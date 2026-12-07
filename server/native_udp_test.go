package main

import (
	"context"
	"net"
	"testing"
	"time"

	"github.com/pion/dtls/v3"
	"github.com/pion/dtls/v3/pkg/crypto/selfsign"
)

func TestNativeUDPDispatchesWrapAndDTLS(t *testing.T) {
	cert, err := selfsign.GenerateSelfSigned()
	if err != nil {
		t.Fatal(err)
	}
	for _, mode := range []string{"wrap", "dtls"} {
		t.Run(mode, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			server, err := net.ListenPacket("udp4", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			defer server.Close()
			client, err := net.ListenPacket("udp4", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			defer client.Close()
			addr := server.LocalAddr()
			go nativeConnection(ctx, server, client.LocalAddr(), cert, nil)
			var reply [16]byte
			if mode == "wrap" {
				client.SetDeadline(time.Now().Add(4 * time.Second))
				if _, err := client.WriteTo([]byte("PING"), addr); err != nil {
					t.Fatal(err)
				}
				n, _, err := client.ReadFrom(reply[:])
				if err != nil || string(reply[:n]) != "PONG" {
					t.Fatalf("WRAP ping failed: %v", err)
				}
				return
			}
			dtlsClient, err := dtls.Client(client, addr, &dtls.Config{
				InsecureSkipVerify: true, ExtendedMasterSecret: dtls.RequireExtendedMasterSecret,
				CipherSuites: []dtls.CipherSuiteID{dtls.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256},
			})
			if err != nil {
				t.Fatal(err)
			}
			defer dtlsClient.Close()
			if err := dtlsClient.HandshakeContext(ctx); err != nil {
				t.Fatal(err)
			}
			dtlsClient.SetDeadline(time.Now().Add(time.Second))
			if _, err := dtlsClient.Write([]byte("PING")); err != nil {
				t.Fatal(err)
			}
			n, err := dtlsClient.Read(reply[:])
			if err != nil || string(reply[:n]) != "PONG" {
				t.Fatalf("DTLS ping failed: %v", err)
			}
		})
	}
}
