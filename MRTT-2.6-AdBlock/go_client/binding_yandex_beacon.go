package main

import (
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/rand"
	"net"
	"net/http"
	"net/url"
	"time"

	"github.com/cbeuw/connutil"
	"github.com/pion/dtls/v3"
	"github.com/pion/dtls/v3/pkg/crypto/selfsign"
	"github.com/pion/transport/v4/stdnet"
	"github.com/pion/turn/v5"
)

const (
	yandexBeaconAAD = "mrtt-yandex-beacon-v1"
)

type yandexBeaconEntry struct {
	User string   `json:"u"`
	Pass string   `json:"p"`
	URLs []string `json:"urls"`
	Exp  int64    `json:"exp"`
}

type yandexBeaconPayload struct {
	Version int                 `json:"v"`
	User    string              `json:"u,omitempty"`
	Pass    string              `json:"p,omitempty"`
	URLs    []string            `json:"urls,omitempty"`
	Exp     int64               `json:"exp,omitempty"`
	Pool    []yandexBeaconEntry `json:"pool,omitempty"`
	Pad     string              `json:"pad,omitempty"`
}

func decryptYandexBeacon(keyB64 string, blob []byte) (yandexBeaconPayload, error) {
	var out yandexBeaconPayload
	key, err := base64.RawURLEncoding.DecodeString(keyB64)
	if err != nil || len(key) != 32 {
		return out, errors.New("invalid beacon key")
	}
	if len(blob) < 12+16 {
		return out, errors.New("invalid beacon format")
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return out, err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return out, err
	}
	nonce, ciphertext := blob[:gcm.NonceSize()], blob[gcm.NonceSize():]
	plain, err := gcm.Open(nil, nonce, ciphertext, []byte(yandexBeaconAAD))
	if err != nil {
		return out, errors.New("beacon decryption failed")
	}
	if err := json.Unmarshal(plain, &out); err != nil {
		return out, err
	}
	return out, nil
}

