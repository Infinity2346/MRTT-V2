package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/cbeuw/connutil"
	"github.com/pion/dtls/v3"
	"github.com/pion/dtls/v3/pkg/crypto/selfsign"
	"github.com/pion/transport/v4/stdnet"
	"github.com/pion/turn/v5"
)

type bindingProxyWireReq struct {
	Grant string          `json:"grant"`
	Body  json.RawMessage `json:"body"`
}

// addProxyStages возвращает на место заголовки с этапом отказа, которые сервер
// дописал к телу (server/binding_proxy.go), и текст для журнала.
func addProxyStages(header http.Header, body []byte) string {
	text := ""
	for _, line := range strings.Split(string(body), "\n") {
		name, value, ok := strings.Cut(line, ": ")
		if !ok || !strings.HasPrefix(name, "MRTT-") {
			continue
		}
		header.Set(name, value)
		if strings.HasSuffix(name, "-Stage") {
			text += " (этап: " + value + ")"
		}
	}
	return text
}

func exchangeBindingOverConn(ctx context.Context, activeConn net.Conn, grant string, body []byte, via string) (*http.Response, error) {
	wireReq, err := json.Marshal(bindingProxyWireReq{
		Grant: grant,
		Body:  json.RawMessage(body),
	})
	if err != nil {
		return nil, err
	}
	deadline := time.Now().Add(8 * time.Second)
	if d, ok := ctx.Deadline(); ok && d.Before(deadline) {
		deadline = d
	}
	_ = activeConn.SetDeadline(deadline)
	if _, err := activeConn.Write(append([]byte("BINDING:"), wireReq...)); err != nil {
		return nil, fmt.Errorf("%s write: %w", via, err)
	}
	respBuf := make([]byte, 8192)
	n, err := activeConn.Read(respBuf)
	if err != nil {
		return nil, fmt.Errorf("%s read: %w", via, err)
	}
	reply := string(respBuf[:n])
	if !strings.HasPrefix(reply, "BINDING_OK:") {
		return nil, fmt.Errorf("%s server error: %s", via, reply)
	}
	rest := strings.TrimPrefix(reply, "BINDING_OK:")
	idx := strings.IndexByte(rest, ':')
	if idx <= 0 {
		return nil, fmt.Errorf("%s malformed reply", via)
	}
	statusCode, err := strconv.Atoi(rest[:idx])
	if err != nil {
		return nil, fmt.Errorf("%s invalid status: %w", via, err)
	}
	respBody := []byte(rest[idx+1:])
	header := http.Header{"Content-Type": []string{"application/json"}}
	if statusCode == http.StatusOK {
		log.Printf("[TURN] Креды серверной привязки получены через %s (без MDTT, HTTP %d)", via, statusCode)
	} else {
		stage := addProxyStages(header, respBody)
		log.Printf("[TURN] Сервер ответил через %s отказом HTTP %d%s", via, statusCode, stage)
	}
	return &http.Response{
		StatusCode: statusCode,
		Header:     header,
		Body:       io.NopCloser(bytes.NewReader(respBody)),
	}, nil
}

