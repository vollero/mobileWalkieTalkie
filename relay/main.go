package main

import (
	"crypto/rand"
	"encoding/base32"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"
)

const frameBytes = 648 // Unix milliseconds (big endian), then 320 little-endian PCM samples.
const roomTTL = 6 * time.Hour

type packet struct {
	kind    int
	data    []byte
	expires time.Time
}
type peer struct {
	conn *websocket.Conn
	out  chan packet
	done chan struct{}
}
type room struct {
	code             string
	expires          time.Time
	members          map[string]*member
	host, owner      *member
	since, lastFrame time.Time
	nextID           int
}
type member struct {
	room        *room
	name, token string
	peer        *peer
	offline     time.Time
}
type counter struct {
	start time.Time
	n     int
}
type relay struct {
	sync.Mutex
	rooms    map[string]*room
	tokens   map[string]*member
	attempts map[string]counter
}

func newRelay() *relay {
	return &relay{rooms: map[string]*room{}, tokens: map[string]*member{}, attempts: map[string]counter{}}
}
func secret(n int) string {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	return base32.StdEncoding.WithPadding(base32.NoPadding).EncodeToString(b)
}
func (s *relay) register(w http.ResponseWriter, req *http.Request) {
	var body struct{ Code string }
	if json.NewDecoder(http.MaxBytesReader(w, req.Body, 512)).Decode(&body) != nil {
		http.Error(w, "Invalid request", 400)
		return
	}
	ip, _, _ := net.SplitHostPort(req.RemoteAddr)
	s.Lock()
	defer s.Unlock()
	now := time.Now()
	count := s.attempts[ip]
	if now.Sub(count.start) >= time.Minute {
		count = counter{start: now}
	}
	count.n++
	s.attempts[ip] = count
	if count.n > 40 {
		http.Error(w, "Try again in a minute", 429)
		return
	}
	r := s.rooms[strings.ToUpper(strings.TrimSpace(body.Code))]
	create := req.URL.Path == "/rooms"
	if create {
		code := secret(5)
		for s.rooms[code] != nil {
			code = secret(5)
		}
		r = &room{code: code, expires: now.Add(roomTTL), members: map[string]*member{}}
		s.rooms[code] = r
	} else if r == nil || !now.Before(r.expires) {
		http.Error(w, "Invalid or expired code", 404)
		return
	}
	if len(r.members) >= 10 {
		http.Error(w, "Outing is full", 409)
		return
	}
	r.nextID++
	m := &member{room: r, name: fmt.Sprintf("Rider %d", r.nextID), token: secret(24), offline: now}
	if create {
		r.host = m
	}
	s.tokens[m.token] = m
	r.members[m.token] = m
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Content-Type", "application/json")
	json.NewEncoder(w).Encode(map[string]any{"code": r.code, "token": m.token, "name": m.name, "host": create})
}
func bearer(req *http.Request) string {
	token, ok := strings.CutPrefix(req.Header.Get("Authorization"), "Bearer ")
	if !ok {
		return ""
	}
	return token
}
func detach(m *member) {
	if p := m.peer; p != nil {
		close(p.done)
		p.conn.Close()
		m.peer = nil
	}
	m.offline = time.Now()
	if m.room.owner == m {
		m.room.owner = nil
	}
}
func (s *relay) remove(r *room) {
	for _, m := range r.members {
		detach(m)
		delete(s.tokens, m.token)
	}
	delete(s.rooms, r.code)
}
func (s *relay) leave(w http.ResponseWriter, req *http.Request) {
	s.Lock()
	defer s.Unlock()
	m := s.tokens[bearer(req)]
	if m == nil {
		w.WriteHeader(204)
		return
	}
	if m == m.room.host {
		s.remove(m.room)
	} else {
		detach(m)
		delete(m.room.members, m.token)
		delete(s.tokens, m.token)
		status(m.room)
	}
	w.WriteHeader(204)
}
func send(m *member, msg packet) {
	if m.peer == nil {
		return
	}
	select {
	case m.peer.out <- msg:
	default:
		detach(m)
	}
}
func control(m *member, msg string) { send(m, packet{kind: websocket.TextMessage, data: []byte(msg)}) }
func status(r *room) {
	speaker := ""
	online := 0
	if r.owner != nil {
		speaker = r.owner.name
	}
	for _, m := range r.members {
		if m.peer != nil {
			online++
		}
	}
	b, _ := json.Marshal(map[string]any{"type": "status", "speaker": speaker, "online": online})
	for _, m := range r.members {
		control(m, string(b))
	}
}