// requestViaYandexBeacon anonymously downloads the AES-256-GCM encrypted
// bootstrap beacon from Yandex Disk (whitelisted in RU), decrypts it with
// MRTT_BEACON_KEY, connects to mrtt-server:56000 over that starter TURN,
// and fetches fresh personal server-bound credentials via BINDING:.
func (b *turnBinding) requestViaYandexBeacon(ctx context.Context, grant string, body []byte) (*http.Response, error) {
	b.mu.Lock()
	tp := b.tp
	peer := b.peerAddr
	beaconURL := b.beaconURL
	beaconKey := b.beaconKey
	b.mu.Unlock()
	if tp == nil || peer == nil || beaconURL == "" || beaconKey == "" {
		return nil, errors.New("yandex beacon not configured")
	}

	bCtx, cancel := context.WithTimeout(ctx, 18*time.Second)
	defer cancel()

	client := &http.Client{Timeout: 12 * time.Second}
	apiURL := "https://cloud-api.yandex.net/v1/disk/public/resources/download?public_key=" + url.QueryEscape(beaconURL)
	req, err := http.NewRequestWithContext(bCtx, http.MethodGet, apiURL, nil)
	if err != nil {
		return nil, err
	}
	resp, err := client.Do(req)
	if err != nil {
		return nil, fmt.Errorf("Yandex Beacon meta: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("Yandex Beacon meta HTTP %d", resp.StatusCode)
	}
	var dl struct {
		Href string `json:"href"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 16<<10)).Decode(&dl); err != nil || dl.Href == "" {
		return nil, errors.New("Yandex Beacon download link missing")
	}

	blobReq, err := http.NewRequestWithContext(bCtx, http.MethodGet, dl.Href, nil)
	if err != nil {
		return nil, err
	}
	blobResp, err := client.Do(blobReq)
	if err != nil {
		return nil, fmt.Errorf("Yandex Beacon download: %w", err)
	}
	defer blobResp.Body.Close()
	if blobResp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("Yandex Beacon download HTTP %d", blobResp.StatusCode)
	}
	blob, err := io.ReadAll(io.LimitReader(blobResp.Body, 16<<10))
	if err != nil {
		return nil, err
	}
	payload, err := decryptYandexBeacon(beaconKey, blob)
	if err != nil {
		return nil, fmt.Errorf("Yandex Beacon decrypt: %w", err)
	}
	entries := payload.Pool
	if len(entries) == 0 && payload.User != "" && payload.Pass != "" && len(payload.URLs) > 0 {
		entries = []yandexBeaconEntry{{
			User: payload.User,
			Pass: payload.Pass,
			URLs: payload.URLs,
			Exp:  payload.Exp,
		}}
	}
	now := time.Now().Unix()
	var valid []yandexBeaconEntry
	for _, e := range entries {
		if e.User == "" || e.Pass == "" || len(e.URLs) == 0 {
			continue
		}
		if e.Exp > 0 && now > e.Exp+60 {
			continue
		}
		valid = append(valid, e)
	}
	if len(valid) == 0 {
		return nil, errors.New("Yandex Beacon has no active starter TURN credentials")
	}
	// Shuffle pool entries so 100 simultaneous clients spread evenly across all
	// starter TURN credentials and fail over immediately if one hits quota.
	rand.Shuffle(len(valid), func(i, j int) { valid[i], valid[j] = valid[j], valid[i] })
	maxTries := min(3, len(valid))
	var lastErr error
	for i := 0; i < maxTries; i++ {
		e := valid[i]
		r, dErr := dialTURNAndExchangeBinding(bCtx, tp, peer, e.User, e.Pass, e.URLs, grant, body, "Yandex Beacon (AES-256)")
		if dErr == nil {
			return r, nil
		}
		lastErr = dErr
		if bCtx.Err() != nil {
			break
		}
	}
	return nil, lastErr
}

func dialTURNAndExchangeBinding(
	bCtx context.Context,
	tp *TurnParams,
	peer *net.UDPAddr,
	username, password string,
	turnURLs []string,
	grant string,
	body []byte,
	via string,
) (*http.Response, error) {
	target, err := selectTurnTarget(tp, turnURLs, 0)
	if err != nil {
		return nil, fmt.Errorf("%s target: %w", via, err)
	}
	turnAddr := target.Addr

	turnConn, turnConnCloser, err := dialTURNConn(bCtx, target)
	if err != nil {
		return nil, fmt.Errorf("%s socket: %w", via, err)
	}
	defer turnConnCloser.Close()

	addrFamily := turn.RequestedAddressFamilyIPv4
	if peer.IP.To4() == nil {
		addrFamily = turn.RequestedAddressFamilyIPv6
	}
	tc, err := turn.NewClient(&turn.ClientConfig{
		STUNServerAddr:         turnAddr,
		TURNServerAddr:         turnAddr,
		Conn:                   turnConn,
		Net:                    new(stdnet.Net),
		Username:               username,
		Password:               password,
		RequestedAddressFamily: addrFamily,
		LoggerFactory:          &NullLoggerFactory{},
	})
	if err != nil {
		return nil, fmt.Errorf("%s TURN client: %w", via, err)
	}
	defer tc.Close()
	stopAlloc := context.AfterFunc(bCtx, func() {
		turnConnCloser.Close()
		tc.Close()
	})
	defer stopAlloc()

	if err := tc.Listen(); err != nil {
		return nil, fmt.Errorf("%s TURN listen: %w", via, err)
	}
	relay, err := tc.Allocate()
	stopAlloc()
	if err != nil {
		return nil, fmt.Errorf("%s TURN allocate: %w", via, err)
	}
	defer relay.Close()

	useWrap := len(tp.WrapKey) == wrapKeyLen
	var activeConn net.Conn
	if useWrap && (tp.NoDTLS || tp.NativeSRTP == "wrap" || tp.NativeSRTP == "auto" || (tp.RawMode && tp.NativeSRTP == "")) {
		obfsCfg, err := NewObfsConfig(tp.ObfsMode)
		if err != nil {
			return nil, err
		}
		obfsWriteState, err := NewObfsState()
		if err != nil {
			return nil, err
		}
		wrapped := &obfsDirectConn{
			relay:      relay,
			peer:       peer,
			wrapKey:    tp.WrapKey,
			cfg:        obfsCfg,
			writeState: obfsWriteState,
		}
		if err := wrapped.handshakeFreshWrap(bCtx); err != nil {
			return nil, fmt.Errorf("%s WRAP handshake: %w", via, err)
		}
		activeConn = wrapped
	} else {
		pipeA, pipeB := connutil.AsyncPacketPipe()
		defer pipeA.Close()
		defer pipeB.Close()
		var dtlsObfsCfg *ObfsConfig
		var obfsWriteState *ObfsState
		if useWrap {
			dtlsObfsCfg, err = NewObfsConfig(tp.ObfsMode)
			if err != nil {
				return nil, err
			}
			obfsWriteState, err = NewObfsState()
			if err != nil {
				return nil, err
			}
		}
		go func() {
			buf := make([]byte, readBufSize+obfsMaxOverhead)
			plain := make([]byte, readBufSize)
			var replay mediaReplay
			for {
				n, _, rErr := relay.ReadFrom(buf)
				if rErr != nil {
					return
				}
				payload := buf[:n]
				if useWrap {
					if !obfsIsRTPPacket(payload) {
						continue
					}
					m, uErr := obfsUnwrapPacket(tp.WrapKey, payload, plain)
					if uErr != nil || !replay.accept(payload, obfsWriteState, dtlsObfsCfg.Unified) {
						continue
					}
					payload = plain[:m]
				}
				if _, wErr := pipeA.WriteTo(payload, peer); wErr != nil {
					return
				}
			}
		}()
		go func() {
			bBuf := make([]byte, readBufSize)
			wire := make([]byte, readBufSize+obfsMaxOverhead)
			for {
				n, _, rErr := pipeA.ReadFrom(bBuf)
				if rErr != nil {
					return
				}
				out := bBuf[:n]
				if useWrap {
					wrapped, wErr := obfsWrapPacketTo(tp.WrapKey, out, dtlsObfsCfg, obfsWriteState, wire)
					if wErr != nil {
						return
					}
					out = wrapped
				}
				if _, wErr := relay.WriteTo(out, peer); wErr != nil {
					return
				}
			}
		}()
		cert, err := selfsign.GenerateSelfSigned()
		if err != nil {
			return nil, err
		}
		dtlsConn, err := dtls.Client(pipeB, peer, &dtls.Config{
			Certificates:           []tls.Certificate{cert},
			InsecureSkipVerify:     true,
			ExtendedMasterSecret:   dtls.RequireExtendedMasterSecret,
			CipherSuites:           []dtls.CipherSuiteID{dtls.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256},
			ConnectionIDGenerator:  dtls.OnlySendCIDGenerator(),
			MTU:                    1100,
			FlightInterval:         dtlsFlightInterval,
			ReplayProtectionWindow: 4096,
		})
		if err != nil {
			return nil, err
		}
		if err := dtlsConn.HandshakeContext(bCtx); err != nil {
			dtlsConn.Close()
			return nil, fmt.Errorf("%s DTLS handshake: %w", via, err)
		}
		activeConn = dtlsConn
	}
	defer activeConn.Close()

	return exchangeBindingOverConn(bCtx, activeConn, grant, body, via)
}
