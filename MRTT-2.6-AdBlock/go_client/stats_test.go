package main

import "testing"

func TestFormatThroughputRate(t *testing.T) {
	for _, tc := range []struct {
		bytes int64
		want  string
	}{
		{bytes: 0, want: "0 КБ/с"},
		{bytes: 512, want: "0.5 КБ/с"},
		{bytes: 512 * 1024, want: "512.0 КБ/с"},
		{bytes: 2 * 1024 * 1024, want: "2.00 МБ/с"},
	} {
		if got := formatThroughputRate(tc.bytes); got != tc.want {
			t.Errorf("formatThroughputRate(%d) = %q, want %q", tc.bytes, got, tc.want)
		}
	}
}

func TestDispatcherQueueSnapshot(t *testing.T) {
	d := &Dispatcher{
		ReturnCh: make(chan []byte, 4),
		workers: []*WorkerSlot{
			{SendCh: make(chan []byte, 2), PrioCh: make(chan []byte, 2), OrderedCh: make(chan []byte, 2)},
			{SendCh: make(chan []byte, 2), PrioCh: make(chan []byte, 2), OrderedCh: make(chan []byte, 2)},
		},
	}
	d.workers[0].SendCh <- []byte{1}
	d.workers[0].PrioCh <- []byte{2}
	d.workers[1].OrderedCh <- []byte{3}
	d.ReturnCh <- []byte{4}
	d.tunReadCount.Store(10)
	d.tunSentCount.Store(8)
	d.tunDroppedCount.Store(2)
	d.returnDroppedCount.Store(3)
	d.downWriteErrors.Store(4)

	got := d.queueSnapshot()
	if got.workerCount != 2 || got.workerQueued != 3 || got.returnQueued != 1 {
		t.Fatalf("queue depths = %+v, want workers=2 queued=3 return=1", got)
	}
	if got.tunRead != 10 || got.tunSent != 8 || got.tunDropped != 2 ||
		got.returnDropped != 3 || got.downErrors != 4 {
		t.Fatalf("counters = %+v", got)
	}
}
