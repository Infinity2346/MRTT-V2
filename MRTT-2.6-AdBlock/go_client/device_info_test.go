package main

import (
	"net"
	"strings"
	"testing"
)

// Отказ по лимиту: клиент один раз повторяет запрос, назвав телефон.
func TestDeviceLimitIsRetriedWithDeviceInfo(t *testing.T) {
	setDeviceInfo("eyJuIjoiT25lUGx1cyAxM1IifQ")
	t.Cleanup(func() { deviceInfo = ""; nameDeviceInRequest.Store(false) })
	if deviceInfo == "" {
		t.Fatal("valid device info was rejected")
	}
	ask := func(reply string) (string, error) {
		client, server := net.Pipe()
		defer client.Close()
		seen := make(chan string, 1)
		go func() {
			b := make([]byte, 2048)
			n, _ := server.Read(b)
			seen <- string(b[:n])
			server.Write([]byte(reply))
			server.Close()
		}()
		_, _, _, _, err := requestRawConfig(client, "id", "pass", true)
		return <-seen, err
	}
	request, err := ask("DENIED:device_limit")
	if request != "GETCONF_RAW:id|pass|app-routing2|R1" || err == nil || strings.Contains(err.Error(), "FATAL_AUTH") {
		t.Fatalf("first request %q: %v", request, err)
	}
	request, err = ask("DENIED:device_limit")
	if !strings.HasPrefix(request, "GETCONF_RAW:id|pass|app-routing2|R1|dev=") || err == nil || !strings.Contains(err.Error(), "FATAL_AUTH") {
		t.Fatalf("second request %q: %v", request, err)
	}
	if _, err = ask("RAWCONF:10.77.0.2|1.1.1.1|1280"); err != nil {
		t.Fatal(err)
	}
}
