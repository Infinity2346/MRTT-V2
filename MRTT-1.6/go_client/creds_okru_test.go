package main

import (
	"context"
	"net/url"
	"strings"
	"testing"
	"time"
)

func fakeOKPost(t *testing.T, join map[string]interface{}) (teamsPost, *[]url.Values) {
	var calls []url.Values
	return func(ctx context.Context, u, ct, body string, h map[string]string) (map[string]interface{}, string, error) {
		v, _ := url.ParseQuery(body)
		calls = append(calls, v)
		switch v.Get("method") {
		case "auth.anonymLogin":
			return map[string]interface{}{"session_key": "SK"}, "", nil
		case "vchat.joinConversationByLink":
			if v.Get("session_key") != "SK" || v.Get("joinLink") != "AbCd1234" {
				t.Errorf("bad join params: %v", v)
			}
			return join, "", nil
		}
		t.Errorf("unexpected method %q", v.Get("method"))
		return nil, "", nil
	}, &calls
}

func TestMintOKCredentials(t *testing.T) {
	post, calls := fakeOKPost(t, map[string]interface{}{"turn_server": map[string]interface{}{
		"username": "1999999999:u", "credential": "pw",
		"urls": []interface{}{"turn:7.7.7.7:3478?transport=udp", "stun:7.7.7.7:3478"},
	}})
	creds, err := mintOKCredentials(context.Background(), post, "AbCd1234", time.Now)
	if err != nil || creds.Password != "pw" || len(creds.ServerAddrs) != 1 || creds.ServerAddrs[0] != "7.7.7.7:3478" {
		t.Fatalf("%+v %v", creds, err)
	}
	if len(*calls) != 2 || (*calls)[0].Get("application_key") == "" {
		t.Fatal("calls", *calls)
	}
}

func TestMintOKCredentialsPermanentError(t *testing.T) {
	post, _ := fakeOKPost(t, map[string]interface{}{"error_code": float64(9005), "error_msg": "Call requires auth"})
	_, err := mintOKCredentials(context.Background(), post, "AbCd1234", time.Now)
	if !isCallLinkError(err) || strings.Contains(err.Error(), "SK") {
		t.Fatalf("want link error, got %v", err)
	}
}

func TestFetchOKCredentialsRetriesTransient(t *testing.T) {
	oldPost, oldThrottle, oldDelay := okNewPost, okThrottle, okRetryDelay
	defer func() { okNewPost, okThrottle, okRetryDelay = oldPost, oldThrottle, oldDelay }()
	okThrottle, okRetryDelay = newCallThrottle(0), time.Millisecond
	n := 0
	factories := 0
	okNewPost = func() (teamsPost, error) {
		factories++
		return func(ctx context.Context, u, ct, body string, h map[string]string) (map[string]interface{}, string, error) {
			v, _ := url.ParseQuery(body)
			if v.Get("method") == "auth.anonymLogin" {
				n++
				if n == 1 {
					return map[string]interface{}{"error_code": float64(1114), "error_msg": "temporary"}, "", nil
				}
				return map[string]interface{}{"session_key": "SK"}, "", nil
			}
			return map[string]interface{}{"turn_server": map[string]interface{}{
				"username": "u", "credential": "p", "urls": []interface{}{"turn:8.8.8.8:3478"}}}, "", nil
		}, nil
	}
	creds, err := fetchOKCredentials(context.Background(), "ok:AbCd1234", 0)
	if err != nil || creds.Username != "u" || n != 2 || factories != 1 {
		t.Fatalf("%+v %v login_attempts=%d client_factories=%d", creds, err, n, factories)
	}
}
