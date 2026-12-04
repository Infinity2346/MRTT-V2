// Yandex Telemost (`goloom`) SFU VP8 room transport for MRTT-V2.
//
// Both client workers and server seats join the same Telemost conference URL
// (`https://telemost.yandex.ru/j/<id>`) as ordinary browser-like participants
// using dual WebRTC PeerConnections (subscriber + publisher) over `goloom`
// WebSocket signaling.
//
// MRTT UDP datagrams are batched, AES-128-CTR + HMAC-SHA256 authenticated with
// a room-derived key, and encapsulated inside valid VP8 keyframe/interframe
// payloads with realistic GOP cadence and idle keepalives.

use anyhow::{Context, Result, anyhow, bail};
use bytes::Bytes;
use ctr::cipher::{InnerIvInit, KeyInit, StreamCipher};
use futures_util::{SinkExt, StreamExt};
use hmac::{Hmac, Mac};
use rtc::interceptor::Registry;
use rtc::media::Sample;
use rtc::media_stream::MediaStreamTrack;
use rtc::peer_connection::configuration::RTCConfigurationBuilder;
use rtc::peer_connection::configuration::interceptor_registry::register_default_interceptors;
use rtc::peer_connection::configuration::media_engine::{
    MIME_TYPE_OPUS, MIME_TYPE_VP8, MediaEngine,
};
use rtc::peer_connection::configuration::setting_engine::SettingEngineBuilder;
use rtc::peer_connection::transport::{RTCDtlsRole, RTCIceServer};
use rtc::rtp_transceiver::PayloadType;
use rtc::rtp_transceiver::rtp_sender::{
    RTCRtpCodec, RTCRtpCodecParameters, RTCRtpCodingParameters, RTCRtpEncodingParameters,
    RtpCodecKind,
};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::fmt;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::sync::{Mutex, mpsc, oneshot, watch};
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use webrtc::media_stream::Track;
use webrtc::media_stream::track_local::static_sample::TrackLocalStaticSample;
use webrtc::media_stream::track_local::TrackLocal;
use webrtc::media_stream::track_remote::{TrackRemote, TrackRemoteEvent};
use webrtc::peer_connection::{
    PeerConnection, PeerConnectionBuilder, PeerConnectionEventHandler, RTCIceCandidateInit,
    RTCPeerConnectionIceEvent, RTCPeerConnectionState, RTCSessionDescription,
};
use webrtc::rtp_transceiver::{
    RTCRtpTransceiverDirection, RTCRtpTransceiverInit, RtpSender,
};

type Aes128Ctr128BE = ctr::Ctr128BE<aes::Aes128>;
type Aes128CtrCore = ctr::CtrCore<aes::Aes128, ctr::flavors::Ctr128BE>;

pub type FallbackResolver =
    fn(String) -> std::pin::Pin<Box<dyn std::future::Future<Output = Vec<std::net::IpAddr>> + Send>>;

static FALLBACK_RESOLVER: OnceLock<FallbackResolver> = OnceLock::new();

pub fn set_fallback_resolver(resolver: FallbackResolver) {
    let _ = FALLBACK_RESOLVER.set(resolver);
}

pub const SERVER_PREFIX: &str = "tm-s";
const CLIENT_TAG: &str = "tm-c";

const TELEMOST_ORIGIN: &str = "https://telemost.yandex.ru";
const TELEMOST_REFERER: &str = "https://telemost.yandex.ru/";
const TELEMOST_API_HOST: &str = "cloud-api.yandex.ru";
const TELEMOST_CLIENT_VERSION: &str = "196.1.0";
const CHROME_USER_AGENT: &str =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36";

const JOIN_TIMEOUT: Duration = Duration::from_secs(30);
const HTTP_TIMEOUT: Duration = Duration::from_secs(12);
const WS_PING_INTERVAL: Duration = Duration::from_secs(5);
const DEFAULT_STATE_CHECK_SECS: u64 = 30;
const OUTBOX_CAPACITY: usize = 512;
const INBOX_CAPACITY: usize = 2048;
const MAX_BATCH_DATAGRAMS: usize = 8;
const MAX_BATCH_BYTES: usize = 10_240;
const MAX_VP8_FRAME_BYTES: usize = 262_144;
const GOP_KEYFRAME_INTERVAL: u64 = 40;
const PEER_STALE_TIMEOUT: Duration = Duration::from_secs(18);
const IDLE_BEACON_MIN_MS: u64 = 320;
const IDLE_BEACON_SPAN_MS: u64 = 240;
const FRAME_KIND_BEACON_SERVER: u8 = 0x01;
const FRAME_KIND_BEACON_CLIENT: u8 = 0x02;
const FRAME_KIND_DATA: u8 = 0x03;

// Valid 16x16 VP8 keyframe prefix (20 bytes) and interframe prefix (17 bytes).
// Matching a real VP8 bitstream cadence prevents DPI/SFU classification as raw binary.
const VP8_KEYFRAME_PREFIX: [u8; 20] = [
    0x30, 0x01, 0x00, 0x9d, 0x01, 0x2a, 0x10, 0x00, 0x10, 0x00,
    0x00, 0x47, 0x08, 0x85, 0x85, 0x88, 0x99, 0x84, 0x88, 0xfc,
];
const VP8_INTERFRAME_PREFIX: [u8; 17] = [
    0xb1, 0x01, 0x00, 0x08, 0x11, 0x18, 0x00, 0x18, 0x00, 0x18,
    0x58, 0x2f, 0xf4, 0x00, 0x08, 0x00, 0x00,
];

const DISPLAY_NAMES: &[&str] = &[
    "Алексей", "Дмитрий", "Сергей", "Андрей", "Максим", "Иван", "Павел", "Кирилл",
    "Елена", "Ольга", "Анна", "Мария", "Наталья", "Татьяна", "Артём", "Роман",
];

// ── Target Parsing ────────────────────────────────────────────────────────────

#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct TelemostTarget {
    pub id: String,
}

impl TelemostTarget {
    /// Accepts `https://telemost.yandex.ru/j/03607661833128`,
    /// `https://telemost.360.yandex.ru/j/03607661833128`,
    /// `telemost.yandex.ru/j/03607661833128`, or bare digits `03607661833128`.
    pub fn parse(raw: &str) -> Option<Self> {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            return None;
        }
        let cleaned = trimmed
            .trim_start_matches("https://")
            .trim_start_matches("http://")
            .split(['?', '#'])
            .next()
            .unwrap_or("")
            .trim_end_matches('/');

        let candidate = if let Some(rest) = cleaned.strip_prefix("telemost.yandex.ru/j/") {
            rest
        } else if let Some(rest) = cleaned.strip_prefix("telemost.360.yandex.ru/j/") {
            rest
        } else if let Some(rest) = cleaned.strip_prefix("telemost.yandex.by/j/") {
            rest
        } else if let Some(rest) = cleaned.strip_prefix("telemost.yandex.kz/j/") {
            rest
        } else if cleaned.contains("/j/") {
            let (host, tail) = cleaned.split_once("/j/")?;
            let host_lc = host.to_ascii_lowercase();
            if !(host_lc.ends_with(".yandex.ru")
                || host_lc.ends_with(".yandex.by")
                || host_lc.ends_with(".yandex.kz")
                || host_lc.ends_with(".yandex.com"))
            {
                return None;
            }
            tail
        } else {
            cleaned
        };

        let id = candidate.split('/').next().unwrap_or("");
        if !(6..=32).contains(&id.len()) || !id.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        Some(Self { id: id.to_owned() })
    }

    pub fn uri(&self) -> String {
        format!("https://telemost.yandex.ru/j/{}", self.id)
    }
}

impl fmt::Display for TelemostTarget {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "https://telemost.yandex.ru/j/{}", self.id)
    }
}

// ── Public Participant API (mirrors shared/jitsi_room.rs) ─────────────────────

#[derive(Clone)]
pub struct TelemostSender {
    outbox: mpsc::Sender<(u32, Vec<u8>)>,
    closed: watch::Receiver<bool>,
}

impl TelemostSender {
    pub async fn send(&self, to: &str, data: &[u8]) -> Result<()> {
        if *self.closed.borrow() {
            bail!("комната Телемост закрыта");
        }
        let target_id = u32::from_str_radix(to, 16).unwrap_or(0);
        self.outbox
            .send((target_id, data.to_vec()))
            .await
            .map_err(|_| anyhow!("комната Телемост закрыта"))
    }

    pub fn is_closed(&self) -> bool {
        *self.closed.borrow()
    }
}

pub struct TelemostParticipant {
    endpoint: String,
    outbox: mpsc::Sender<(u32, Vec<u8>)>,
    inbound: mpsc::Receiver<(String, Vec<u8>)>,
    occupants: watch::Receiver<HashMap<String, String>>,
    closed: watch::Receiver<bool>,
    closed_tx: Arc<watch::Sender<bool>>,
    pub_pc: Option<Arc<dyn PeerConnection>>,
    sub_pc: Option<Arc<dyn PeerConnection>>,
    ws_out: mpsc::UnboundedSender<String>,
    tasks: Vec<tokio::task::JoinHandle<()>>,
}

impl TelemostParticipant {
    pub fn endpoint(&self) -> &str {
        &self.endpoint
    }

    pub fn sender(&self) -> TelemostSender {
        TelemostSender {
            outbox: self.outbox.clone(),
            closed: self.closed.clone(),
        }
    }

    pub fn occupants(&self) -> watch::Receiver<HashMap<String, String>> {
        self.occupants.clone()
    }

    pub async fn recv(&mut self) -> Option<(String, Vec<u8>)> {
        self.inbound.recv().await
    }

