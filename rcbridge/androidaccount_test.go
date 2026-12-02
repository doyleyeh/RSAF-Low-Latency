// SPDX-License-Identifier: GPL-3.0-only
package rcbridge

import (
	"io"
	"net/http"
	"strings"
	"testing"
)

type fakeAccountTokens struct{ requested, invalidated int }

func (f *fakeAccountTokens) Token(string) (string, error) { f.requested++; return "fixture-token", nil }
func (f *fakeAccountTokens) Invalidate(string)            { f.invalidated++ }

type recordingTransport struct {
	auth       string
	status     int
	calls      int
	nextStatus int
}

func (r *recordingTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	r.auth = req.Header.Get("Authorization")
	r.calls++
	status := r.status
	if r.nextStatus != 0 {
		r.status, r.nextStatus = r.nextStatus, 0
	}
	return &http.Response{StatusCode: status, Body: io.NopCloser(strings.NewReader(""))}, nil
}
func TestAndroidAccountTransport(t *testing.T) {
	source, base := &fakeAccountTokens{}, &recordingTransport{status: 200}
	s := &accountTransport{base: base, source: source}
	request := func(url string) error {
		req, e := http.NewRequest(http.MethodGet, url, nil)
		if e != nil {
			t.Fatal(e)
		}
		response, e := s.RoundTrip(req)
		if response != nil {
			response.Body.Close()
		}
		if req.Header.Get("Authorization") != "" {
			t.Fatal("modified caller request")
		}
		return e
	}
	if e := request("https://www.googleapis.com/drive/v3/files"); e != nil || base.auth != "Bearer fixture-token" {
		t.Fatal("Drive authorization failed")
	}
	if e := request("https://files.example.test/object"); e != nil || base.auth != "" {
		t.Fatal("credentials crossed the origin boundary")
	}
	if e := request("http://www.googleapis.com/drive"); e == nil {
		t.Fatal("accepted plaintext Drive URL")
	}
	base.status, base.nextStatus = 401, 200
	before := base.calls
	get, _ := http.NewRequest(http.MethodGet, "https://www.googleapis.com/drive", nil)
	res, err := s.RoundTrip(get)
	if err != nil || res.StatusCode != 200 || base.calls != before+2 || source.requested != 2 || source.invalidated != 1 {
		t.Fatal("read did not recover after one token refresh")
	}
	res.Body.Close()
	base.status = 401
	before = base.calls
	res, err = s.RoundTrip(get)
	if err != nil || res.StatusCode != 401 || base.calls != before+2 {
		t.Fatal("repeated rejection must return the final response")
	}
	res.Body.Close()
	post, _ := http.NewRequest(http.MethodPost, "https://www.googleapis.com/upload", strings.NewReader("fixture"))
	before = base.calls
	res, err = s.RoundTrip(post)
	if err != nil || res.StatusCode != 401 || base.calls != before+1 {
		t.Fatal("upload request replayed")
	}
	res.Body.Close()
}