// requestViaBootstrapCascade получает креды привязки, когда прямой HTTPS (:56002) недоступен.
// Методы идут от самого простого к самому «тяжёлому», следующий стартует через
// bootstrapNextStageAfter, если предыдущий ещё молчит; VK Teams — только когда
// остальные отказали:
//  1. прямой UDP + RTP-obfs до сервера (:56000), без сторонних доменов;
//  2. Яндекс Маяк: стартовые креды привязанных сервисов (VK, MAX, OK) из файла на
//     Диске; через них клиент обращается к серверу за полным набором воркеров;
//  3. анонимный VK Teams TURN, если Маяка нет или он не сработал.
//
// Первый успешный метод завершает каскад.
func (b *turnBinding) requestViaBootstrapCascade(ctx context.Context, grant string, body []byte) (*http.Response, error) {
	b.mu.Lock()
	hasBeacon := b.beaconURL != "" && b.beaconKey != ""
	b.mu.Unlock()

	type stage struct {
		name    string
		timeout time.Duration
		run     func(context.Context) (*http.Response, error)
	}
	stages := []stage{{"прямой UDP", 6 * time.Second, func(c context.Context) (*http.Response, error) {
		return b.requestViaDirectUDPBootstrap(c, grant, body)
	}}}
	if hasBeacon {
		stages = append(stages, stage{"Яндекс Маяк", yandexBeaconStageTimeout, func(c context.Context) (*http.Response, error) {
			return b.requestViaYandexBeacon(c, grant, body)
		}})
	}
	// VK Teams — последним: его анонимный TURN только доставляет запрос на сервер,
	// воркеры всё равно работают на кредах привязанного аккаунта.
	stages = append(stages, stage{"VK Teams (только доставка запроса)", 9 * time.Second, func(c context.Context) (*http.Response, error) {
		return b.requestViaTeamsBootstrap(c, grant, body)
	}})

	ctx, cancelAll := context.WithCancel(ctx)
	defer cancelAll()
	type outcome struct {
		name     string
		response *http.Response
		err      error
	}
	results := make(chan outcome, len(stages))
	next, pending := 0, 0
	launch := func() {
		if next >= len(stages) || ctx.Err() != nil {
			return
		}
		st := stages[next]
		next++
		pending++
		log.Printf("[ПРИВЯЗКА] Прямой HTTPS до сервера закрыт, запрашиваем креды так: %s", st.name)
		go func() {
			stageCtx, cancel := context.WithTimeout(ctx, st.timeout)
			defer cancel()
			response, err := st.run(stageCtx)
			if err == nil && response == nil {
				err = errors.New("пустой ответ")
			}
			results <- outcome{st.name, response, err}
		}()
	}
	launch()
	// Медленный путь не держит следующий: в сетях с белым списком прямой UDP
	// молчит до своего срока, а Маяк отвечает за секунды.
	ticker := time.NewTicker(bootstrapNextStageAfter)
	defer ticker.Stop()
	var failures []string
	for pending > 0 {
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-ticker.C:
			if next < len(stages)-1 {
				launch()
			}
		case r := <-results:
			pending--
			if r.err == nil {
				return r.response, nil
			}
			reason := bootstrapFailure(r.err)
			log.Printf("[ПРИВЯЗКА] Путь «%s» не сработал: %s", r.name, reason)
			failures = append(failures, r.name+": "+reason)
			if pending == 0 {
				launch()
			}
		}
	}
	return nil, errors.New(strings.Join(failures, "; "))
}

const bootstrapNextStageAfter = 1500 * time.Millisecond

// bootstrapFailure объясняет отказ словами. Срок пути закрывает его сокет, поэтому
// «use of closed network connection» и «i/o timeout» — одно и то же: нет ответа.
func bootstrapFailure(err error) string {
	var netErr net.Error
	if errors.Is(err, net.ErrClosed) || errors.Is(err, context.DeadlineExceeded) || errors.Is(err, os.ErrDeadlineExceeded) ||
		errors.As(err, &netErr) && netErr.Timeout() || strings.Contains(err.Error(), net.ErrClosed.Error()) {
		return "нет ответа за отведённое время"
	}
	return err.Error()
}