    pub async fn leave(&mut self) {
        let _ = self.closed_tx.send(true);
        let _ = self.ws_out.send(String::new());
        if let Some(pc) = self.pub_pc.take() {
            let _ = tokio::time::timeout(Duration::from_secs(2), pc.close()).await;
        }
        if let Some(pc) = self.sub_pc.take() {
            let _ = tokio::time::timeout(Duration::from_secs(2), pc.close()).await;
        }
        for handle in self.tasks.drain(..) {
            handle.abort();
        }
    }
}

impl Drop for TelemostParticipant {
    fn drop(&mut self) {
        let _ = self.closed_tx.send(true);
        for handle in self.tasks.drain(..) {
            handle.abort();
        }
    }
}

pub fn peers_in(occupants: &HashMap<String, String>, prefix: &str) -> Vec<String> {
    let mut list: Vec<String> = occupants
        .iter()
        .filter(|(_, role)| role.starts_with(prefix))
        .map(|(id, _)| id.clone())
        .collect();
    list.sort();
    list
}

// ── Room Creation via Yandex Session Cookie ───────────────────────────────────

/// Creates a live ~24h Yandex Telemost conference using personal Yandex session cookies,
/// without joining or ending the call in UI.
pub async fn create_conference_with_cookie(cookie: &str) -> Result<TelemostTarget> {
    let cookie = cookie.trim();
    if cookie.is_empty() {
        bail!("пустые куки Яндекса");
    }
    let instance_id = random_uuid_v4();
    let me_headers = vec![
        ("Cookie", cookie.to_owned()),
        ("Origin", TELEMOST_ORIGIN.to_owned()),
        ("Referer", TELEMOST_REFERER.to_owned()),
        ("Client-Instance-Id", instance_id.clone()),
        ("X-Telemost-Client-Version", TELEMOST_CLIENT_VERSION.to_owned()),
        ("Accept", "application/json".to_owned()),
    ];
    let (me_status, me_body) = https_request(
        "GET",
        TELEMOST_API_HOST,
        "/telemost_front/v2/telemost/users/me",
        &me_headers,
        None,
    )
    .await
    .context("запрос профиля Телемост")?;
    if !(200..300).contains(&me_status) {
        bail!("Яндекс отклонил сессию (HTTP {me_status})");
    }
    let me_json: Value = serde_json::from_slice(&me_body).context("ответ users/me")?;
    let uid = me_json
        .get("uid")
        .and_then(|v| {
            v.as_str()
                .map(ToOwned::to_owned)
                .or_else(|| v.as_u64().map(|n| n.to_string()))
        })
        .filter(|s| !s.is_empty())
        .context("Яндекс не вернул uid")?;

    let create_headers = vec![
        ("Cookie", cookie.to_owned()),
        ("X-Uid", uid),
        ("Origin", TELEMOST_ORIGIN.to_owned()),
        ("Referer", TELEMOST_REFERER.to_owned()),
        ("Content-Type", "application/json".to_owned()),
        ("Accept", "application/json".to_owned()),
        ("Client-Instance-Id", instance_id),
        ("Idempotency-Key", random_uuid_v4()),
        ("X-Telemost-Client-Version", TELEMOST_CLIENT_VERSION.to_owned()),
    ];
    let (status, body) = https_request(
        "POST",
        TELEMOST_API_HOST,
        "/telemost_front/v2/telemost/conferences?next_gen_media_platform_allowed=true",
        &create_headers,
        Some(b"{}"),
    )
    .await
    .context("создание конференции Телемост")?;
    if !(200..300).contains(&status) {
        bail!("не удалось создать встречу Телемост (HTTP {status})");
    }
    let resp: Value = serde_json::from_slice(&body).context("ответ создания встречи")?;
    let uri = resp
        .get("uri")
        .and_then(Value::as_str)
        .context("ответ Телемост без uri")?;
    TelemostTarget::parse(uri).with_context(|| format!("некорректный uri Телемост: {uri}"))
}

// ── Join Flow ─────────────────────────────────────────────────────────────────

pub async fn join(target: &TelemostTarget, server_seat: Option<usize>) -> Result<TelemostParticipant> {
    tokio::time::timeout(JOIN_TIMEOUT, join_inner(target, server_seat))
        .await
        .map_err(|_| anyhow!("вход в комнату Телемост {target}: таймаут"))?
        .with_context(|| format!("комната Телемост {target}"))
}

