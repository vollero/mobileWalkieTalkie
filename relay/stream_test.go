package main

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"net"
	"net/http"
	"sync"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

// Connect real WebSocket clients to the HTTP server without requiring a network interface.
type memoryListener struct {
	incoming chan net.Conn
	done     chan struct{}
	once     sync.Once
}

func (l *memoryListener) Addr() net.Addr { return &net.TCPAddr{} }
func (l *memoryListener) Close() error   { l.once.Do(func() { close(l.done) }); return nil }
func (l *memoryListener) Accept() (net.Conn, error) {
	select {
	case c := <-l.incoming:
		return c, nil
	case <-l.done:
		return nil, net.ErrClosed
	}
}
func TestLiveSocketReconnectAndHostShutdown(t *testing.T) {
	s := newRelay()
	a := register(t, s, "")
	b := register(t, s, a.room.code)
	l := &memoryListener{incoming: make(chan net.Conn), done: make(chan struct{})}
	server := &http.Server{Handler: s.handler()}
	go server.Serve(l)
	defer server.Close()
	dialer := websocket.Dialer{NetDialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
		client, server := net.Pipe()
		l.incoming <- server
		return client, nil
	}}
	connect := func(m *member) *websocket.Conn {
		h := http.Header{}
		h.Set("Authorization", "Bearer "+m.token)
		c, _, err := dialer.Dial("ws://relay/stream", h)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { c.Close() })
		return c
	}
	await := func(c *websocket.Conn, event string) {
		t.Helper()
		c.SetReadDeadline(time.Now().Add(2 * time.Second))
		for {
			kind, b, err := c.ReadMessage()
			if err != nil {
				t.Fatal(err)
			}
			var msg struct{ Type string }
			if kind == websocket.TextMessage && json.Unmarshal(b, &msg) == nil && msg.Type == event {
				return
			}
		}
	}
	first, second := connect(a), connect(b)
	await(second, "status")
	if err := first.WriteMessage(websocket.TextMessage, []byte("claim")); err != nil {
		t.Fatal(err)
	}
	await(first, "grant")
	frame := make([]byte, frameBytes)
	binary.BigEndian.PutUint64(frame, uint64(time.Now().UnixMilli()))
	if err := first.WriteMessage(websocket.BinaryMessage, frame); err != nil {
		t.Fatal(err)
	}
	second.SetReadDeadline(time.Now().Add(2 * time.Second))
	for {
		kind, _, err := second.ReadMessage()
		if err != nil {
			t.Fatal(err)
		}
		if kind == websocket.BinaryMessage {
			break
		}
	}
	first.Close()
	// The listener must observe the floor release before making the next claim.
	for {
		var state struct{ Type, Speaker string }
		if err := second.ReadJSON(&state); err != nil {
			t.Fatal(err)
		}
		if state.Type == "status" && state.Speaker == "" {
			break
		}
	}
	if err := second.WriteMessage(websocket.TextMessage, []byte("claim")); err != nil {
		t.Fatal(err)
	}
	await(second, "grant")
	reconnect := connect(a)
	k, _, err := reconnect.ReadMessage()
	if err != nil || k != websocket.TextMessage {
		t.Fatal("expected current state", err)
	}
	req, _ := http.NewRequest("DELETE", "/member", nil)
	req.Header.Set("Authorization", "Bearer "+a.token)
	client := http.Client{Transport: &http.Transport{DialContext: dialer.NetDialContext}}
	req.URL.Scheme = "http"
	req.URL.Host = "relay"
	resp, err := client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	client.CloseIdleConnections()
	for {
		_, _, err := reconnect.ReadMessage()
		if err != nil {
			break
		}
	}
	s.Lock()
	defer s.Unlock()
	if len(s.tokens) != 0 {
		t.Fatal("host shutdown retained tokens")
	}
}
