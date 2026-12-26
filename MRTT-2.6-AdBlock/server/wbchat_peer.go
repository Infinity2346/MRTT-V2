package main

// WB Chat: полосы звонка.
//
// Один звонок WB несёт несколько независимых полос: телефон присылает в канал
// звонка свой SDP на каждую полосу (метка totsLane), сервер отвечает своим.
// Обмен SDP идёт по realtime-каналу, а данные полосы — внутри WebRTC.
//
// Сейчас здесь разобрана сигнальная часть: сервер видит полосы, отвечает на
// приветствие и держит звонок до его конца. Подключение WebRTC-полос
// (pion/webrtc) добавляется поверх — см. wbChatLane.peer.

import (
	"context"
	"encoding/json"
	"errors"
	"log"
	"strings"
	"time"
)

const (
	// Сколько живёт звонок без единой полосы: телефон должен прислать SDP
	// вскоре после принятия звонка.
	wbChatLaneIdle = 60 * time.Second
	// Сколько полос терпим в одном звонке (как в ToTS: до 24).
	wbChatMaxLanes = 24
)

// wbChatSDP — SDP одной полосы, как его публикует телефон.
type wbChatSDP struct {
	Type string `json:"type"`
	SDP  string `json:"sdp"`
}

type wbChatLanes struct {
	rt     *wbChatRT
	call   wbChatCall
	local  string
	remote string
	lanes  map[int]bool
	state  wbChatCallState
}

func newWBChatLanes(rt *wbChatRT, call wbChatCall, local, remote string) *wbChatLanes {
	return &wbChatLanes{rt: rt, call: call, local: local, remote: remote, lanes: map[int]bool{},
		state: wbChatCallState{CallID: call.CallID, Version: call.Version}}
}

// close освобождает полосы.
func (l *wbChatLanes) close() {
	for lane := range l.lanes {
		delete(l.lanes, lane)
	}
}

// serve читает события звонка, пока он жив, и заводит полосы по SDP телефона.
func (l *wbChatLanes) serve(ctx context.Context) error {
	channel := l.call.Channel
	idle := time.NewTimer(wbChatLaneIdle)
	defer idle.Stop()
	for {
		select {
		case <-ctx.Done():
			return nil
		case <-idle.C:
			if len(l.lanes) == 0 {
				return errors.New("телефон не открыл ни одной полосы")
			}
			idle.Reset(wbChatLaneIdle)
		case event := <-l.rt.events:
			if event.Channel != "" && channel != "" && event.Channel != channel {
				continue
			}
			switch event.action() {
			case "sdp":
				l.noteSDP(channel, event)
			case "ended", "declined", "cancelled", "timeout":
				log.Printf("[WB ЧАТ] Звонок %s закрыт телефоном (%s)", l.call.CallID, event.action())
				return nil
			}
		}
	}
}

// noteSDP разбирает чужой SDP: полоса, тип и кому он адресован.
func (l *wbChatLanes) noteSDP(channel string, event wbChatEvent) {
	var payload struct {
		From string    `json:"from"`
		To   string    `json:"to"`
		SDP  wbChatSDP `json:"sdp"`
		Lane *int      `json:"totsLane"`
	}
	if json.Unmarshal(event.Payload, &payload) != nil {
		return
	}
	if payload.To != "" && l.local != "" && payload.To != l.local {
		return
	}
	if payload.From != "" && l.remote != "" && payload.From != l.remote {
		return
	}
	lane := 0
	if payload.Lane != nil {
		lane = *payload.Lane
	}
	if lane < 0 || lane >= wbChatMaxLanes {
		return
	}
	if strings.TrimSpace(payload.SDP.SDP) == "" {
		return
	}
	if !l.lanes[lane] {
		l.lanes[lane] = true
		kinds := strings.Join(sdpMediaKinds(payload.SDP.SDP), ",")
		log.Printf("[WB ЧАТ] Звонок %s: полоса %d, SDP %q (%d Б, медиа: %s)",
			l.call.CallID, lane, payload.SDP.Type, len(payload.SDP.SDP), kinds)
	}
}

// sdpMediaKinds перечисляет, что предложено в SDP: audio/video/application.
func sdpMediaKinds(sdp string) []string {
	var kinds []string
	for _, line := range strings.Split(sdp, "\r\n") {
		if strings.HasPrefix(line, "m=") {
			if kind, _, ok := strings.Cut(line[2:], " "); ok {
				kinds = append(kinds, kind)
			}
		}
	}
	return kinds
}
