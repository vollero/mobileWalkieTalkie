package main

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

func register(t *testing.T, s *relay, code string) *member {
	t.Helper()
	path := "/rooms"
	if code != "" {
		path = "/join"
	}
	req := httptest.NewRequest("POST", path, strings.NewReader(`{"code":"`+code+`"}`))
	w := httptest.NewRecorder()
	s.handler().ServeHTTP(w, req)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	var ticket struct{ Token string }
	if err := json.Unmarshal(w.Body.Bytes(), &ticket); err != nil {
		t.Fatal(err)
	}
	return s.tokens[ticket.Token]
}
func attach(m *member) { m.peer = &peer{out: make(chan packet, 48), done: make(chan struct{})} }
func TestConcurrentClaimsAndFreshFrames(t *testing.T) {
	s := newRelay()
	a := register(t, s, "")
	b := register(t, s, a.room.code)
	c := register(t, s, a.room.code)
	for _, m := range []*member{a, b, c} {
		attach(m)
	}
	now := time.Now()
	var wg sync.WaitGroup
	for _, m := range []*member{a, b} {
		wg.Add(1)
		go func(m *member) {
			defer wg.Done()
			s.Lock()
			defer s.Unlock()
			s.receive(m, websocket.TextMessage, []byte("claim"), now)
		}(m)
	}
	wg.Wait()
	winner := a.room.owner
	loser := b
	if winner == b {
		loser = a
	}
	grants, busies := 0, 0
	for _, m := range []*member{a, b, c} {
		for len(m.peer.out) > 0 {
			p := <-m.peer.out
			switch string(p.data) {
			case `{"type":"grant"}`:
				grants++
				if m != winner {
					t.Fatal("wrong winner")
				}
			case `{"type":"busy"}`:
				busies++
				if m != loser {
					t.Fatal("wrong denial")
				}
			}
		}
	}
	if grants != 1 || busies != 1 {
		t.Fatal(grants, busies)
	}
	frame := make([]byte, frameBytes)
	binary.BigEndian.PutUint64(frame, uint64(now.UnixMilli()))
	s.receive(loser, websocket.BinaryMessage, frame, now)
	s.receive(winner, websocket.BinaryMessage, frame, now.Add(2*time.Second))
	if len(c.peer.out) != 0 {
		t.Fatal("unauthorized or stale audio delivered")
	}
	s.receive(winner, websocket.BinaryMessage, frame, now)
	if len(c.peer.out) != 1 || !bytes.Equal((<-c.peer.out).data, frame) || len(winner.peer.out) != 0 {
		t.Fatal("incorrect audio fanout")
	}
	s.receive(winner, websocket.TextMessage, []byte("release"), now)
	s.receive(loser, websocket.TextMessage, []byte("claim"), now)
	if a.room.owner != loser {
		t.Fatal("did not free channel")
	}
	a.room.lastFrame = now.Add(30 * time.Second) // Continuous speech still hits the hard limit.
	s.sweep(now.Add(30 * time.Second))
	if a.room.owner != nil {
		t.Fatal("did not enforce time cap")
	}
}
func TestCapacityExpiryAndHostEnd(t *testing.T) {
	s := newRelay()
	host := register(t, s, "")
	for i := 1; i < 10; i++ {
		register(t, s, host.room.code)
	}
	req := httptest.NewRequest("POST", "/join", strings.NewReader(`{"code":"`+host.room.code+`"}`))
	w := httptest.NewRecorder()
	s.handler().ServeHTTP(w, req)
	if w.Code != 409 {
		t.Fatal(w.Code)
	}
	req = httptest.NewRequest("DELETE", "/member", nil)
	req.Header.Set("Authorization", "Bearer "+host.token)
	s.handler().ServeHTTP(httptest.NewRecorder(), req)
	if len(s.tokens)+len(s.rooms) != 0 {
		t.Fatal("ended outing retained")
	}
	h := register(t, s, "")
	s.sweep(h.room.expires)
	if len(s.tokens) != 0 {
		t.Fatal("expired credentials retained")
	}
}
func TestRateLimitAndAnonymousSocket(t *testing.T) {
	s := newRelay()
	w := httptest.NewRecorder()
	s.handler().ServeHTTP(w, httptest.NewRequest("GET", "/stream", nil))
	if w.Code != 401 {
		t.Fatal(w.Code)
	}
	for i := 0; i <= 40; i++ {
		w = httptest.NewRecorder()
		s.handler().ServeHTTP(w, httptest.NewRequest("POST", "/join", strings.NewReader(`{"code":"unknown"}`)))
	}
	if w.Code != 429 {
		t.Fatal(w.Code)
	}
}
