package main

import (
	"errors"
	"net"
	"net/netip"
	"net/url"
	"sync/atomic"
)

// TURN сервиса WB Chat может не пускать на обычный адрес сервера. Тогда сервер
// сам открывает каналы на том же TURN и присылает их адреса вместе с кредами:
// телефон шлёт пакеты туда, а сервер забирает их со своей стороны.

const maxRelayPeers = 16

// relayPeerTurn разводит воркеров по каналам сервера; повтор попадает на другой канал.
var relayPeerTurn atomic.Uint32

func parseRelayPeers(list []string) []*net.UDPAddr {
	var out []*net.UDPAddr
	for _, raw := range list {
		addr, err := netip.ParseAddrPort(raw)
		if err != nil || !addr.Addr().Is4() || addr.Port() == 0 || len(out) == maxRelayPeers {
			continue
		}
		out = append(out, net.UDPAddrFromAddrPort(addr))
	}
	return out
}

func relayPeerKey(user, pass string) string { return user + "\x00" + pass }

// setRelayPeers запоминает каналы сервера для выданных кредов. Пустой список
// означает обычный путь: TURN пускает прямо на адрес сервера.
func (b *turnBinding) setRelayPeers(user, pass string, list []string) int {
	peers := parseRelayPeers(list)
	b.mu.Lock()
	defer b.mu.Unlock()
	if len(peers) == 0 {
		delete(b.relayPeers, relayPeerKey(user, pass))
		return 0
	}
	if b.relayPeers == nil || len(b.relayPeers) >= 64 {
		b.relayPeers = map[string][]*net.UDPAddr{}
	}
	b.relayPeers[relayPeerKey(user, pass)] = peers
	return len(peers)
}

// relayPeer — куда слать пакеты с этими кредами: на канал сервера или, как
// обычно, на адрес из профиля.
func (b *turnBinding) relayPeer(creds *Credentials, peer *net.UDPAddr) (*net.UDPAddr, bool) {
	if b == nil || creds == nil {
		return peer, false
	}
	b.mu.Lock()
	peers := b.relayPeers[relayPeerKey(creds.User, creds.Pass)]
	b.mu.Unlock()
	if len(peers) == 0 {
		return peer, false
	}
	return peers[int(relayPeerTurn.Add(1)-1)%len(peers)], true
}

// bindingDetail — причина отказа из заголовка сервера.
func bindingDetail(raw string) string {
	text, err := url.PathUnescape(raw)
	if err != nil {
		return ""
	}
	return text
}

func wbBindingRefusal(stage string) error {
	switch stage {
	case "session":
		return errors.New("WB Chat: сервер не прочитал сохранённый вход, войдите в WB Chat заново")
	case "callee":
		return errors.New("WB Chat: некому звонить. Добавьте на сервер второй аккаунт WB или укажите его ID при входе")
	case "wait":
		return errors.New("WB Chat: сервер ещё получает доступ, повторяем")
	case "token":
		return errors.New("WB Chat: WB не принимает токен в своём старом API звонков (Token validation failed) — адресов для туннеля он больше не выдаёт. Вход жив, входить заново не нужно. Выберите VK, MAX или OK")
	case "start-call":
		return errors.New("WB Chat: сервер не смог создать звонок, причина в строке выше")
	case "turn":
		return errors.New("WB Chat: сервер не получил рабочий TURN, причина в строке выше")
	case "relay-closed":
		return errors.New("WB Chat: их TURN не пускает к серверу ни прямо, ни через свои каналы. Выберите VK, MAX или OK")
	default:
		return errors.New("WB Chat: сервер привязки не смог выдать TURN (HTTP 502)")
	}
}
