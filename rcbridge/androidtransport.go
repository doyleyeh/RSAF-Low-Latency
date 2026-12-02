// SPDX-License-Identifier: GPL-3.0-only

package rcbridge

import (
	"errors"
	"net/http"
	"sync"
	"time"
)

// RbAndroidAccountTokens is implemented by Android's AccountManager adapter.
type RbAndroidAccountTokens interface {
	Token(account string) (string, error)
	Invalidate(token string)
}

var androidTokens struct {
	sync.RWMutex
	source RbAndroidAccountTokens
}

type accountTransport struct {
	base       http.RoundTripper
	source     RbAndroidAccountTokens
	account    string
	mu         sync.Mutex
	token      string
	validUntil time.Time
}

func newAndroidAccountClient(account string, base *http.Client) (*http.Client, error) {
	androidTokens.RLock()
	source := androidTokens.source
	androidTokens.RUnlock()
	if source == nil {
		return nil, errors.New("Android account authorization unavailable")
	}
	client := *base
	transport := client.Transport
	if transport == nil {
		transport = http.DefaultTransport
	}
	client.Transport = &accountTransport{base: transport, account: account, source: source}
	return &client, nil
}

func (t *accountTransport) accessToken() (string, error) {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.token != "" && time.Now().Before(t.validUntil) {
		return t.token, nil
	}
	token, err := t.source.Token(t.account)
	if err != nil || token == "" {
		return "", errors.New("Google account requires authorization in RSAF settings")
	}
	t.token, t.validUntil = token, time.Now().Add(45*time.Minute)
	return token, nil
}

func (t *accountTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	// Signed content redirects can go to other hosts. Only Drive API origins get the account token.
	switch req.URL.Host {
	case "www.googleapis.com", "content.googleapis.com", "drive.googleapis.com", "sheets.googleapis.com":
	default:
		return t.base.RoundTrip(req)
	}
	if req.URL.Scheme != "https" {
		return nil, errors.New("Drive requires HTTPS")
	}
	// Retry a bodyless read once after a rejected credential. The VFS owns
	// mutation retries and checks the remote outcome before resending data.
	retryable := (req.Method == http.MethodGet || req.Method == http.MethodHead) && (req.Body == nil || req.Body == http.NoBody)
	for attempt := 0; ; attempt++ {
		token, err := t.accessToken()
		if err != nil {
			return nil, err
		}
		r := req.Clone(req.Context())
		r.Header.Set("Authorization", "Bearer "+token)
		res, err := t.base.RoundTrip(r)
		if err != nil || res.StatusCode != http.StatusUnauthorized {
			return res, err
		}
		t.mu.Lock()
		if t.token == token {
			t.source.Invalidate(token)
			t.token = ""
		}
		t.mu.Unlock()
		if !retryable || attempt > 0 {
			return res, nil
		}
		res.Body.Close()
	}
}