async fn join_inner(
    target: &TelemostTarget,
    server_seat: Option<usize>,
) -> Result<TelemostParticipant> {
    let instance_id = random_uuid_v4();
    let display_name = pick_display_name();
    let conn = fetch_connection_info(target, &instance_id, display_name).await?;

    let local_id = random_nonzero_u32();
    let endpoint = format!("{local_id:08x}");
    let cipher = Arc::new(RoomCipher::new(&target.id));

    let (ws_out, mut ws_in) = connect_goloom_ws(&conn.media_server_url).await?;

    // Send initial `hello` matching the real Telemost browser SDK.
    send_hello(&ws_out, &conn, display_name)?;

    // Wait for `serverHello` and extract ICE servers.
    let server_hello = wait_for_server_hello(&ws_out, &mut ws_in).await?;
    let mut ice_servers = conn.ice_servers.clone();
    ice_servers.extend(parse_rtc_ice_servers(&server_hello));
    if ice_servers.is_empty() {
        ice_servers.push(RTCIceServer {
            urls: vec!["stun:stun.l.google.com:19302".to_owned()],
            ..Default::default()
        });
    }

    let (closed_tx, closed) = watch::channel(false);
    let closed_tx = Arc::new(closed_tx);
    let (outbox_tx, outbox_rx) = mpsc::channel::<(u32, Vec<u8>)>(OUTBOX_CAPACITY);
    let (inbound_tx, inbound_rx) = mpsc::channel::<(String, Vec<u8>)>(INBOX_CAPACITY);
    let (occupants_tx, occupants_rx) = watch::channel(HashMap::<String, String>::new());
    let peer_seen = Arc::new(Mutex::new(HashMap::<String, (String, Instant)>::new()));

    let pub_pc_seq = Arc::new(AtomicU32::new(1));
    let sub_pc_seq = Arc::new(AtomicU32::new(1));
    let ready_flag = Arc::new(AtomicBool::new(false));
    let (pub_answer_tx, pub_answer_rx) = oneshot::channel::<()>();

    // Build Subscriber PeerConnection (receives remote VP8 tracks).
    let sub_pc = build_subscriber_pc(
        ice_servers.clone(),
        ws_out.clone(),
        sub_pc_seq.clone(),
        closed_tx.clone(),
        local_id,
        cipher.clone(),
        inbound_tx.clone(),
        occupants_tx.clone(),
        peer_seen.clone(),
    )
    .await?;

    // Build Publisher PeerConnection (sends Opus + VP8 video track).
    let (pub_pc, video_track, video_sender, video_ssrc) = build_publisher_pc(
        ice_servers,
        ws_out.clone(),
        pub_pc_seq.clone(),
        closed_tx.clone(),
    )
    .await?;

    // Drain local track RTCP feedback events so internal driver channel never stalls.
    let mut tasks = Vec::new();
    {
        let track = video_track.clone();
        tasks.push(tokio::spawn(async move {
            while track.poll().await.is_some() {}
        }));
    }

    // Signaling loop: handles subscriberSdpOffer, publisherSdpAnswer, trickle ICE,
    // track/participant updates, and acks every server message.
    let (pub_answer_slot, mut pub_answer_rx_wait) = (Arc::new(Mutex::new(Some(pub_answer_tx))), pub_answer_rx);
    {
        let ws_out_sig = ws_out.clone();
        let sub_pc_sig = sub_pc.clone();
        let pub_pc_sig = pub_pc.clone();
        let sub_seq_sig = sub_pc_seq.clone();
        let pub_seq_sig = pub_pc_seq.clone();
        let closed_sig = closed_tx.clone();
        let ready_sig = ready_flag.clone();
        tasks.push(tokio::spawn(async move {
            let mut sub_remote_set = false;
            let mut pub_remote_set = false;
            let mut pub_offer_sent = false;
            let mut pending_sub_ice: Vec<RTCIceCandidateInit> = Vec::new();
            let mut pending_pub_ice: Vec<RTCIceCandidateInit> = Vec::new();
            let mut audio_mid = String::from("0");
            let mut video_mid = String::from("1");

            while let Some(raw) = ws_in.recv().await {
                let Ok(msg) = serde_json::from_str::<Value>(&raw) else {
                    continue;
                };
                if let Some(uid) = msg.get("uid").and_then(Value::as_str)
                    && !uid.is_empty()
                    && msg.get("ack").is_none()
                    && msg.get("pong").is_none()
                {
                    let _ = send_ack(&ws_out_sig, uid);
                }

                if let Some(offer) = msg.get("subscriberSdpOffer") {
                    let sdp = offer.get("sdp").and_then(Value::as_str).unwrap_or("");
                    let seq = offer.get("pcSeq").and_then(Value::as_u64).unwrap_or(1) as u32;
                    if sdp.is_empty() {
                        continue;
                    }
                    sub_seq_sig.store(seq, Ordering::Release);
                    let Ok(desc) = RTCSessionDescription::offer(sdp.to_owned()) else {
                        continue;
                    };
                    if sub_pc_sig.set_remote_description(desc).await.is_err() {
                        let _ = closed_sig.send(true);
                        break;
                    }
                    sub_remote_set = true;
                    for cand in pending_sub_ice.drain(..) {
                        let _ = sub_pc_sig.add_ice_candidate(cand).await;
                    }
                    let Ok(answer) = sub_pc_sig.create_answer(None).await else {
                        let _ = closed_sig.send(true);
                        break;
                    };
                    let answer_sdp = answer.sdp.clone();
                    if sub_pc_sig.set_local_description(answer).await.is_err() {
                        let _ = closed_sig.send(true);
                        break;
                    }
                    let _ = send_subscriber_answer(&ws_out_sig, &answer_sdp, seq);

                    if !pub_offer_sent {
                        pub_offer_sent = true;
                        let pseq = pub_seq_sig.load(Ordering::Acquire);
                        if let Ok(pub_offer) = pub_pc_sig.create_offer(None).await {
                            let raw_sdp = pub_offer.sdp.clone();
                            if pub_pc_sig.set_local_description(pub_offer).await.is_ok() {
                                let munged = munge_sdp_add_video_content(&raw_sdp);
                                let (a_mid, v_mid) = extract_media_mids(&munged);
                                if !a_mid.is_empty() {
                                    audio_mid = a_mid;
                                }
                                if !v_mid.is_empty() {
                                    video_mid = v_mid;
                                }
                                let _ = send_publisher_offer(
                                    &ws_out_sig,
                                    &munged,
                                    pseq,
                                    &audio_mid,
                                    &video_mid,
                                );
                            }
                        }
                    }
                } else if let Some(answer) = msg.get("publisherSdpAnswer") {
                    let sdp = answer.get("sdp").and_then(Value::as_str).unwrap_or("");
                    if sdp.is_empty() {
                        continue;
                    }
                    let Ok(desc) = RTCSessionDescription::answer(sdp.to_owned()) else {
                        continue;
                    };
                    if pub_pc_sig.set_remote_description(desc).await.is_err() {
                        let _ = closed_sig.send(true);
                        break;
                    }
                    pub_remote_set = true;
                    for cand in pending_pub_ice.drain(..) {
                        let _ = pub_pc_sig.add_ice_candidate(cand).await;
                    }

                    // Send Goloom browser init bundle: codecs info, track descriptions, and slot ramp.
                    let _ = send_sdk_codecs_info(&ws_out_sig);
                    let _ = send_publisher_track_descriptions(&ws_out_sig, &audio_mid, &video_mid);
                    let ws_slots = ws_out_sig.clone();
                    tokio::spawn(async move {
                        send_startup_slots_ramp(&ws_slots).await;
                    });
                    ready_sig.store(true, Ordering::Release);
                    if let Some(tx) = pub_answer_slot.lock().await.take() {
                        let _ = tx.send(());
                    }
                } else if let Some(ice) = msg.get("webrtcIceCandidate") {
                    let cand_str = ice.get("candidate").and_then(Value::as_str).unwrap_or("");
                    if cand_str.is_empty() {
                        continue;
                    }
                    let init = RTCIceCandidateInit {
                        candidate: cand_str.to_owned(),
                        sdp_mid: ice
                            .get("sdpMid")
                            .and_then(Value::as_str)
                            .map(ToOwned::to_owned),
                        sdp_mline_index: ice
                            .get("sdpMlineIndex")
                            .and_then(Value::as_u64)
                            .map(|v| v as u16),
                        ..Default::default()
                    };
                    let target_kind = ice.get("target").and_then(Value::as_str).unwrap_or("");
                    if target_kind.eq_ignore_ascii_case("PUBLISHER") {
                        if pub_remote_set {
                            let _ = pub_pc_sig.add_ice_candidate(init).await;
                        } else {
                            pending_pub_ice.push(init);
                        }
                    } else if sub_remote_set {
                        let _ = sub_pc_sig.add_ice_candidate(init).await;
                    } else {
                        pending_sub_ice.push(init);
                    }
                } else if msg.get("bye").is_some() || msg.get("close").is_some() {
                    let _ = closed_sig.send(true);
                    break;
                }
            }
            let _ = closed_sig.send(true);
        }));
    }

    // Wait for SDP negotiation (publisherSdpAnswer) to finish.
    tokio::select! {
        res = &mut pub_answer_rx_wait => {
            if res.is_err() {
                bail!("сигналинг Телемост оборвался до завершения SDP");
            }
        }
        _ = tokio::time::sleep(Duration::from_secs(18)) => {
            bail!("таймаут SDP-рукопожатия Телемост");
        }
    }

    // Determine negotiated VP8 RTP payload type.
    let payload_type = negotiated_payload_type(&video_sender).await.unwrap_or(96);

    // Keepalive task 1: WS JSON ping every 5s.
    {
        let ws_ping = ws_out.clone();
        let mut closed_rx = closed.clone();
        tasks.push(tokio::spawn(async move {
            let mut ticker = tokio::time::interval(WS_PING_INTERVAL);
            ticker.tick().await;
            loop {
                tokio::select! {
                    _ = ticker.tick() => {
                        if *closed_rx.borrow() {
                            break;
                        }
                        let msg = json!({
                            "uid": random_uuid_v4(),
                            "ping": {}
                        });
                        if ws_ping.send(msg.to_string()).is_err() {
                            break;
                        }
                    }
                    changed = closed_rx.changed() => {
                        if changed.is_err() || *closed_rx.borrow() {
                            break;
                        }
                    }
                }
            }
        }));
    }

    // Keepalive task 2: HTTP POST /request-states every `state_check_interval_seconds`.
    {
        let target_uri = target.uri();
        let instance_id_ka = instance_id.clone();
        let peer_id_ka = conn.peer_id.clone();
        let interval_secs = conn.state_check_interval_secs.clamp(15, 60);
        let mut closed_rx = closed.clone();
        tasks.push(tokio::spawn(async move {
            let mut ticker = tokio::time::interval(Duration::from_secs(interval_secs));
            ticker.tick().await;
            loop {
                tokio::select! {
                    _ = ticker.tick() => {
                        if *closed_rx.borrow() {
                            break;
                        }
                        let _ = send_request_states(&target_uri, &instance_id_ka, &peer_id_ka).await;
                    }
                    changed = closed_rx.changed() => {
                        if changed.is_err() || *closed_rx.borrow() {
                            break;
                        }
                    }
                }
            }
        }));
    }

    // Occupant janitor: expire stale peers that stopped sending VP8 beacons/data.
    {
        let peer_seen_jan = peer_seen.clone();
        let occupants_jan = occupants_tx.clone();
        let mut closed_rx = closed.clone();
        tasks.push(tokio::spawn(async move {
            let mut ticker = tokio::time::interval(Duration::from_secs(5));
            loop {
                tokio::select! {
                    _ = ticker.tick() => {
                        if *closed_rx.borrow() {
                            break;
                        }
                        let mut seen = peer_seen_jan.lock().await;
                        let before = seen.len();
                        seen.retain(|_, (_, at)| at.elapsed() < PEER_STALE_TIMEOUT);
                        if seen.len() != before {
                            let snapshot: HashMap<String, String> = seen
                                .iter()
                                .map(|(id, (role, _))| (id.clone(), role.clone()))
                                .collect();
                            let _ = occupants_jan.send(snapshot);
                        }
                    }
                    changed = closed_rx.changed() => {
                        if changed.is_err() || *closed_rx.borrow() {
                            break;
                        }
                    }
                }
            }
        }));
    }

    // Outbound VP8 video writer: batches MRTT datagrams + emits stealth I/P VP8 cadence + beacons.
    {
        let closed_out = closed_tx.clone();
        let role_kind = if server_seat.is_some() {
            FRAME_KIND_BEACON_SERVER
        } else {
            FRAME_KIND_BEACON_CLIENT
        };
        let seat_byte = server_seat.unwrap_or(0).min(255) as u8;
        tasks.push(tokio::spawn(pump_vp8_out(
            outbox_rx,
            video_track,
            video_ssrc,
            payload_type,
            local_id,
            role_kind,
            seat_byte,
            cipher,
            closed_out,
        )));
    }

    Ok(TelemostParticipant {
        endpoint,
        outbox: outbox_tx,
        inbound: inbound_rx,
        occupants: occupants_rx,
        closed,
        closed_tx,
        pub_pc: Some(pub_pc),
        sub_pc: Some(sub_pc),
        ws_out,
        tasks,
    })
}

// ── Outbound VP8 Pump ─────────────────────────────────────────────────────────

#[allow(clippy::too_many_arguments)]
async fn pump_vp8_out(
    mut outbox: mpsc::Receiver<(u32, Vec<u8>)>,
    video_track: Arc<TrackLocalStaticSample>,
    ssrc: u32,
    payload_type: PayloadType,
    local_id: u32,
    beacon_kind: u8,
    seat_byte: u8,
    cipher: Arc<RoomCipher>,
    closed: Arc<watch::Sender<bool>>,
) {
    let mut frame_index: u64 = 0;

    // Emit 3 immediate startup beacons (as keyframes) so remote peers discover us quickly.
    for _ in 0..3 {
        let frame = build_beacon_frame(&cipher, local_id, beacon_kind, seat_byte, true);
        if write_vp8_sample(&video_track, ssrc, payload_type, frame).await.is_err() {
            let _ = closed.send(true);
            return;
        }
        frame_index += 1;
        tokio::time::sleep(Duration::from_millis(90)).await;
    }

    let mut pending: Option<(u32, Vec<u8>)> = None;

    loop {
        let idle_ms = IDLE_BEACON_MIN_MS + (random_u32() as u64 % IDLE_BEACON_SPAN_MS);
        let first = match pending.take() {
            Some(item) => Some(item),
            None => match tokio::time::timeout(Duration::from_millis(idle_ms), outbox.recv()).await {
                Ok(Some(item)) => Some(item),
                Ok(None) => break,
                Err(_) => None,
            },
        };

        let keyframe = frame_index % GOP_KEYFRAME_INTERVAL == 0;
        let frame = match first {
            Some((target_id, first_pkt)) => {
                let mut batch = vec![first_pkt];
                let mut total_bytes = batch[0].len();
                while batch.len() < MAX_BATCH_DATAGRAMS && total_bytes < MAX_BATCH_BYTES {
                    match outbox.try_recv() {
                        Ok((next_target, next_pkt)) => {
                            if next_target == target_id
                                && total_bytes + next_pkt.len() <= MAX_BATCH_BYTES
                            {
                                total_bytes += next_pkt.len();
                                batch.push(next_pkt);
                            } else {
                                pending = Some((next_target, next_pkt));
                                break;
                            }
                        }
                        Err(_) => break,
                    }
                }
                build_data_frame(
                    &cipher,
                    local_id,
                    target_id,
                    beacon_kind,
                    seat_byte,
                    &batch,
                    keyframe,
                )
            }
            None => build_beacon_frame(&cipher, local_id, beacon_kind, seat_byte, keyframe),
        };

        if write_vp8_sample(&video_track, ssrc, payload_type, frame).await.is_err() {
            break;
        }
        frame_index = frame_index.wrapping_add(1);
    }

    let _ = closed.send(true);
}

