package main

// parseDownlinkFlowKey extracts the protocol and 4-tuple from an IPv4 TCP/UDP
// packet. Fragmented packets are left on the existing routed/chunk path: a
// non-first fragment does not contain ports, and mixing it with an ordered
// flow would reintroduce reordering.
func parseDownlinkFlowKey(pkt []byte) (downlinkUDPKey, bool) {
	var key downlinkUDPKey
	if len(pkt) < 20 || pkt[0]>>4 != 4 {
		return key, false
	}
	ihl := int(pkt[0]&0x0f) * 4
	if ihl < 20 || len(pkt) < ihl {
		return key, false
	}
	key.proto = pkt[9]
	if key.proto != 6 && key.proto != 17 {
		return key, false
	}
	if pkt[6]&0x20 != 0 || (uint16(pkt[6])&0x1f)<<8|uint16(pkt[7]) != 0 {
		return key, false
	}
	headerLen := 8
	if key.proto == 6 {
		headerLen = 20
	}
	if len(pkt) < ihl+headerLen {
		return key, false
	}
	copy(key.src[:], pkt[12:16])
	copy(key.dst[:], pkt[16:20])
	key.sport = uint16(pkt[ihl])<<8 | uint16(pkt[ihl+1])
	key.dport = uint16(pkt[ihl+2])<<8 | uint16(pkt[ihl+3])
	return key, true
}

// orderedDownlinkWorker returns the stable worker for a TCP or QUIC flow.
// The caller enqueues without holding rawRouter.mu. Short and moderate flows
// stay pinned to one worker to prevent per-RTT reordering; stale empty workers
// are evicted immediately, and sustained bulk flows (>512 KB) rotate across
// live least-loaded workers at macro-chunk boundaries so video/downloads
// aggregate bandwidth across multiple TURN relays instead of capping at one.
func orderedDownlinkWorker(cs *rawClientSessions, key downlinkUDPKey, now int64, pktLen ...int) *downlinkWorker {
	if len(cs.workers) == 0 {
		return nil
	}
	if cs.orderedFlows == nil {
		cs.orderedFlows = make(map[downlinkUDPKey]*downlinkPinnedFlow)
	}
	if now-cs.orderedLastSweep >= downlinkPinSweepMS {
		cs.orderedLastSweep = now
		for k, f := range cs.orderedFlows {
			// Do not forget an idle flow while its old ordered queue still has
			// packets: the next packet must not overtake them on another relay.
			if now-f.lastSeen > downlinkPinIdleMS && (f.worker == nil || len(f.worker.orderedCh) == 0) {
				delete(cs.orderedFlows, k)
			}
		}
	}
	f := cs.orderedFlows[key]
	if f == nil {
		if len(cs.orderedFlows) >= downlinkPinMax {
			// Do not clear active ordered flows: doing so would move their
			// subsequent packets to different relays.
			for k, old := range cs.orderedFlows {
				if now-old.lastSeen > downlinkPinIdleMS && (old.worker == nil || len(old.worker.orderedCh) == 0) {
					delete(cs.orderedFlows, k)
				}
			}
		}
		f = &downlinkPinnedFlow{}
		cs.orderedFlows[key] = f
	}
	needPick := downlinkWorkerIndex(cs.workers, f.worker) < 0 || f.worker.failed.Load()
	if !needPick && f.worker.stale(now) {
		// Current worker stopped responding: move immediately to a live worker
		// even if packets remain stuck in the dead worker's orderedCh, instead
		// of blackholing video/downloads for 15+ seconds.
		needPick = true
	}
	if !needPick && len(pktLen) > 0 && len(cs.workers) > 1 {
		rotateBytes := int64(downlinkOrderedRotateTCPBytes)
		if key.proto == 17 {
			rotateBytes = downlinkOrderedRotateQUICBytes
		}
		f.backlog += int64(pktLen[0])
		// Rotate across live least-loaded TURN workers once the flow reaches a
		// macro-chunk boundary OR the current relay's queue builds up (>= 16),
		// without waiting for the congested worker's queue to fully drain.
		if f.backlog >= rotateBytes || len(f.worker.orderedCh) >= downlinkOrderedCongestQueue {
			f.backlog = 0
			needPick = true
		}
	}
	if needPick {
		idx := nextLiveLeastLoaded(cs.workers, cs.udpRR, now)
		if idx < 0 {
			return nil
		}
		f.worker = cs.workers[idx]
		cs.udpRR = (idx + 1) % len(cs.workers)
		f.backlog = 0
	}
	f.lastSeen = now
	return f.worker
}
