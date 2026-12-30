package main

import (
	"net"
	"strings"
	"sync"
	"testing"
	"time"
)

type workerTestConn struct {
	net.Conn
	addr  net.Addr
	state *workerTestState
}

type workerTestState struct {
	sync.Mutex
	closed bool
	sent   string
}

func (c workerTestConn) RemoteAddr() net.Addr { return c.addr }

func (c workerTestConn) SetWriteDeadline(time.Time) error { return nil }

func (c workerTestConn) Write(b []byte) (int, error) {
	c.state.Lock()
	defer c.state.Unlock()
	c.state.sent += string(b)
	return len(b), nil
}

func (c workerTestConn) Close() error {
	c.state.Lock()
	defer c.state.Unlock()
	c.state.closed = true
	return nil
}

func (s *workerTestState) isClosed() bool {
	s.Lock()
	defer s.Unlock()
	return s.closed
}

func testWorker(t *testing.T, device, info string) (*workerSession, *workerTestState) {
	t.Helper()
	state := &workerTestState{}
	worker := &downlinkWorker{}
	worker.noteRx(time.Now())
	s := startWorkerSession(device, "10.77.0.9", workerTestConn{addr: &net.UDPAddr{IP: net.IPv4(10, 1, 1, 1), Port: 1}, state: state}, worker)
	t.Cleanup(s.finish)
	if info != "" {
		s.applyInfo(info)
		s.heard.Store(true)
	}
	return s, state
}

func TestNewWorkerReplacesAbandonedOnes(t *testing.T) {
	_, old := testWorker(t, "raw:replace-a", "WORKERINFO:1|ok|0|1000")
	_, sameNumber := testWorker(t, "raw:replace-a", "WORKERINFO:5|vk|0|2000")
	if !old.isClosed() {
		t.Fatal("воркер прошлого запуска остался на сервере")
	}
	_, neighbour := testWorker(t, "raw:replace-a", "WORKERINFO:6|vk|0|2000")
	_, stranger := testWorker(t, "raw:replace-b", "WORKERINFO:5|vk|0|1000")
	_, probe := testWorker(t, "raw:replace-a", "WORKERINFO:5|vk|0")
	latest, state := testWorker(t, "raw:replace-a", "WORKERINFO:5|vk|0|2000")
	if !sameNumber.isClosed() {
		t.Fatal("прежний воркер с тем же номером остался")
	}
	latest.applyInfo("WORKERINFO:5|vk|0|2000") // повтор кадра
	for name, s := range map[string]*workerTestState{"сосед": neighbour, "другое устройство": stranger, "проба связи": probe, "сам воркер": state} {
		if s.isClosed() {
			t.Fatalf("закрыт лишний: %s", name)
		}
	}
}

func TestStoppedClientClosesAllItsWorkers(t *testing.T) {
	first, _ := testWorker(t, "raw:stop-a", "WORKERINFO:1|vk|0|3000")
	_, second := testWorker(t, "raw:stop-a", "WORKERINFO:2|vk|0|3000")
	_, unborn := testWorker(t, "raw:stop-a", "")
	_, next := testWorker(t, "raw:stop-a", "WORKERINFO:1|max|0|4000")
	_, stranger := testWorker(t, "raw:stop-b", "WORKERINFO:1|vk|0|3000")
	if first.endRun("RAWRUN_END:zero") || !first.endRun("RAWRUN_END:3000") {
		t.Fatal("кадр закрытия разобран неверно")
	}
	deadline := time.Now().Add(2 * time.Second)
	for !(second.isClosed() && unborn.isClosed()) {
		if time.Now().After(deadline) {
			t.Fatal("после выключения клиента воркеры остались")
		}
		time.Sleep(5 * time.Millisecond)
	}
	if next.isClosed() || stranger.isClosed() {
		t.Fatal("закрыт воркер нового запуска или другого телефона")
	}
	if _, late := testWorker(t, "raw:stop-a", "WORKERINFO:9|vk|0|3000"); !late.isClosed() {
		t.Fatal("опоздавший воркер выключенного клиента остался")
	}
}

func TestSilentPhoneIsNotShownOnline(t *testing.T) {
	s, _ := testWorker(t, "raw:quiet-1", "WORKERINFO:1|vk|0|5000")
	if !liveDevices()["raw:quiet-1"] {
		t.Fatal("подключённый телефон не виден")
	}
	s.lastRx.Store(time.Now().Add(-workerLiveWindow - time.Second).UnixMilli())
	if liveDevices()["raw:quiet-1"] {
		t.Fatal("замолчавший телефон значится подключённым")
	}
	if got := deviceWorkersText(s.device); !strings.Contains(got, "воркеров 0, ещё 1 молчат") {
		t.Fatal(got)
	}
}

// Запрос кредов в обход HTTPS приходит первым сообщением нового WRAP: сервер его ждёт.
func TestFreshWrapAcceptsCredentialRequest(t *testing.T) {
	if !isRawGreeting([]byte(`BINDING:{"grant":"x"}`)) || isRawGreeting([]byte("DISCONNECT_RAW:x")) {
		t.Fatal("первое сообщение разобрано неверно")
	}
}