async fn write_vp8_sample(
    track: &TrackLocalStaticSample,
    ssrc: u32,
    payload_type: PayloadType,
    frame: Vec<u8>,
) -> Result<()> {
    track
        .sample_writer(ssrc, payload_type)
        .write_sample(&Sample {
            data: Bytes::from(frame),
            duration: Duration::from_millis(16),
            ..Sample::new(Instant::now())
        })
        .await
        .map_err(|error| anyhow!("VP8 write_sample: {error}"))
}

// ── PeerConnection Builders & Event Handlers ──────────────────────────────────

struct SubHandler {
    ws_out: mpsc::UnboundedSender<String>,
    pc_seq: Arc<AtomicU32>,
    closed: Arc<watch::Sender<bool>>,
    local_id: u32,
    cipher: Arc<RoomCipher>,
    inbound: mpsc::Sender<(String, Vec<u8>)>,
    occupants: watch::Sender<HashMap<String, String>>,
    peer_seen: Arc<Mutex<HashMap<String, (String, Instant)>>>,
}

#[async_trait::async_trait]
impl PeerConnectionEventHandler for SubHandler {
    async fn on_ice_candidate(&self, event: RTCPeerConnectionIceEvent) {
        if let Ok(init) = event.candidate.to_json() {
            let _ = send_ice_candidate(
                &self.ws_out,
                "SUBSCRIBER",
                self.pc_seq.load(Ordering::Acquire),
                &init,
            );
        }
    }

    async fn on_connection_state_change(&self, state: RTCPeerConnectionState) {
        if matches!(
            state,
            RTCPeerConnectionState::Failed | RTCPeerConnectionState::Closed
        ) {
            let _ = self.closed.send(true);
        }
    }

    async fn on_track(&self, track: Arc<dyn TrackRemote>) {
        if track.kind().await != RtpCodecKind::Video {
            // Drain audio tracks quietly so buffers never accumulate.
            tokio::spawn(async move {
                while track.poll().await.is_some() {}
            });
            return;
        }
        let local_id = self.local_id;
        let cipher = self.cipher.clone();
        let inbound = self.inbound.clone();
        let occupants = self.occupants.clone();
        let peer_seen = self.peer_seen.clone();
        tokio::spawn(async move {
            let mut depacketizer = Vp8Depacketizer::new();
            while let Some(event) = track.poll().await {
                if let TrackRemoteEvent::OnRtpPacket(pkt) = event
                    && let Some(frame) =
                        depacketizer.push(pkt.header.sequence_number, pkt.header.marker, &pkt.payload)
                {
                    handle_vp8_frame(
                        &cipher,
                        local_id,
                        &frame,
                        &inbound,
                        &occupants,
                        &peer_seen,
                    )
                    .await;
                }
            }
        });
    }
}

struct PubHandler {
    ws_out: mpsc::UnboundedSender<String>,
    pc_seq: Arc<AtomicU32>,
    closed: Arc<watch::Sender<bool>>,
}

#[async_trait::async_trait]
impl PeerConnectionEventHandler for PubHandler {
    async fn on_ice_candidate(&self, event: RTCPeerConnectionIceEvent) {
        if let Ok(init) = event.candidate.to_json() {
            let _ = send_ice_candidate(
                &self.ws_out,
                "PUBLISHER",
                self.pc_seq.load(Ordering::Acquire),
                &init,
            );
        }
    }

    async fn on_connection_state_change(&self, state: RTCPeerConnectionState) {
        if matches!(
            state,
            RTCPeerConnectionState::Failed | RTCPeerConnectionState::Closed
        ) {
            let _ = self.closed.send(true);
        }
    }
}

#[allow(clippy::too_many_arguments)]
async fn build_subscriber_pc(
    ice_servers: Vec<RTCIceServer>,
    ws_out: mpsc::UnboundedSender<String>,
    pc_seq: Arc<AtomicU32>,
    closed: Arc<watch::Sender<bool>>,
    local_id: u32,
    cipher: Arc<RoomCipher>,
    inbound: mpsc::Sender<(String, Vec<u8>)>,
    occupants: watch::Sender<HashMap<String, String>>,
    peer_seen: Arc<Mutex<HashMap<String, (String, Instant)>>>,
) -> Result<Arc<dyn PeerConnection>> {
    let mut media = MediaEngine::default();
    media
        .register_default_codecs()
        .map_err(|e| anyhow!("MediaEngine sub: {e}"))?;
    let registry = register_default_interceptors(Registry::new(), &mut media)
        .map_err(|e| anyhow!("Interceptors sub: {e}"))?;
    let setting_engine = SettingEngineBuilder::new()
        .with_answering_dtls_role(RTCDtlsRole::Server)
        .build();
    let pc = PeerConnectionBuilder::new()
        .with_configuration(
            RTCConfigurationBuilder::new()
                .with_ice_servers(ice_servers)
                .build(),
        )
        .with_media_engine(media)
        .with_interceptor_registry(registry)
        .with_setting_engine(setting_engine)
        .with_handler(Arc::new(SubHandler {
            ws_out,
            pc_seq,
            closed,
            local_id,
            cipher,
            inbound,
            occupants,
            peer_seen,
        }))
        .with_udp_addrs(vec!["0.0.0.0:0".to_owned()])
        .build()
        .await
        .map_err(|e| anyhow!("WebRTC sub_pc: {e}"))?;
    Ok(Arc::new(pc))
}

async fn build_publisher_pc(
    ice_servers: Vec<RTCIceServer>,
    ws_out: mpsc::UnboundedSender<String>,
    pc_seq: Arc<AtomicU32>,
    closed: Arc<watch::Sender<bool>>,
) -> Result<(
    Arc<dyn PeerConnection>,
    Arc<TrackLocalStaticSample>,
    Arc<dyn RtpSender>,
    u32,
)> {
    let mut media = MediaEngine::default();
    let audio_codec = RTCRtpCodecParameters {
        rtp_codec: RTCRtpCodec {
            mime_type: MIME_TYPE_OPUS.to_owned(),
            clock_rate: 48000,
            channels: 2,
            sdp_fmtp_line: "minptime=10;useinbandfec=1".to_owned(),
            rtcp_feedback: vec![],
        },
        payload_type: 111,
        ..Default::default()
    };
    let video_codec = RTCRtpCodecParameters {
        rtp_codec: RTCRtpCodec {
            mime_type: MIME_TYPE_VP8.to_owned(),
            clock_rate: 90000,
            channels: 0,
            sdp_fmtp_line: String::new(),
            rtcp_feedback: vec![],
        },
        payload_type: 96,
        ..Default::default()
    };
    media
        .register_codec(audio_codec.clone(), RtpCodecKind::Audio)
        .map_err(|e| anyhow!("register opus: {e}"))?;
    media
        .register_codec(video_codec.clone(), RtpCodecKind::Video)
        .map_err(|e| anyhow!("register vp8: {e}"))?;
    let registry = register_default_interceptors(Registry::new(), &mut media)
        .map_err(|e| anyhow!("Interceptors pub: {e}"))?;
    let setting_engine = SettingEngineBuilder::new()
        .with_answering_dtls_role(RTCDtlsRole::Server)
        .build();

    let pc = PeerConnectionBuilder::new()
        .with_configuration(
            RTCConfigurationBuilder::new()
                .with_ice_servers(ice_servers)
                .build(),
        )
        .with_media_engine(media)
        .with_interceptor_registry(registry)
        .with_setting_engine(setting_engine)
        .with_handler(Arc::new(PubHandler {
            ws_out,
            pc_seq,
            closed,
        }))
        .with_udp_addrs(vec!["0.0.0.0:0".to_owned()])
        .build()
        .await
        .map_err(|e| anyhow!("WebRTC pub_pc: {e}"))?;
    let pc: Arc<dyn PeerConnection> = Arc::new(pc);

    let stream_id = random_uuid_v4();
    let audio_ssrc = random_nonzero_u32();
    let audio_track: Arc<TrackLocalStaticSample> = Arc::new(
        TrackLocalStaticSample::new(
            Instant::now(),
            MediaStreamTrack::new(
                stream_id.clone(),
                format!("audio-{}", random_uuid_v4()),
                "audio".to_owned(),
                RtpCodecKind::Audio,
                vec![RTCRtpEncodingParameters {
                    rtp_coding_parameters: RTCRtpCodingParameters {
                        ssrc: Some(audio_ssrc),
                        ..Default::default()
                    },
                    codec: audio_codec.rtp_codec.clone(),
                    ..Default::default()
                }],
            ),
        )
        .map_err(|e| anyhow!("audio track: {e}"))?,
    );
    let _audio_tr = pc
        .add_transceiver_from_track(
            audio_track as Arc<dyn TrackLocal>,
            Some(RTCRtpTransceiverInit {
                direction: RTCRtpTransceiverDirection::Sendonly,
                ..Default::default()
            }),
        )
        .await
        .map_err(|e| anyhow!("add audio transceiver: {e}"))?;

    let video_ssrc = random_nonzero_u32();
    let video_track: Arc<TrackLocalStaticSample> = Arc::new(
        TrackLocalStaticSample::new(
            Instant::now(),
            MediaStreamTrack::new(
                stream_id,
                format!("video-{}", random_uuid_v4()),
                "video".to_owned(),
                RtpCodecKind::Video,
                vec![RTCRtpEncodingParameters {
                    rtp_coding_parameters: RTCRtpCodingParameters {
                        ssrc: Some(video_ssrc),
                        ..Default::default()
                    },
                    codec: video_codec.rtp_codec.clone(),
                    ..Default::default()
                }],
            ),
        )
        .map_err(|e| anyhow!("video track: {e}"))?,
    );
    let video_tr = pc
        .add_transceiver_from_track(
            Arc::clone(&video_track) as Arc<dyn TrackLocal>,
            Some(RTCRtpTransceiverInit {
                direction: RTCRtpTransceiverDirection::Sendonly,
                ..Default::default()
            }),
        )
        .await
        .map_err(|e| anyhow!("add video transceiver: {e}"))?;
    let video_sender = video_tr
        .sender()
        .await
        .map_err(|e| anyhow!("video transceiver sender: {e}"))?
        .context("отсутствует RtpSender для видео")?;

    Ok((pc, video_track, video_sender, video_ssrc))
}

