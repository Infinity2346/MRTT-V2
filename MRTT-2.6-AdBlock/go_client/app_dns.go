package main

// Переопределение DNS для отдельных приложений (rawtun, IPv4/UDP:53).
//
// Работает поверх того же протокола DNS_OWNER, что и AdBlock: Kotlin определяет
// UID владельца сокета и возвращает третье поле `DNS_OWNER_ANSWER|id|0/1|dnsArg`.
// Если для приложения задан отдельный DNS, запрос резолвится через кэшируемую
// цепочку dnsChain без автоматического отката на DNS оператора, а ответ
// возвращается обратно в TUN.
//
// Публичные DNS-серверы опрашиваются через netstack-стек активного туннеля
// (без утечки DNS мимо VPN и с работой при блокировках на стороне оператора);
// операторский DNS (-dns-fallback) и локальные/приватные адреса (например,
// 192.168.x.x) опрашиваются напрямую.

import (
	"context"
	"encoding/binary"
	"errors"
	"log"
	"net"
	"net/netip"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	appDNSResolveTimeout = 5 * time.Second
	appDNSMaxCached      = 32
	appDNSDefaultMTU     = 1280
)

var (
	appDNSEnabled atomic.Bool
	// Отдельный семафор, чтобы медленные ответы DNS (DoH до 4 с) не забивали
	// быстрый пул запросов UID (adOwnerSem).
	appDNSSem = make(chan struct{}, 64)

	appDNSNetworkMu sync.RWMutex
	appDNSNetwork   []string

	cgnatPrefix = netip.MustParsePrefix("100.64.0.0/10")
)

func init() {
	if os.Getenv("MRTT_APP_DNS") != "" {
		appDNSEnabled.Store(true)
		log.Printf("[DNS-APP] Переопределения DNS приложений включены (env MRTT_APP_DNS)")
	}
}

func setAppDNSEnabled(enabled bool) {
	appDNSEnabled.Store(enabled)
}

func setAppDNSNetworkServers(servers []string) {
	copied := append([]string(nil), servers...)
	appDNSNetworkMu.Lock()
	appDNSNetwork = copied
	appDNSNetworkMu.Unlock()
}

func getAppDNSNetworkServers() []string {
	appDNSNetworkMu.RLock()
	servers := appDNSNetwork
	appDNSNetworkMu.RUnlock()
	return servers
}

// buildAppDNSUpstreams строит цепочку для отдельного DNS приложения.
// В отличие от глобального DNS транспорта, DNS оператора не добавляется
// скрытым запасным вариантом для явно выбранного резолвера.
func buildAppDNSUpstreams(arg string, network []string) []dnsUpstream {
	arg = strings.TrimSpace(arg)
	if arg == "" {
		return nil
	}
	if strings.EqualFold(arg, "operator") {
		if len(network) > 0 {
			return buildDNSUpstreams("operator", network)
		}
		return buildDNSUpstreams("yandex", nil)
	}
	return buildDNSUpstreams(arg, nil)
}

func isPrivateOrLocalDNSAddr(addr string) bool {
	host, _, err := net.SplitHostPort(addr)
	if err != nil {
		host = addr
	}
	host = strings.Trim(strings.TrimSpace(host), "[]")
	ip, err := netip.ParseAddr(host)
	if err != nil {
		return false
	}
	ip = ip.Unmap()
	return ip.IsLoopback() || ip.IsPrivate() || ip.IsLinkLocalUnicast() ||
		ip.IsLinkLocalMulticast() || ip.IsUnspecified() || cgnatPrefix.Contains(ip)
}

