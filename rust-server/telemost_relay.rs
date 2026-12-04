use crate::App;
use crate::telemost_room::{self, TelemostSender, TelemostTarget};
use std::collections::HashMap;
use std::net::{Ipv4Addr, SocketAddr};
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant};
use tokio::net::UdpSocket;
use tokio::sync::watch;

const IDLE_FORGET: Duration = Duration::from_secs(120);
const SWEEP_EVERY: Duration = Duration::from_secs(30);
const REJOIN_MIN: Duration = Duration::from_secs(3);
const REJOIN_MAX: Duration = Duration::from_secs(60);
const DATAGRAM_MAX: usize = 2048;

#[derive(Clone, PartialEq, Eq)]
pub struct Config {
    pub room: Option<TelemostTarget>,
    pub seats: usize,
}

impl Config {
    pub fn from_db(db: &crate::model::Database) -> Self {
        Self {
            room: TelemostTarget::parse(&db.telemost_room),
            seats: db.telemost_seats() as usize,
        }
    }
}

static CONFIG: OnceLock<watch::Sender<Config>> = OnceLock::new();

pub fn start(app: Arc<App>, peer_port: u16, initial: Config) {
    let (tx, mut rx) = watch::channel(initial);
    let _ = CONFIG.set(tx);
    tokio::spawn(async move {
        loop {
            let config = rx.borrow_and_update().clone();
            let seats = match &config.room {
                Some(room) => spawn_seats(&app, room, config.seats, peer_port),
                None => Vec::new(),
            };
            if rx.changed().await.is_err() {
                break;
            }
            for seat in seats {
                seat.abort();
            }
        }
    });
}

pub fn configure(config: Config) {
    if let Some(tx) = CONFIG.get() {
        tx.send_if_modified(|current| {
            let changed = *current != config;
            *current = config;
            changed
        });
    }
}

pub fn current_seats() -> usize {
    CONFIG.get().map_or(0, |config| config.borrow().seats)
}

pub fn current_room_id() -> Option<String> {
    CONFIG.get()?.borrow().room.as_ref().map(|r| r.id.clone())
}

fn spawn_seats(
    app: &Arc<App>,
    target: &TelemostTarget,
    seats: usize,
    peer_port: u16,
) -> Vec<tokio::task::JoinHandle<()>> {
    (0..seats.max(1))
        .map(|seat| {
            let target = target.clone();
            let app = app.clone();
            tokio::spawn(async move {
                // Stagger joins so Goloom does not rate-limit a simultaneous burst.
                tokio::time::sleep(Duration::from_millis(900 * seat as u64)).await;
                let mut backoff = REJOIN_MIN;
                loop {
                    let started = Instant::now();
                    match run_seat(&app, &target, seat, peer_port).await {
                        Ok(()) => crate::log_event(
                            &app,
                            "WARN",
                            "TELEMOST",
                            &format!("место {seat} покинуло комнату {target}"),
                        ),
                        Err(error) => crate::log_event(
                            &app,
                            "WARN",
                            "TELEMOST",
                            &format!("место {seat} в {target}: {error:#}"),
                        ),
                    }
                    backoff = if started.elapsed() > REJOIN_MAX {
                        REJOIN_MIN
                    } else {
                        (backoff * 2).min(REJOIN_MAX)
                    };
                    tokio::time::sleep(backoff).await;
                }
            })
        })
        .collect()
}

struct Flow {
    socket: Arc<UdpSocket>,
    last: Instant,
    reader: tokio::task::JoinHandle<()>,
}

impl Drop for Flow {
    fn drop(&mut self) {
        self.reader.abort();
    }
}

async fn run_seat(
    app: &Arc<App>,
    target: &TelemostTarget,
    seat: usize,
    peer_port: u16,
) -> anyhow::Result<()> {
    let mut participant = telemost_room::join(target, Some(seat)).await?;
    crate::log_event(
        app,
        "INFO",
        "TELEMOST",
        &format!(
            "место {seat} в комнате {target} (endpoint {})",
            participant.endpoint()
        ),
    );
    let peer = SocketAddr::from((Ipv4Addr::LOCALHOST, peer_port));
    let sender = participant.sender();
    let mut flows: HashMap<String, Flow> = HashMap::new();
    let mut sweep = tokio::time::interval(SWEEP_EVERY);
    let result = loop {
        tokio::select! {
            received = participant.recv() => {
                let Some((from, data)) = received else { break Ok(()) };
                let flow = match flows.get_mut(&from) {
                    Some(flow) => flow,
                    None => {
                        let socket = Arc::new(UdpSocket::bind((Ipv4Addr::LOCALHOST, 0)).await?);
                        socket.connect(peer).await?;
                        let reader = tokio::spawn(pump_back(socket.clone(), sender.clone(), from.clone()));
                        flows.entry(from.clone()).or_insert(Flow { socket, last: Instant::now(), reader })
                    }
                };
                flow.last = Instant::now();
                let _ = flow.socket.send(&data).await;
            }
            _ = sweep.tick() => {
                flows.retain(|_, flow| flow.last.elapsed() < IDLE_FORGET);
                if sender.is_closed() {
                    break Ok(());
                }
            }
        }
    };
    drop(flows);
    participant.leave().await;
    result
}

async fn pump_back(socket: Arc<UdpSocket>, sender: TelemostSender, to: String) {
    let mut buffer = vec![0u8; DATAGRAM_MAX];
    while let Ok(len) = socket.recv(&mut buffer).await {
        if sender.send(&to, &buffer[..len]).await.is_err() {
            break;
        }
    }
}