async fn negotiated_payload_type(sender: &Arc<dyn RtpSender>) -> Result<PayloadType> {
    sender
        .get_parameters()
        .await
        .map_err(|e| anyhow!("get_parameters: {e}"))?
        .rtp_parameters
        .codecs
        .first()
        .map(|codec| codec.payload_type)
        .ok_or_else(|| anyhow!("нет согласованного VP8 payload type"))
}

// ── Goloom Signaling Messages ─────────────────────────────────────────────────

struct ConnectionInfo {
    peer_id: String,
    room_id: String,
    credentials: String,
    media_server_url: String,
    service_name: String,
    ice_servers: Vec<RTCIceServer>,
    state_check_interval_secs: u64,
}

async fn fetch_connection_info(
    target: &TelemostTarget,
    instance_id: &str,
    display_name: &str,
) -> Result<ConnectionInfo> {
    let encoded_uri = url_encode(&target.uri());
    let encoded_name = url_encode(display_name);
    let path = format!(
        "/telemost_front/v2/telemost/conferences/{encoded_uri}/connection?next_gen_media_platform_allowed=true&display_name={encoded_name}&waiting_room_supported=true"
    );
    let headers = vec![
        ("Origin", TELEMOST_ORIGIN.to_owned()),
        ("Referer", TELEMOST_REFERER.to_owned()),
        ("Accept", "application/json".to_owned()),
        ("Client-Instance-Id", instance_id.to_owned()),
        ("X-Telemost-Client-Version", TELEMOST_CLIENT_VERSION.to_owned()),
    ];
    let (status, body) = https_request("GET", TELEMOST_API_HOST, &path, &headers, None)
        .await
        .context("запрос connection Телемост")?;
    if !(200..300).contains(&status) {
        let preview = String::from_utf8_lossy(&body);
        bail!(
            "Телемост отклонил вход (HTTP {status}): {}",
            preview.chars().take(160).collect::<String>()
        );
    }
    let json: Value = serde_json::from_slice(&body).context("JSON ответа connection")?;

    if json.get("access_level").and_then(Value::as_str) == Some("WAITING_ROOM") {
        bail!("комната Телемост требует подтверждения организатора (комната ожидания)");
    }

    let peer_id = json
        .get("peer_id")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .context("нет peer_id")?
        .to_owned();
    let room_id = json
        .get("room_id")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .context("нет room_id")?
        .to_owned();
    let credentials = json
        .get("credentials")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .context("нет credentials")?
        .to_owned();
    let cfg = json
        .get("client_configuration")
        .context("нет client_configuration")?;
    let media_server_url = cfg
        .get("media_server_url")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .context("нет media_server_url")?
        .to_owned();
    let service_name = cfg
        .get("service_name")
        .and_then(Value::as_str)
        .unwrap_or("telemost")
        .to_owned();
    let state_check_interval_secs = cfg
        .get("state_check_interval_seconds")
        .and_then(Value::as_u64)
        .unwrap_or(DEFAULT_STATE_CHECK_SECS);
    let ice_servers = cfg
        .get("ice_servers")
        .map(parse_ice_server_array)
        .unwrap_or_default();

    Ok(ConnectionInfo {
        peer_id,
        room_id,
        credentials,
        media_server_url,
        service_name,
        ice_servers,
        state_check_interval_secs,
    })
}

async fn send_request_states(target_uri: &str, instance_id: &str, peer_id: &str) -> Result<()> {
    let encoded_uri = url_encode(target_uri);
    let path = format!("/telemost_front/v2/telemost/conferences/{encoded_uri}/request-states");
    let headers = vec![
        ("Origin", TELEMOST_ORIGIN.to_owned()),
        ("Referer", TELEMOST_REFERER.to_owned()),
        ("Content-Type", "application/json".to_owned()),
        ("Accept", "application/json".to_owned()),
        ("Client-Instance-Id", instance_id.to_owned()),
        ("X-Telemost-Client-Version", TELEMOST_CLIENT_VERSION.to_owned()),
    ];
    let body = json!({ "peer_id": peer_id }).to_string();
    let _ = https_request("POST", TELEMOST_API_HOST, &path, &headers, Some(body.as_bytes())).await?;
    Ok(())
}

async fn connect_goloom_ws(
    url: &str,
) -> Result<(mpsc::UnboundedSender<String>, mpsc::UnboundedReceiver<String>)> {
    let (host, port) = parse_ws_host_port(url)?;
    let mut request = url.into_client_request().context("WS request")?;
    request.headers_mut().insert("Origin", TELEMOST_ORIGIN.parse()?);
    request
        .headers_mut()
        .insert("User-Agent", CHROME_USER_AGENT.parse()?);
    let tcp = connect_tcp(&host, port).await?;
    let (ws, _) = tokio_tungstenite::client_async_tls(request, tcp)
        .await
        .with_context(|| format!("Goloom WS {host}"))?;
    let (mut sink, mut stream) = ws.split();
    let (out_tx, mut out_rx) = mpsc::unbounded_channel::<String>();
    let (in_tx, in_rx) = mpsc::unbounded_channel::<String>();

    tokio::spawn(async move {
        while let Some(text) = out_rx.recv().await {
            if text.is_empty() {
                let _ = sink.send(Message::Close(None)).await;
                break;
            }
            if sink.send(Message::Text(text.into())).await.is_err() {
                break;
            }
        }
    });
    tokio::spawn(async move {
        while let Some(Ok(message)) = stream.next().await {
            match message {
                Message::Text(text) => {
                    if in_tx.send(text.to_string()).is_err() {
                        break;
                    }
                }
                Message::Close(_) => break,
                _ => {}
            }
        }
    });
    Ok((out_tx, in_rx))
}

fn send_hello(
    ws_out: &mpsc::UnboundedSender<String>,
    conn: &ConnectionInfo,
    display_name: &str,
) -> Result<()> {
    let meta = json!({
        "name": display_name,
        "role": "SPEAKER",
        "description": "",
        "sendAudio": false,
        "sendVideo": true,
    })
    .to_string();
    let msg = json!({
        "uid": random_uuid_v4(),
        "hello": {
            "participantMeta": meta,
            "participantAttributes": {
                "name": display_name,
                "role": "SPEAKER",
                "description": "",
            },
            "sendAudio": false,
            "sendVideo": true,
            "sendSharing": false,
            "participantId": conn.peer_id,
            "roomId": conn.room_id,
            "serviceName": conn.service_name,
            "credentials": conn.credentials,
            "capabilitiesOffer": {
                "offerAnswerMode": ["SEPARATE"],
                "initialSubscriberOffer": ["ON_HELLO"],
                "slotsMode": ["FROM_CONTROLLER"],
                "simulcastMode": ["DISABLED", "STATIC"],
                "selfSubscriberAudio": ["DISABLED"],
                "selfSubscriberVideo": ["DISABLED"],
                "selfSubscriberSharing": ["DISABLED"],
                "dataChannelSharing": ["DISABLED"],
                "videoDegradationPreference": ["MAINTAIN_FRAMERATE"],
                "audioLevel": ["DISABLED"],
                "red": ["DISABLED"],
                "rtx": ["ENABLED", "DISABLED"],
                "svc": ["DISABLED"],
                "av1": ["DISABLED"],
                "vp9": ["DISABLED"],
                "h264": ["DISABLED"],
                "vp8": ["ENABLED"],
            },
            "sdkInfo": {
                "implementation": "browser",
                "version": "6.0.0",
                "userAgent": CHROME_USER_AGENT,
                "hwConcurrency": 8,
            },
            "sdkInitializationId": random_uuid_v4(),
            "disablePublisher": false,
            "disableSubscriber": false,
            "disableSubscriberAudio": false,
        }
    });
    ws_out
        .send(msg.to_string())
        .map_err(|_| anyhow!("WS закрыт при отправке hello"))
}