func (d *Dispatcher) getAppDNSChain(arg string) *dnsChain {
	key := strings.TrimSpace(arg)
	if key == "" {
		return nil
	}
	d.appDNSMu.Lock()
	if d.appDNSChains != nil {
		if chain := d.appDNSChains[key]; chain != nil {
			d.appDNSMu.Unlock()
			return chain
		}
	}
	d.appDNSMu.Unlock()

	network := getAppDNSNetworkServers()
	ups := buildAppDNSUpstreams(key, network)
	if len(ups) == 0 {
		return nil
	}
	netSet := make(map[string]bool, len(network))
	if strings.EqualFold(key, "operator") {
		for _, srv := range network {
			netSet[srv] = true
		}
	}

	label := goDNSLabel(key)
	if strings.EqualFold(key, "operator") {
		label = "Операторский DNS"
	}
	chain := newDNSChain(label, ups)
	chain.dialContext = func(ctx context.Context, proto, addr string) (net.Conn, error) {
		direct := netSet[addr] || isPrivateOrLocalDNSAddr(addr)
		if d.appDNSDial != nil {
			return d.appDNSDial(ctx, proto, addr, direct)
		}
		if direct {
			return newDoHBootstrapDialer().DialContext(ctx, proto, addr)
		}
		proxy := d.httpProxy.Load()
		if proxy == nil || proxy.transport == nil || proxy.transport.DialContext == nil {
			return nil, errors.New("dns: туннель ещё не готов")
		}
		return proxy.transport.DialContext(ctx, proto, addr)
	}

	var list []string
	allDirect := true
	anyDirect := false
	for _, u := range ups {
		list = append(list, u.String())
		if netSet[u.addr] || isPrivateOrLocalDNSAddr(u.addr) {
			anyDirect = true
		} else {
			allDirect = false
		}
	}
	routeDesc := "через туннель"
	if allDirect {
		routeDesc = "напрямую"
	} else if anyDirect {
		routeDesc = "напрямую / через туннель"
	}

	d.appDNSMu.Lock()
	if d.appDNSChains == nil {
		d.appDNSChains = make(map[string]*dnsChain)
	} else if existing := d.appDNSChains[key]; existing != nil {
		d.appDNSMu.Unlock()
		return existing
	} else if len(d.appDNSChains) >= appDNSMaxCached {
		clear(d.appDNSChains)
	}
	d.appDNSChains[key] = chain
	d.appDNSMu.Unlock()

	log.Printf("[DNS-APP] Активен отдельный DNS: %s (%s) — %s", label, strings.Join(list, ", "), routeDesc)
	return chain
}

func (d *Dispatcher) handlePerAppDNS(raw []byte, filter *AdFilter, adBlocked bool, adEnd int) bool {
	select {
	case adOwnerSem <- struct{}{}:
	default:
		return false
	}
	q := getPktBuf(len(raw))
	copy(q, raw)
	tun := d.tunFile
	d.wg.Add(1)
	go func() {
		defer func() {
			putPktBuf(q)
			d.wg.Done()
		}()
		if !appDNSEnabled.Load() && (!adBlocked || filter == nil || filter.disabled.Load()) {
			<-adOwnerSem
			if d.ctx.Err() == nil {
				d.stats.TotalBytesUp.Add(int64(len(q)))
				d.tunReadCount.Add(1)
				d.dispatchPacket(q)
			}
			return
		}
		info, ok := queryDNSOwner(d.ctx, q)
		<-adOwnerSem
		if d.ctx.Err() != nil {
			return
		}
		if appDNSEnabled.Load() && !ok {
			noteAppDNSFallback("timeout: владелец DNS-запроса не ответил — запрос ушёл в DNS туннеля")
		}
		if adBlocked && filter != nil && ok && info.wantsFilter && !filter.disabled.Load() {
			if replyLen, written := writeDNSBlockReply(q, adEnd); written && d.ctx.Err() == nil {
				_, _ = tun.Write(q[:replyLen])
			}
			return
		}
		if ok && info.dnsArg != "" && appDNSEnabled.Load() {
			select {
			case appDNSSem <- struct{}{}:
				defer func() { <-appDNSSem }()
			default:
				// При перегрузке отдаём запрос обычному DNS туннеля, чтобы приложение
				// не теряло связь (раньше пакет молча отбрасывался).
				noteAppDNSFallback("очередь отдельного DNS переполнена — запрос ушёл в DNS туннеля")
				d.stats.TotalBytesUp.Add(int64(len(q)))
				d.tunReadCount.Add(1)
				d.dispatchPacket(q)
				return
			}
			for _, replyPkt := range d.resolvePerAppDNS(q, info.dnsArg) {
				if d.ctx.Err() != nil {
					break
				}
				_, _ = tun.Write(replyPkt)
			}
			return
		}
		if appDNSEnabled.Load() && ok && info.dnsArg == "" {
			noteAppDNSFallback("у этого пакета нет своего DNS — запрос ушёл в DNS туннеля")
		}
		d.stats.TotalBytesUp.Add(int64(len(q)))
		d.tunReadCount.Add(1)
		d.dispatchPacket(q)
	}()
	return true
}

