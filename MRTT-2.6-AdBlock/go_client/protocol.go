package main

import (
	"encoding/base64"
	"errors"
	"fmt"
	"net"
	"slices"
	"strconv"
	"strings"
	"sync/atomic"
	"time"
)

var errRawWorkerLimit = errors.New("достигнут лимит потоков профиля")

// RequestConfig запрашивает конфиг через DTLS-соединение.
func RequestConfig(conn net.Conn, localPort, deviceID, password string) (string, error) {
	payload := fmt.Sprintf("GETCONF:%s|%s|%s|app-routing2", localPort, deviceID, password)
	if _, err := conn.Write([]byte(payload)); err != nil {
		return "", fmt.Errorf("отправка GETCONF: %w", err)
	}

	b := make([]byte, 4096)
	if err := conn.SetReadDeadline(time.Now().Add(45 * time.Second)); err != nil {
		return "", fmt.Errorf("установка дедлайна: %w", err)
	}
	n, err := conn.Read(b)
	defer conn.SetReadDeadline(time.Time{})
	if err != nil {
		return "", fmt.Errorf("чтение ответа конфига: %w", err)
	}

	resp := string(b[:n])
	if strings.HasPrefix(resp, "WGCONF2|") {
		if err := conn.SetReadDeadline(time.Now().Add(5 * time.Second)); err != nil {
			return "", err
		}
		return readClientConfig(conn, b, resp, nil)
	}
	if resp == "NOCONF" {
		return "", nil
	}

	if strings.HasPrefix(resp, "DENIED:") {
		reason := strings.TrimPrefix(resp, "DENIED:")
		switch reason {
		case "wrong_password":
			return "", fmt.Errorf("FATAL_AUTH: неверный пароль подключения")
		case "expired":
			return "", fmt.Errorf("FATAL_AUTH: срок действия пароля истёк")
		case "device_mismatch":
			return "", fmt.Errorf("FATAL_AUTH: пароль привязан к другому устройству")
		case "device_limit":
			return "", fmt.Errorf("FATAL_AUTH: достигнут лимит устройств")
		default:
			return "", fmt.Errorf("FATAL_AUTH: доступ запрещён (%s)", reason)
		}
	}

	return resp, nil
}

// isTunnelDataFrame — кадр данных туннеля, а не ответ на запрос конфига:
// keepalive (0xFF) или IPv4-пакет. На повторном запросе сервер шлёт конфиг
// уже после регистрации потока, и между фрагментами может прийти downlink
// устройства, которое уже работает через другую группу.
func isTunnelDataFrame(b []byte) bool {
	if len(b) > 0 && b[0] == 0xFF {
		return true
	}
	return len(b) >= 20 && b[0]>>4 == 4 && b[0]&0x0f >= 5 &&
		int(b[2])<<8|int(b[3]) == len(b)
}

func readClientConfig(conn net.Conn, buffer []byte, frame string, retry func() error) (string, error) {
	const maxChunks = 41 // 32 KiB in chunks of 800 bytes
	var parts []string
	// Первая отправка и два повтора по maxChunks фрагментов плюс запас на
	// кадры данных: раньше 2*maxChunks не хватало уже на второй повтор.
	for attempts := 0; attempts < 5*maxChunks; attempts++ {
		fields := strings.SplitN(frame, "|", 4)
		if len(fields) != 4 || fields[0] != "WGCONF2" || len(fields[3]) == 0 || len(fields[3]) > 800 {
			return "", fmt.Errorf("некорректный фрагмент конфига")
		}
		index, indexErr := strconv.Atoi(fields[1])
		count, countErr := strconv.Atoi(fields[2])
		if indexErr != nil || countErr != nil || count < 2 || count > maxChunks || index < 0 || index >= count {
			return "", fmt.Errorf("неверный номер фрагмента конфига")
		}
		if parts == nil {
			parts = make([]string, count)
		}
		if len(parts) != count || parts[index] != "" && parts[index] != fields[3] {
			return "", fmt.Errorf("конфликт фрагментов конфига")
		}
		parts[index] = fields[3]
		if !slices.Contains(parts, "") {
			return strings.Join(parts, ""), nil
		}
		for {
			n, err := conn.Read(buffer)
			if err == nil && isTunnelDataFrame(buffer[:n]) {
				continue
			}
			if err == nil {
				frame = string(buffer[:n])
				break
			}
			if timeout, ok := err.(net.Error); retry == nil || !ok || !timeout.Timeout() {
				return "", fmt.Errorf("чтение фрагмента конфига: %w", err)
			}
			if err := retry(); err != nil {
				return "", err
			}
		}
	}
	return "", fmt.Errorf("слишком много фрагментов конфига")
}