async fn wait_for_server_hello(
    ws_out: &mpsc::UnboundedSender<String>,
    ws_in: &mut mpsc::UnboundedReceiver<String>,
) -> Result<Value> {
    while let Some(raw) = ws_in.recv().await {
        let Ok(msg) = serde_json::from_str::<Value>(&raw) else {
            continue;
        };
        if let Some(uid) = msg.get("uid").and_then(Value::as_str)
            && !uid.is_empty()
            && msg.get("ack").is_none()
        {
            let _ = send_ack(ws_out, uid);
        }
        if let Some(sh) = msg.get("serverHello") {
            return Ok(sh.clone());
        }
        if let Some(ack) = msg.get("ack")
            && let Some(code) = ack.pointer("/status/code").and_then(Value::as_str)
            && code != "OK"
        {
            let desc = ack
                .pointer("/status/description")
                .and_then(Value::as_str)
                .unwrap_or("");
            bail!("Goloom hello отклонён: {code} {desc}");
        }
    }
    bail!("Goloom WS закрыт до serverHello")
}

fn send_ack(ws_out: &mpsc::UnboundedSender<String>, uid: &str) -> Result<()> {
    let msg = json!({
        "uid": uid,
        "ack": {
            "status": {
                "code": "OK",
                "description": "",
            }
        }
    });
    ws_out.send(msg.to_string()).map_err(|_| anyhow!("WS закрыт"))
}

fn send_subscriber_answer(
    ws_out: &mpsc::UnboundedSender<String>,
    sdp: &str,
    pc_seq: u32,
) -> Result<()> {
    let msg = json!({
        "uid": random_uuid_v4(),
        "subscriberSdpAnswer": {
            "pcSeq": pc_seq,
            "sdp": sdp,
        }
    });
    ws_out.send(msg.to_string()).map_err(|_| anyhow!("WS закрыт"))
}

fn send_publisher_offer(
    ws_out: &mpsc::UnboundedSender<String>,
    sdp: &str,
    pc_seq: u32,
    audio_mid: &str,
    video_mid: &str,
) -> Result<()> {
    let msg = json!({
        "uid": random_uuid_v4(),
        "publisherSdpOffer": {
            "pcSeq": pc_seq,
            "sdp": sdp,
            "tracks": [
                {
                    "id": audio_mid,
                    "mid": audio_mid,
                    "kind": "AUDIO",
                    "label": "audio",
                    "description": {
                        "mediaType": "AUDIO",
                        "source": "MICROPHONE",
                    }
                },
                {
                    "id": video_mid,
                    "mid": video_mid,
                    "kind": "VIDEO",
                    "label": "video",
                    "description": {
                        "mediaType": "VIDEO",
                        "source": "CAMERA",
                    }
                }
            ]
        }
    });
    ws_out.send(msg.to_string()).map_err(|_| anyhow!("WS закрыт"))
}

fn send_ice_candidate(
    ws_out: &mpsc::UnboundedSender<String>,
    target: &str,
    pc_seq: u32,
    init: &RTCIceCandidateInit,
) -> Result<()> {
    if init.candidate.is_empty() {
        return Ok(());
    }
    let msg = json!({
        "uid": random_uuid_v4(),
        "webrtcIceCandidate": {
            "candidate": init.candidate,
            "sdpMid": init.sdp_mid.as_deref().unwrap_or("0"),
            "sdpMlineIndex": init.sdp_mline_index.unwrap_or(0),
            "target": target,
            "pcSeq": pc_seq,
        }
    });
    ws_out.send(msg.to_string()).map_err(|_| anyhow!("WS закрыт"))
}

fn send_sdk_codecs_info(ws_out: &mpsc::UnboundedSender<String>) -> Result<()> {
    let msg = json!({
        "uid": random_uuid_v4(),
        "sdkCodecsInfo": {
            "videoSendCodecs": ["VP8"],
            "videoRecvCodecs": ["VP8"],
            "audioSendCodecs": ["opus"],
            "audioRecvCodecs": ["opus"],
        }
    });
    ws_out.send(msg.to_string()).map_err(|_| anyhow!("WS закрыт"))
}

fn send_publisher_track_descriptions(
    ws_out: &mpsc::UnboundedSender<String>,
    audio_mid: &str,
    video_mid: &str,
) -> Result<()> {
    let msg = json!({
        "uid": random_uuid_v4(),
        "updatePublisherTrackDescription": {
            "descriptions": [
                {
                    "mid": audio_mid,
                    "mediaType": "AUDIO",
                    "source": "MICROPHONE",
                    "muted": true,
                },
                {
                    "mid": video_mid,
                    "mediaType": "VIDEO",
                    "source": "CAMERA",
                    "muted": false,
                }
            ]
        }
    });
    ws_out.send(msg.to_string()).map_err(|_| anyhow!("WS закрыт"))
}

async fn send_startup_slots_ramp(ws_out: &mpsc::UnboundedSender<String>) {
    // Realistic 4-step viewport slot subscription ramp so Goloom SFU forwards remote video tracks.
    let steps: &[(u32, u32, u64)] = &[
        (320, 180, 0),
        (640, 360, 180),
        (960, 540, 350),
        (1280, 720, 500),
    ];
    for &(w, h, delay_ms) in steps {
        if delay_ms > 0 {
            tokio::time::sleep(Duration::from_millis(delay_ms)).await;
        }
        let slots: Vec<Value> = (0..6)
            .map(|_| {
                json!({
                    "width": w,
                    "height": h,
                })
            })
            .collect();
        let msg = json!({
            "uid": random_uuid_v4(),
            "setSlots": {
                "slots": slots,
                "audioSlotsCount": 2,
                "keyframe": true,
            }
        });
        if ws_out.send(msg.to_string()).is_err() {
            break;
        }
    }
}

// ── SDP Munging & ICE Parsing ─────────────────────────────────────────────────

/// Injects `a=content:speaker,main` right after `a=mid:` inside the `m=video` section
/// (required by Goloom SFU so remote participants subscribe to our camera stream).
fn munge_sdp_add_video_content(sdp: &str) -> String {
    let mut out = String::with_capacity(sdp.len() + 64);
    let mut in_video = false;
    let mut injected = false;
    for raw_line in sdp.split("\r\n") {
        let line = raw_line.trim_end_matches('\r');
        if line.is_empty() {
            continue;
        }
        if line.starts_with("m=video ") {
            in_video = true;
            injected = false;
        } else if line.starts_with("m=") {
            in_video = false;
        }
        out.push_str(line);
        out.push_str("\r\n");
        if in_video && !injected && line.starts_with("a=mid:") {
            out.push_str("a=content:speaker,main\r\n");
            injected = true;
        }
    }
    out
}

fn extract_media_mids(sdp: &str) -> (String, String) {
    let mut current = "";
    let mut audio_mid = String::new();
    let mut video_mid = String::new();
    for raw_line in sdp.lines() {
        let line = raw_line.trim();
        if line.starts_with("m=audio ") {
            current = "audio";
        } else if line.starts_with("m=video ") {
            current = "video";
        } else if line.starts_with("m=") {
            current = "";
        } else if let Some(mid) = line.strip_prefix("a=mid:") {
            match current {
                "audio" if audio_mid.is_empty() => audio_mid = mid.trim().to_owned(),
                "video" if video_mid.is_empty() => video_mid = mid.trim().to_owned(),
                _ => {}
            }
        }
    }
    (audio_mid, video_mid)
}

fn parse_rtc_ice_servers(server_hello: &Value) -> Vec<RTCIceServer> {
    server_hello
        .pointer("/rtcConfiguration/iceServers")
        .map(parse_ice_server_array)
        .unwrap_or_default()
}

fn parse_ice_server_array(value: &Value) -> Vec<RTCIceServer> {
    let Some(arr) = value.as_array() else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for item in arr {
        let urls: Vec<String> = match item.get("urls") {
            Some(Value::Array(list)) => list
                .iter()
                .filter_map(Value::as_str)
                .map(ToOwned::to_owned)
                .collect(),
            Some(Value::String(one)) => vec![one.clone()],
            _ => continue,
        };
        if urls.is_empty() {
            continue;
        }
        let username = item
            .get("username")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_owned();
        let credential = item
            .get("credential")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_owned();
        out.push(RTCIceServer {
            urls,
            username,
            credential,
            ..Default::default()
        });
    }
    out
}

// ── VP8 Framing, Room Cipher & RFC 7741 Depacketizer ──────────────────────────

struct RoomCipher {
    aes: aes::Aes128,
    mac_key: [u8; 32],
}

impl RoomCipher {
    fn new(room_id: &str) -> Self {
        let mut h = Sha256::new();
        h.update(b"mrtt-tm-vp8-enc-v1:");
        h.update(room_id.as_bytes());
        let enc_key = h.finalize();

        let mut h2 = Sha256::new();
        h2.update(b"mrtt-tm-vp8-mac-v1:");
        h2.update(room_id.as_bytes());
        let mac_key: [u8; 32] = h2.finalize().into();

        let aes = aes::Aes128::new_from_slice(&enc_key[..16]).expect("AES-128 key");
        Self { aes, mac_key }
    }