var (
	appDNSFallbackMu   sync.Mutex
	appDNSFallbackLast time.Time
)

// noteAppDNSFallback пишет в лог (не чаще раза в 15 с), что запрос ушёл в DNS
// туннеля вместо отдельного DNS приложения. Помогает увидеть, на каком этапе
// срабатывает откат: таймаут владельца сокета или отсутствие переопределения.
func noteAppDNSFallback(reason string) {
	appDNSFallbackMu.Lock()
	defer appDNSFallbackMu.Unlock()
	if time.Since(appDNSFallbackLast) < 15*time.Second {
		return
	}
	appDNSFallbackLast = time.Now()
	log.Printf("[DNS-APP] %s", reason)
}

// resolvePerAppDNS возвращает один или несколько IPv4-пакетов с ответом:
// обычно один, а при ответе длиннее MTU — серию IP-фрагментов (см.
// buildDNSReplyPackets).
func (d *Dispatcher) resolvePerAppDNS(queryPkt []byte, dnsArg string) [][]byte {
	if len(queryPkt) < 40 {
		return nil
	}
	chain := d.getAppDNSChain(dnsArg)
	if chain == nil {
		if p := buildDNSServFailPacket(queryPkt); p != nil {
			return [][]byte{p}
		}
		return nil
	}
	ctx, cancel := context.WithTimeout(d.ctx, appDNSResolveTimeout)
	defer cancel()
	resp, err := chain.resolve(ctx, queryPkt[28:])
	if err != nil {
		if d.ctx.Err() != nil {
			return nil
		}
		if p := buildDNSServFailPacket(queryPkt); p != nil {
			return [][]byte{p}
		}
		return nil
	}
	mtu := int(d.tunMTU.Load())
	if mtu <= 0 {
		mtu = appDNSDefaultMTU
	}
	maxPayload := mtu - 28
	if maxPayload < 512 {
		maxPayload = 512
	} else if maxPayload > 1472 {
		maxPayload = 1472
	}
	return buildDNSReplyPackets(queryPkt, resp, maxPayload)
}

func dnsQuestionEnd(p []byte) int {
	if len(p) < 45 {
		return 0
	}
	offset := 40
	for {
		if offset >= len(p) {
			return 0
		}
		size := int(p[offset])
		offset++
		if size == 0 {
			break
		}
		if size > 63 || offset+size >= 295 || offset+size > len(p) {
			return 0
		}
		offset += size
	}
	end := offset + 4
	if end > len(p) {
		return 0
	}
	return end
}

func writeIPv4UDPDNSPacket(queryPkt, dnsPayload []byte) []byte {
	if len(queryPkt) < 28 || len(dnsPayload) < 12 || 28+len(dnsPayload) > 65535 {
		return nil
	}
	total := 28 + len(dnsPayload)
	out := make([]byte, total)
	out[0] = 0x45
	binary.BigEndian.PutUint16(out[2:4], uint16(total))
	out[6] = 0x40 // DF
	out[8] = 64   // TTL
	out[9] = 17   // UDP
	copy(out[12:16], queryPkt[16:20])
	copy(out[16:20], queryPkt[12:16])
	binary.BigEndian.PutUint16(out[10:12], ipChecksum(out[:20]))
	copy(out[20:22], queryPkt[22:24])
	copy(out[22:24], queryPkt[20:22])
	binary.BigEndian.PutUint16(out[24:26], uint16(8+len(dnsPayload)))
	copy(out[28:], dnsPayload)
	return out
}