// SendAuth отправляет команду авторизации, чтобы сервер мог связать соединение с устройством
func SendAuth(conn net.Conn, deviceID, password string) error {
	payload := fmt.Sprintf("AUTH:%s|%s|R1", deviceID, password)
	if _, err := conn.Write([]byte(payload)); err != nil {
		return fmt.Errorf("отправка AUTH: %w", err)
	}

	return nil
}

// RequestRawConfig запрашивает у сервера конфигурацию для raw-IP режима
// (без WireGuard) — сервер отвечает "RAWCONF:ip|dns|mtu" (см. server/raw.go
// handleConnRaw). ip пусто на первый вызов, если сервер ещё не назначил его.
func RequestRawConfig(conn net.Conn, deviceID, password string) (ip, dnsCSV string, mtu int, err error) {
	ip, dnsCSV, mtu, _, err = requestRawConfig(conn, deviceID, password, false)
	return
}

// rawConfigWaits — сколько ждать ответ на каждую отправку GETCONF_RAW.
// Отправок не больше шести: сервер прежних сборок отвечает на первую и ещё на
// пять повторов.
var rawConfigWaits = []time.Duration{400 * time.Millisecond, 500 * time.Millisecond, 700 * time.Millisecond,
	900 * time.Millisecond, time.Second, 3500 * time.Millisecond}

// rawConfigGiveUp — после какого молчания поток бросает свой relay, если
// остальные уже работают: сеть исправна, ответ приходит за доли секунды, и
// ждать дальше нечего. Раньше поток держался 9 с при четырёх отправках, и
// последние воркеры из сотни добирались по полминуты.
const rawConfigGiveUp = 3 * time.Second

// errRawConfigLost — сервер не ответил на GETCONF_RAW ни разу.
var errRawConfigLost = errors.New("чтение ответа RAWCONF")

// deviceInfo — название и отпечаток телефона (-device-info), base64 от JSON.
// Сервер показывает его владельцу и узнаёт телефон после переустановки.
var deviceInfo string

// nameDeviceInRequest — слать deviceInfo прямо в GETCONF_RAW. Только после отказа
// по лимиту: сервер прежних сборок на лишнее поле не присылает правила приложений.
var nameDeviceInRequest atomic.Bool

func setDeviceInfo(value string) {
	if data, err := base64.RawURLEncoding.DecodeString(value); err == nil && len(data) > 0 && len(value) <= 640 {
		deviceInfo = value
	}
}

func requestRawConfig(conn net.Conn, deviceID, password string, routing bool) (ip, dnsCSV string, mtu int, rule string, err error) {
	return requestRawConfigBeside(conn, deviceID, password, routing, func() bool { return false })
}