    fn seal(&self, sender_id: u32, plaintext: &[u8], keyframe: bool) -> Vec<u8> {
        let prefix: &[u8] = if keyframe {
            &VP8_KEYFRAME_PREFIX
        } else {
            &VP8_INTERFRAME_PREFIX
        };
        let mut nonce = [0u8; 8];
        fill_random(&mut nonce);

        let mut iv = [0u8; 16];
        iv[0..4].copy_from_slice(&sender_id.to_be_bytes());
        iv[4..12].copy_from_slice(&nonce);

        let mut ciphertext = plaintext.to_vec();
        let mut stream = Aes128Ctr128BE::from_core(Aes128CtrCore::inner_iv_init(
            self.aes.clone(),
            (&iv).into(),
        ));
        stream.apply_keystream(&mut ciphertext);

        let mut mac = <Hmac<Sha256> as hmac::digest::KeyInit>::new_from_slice(&self.mac_key)
            .expect("HMAC-SHA256");
        mac.update(&sender_id.to_be_bytes());
        mac.update(&nonce);
        mac.update(&ciphertext);
        let tag = mac.finalize().into_bytes();

        let mut frame = Vec::with_capacity(prefix.len() + 4 + 8 + ciphertext.len() + 8);
        frame.extend_from_slice(prefix);
        frame.extend_from_slice(&sender_id.to_be_bytes());
        frame.extend_from_slice(&nonce);
        frame.extend_from_slice(&ciphertext);
        frame.extend_from_slice(&tag[..8]);
        frame
    }

    fn open(&self, frame: &[u8]) -> Option<(u32, Vec<u8>)> {
        let rest = if frame.starts_with(&VP8_KEYFRAME_PREFIX) {
            &frame[VP8_KEYFRAME_PREFIX.len()..]
        } else if frame.starts_with(&VP8_INTERFRAME_PREFIX) {
            &frame[VP8_INTERFRAME_PREFIX.len()..]
        } else {
            return None;
        };
        // Header: 4B sender_id + 8B nonce + >= 6B ciphertext + 8B tag
        if rest.len() < 4 + 8 + 6 + 8 {
            return None;
        }
        let sender_id = u32::from_be_bytes(rest[0..4].try_into().ok()?);
        let nonce = &rest[4..12];
        let tag_offset = rest.len() - 8;
        let ciphertext = &rest[12..tag_offset];
        let received_tag = &rest[tag_offset..];

        let mut mac = <Hmac<Sha256> as hmac::digest::KeyInit>::new_from_slice(&self.mac_key)
            .expect("HMAC-SHA256");
        mac.update(&sender_id.to_be_bytes());
        mac.update(nonce);
        mac.update(ciphertext);
        let expected_tag = mac.finalize().into_bytes();
        // Constant-time compare on truncated 8-byte MAC.
        let mut diff = 0u8;
        for (a, b) in expected_tag[..8].iter().zip(received_tag.iter()) {
            diff |= a ^ b;
        }
        if diff != 0 {
            return None;
        }

        let mut iv = [0u8; 16];
        iv[0..4].copy_from_slice(&sender_id.to_be_bytes());
        iv[4..12].copy_from_slice(nonce);

        let mut plaintext = ciphertext.to_vec();
        let mut stream = Aes128Ctr128BE::from_core(Aes128CtrCore::inner_iv_init(
            self.aes.clone(),
            (&iv).into(),
        ));
        stream.apply_keystream(&mut plaintext);
        Some((sender_id, plaintext))
    }
}

fn build_beacon_frame(
    cipher: &RoomCipher,
    local_id: u32,
    beacon_kind: u8,
    seat_byte: u8,
    keyframe: bool,
) -> Vec<u8> {
    // Plaintext: [target_id=0: 4B][kind: 1B][seat: 1B][pad_len: 1B][random padding]
    let pad_len = 48 + (random_u32() as usize % 160);
    let mut plain = vec![0u8; 7 + pad_len];
    plain[4] = beacon_kind;
    plain[5] = seat_byte;
    plain[6] = pad_len as u8;
    fill_random(&mut plain[7..]);
    cipher.seal(local_id, &plain, keyframe)
}

fn build_data_frame(
    cipher: &RoomCipher,
    local_id: u32,
    target_id: u32,
    beacon_kind: u8,
    seat_byte: u8,
    datagrams: &[Vec<u8>],
    keyframe: bool,
) -> Vec<u8> {
    // Plaintext: [target_id: 4B][kind=DATA: 1B][role_meta: 1B][count: 1B] + repeated [len: u16 BE][bytes]
    // role_meta: high bit = is_server, low 7 bits = seat index.
    let role_meta = if beacon_kind == FRAME_KIND_BEACON_SERVER {
        0x80 | (seat_byte & 0x7f)
    } else {
        0x00
    };
    let cap: usize = 7 + datagrams.iter().map(|d| 2 + d.len()).sum::<usize>();
    let mut plain = Vec::with_capacity(cap);
    plain.extend_from_slice(&target_id.to_be_bytes());
    plain.push(FRAME_KIND_DATA);
    plain.push(role_meta);
    plain.push(datagrams.len().min(255) as u8);
    for pkt in datagrams.iter().take(255) {
        let len = pkt.len().min(u16::MAX as usize) as u16;
        plain.extend_from_slice(&len.to_be_bytes());
        plain.extend_from_slice(&pkt[..len as usize]);
    }
    cipher.seal(local_id, &plain, keyframe)
}

async fn handle_vp8_frame(
    cipher: &RoomCipher,
    local_id: u32,
    frame: &[u8],
    inbound: &mpsc::Sender<(String, Vec<u8>)>,
    occupants: &watch::Sender<HashMap<String, String>>,
    peer_seen: &Arc<Mutex<HashMap<String, (String, Instant)>>>,
) {
    let Some((sender_id, plain)) = cipher.open(frame) else {
        return;
    };
    if sender_id == local_id || plain.len() < 7 {
        return;
    }
    let target_id = u32::from_be_bytes([plain[0], plain[1], plain[2], plain[3]]);
    let kind = plain[4];
    let meta = plain[5];
    let sender_hex = format!("{sender_id:08x}");

    let role_tag = match kind {
        FRAME_KIND_BEACON_SERVER => format!("{SERVER_PREFIX}{meta}"),
        FRAME_KIND_BEACON_CLIENT => CLIENT_TAG.to_owned(),
        FRAME_KIND_DATA => {
            if (meta & 0x80) != 0 {
                format!("{SERVER_PREFIX}{}", meta & 0x7f)
            } else {
                CLIENT_TAG.to_owned()
            }
        }
        _ => return,
    };

    // Track active room peers (so client discovers server seats & detects disconnects).
    {
        let mut seen = peer_seen.lock().await;
        let is_new = seen
            .get(&sender_hex)
            .map_or(true, |(old_role, _)| old_role != &role_tag);
        seen.insert(sender_hex.clone(), (role_tag, Instant::now()));
        if is_new {
            let snapshot: HashMap<String, String> = seen
                .iter()
                .map(|(id, (r, _))| (id.clone(), r.clone()))
                .collect();
            let _ = occupants.send(snapshot);
        }
    }

    if kind != FRAME_KIND_DATA {
        return;
    }
    if target_id != 0 && target_id != local_id {
        return;
    }

    let count = plain[6] as usize;
    let mut pos = 7usize;
    for _ in 0..count {
        if pos + 2 > plain.len() {
            break;
        }
        let len = u16::from_be_bytes([plain[pos], plain[pos + 1]]) as usize;
        pos += 2;
        if pos + len > plain.len() {
            break;
        }
        let datagram = plain[pos..pos + len].to_vec();
        pos += len;
        if inbound.try_send((sender_hex.clone(), datagram)).is_err() {
            break;
        }
    }
}

/// RFC 7741 VP8 RTP payload depacketizer.
struct Vp8Depacketizer {
    buf: Vec<u8>,
    active: bool,
    last_seq: u16,
}

impl Vp8Depacketizer {
    fn new() -> Self {
        Self {
            buf: Vec::with_capacity(16 * 1024),
            active: false,
            last_seq: 0,
        }
    }

    fn push(&mut self, seq: u16, marker: bool, payload: &[u8]) -> Option<Vec<u8>> {
        let (is_start, header_len) = parse_vp8_rtp_descriptor(payload)?;
        let data = &payload[header_len..];

        if is_start {
            self.buf.clear();
            self.active = true;
            self.last_seq = seq;
            if data.len() > MAX_VP8_FRAME_BYTES {
                self.active = false;
                return None;
            }
            self.buf.extend_from_slice(data);
        } else if self.active && seq == self.last_seq.wrapping_add(1) {
            self.last_seq = seq;
            if self.buf.len() + data.len() > MAX_VP8_FRAME_BYTES {
                self.buf.clear();
                self.active = false;
                return None;
            }
            self.buf.extend_from_slice(data);
        } else {
            self.buf.clear();
            self.active = false;
            return None;
        }

        if marker && self.active {
            self.active = false;
            let frame = std::mem::take(&mut self.buf);
            return Some(frame);
        }
        None
    }
}

/// Parses RFC 7741 Section 4.2 VP8 payload descriptor.
/// Returns `(is_partition_start, descriptor_len)`.
fn parse_vp8_rtp_descriptor(payload: &[u8]) -> Option<(bool, usize)> {
    if payload.is_empty() {
        return None;
    }
    let b0 = payload[0];
    let x = (b0 & 0x80) != 0;
    let s = (b0 & 0x10) != 0;
    let pid = b0 & 0x0f;
    let mut off = 1usize;

    if x {
        if off >= payload.len() {
            return None;
        }
        let ext = payload[off];
        off += 1;
        let i = (ext & 0x80) != 0;
        let l = (ext & 0x40) != 0;
        let t = (ext & 0x20) != 0;
        let k = (ext & 0x10) != 0;
        if i {
            if off >= payload.len() {
                return None;
            }
            let m = (payload[off] & 0x80) != 0;
            off += if m { 2 } else { 1 };
        }
        if l {
            off += 1;
        }
        if t || k {
            off += 1;
        }
    }
    if off > payload.len() {
        return None;
    }
    Some((s && pid == 0, off))
}

// ── Minimal HTTPS/1.1 + TCP + Random Utilities ───────────────────────────────