// requestViaDirectUDPBootstrap sends the /api/turn-binding request directly to
// mrtt-server:56000 over UDP wrapped in RTP-obfs AEAD (Opus/H.264 masquerade).
// Requires no TCP, no TLS SNI, no third-party domain, no MDTT, and no accounts.
func (b *turnBinding) requestViaDirectUDPBootstrap(ctx context.Context, grant string, body []byte) (*http.Response, error) {
	b.mu.Lock()
	tp := b.tp
	peer := b.peerAddr
	b.mu.Unlock()
	if tp == nil || peer == nil || len(tp.WrapKey) != wrapKeyLen {
		return nil, errors.New("direct UDP bootstrap unavailable")
	}
	dCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()

	network := "udp4"
	if peer.IP.To4() == nil {
		network = "udp6"
	}
	udpConn, err := net.ListenUDP(network, nil)
	if err != nil {
		return nil, fmt.Errorf("Direct UDP bootstrap listen: %w", err)
	}
	defer udpConn.Close()
	stopUDP := context.AfterFunc(dCtx, func() { _ = udpConn.Close() })
	defer stopUDP()

	obfsCfg, err := NewObfsConfig(tp.ObfsMode)
	if err != nil {
		return nil, err
	}
	obfsWriteState, err := NewObfsState()
	if err != nil {
		return nil, err
	}
	wrapped := &obfsDirectConn{
		relay:      udpConn,
		peer:       peer,
		wrapKey:    tp.WrapKey,
		cfg:        obfsCfg,
		writeState: obfsWriteState,
	}
	if err := wrapped.handshakeFreshWrap(dCtx); err != nil {
		return nil, fmt.Errorf("Direct UDP bootstrap WRAP handshake: %w", err)
	}
	defer wrapped.Close()
	return exchangeBindingOverConn(dCtx, wrapped, grant, body, "Direct UDP RTP bootstrap")
}

// requestViaTeamsBootstrap delivers a /api/turn-binding request to mrtt-server's
// main UDP port (56000) through a free, anonymous VK Teams TURN relay.
// It requires no MDTT, no custom domain, no registration, and no VK/MAX account,
// enabling server-bound VK/MAX profiles to connect even behind strict operator
// whitelists where direct HTTPS/UDP to the VPS is blocked.
func (b *turnBinding) requestViaTeamsBootstrap(ctx context.Context, grant string, body []byte) (*http.Response, error) {
	b.mu.Lock()
	tp := b.tp
	peer := b.peerAddr
	b.mu.Unlock()
	if tp == nil || peer == nil {
		return nil, errors.New("teams bootstrap unavailable: tunnel params not set")
	}

	bCtx, cancel := context.WithTimeout(ctx, 18*time.Second)
	defer cancel()

	creds, err := fetchTeamsCredentials(bCtx, teamsLinkPlaceholder, 0)
	if err != nil {
		return nil, fmt.Errorf("VK Teams bootstrap creds: %w", err)
	}
	if len(creds.ServerAddrs) == 0 {
		return nil, errors.New("VK Teams bootstrap: empty TURN server list")
	}

	target, err := selectTurnTarget(tp, creds.ServerAddrs, 0)
	if err != nil {
		return nil, fmt.Errorf("VK Teams bootstrap target: %w", err)
	}
	turnAddr := target.Addr

	turnConn, turnConnCloser, err := dialTURNConn(bCtx, target)
	if err != nil {
		return nil, fmt.Errorf("VK Teams bootstrap socket: %w", err)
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
		Username:               creds.Username,
		Password:               creds.Password,
		RequestedAddressFamily: addrFamily,
		LoggerFactory:          &NullLoggerFactory{},
	})
	if err != nil {
		return nil, fmt.Errorf("VK Teams bootstrap TURN client: %w", err)
	}
	defer tc.Close()
	stopAlloc := context.AfterFunc(bCtx, func() {
		turnConnCloser.Close()
		tc.Close()
	})
	defer stopAlloc()

	if err := tc.Listen(); err != nil {
		return nil, fmt.Errorf("VK Teams bootstrap TURN listen: %w", err)
	}
	relay, err := tc.Allocate()
	stopAlloc()
	if err != nil {
		return nil, fmt.Errorf("VK Teams bootstrap TURN allocate: %w", err)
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
			return nil, fmt.Errorf("VK Teams bootstrap WRAP handshake: %w", err)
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
			return nil, fmt.Errorf("VK Teams bootstrap DTLS handshake: %w", err)
		}
		activeConn = dtlsConn
	}
	defer activeConn.Close()

	return exchangeBindingOverConn(bCtx, activeConn, grant, body, "VK Teams bootstrap")
}