var upgrade = websocket.Upgrader{HandshakeTimeout: 5 * time.Second}

func (s *relay) stream(w http.ResponseWriter, req *http.Request) {
	token := bearer(req)
	s.Lock()
	m := s.tokens[token]
	s.Unlock()
	if m == nil {
		http.Error(w, "Outing ended", 401)
		return
	}
	conn, err := upgrade.Upgrade(w, req, nil)
	if err != nil {
		return
	}
	p := &peer{conn: conn, out: make(chan packet, 48), done: make(chan struct{})}
	s.Lock()
	if s.tokens[token] != m {
		s.Unlock()
		conn.Close()
		return
	}
	detach(m)
	m.peer = p
	status(m.room)
	s.Unlock()
	defer func() {
		s.Lock()
		defer s.Unlock()
		if m.peer == p {
			detach(m)
			status(m.room)
		}
	}()
	go p.write()
	conn.SetReadLimit(frameBytes)
	conn.SetReadDeadline(time.Now().Add(15 * time.Second))
	conn.SetPongHandler(func(string) error { return conn.SetReadDeadline(time.Now().Add(15 * time.Second)) })
	for {
		kind, b, err := conn.ReadMessage()
		if err != nil {
			return
		}
		s.Lock()
		if m.peer != p {
			s.Unlock()
			return
		}
		s.receive(m, kind, b, time.Now())
		s.Unlock()
	}
}
func (p *peer) write() {
	defer p.conn.Close()
	tick := time.NewTicker(5 * time.Second)
	defer tick.Stop()
	for {
		var msg packet
		select {
		case <-p.done:
			return
		case <-tick.C:
			msg.kind = websocket.PingMessage
		case msg = <-p.out:
			if !msg.expires.IsZero() && time.Now().After(msg.expires) {
				continue
			}
		}
		p.conn.SetWriteDeadline(time.Now().Add(time.Second))
		if p.conn.WriteMessage(msg.kind, msg.data) != nil {
			return
		}
	}
}
func (s *relay) receive(m *member, kind int, b []byte, now time.Time) {
	r := m.room
	if kind == websocket.TextMessage {
		switch string(b) {
		case "claim":
			if r.owner != nil {
				control(m, `{"type":"busy"}`)
				return
			}
			r.owner = m
			r.since = now
			r.lastFrame = now
			control(m, `{"type":"grant"}`)
			status(r)
		case "release":
			if r.owner == m {
				r.owner = nil
				status(r)
			}
		}
		return
	}
	if kind != websocket.BinaryMessage || r.owner != m || len(b) != frameBytes {
		return
	}
	stamp := time.UnixMilli(int64(binary.BigEndian.Uint64(b)))
	if now.Sub(stamp) > time.Second || stamp.Sub(now) > 500*time.Millisecond {
		return
	}
	r.lastFrame = now
	for _, listener := range r.members {
		if listener != m {
			send(listener, packet{kind: kind, data: b, expires: stamp.Add(time.Second)})
		}
	}
}
func (s *relay) sweep(now time.Time) {
	s.Lock()
	defer s.Unlock()
	for ip, count := range s.attempts {
		if now.Sub(count.start) >= time.Minute {
			delete(s.attempts, ip)
		}
	}
	for _, r := range s.rooms {
		if !now.Before(r.expires) || (r.host.peer == nil && now.Sub(r.host.offline) > 15*time.Minute) {
			s.remove(r)
			continue
		}
		for token, m := range r.members {
			if m.peer == nil && now.Sub(m.offline) > 15*time.Minute {
				delete(r.members, token)
				delete(s.tokens, token)
			}
		}
		if r.owner != nil && (now.Sub(r.since) >= 30*time.Second || now.Sub(r.lastFrame) > time.Second) {
			owner := r.owner
			r.owner = nil
			control(owner, `{"type":"revoked"}`)
			status(r)
		}
	}
}
func (s *relay) handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /rooms", s.register)
	mux.HandleFunc("POST /join", s.register)
	mux.HandleFunc("DELETE /member", s.leave)
	mux.HandleFunc("GET /stream", s.stream)
	return mux
}
func main() {
	s := newRelay()
	go func() {
		for now := range time.Tick(100 * time.Millisecond) {
			s.sweep(now)
		}
	}()
	server := http.Server{Addr: ":8080", Handler: s.handler(), ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 10 * time.Second, IdleTimeout: 30 * time.Second}
	if err := server.ListenAndServe(); err != nil {
		panic(err)
	}
}