async fn connect_tcp(host: &str, port: u16) -> Result<TcpStream> {
    if let Ok(stream) = TcpStream::connect((host, port)).await {
        let _ = stream.set_nodelay(true);
        return Ok(stream);
    }
    if let Some(resolver) = FALLBACK_RESOLVER.get() {
        for ip in resolver(host.to_owned()).await {
            if let Ok(stream) = TcpStream::connect((ip, port)).await {
                let _ = stream.set_nodelay(true);
                return Ok(stream);
            }
        }
    }
    bail!("не удалось подключиться к {host}:{port}")
}

fn tls_client_config() -> Result<Arc<rustls::ClientConfig>> {
    static CONFIG: OnceLock<Arc<rustls::ClientConfig>> = OnceLock::new();
    if let Some(cfg) = CONFIG.get() {
        return Ok(cfg.clone());
    }
    let mut roots = rustls::RootCertStore::empty();
    roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
    let cfg = rustls::ClientConfig::builder_with_provider(Arc::new(
        rustls::crypto::aws_lc_rs::default_provider(),
    ))
    .with_safe_default_protocol_versions()
    .map_err(|e| anyhow!("TLS versions: {e}"))?
    .with_root_certificates(roots)
    .with_no_client_auth();
    let arc = Arc::new(cfg);
    let _ = CONFIG.set(arc.clone());
    Ok(arc)
}

async fn https_request(
    method: &str,
    host: &str,
    path: &str,
    headers: &[(&str, String)],
    body: Option<&[u8]>,
) -> Result<(u16, Vec<u8>)> {
    tokio::time::timeout(HTTP_TIMEOUT, async {
        let tcp = connect_tcp(host, 443).await?;
        let connector = tokio_rustls::TlsConnector::from(tls_client_config()?);
        let server_name = rustls::pki_types::ServerName::try_from(host.to_owned())
            .map_err(|_| anyhow!("некорректный хост TLS: {host}"))?;
        let mut tls = connector
            .connect(server_name, tcp)
            .await
            .with_context(|| format!("TLS handshake {host}"))?;

        let mut req = format!(
            "{method} {path} HTTP/1.1\r\nHost: {host}\r\nUser-Agent: {CHROME_USER_AGENT}\r\nConnection: close\r\n"
        );
        for (name, val) in headers {
            req.push_str(name);
            req.push_str(": ");
            req.push_str(val);
            req.push_str("\r\n");
        }
        if let Some(data) = body {
            req.push_str(&format!("Content-Length: {}\r\n", data.len()));
        }
        req.push_str("\r\n");
        tls.write_all(req.as_bytes()).await?;
        if let Some(data) = body {
            tls.write_all(data).await?;
        }
        tls.flush().await?;

        let mut raw = Vec::with_capacity(4096);
        tls.read_to_end(&mut raw).await?;
        parse_http_response(&raw)
    })
    .await
    .map_err(|_| anyhow!("таймаут HTTPS {host}{path}"))?
}

fn parse_http_response(raw: &[u8]) -> Result<(u16, Vec<u8>)> {
    let split = raw
        .windows(4)
        .position(|w| w == b"\r\n\r\n")
        .context("некорректный HTTP-ответ")?;
    let head = std::str::from_utf8(&raw[..split]).context("HTTP-заголовки не UTF-8")?;
    let status_line = head.lines().next().context("пустой HTTP-ответ")?;
    let status: u16 = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse().ok())
        .context("нет HTTP-статуса")?;
    let chunked = head.lines().any(|line| {
        line.to_ascii_lowercase().starts_with("transfer-encoding:")
            && line.to_ascii_lowercase().contains("chunked")
    });
    let body_raw = &raw[split + 4..];
    let body = if chunked {
        decode_chunked(body_raw)?
    } else {
        body_raw.to_vec()
    };
    Ok((status, body))
}

fn decode_chunked(mut input: &[u8]) -> Result<Vec<u8>> {
    let mut out = Vec::new();
    loop {
        let Some(crlf) = input.windows(2).position(|w| w == b"\r\n") else {
            break;
        };
        let size_str = std::str::from_utf8(&input[..crlf])
            .context("chunk size utf8")?
            .split(';')
            .next()
            .unwrap_or("")
            .trim();
        let size = usize::from_str_radix(size_str, 16).context("chunk size hex")?;
        input = &input[crlf + 2..];
        if size == 0 {
            break;
        }
        if input.len() < size {
            bail!("обрезанный chunked HTTP-ответ");
        }
        out.extend_from_slice(&input[..size]);
        input = &input[size..];
        if input.starts_with(b"\r\n") {
            input = &input[2..];
        }
    }
    Ok(out)
}

fn parse_ws_host_port(url: &str) -> Result<(String, u16)> {
    let rest = url
        .strip_prefix("wss://")
        .or_else(|| url.strip_prefix("https://"))
        .context("ожидался wss:// URL")?;
    let authority = rest.split('/').next().unwrap_or("");
    if let Some((h, p)) = authority.rsplit_once(':')
        && let Ok(port) = p.parse::<u16>()
    {
        return Ok((h.to_owned(), port));
    }
    if authority.is_empty() {
        bail!("пустой хост в {url}");
    }
    Ok((authority.to_owned(), 443))
}

fn url_encode(input: &str) -> String {
    let mut out = String::with_capacity(input.len() * 2);
    for b in input.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char);
            }
            _ => {
                out.push_str(&format!("%{b:02X}"));
            }
        }
    }
    out
}

fn fill_random(buf: &mut [u8]) {
    let _ = aws_lc_rs::rand::fill(buf);
}

fn random_u32() -> u32 {
    let mut b = [0u8; 4];
    fill_random(&mut b);
    u32::from_be_bytes(b)
}

fn random_nonzero_u32() -> u32 {
    loop {
        let v = random_u32();
        if v != 0 {
            return v;
        }
    }
}

fn random_uuid_v4() -> String {
    let mut b = [0u8; 16];
    fill_random(&mut b);
    b[6] = (b[6] & 0x0f) | 0x40;
    b[8] = (b[8] & 0x3f) | 0x80;
    format!(
        "{:02x}{:02x}{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}{:02x}{:02x}{:02x}{:02x}",
        b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7], b[8], b[9], b[10], b[11], b[12], b[13],
        b[14], b[15]
    )
}

fn pick_display_name() -> &'static str {
    let idx = (random_u32() as usize) % DISPLAY_NAMES.len();
    DISPLAY_NAMES[idx]
}

// ── Unit Tests ────────────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn telemost_target_parsing() {
        assert_eq!(
            TelemostTarget::parse("https://telemost.yandex.ru/j/03607661833128")
                .unwrap()
                .id,
            "03607661833128"
        );
        assert_eq!(
            TelemostTarget::parse("https://telemost.360.yandex.ru/j/03607661833128?foo=1")
                .unwrap()
                .uri(),
            "https://telemost.yandex.ru/j/03607661833128"
        );
        assert_eq!(
            TelemostTarget::parse("03607661833128").unwrap().id,
            "03607661833128"
        );
        assert!(TelemostTarget::parse("https://example.com/j/03607661833128").is_none());
        assert!(TelemostTarget::parse("abc").is_none());
    }

    #[test]
    fn sdp_munge_injects_video_content_and_extracts_mids() {
        let sdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=mid:0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\na=mid:1\r\na=sendonly\r\n";
        let munged = munge_sdp_add_video_content(sdp);
        assert!(munged.contains("a=mid:1\r\na=content:speaker,main\r\n"));
        assert!(!munged.contains("a=mid:0\r\na=content:speaker,main\r\n"));
        assert_eq!(extract_media_mids(&munged), ("0".to_owned(), "1".to_owned()));
    }

    #[test]
    fn vp8_cipher_round_trip_and_room_isolation() {
        let c1 = RoomCipher::new("03607661833128");
        let c2 = RoomCipher::new("99999999999999");

        let kf = build_data_frame(
            &c1,
            0x11223344,
            0x55667788,
            FRAME_KIND_BEACON_SERVER,
            2,
            &[b"hello".to_vec(), b"world".to_vec()],
            true,
        );
        assert!(kf.starts_with(&VP8_KEYFRAME_PREFIX));
        let (sender, plain) = c1.open(&kf).expect("valid keyframe");
        assert_eq!(sender, 0x11223344);
        assert_eq!(plain[4], FRAME_KIND_DATA);
        assert!(c2.open(&kf).is_none());

        let pf = build_beacon_frame(&c1, 0xabcdef01, FRAME_KIND_BEACON_CLIENT, 0, false);
        assert!(pf.starts_with(&VP8_INTERFRAME_PREFIX));
        let (sender2, plain2) = c1.open(&pf).expect("valid interframe");
        assert_eq!(sender2, 0xabcdef01);
        assert_eq!(plain2[4], FRAME_KIND_BEACON_CLIENT);
    }

    #[test]
    fn vp8_rtp_depacketizer_reassembles_and_drops_gaps() {
        let mut dep = Vp8Depacketizer::new();
        // Start packet: X=0, S=1, PID=0 -> 0x10
        assert!(dep.push(10, false, &[0x10, 1, 2, 3]).is_none());
        // Continuation packet with X=1, I=1 (15-bit PictureID): 0x80, 0x80, 0x80, 0x01
        let frame = dep
            .push(11, true, &[0x80, 0x80, 0x80, 0x01, 4, 5])
            .expect("completed frame");
        assert_eq!(frame, vec![1, 2, 3, 4, 5]);

        // Gap in sequence number must drop the incomplete frame.
        assert!(dep.push(20, false, &[0x10, 9, 9]).is_none());
        assert!(dep.push(22, true, &[0x00, 8, 8]).is_none());
    }
}