// requestRawConfigBeside — othersAlive сообщает, работают ли другие потоки.
func requestRawConfigBeside(conn net.Conn, deviceID, password string, routing bool, othersAlive func() bool) (ip, dnsCSV string, mtu int, rule string, err error) {
	// R1 — «клиент умеет нумерованную раздачу даунлинка» (кадры 0xF1 со сборкой
	// по номерам). Без этого флага сервер раздаёт каждый TCP/QUIC-поток одному
	// relay и переключает его каждые 128 КБ — для скачивания это перестановки и
	// обвал окна. Раньше флаг уходил только в AUTH, а в raw-режиме AUTH не
	// отправляется вовсе: конфиг идёт GETCONF_RAW. Из-за этого раздача с
	// номерами не включалась никогда.
	payload := fmt.Sprintf("GETCONF_RAW:%s|%s", deviceID, password)
	if routing {
		payload += "|app-routing2"
	}
	payload += "|R1"
	named := deviceInfo != "" && nameDeviceInRequest.Load()
	if named {
		payload += "|dev=" + deviceInfo
	}
	b := make([]byte, 4096)
	defer conn.SetReadDeadline(time.Time{})
	var n int
	started := time.Now()
	for _, wait := range rawConfigWaits {
		if _, err = conn.Write([]byte(payload)); err != nil {
			return "", "", 0, "", fmt.Errorf("отправка GETCONF_RAW: %w", err)
		}
		if err = conn.SetReadDeadline(time.Now().Add(wait)); err != nil {
			return "", "", 0, "", fmt.Errorf("установка дедлайна: %w", err)
		}
		for {
			n, err = conn.Read(b)
			if err != nil || !isTunnelDataFrame(b[:n]) {
				break
			}
		}
		if err == nil {
			break
		}
		if timeout, ok := err.(net.Error); !ok || !timeout.Timeout() {
			break
		}
		if time.Since(started) >= rawConfigGiveUp && othersAlive() {
			break
		}
	}
	if err != nil {
		return "", "", 0, "", fmt.Errorf("%w: %w", errRawConfigLost, err)
	}

	resp := string(b[:n])
	if routing && strings.HasPrefix(resp, "WGCONF2|") {
		if err := conn.SetReadDeadline(time.Now().Add(1500 * time.Millisecond)); err != nil {
			return "", "", 0, "", err
		}
		retries := 2
		resp, err = readClientConfig(conn, b, resp, func() error {
			if retries == 0 {
				return fmt.Errorf("неполный RAW-конфиг после двух повторов")
			}
			retries--
			if _, err := conn.Write([]byte("GETCONF_RAW_RETRY")); err != nil {
				return err
			}
			return conn.SetReadDeadline(time.Now().Add(1500 * time.Millisecond))
		})
		if err != nil {
			return "", "", 0, "", err
		}
	}
	if resp == "NOCONF" {
		return "", "", 0, "", nil
	}
	if strings.HasPrefix(resp, "DENIED:") {
		reason := strings.TrimPrefix(resp, "DENIED:")
		switch reason {
		case "worker_limit":
			return "", "", 0, "", errRawWorkerLimit
		case "wrong_password":
			return "", "", 0, "", fmt.Errorf("FATAL_AUTH: неверный пароль подключения")
		case "expired":
			return "", "", 0, "", fmt.Errorf("FATAL_AUTH: срок действия пароля истёк")
		case "device_mismatch":
			return "", "", 0, "", fmt.Errorf("FATAL_AUTH: пароль привязан к другому устройству")
		case "device_limit":
			// Лимит может занимать прежняя запись этого же телефона: приложение
			// переустановили, и его номер сменился. Повторяем, назвав телефон.
			if deviceInfo != "" && !named {
				nameDeviceInRequest.Store(true)
				return "", "", 0, "", errors.New("лимит устройств: уточняем, не этот ли телефон уже привязан")
			}
			return "", "", 0, "", fmt.Errorf("FATAL_AUTH: достигнут лимит устройств")
		default:
			return "", "", 0, "", fmt.Errorf("FATAL_AUTH: доступ запрещён (%s)", reason)
		}
	}
	if !strings.HasPrefix(resp, "RAWCONF:") {
		return "", "", 0, "", fmt.Errorf("неожиданный ответ RAWCONF: %q", resp)
	}

	parts := strings.Split(strings.TrimPrefix(resp, "RAWCONF:"), "|")
	if len(parts) != 3 && !(routing && len(parts) == 4) {
		return "", "", 0, "", fmt.Errorf("некорректный формат RAWCONF")
	}
	mtuVal, convErr := strconv.Atoi(strings.TrimSpace(parts[2]))
	if convErr != nil {
		return "", "", 0, "", fmt.Errorf("некорректный MTU в RAWCONF: %q", parts[2])
	}
	if len(parts) == 4 {
		rule = parts[3]
	}
	return strings.TrimSpace(parts[0]), strings.TrimSpace(parts[1]), mtuVal, rule, nil
}