// buildDNSReplyPackets собирает пакет(ы) с ответом приложению в TUN.
// Ответ, не помещающийся в MTU, уходит IP-фрагментами: ядро Android
// реконфигурирует их на стороне приложения, поэтому приложение остаётся
// на своём UDP-запросе. Прежний ответ с флагом TC заставлял клиента
// повторить запрос по TCP:53, а TCP-запросы не проходят по пути
// индивидуального DNS и уходили в общий DNS туннеля (утечка выбора DNS).
func buildDNSReplyPackets(queryPkt, resp []byte, maxPayload int) [][]byte {
	if maxPayload < 512 {
		maxPayload = 512
	}
	if len(resp) < 12 || len(queryPkt) < 40 {
		return nil
	}
	if len(resp) <= maxPayload {
		if p := writeIPv4UDPDNSPacket(queryPkt, resp); p != nil {
			return [][]byte{p}
		}
		return nil
	}
	return fragmentIPv4UDPDNSPacket(queryPkt, resp, maxPayload)
}

// dnsFragmentID — общий идентификатор для фрагментов одного датаграма.
var dnsFragmentID atomic.Uint32

// fragmentIPv4UDPDNSPacket режет полный UDP-датаграм на IP-фрагменты
// размером не более maxPayload (кратно 8 байтам). DF не ставится, а
// UDP-чексумма остаётся нулевой: в IPv4 это легально, а между приложением
// и фильтром — только локальный TUN, где пересчёту ничего не мешает.
func fragmentIPv4UDPDNSPacket(queryPkt, resp []byte, maxPayload int) [][]byte {
	if len(queryPkt) < 28 || len(resp) < 12 {
		return nil
	}
	dgram := make([]byte, 8+len(resp))
	// Порты меняем местами — так же, как в writeIPv4UDPDNSPacket.
	copy(dgram[0:2], queryPkt[22:24])
	copy(dgram[2:4], queryPkt[20:22])
	binary.BigEndian.PutUint16(dgram[4:6], uint16(8+len(resp)))
	copy(dgram[8:], resp)

	chunk := maxPayload &^ 7 // размер данных фрагмента кратен 8
	if chunk < 8 {
		return nil
	}
	total := len(dgram)
	id := uint16(dnsFragmentID.Add(1))
	var out [][]byte
	for off := 0; off < total; off += chunk {
		end := off + chunk
		if end > total {
			end = total
		}
		pkt := make([]byte, 20+(end-off))
		pkt[0] = 0x45
		binary.BigEndian.PutUint16(pkt[2:4], uint16(len(pkt)))
		binary.BigEndian.PutUint16(pkt[4:6], id)
		// MF=1 у всех фрагментов, кроме последнего; смещение — в словах по 8 байт.
		if end < total {
			pkt[6] = 0x20
		}
		fragOff := off / 8
		pkt[6] |= byte(fragOff >> 8)
		pkt[7] = byte(fragOff)
		pkt[8] = 64                       // TTL
		pkt[9] = 17                       // UDP
		copy(pkt[12:16], queryPkt[16:20]) // src = dst запроса
		copy(pkt[16:20], queryPkt[12:16]) // dst = src запроса
		binary.BigEndian.PutUint16(pkt[10:12], ipChecksum(pkt[:20]))
		copy(pkt[20:], dgram[off:end])
		out = append(out, pkt)
	}
	return out
}

func buildDNSServFailPacket(queryPkt []byte) []byte {
	qEnd := dnsQuestionEnd(queryPkt)
	if qEnd <= 40 {
		return nil
	}
	resp := make([]byte, 12+(qEnd-40))
	resp[0], resp[1] = queryPkt[28], queryPkt[29]
	resp[2] = 0x80 | (queryPkt[30] & 0x01) // QR=1, RD из запроса
	resp[3] = 0x82                         // RA=1, SERVFAIL
	resp[5] = 1                            // QDCOUNT=1
	copy(resp[12:], queryPkt[40:qEnd])
	return writeIPv4UDPDNSPacket(queryPkt, resp)
}
