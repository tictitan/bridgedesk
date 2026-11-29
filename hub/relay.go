package main

// Cloudflare relay ("Aria relay"): reach this hub from anywhere with no fixed IP, port forwarding
// or VPN. The hub keeps one outbound WebSocket to a relay Worker (see /relay). When a phone or
// another hub connects through the relay, the Worker asks us to open a matching data WebSocket and
// pipes bytes between the two. Those bytes are our normal pinned-TLS session — the TLS listener
// runs on top of the relayed stream — so the relay only sees ciphertext, and the access key,
// certificate pinning and optional Google gate all still apply.
//
// Relayed connections get a non-loopback RemoteAddr ("cf-relay:0"), so they are never mistaken for
// the owner's own PC (loopback skips the Google gate and MCP key check).

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"
)

const relayIDLen = 12 // bytes → 24 hex chars

// ensureRelayIdentity creates this hub's relay id, owner secret and join token on first use.
func (c *Config) ensureRelayIdentity() bool {
	changed := false
	if c.RelayID == "" {
		c.RelayID, changed = randHex(relayIDLen), true
	}
	if c.RelaySecret == "" {
		c.RelaySecret, changed = randHex(24), true
	}
	if c.RelayJoin == "" {
		c.RelayJoin, changed = randHex(16), true
	}
	return changed
}

// normRelayURL accepts "aria-relay.x.workers.dev", "https://…" or "wss://…" and returns "wss://host"
// (or "ws://127.0.0.1:port" for a local test relay).
func normRelayURL(u string) string {
	u = strings.TrimSpace(strings.TrimRight(u, "/"))
	if u == "" {
		return ""
	}
	plain := strings.HasPrefix(u, "http://") || strings.HasPrefix(u, "ws://")
	for _, p := range []string{"https://", "http://", "wss://", "ws://"} {
		u = strings.TrimPrefix(u, p)
	}
	if i := strings.IndexAny(u, "/?#"); i >= 0 {
		u = u[:i]
	}
	// Plain ws:// only for a relay on this machine (wrangler dev / tests); anything else is wss.
	if plain {
		if h, _, err := net.SplitHostPort(u); err == nil && (h == "127.0.0.1" || h == "localhost") {
			return "ws://" + u
		}
	}
	return "wss://" + u
}

// ---------- net.Conn over a WebSocket (binary frames) ----------

type relayAddr struct{}

func (relayAddr) Network() string { return "relay" }
func (relayAddr) String() string  { return "cf-relay:0" }

// wsConn adapts a WebSocket carrying binary frames to a byte stream. Small writes are coalesced for
// a couple of milliseconds so a burst of TLS records becomes one frame (fewer relay messages).
//
// Read deadlines are handled here, not passed to gorilla: a gorilla read error is permanent, but
// net.Conn users rely on a deadline timeout being recoverable. net/http in particular interrupts
// its background read with a deadline in the past whenever a handler hijacks the connection (every
// WebSocket upgrade), and the stream must survive that.
type wsConn struct {
	ws *websocket.Conn

	in   chan []byte   // whole binary messages from the pump
	done chan struct{} // closed by Close
	rerr error         // why the pump stopped; read after in is closed
	pend []byte        // rest of the message being read

	dmu  sync.Mutex
	rdl  time.Time
	rdlC chan struct{} // closed (and replaced) when the read deadline changes

	wmu    sync.Mutex
	wbuf   []byte
	timer  *time.Timer
	werr   error
	closed bool
	cOnce  sync.Once
}

const (
	coalesceDelay = 3 * time.Millisecond
	coalesceMax   = 256 * 1024
)

func newWSConn(ws *websocket.Conn) *wsConn {
	ws.SetReadLimit(8 << 20)
	c := &wsConn{ws: ws, in: make(chan []byte, 8), done: make(chan struct{}), rdlC: make(chan struct{})}
	go c.pump()
	return c
}

func (c *wsConn) pump() {
	defer close(c.in)
	for {
		mt, r, err := c.ws.NextReader()
		if err != nil {
			if websocket.IsCloseError(err, websocket.CloseNormalClosure, websocket.CloseGoingAway, websocket.CloseNoStatusReceived) {
				err = io.EOF
			}
			c.rerr = err
			return
		}
		if mt != websocket.BinaryMessage {
			continue
		}
		b, err := io.ReadAll(r)
		if err != nil {
			c.rerr = err
			return
		}
		if len(b) == 0 {
			continue
		}
		select {
		case c.in <- b:
		case <-c.done:
			c.rerr = net.ErrClosed
			return
		}
	}
}

func (c *wsConn) Read(p []byte) (int, error) {
	for {
		if len(c.pend) > 0 {
			n := copy(p, c.pend)
			c.pend = c.pend[n:]
			return n, nil
		}
		c.dmu.Lock()
		dl, changed := c.rdl, c.rdlC
		c.dmu.Unlock()
		var expire <-chan time.Time
		var t *time.Timer
		if !dl.IsZero() {
			d := time.Until(dl)
			if d <= 0 {
				return 0, os.ErrDeadlineExceeded
			}
			t = time.NewTimer(d)
			expire = t.C
		}
		select {
		case b, ok := <-c.in:
			if t != nil {
				t.Stop()
			}
			if !ok {
				if c.rerr == nil {
					return 0, io.EOF
				}
				return 0, c.rerr
			}
			c.pend = b
		case <-expire:
			return 0, os.ErrDeadlineExceeded
		case <-changed:
			if t != nil {
				t.Stop()
			}
		case <-c.done:
			if t != nil {
				t.Stop()
			}
			return 0, net.ErrClosed
		}
	}
}

func (c *wsConn) Write(p []byte) (int, error) {
	c.wmu.Lock()
	defer c.wmu.Unlock()
	if c.werr != nil {
		return 0, c.werr
	}
	if c.closed {
		return 0, net.ErrClosed
	}
	c.wbuf = append(c.wbuf, p...)
	if len(c.wbuf) >= coalesceMax {
		return len(p), c.flushLocked()
	}
	if c.timer == nil {
		c.timer = time.AfterFunc(coalesceDelay, func() {
			c.wmu.Lock()
			c.timer = nil
			c.flushLocked()
			c.wmu.Unlock()
		})
	}
	return len(p), nil
}

func (c *wsConn) flushLocked() error {
	if len(c.wbuf) == 0 || c.werr != nil {
		return c.werr
	}
	c.ws.SetWriteDeadline(time.Now().Add(30 * time.Second))
	err := c.ws.WriteMessage(websocket.BinaryMessage, c.wbuf)
	c.wbuf = c.wbuf[:0]
	if err != nil {
		c.werr = err
	}
	return err
}

func (c *wsConn) Close() error {
	c.wmu.Lock()
	if c.timer != nil {
		c.timer.Stop()
		c.timer = nil
	}
	c.flushLocked()
	already := c.closed
	c.closed = true
	if !already {
		c.ws.SetWriteDeadline(time.Now().Add(2 * time.Second))
		c.ws.WriteMessage(websocket.CloseMessage, websocket.FormatCloseMessage(websocket.CloseNormalClosure, ""))
	}
	c.wmu.Unlock()
	c.cOnce.Do(func() { close(c.done) })
	return c.ws.Close()
}

func (c *wsConn) LocalAddr() net.Addr  { return relayAddr{} }
func (c *wsConn) RemoteAddr() net.Addr { return relayAddr{} }
func (c *wsConn) SetDeadline(t time.Time) error { return c.SetReadDeadline(t) }
func (c *wsConn) SetReadDeadline(t time.Time) error {
	c.dmu.Lock()
	c.rdl = t
	close(c.rdlC)
	c.rdlC = make(chan struct{})
	c.dmu.Unlock()
	return nil
}
func (c *wsConn) SetWriteDeadline(t time.Time) error { return nil } // writes carry their own deadline

// ---------- listener fed by the relay ----------

type relayListener struct {
	ch   chan net.Conn
	done chan struct{}
	once sync.Once
}

func newRelayListener() *relayListener {
	return &relayListener{ch: make(chan net.Conn, 16), done: make(chan struct{})}
}

func (l *relayListener) Accept() (net.Conn, error) {
	select {
	case c := <-l.ch:
		return c, nil
	case <-l.done:
		return nil, net.ErrClosed
	}
}
func (l *relayListener) Close() error   { l.once.Do(func() { close(l.done) }); return nil }
func (l *relayListener) Addr() net.Addr { return relayAddr{} }

// ---------- hub side ----------

type relayState struct {
	mu        sync.Mutex
	online    bool
	lastError string
	stop      chan struct{}
}

func (s *Server) relayStatus() (bool, string) {
	s.relay.mu.Lock()
	defer s.relay.mu.Unlock()
	return s.relay.online, s.relay.lastError
}

func (s *Server) setRelayStatus(online bool, errText string) {
	s.relay.mu.Lock()
	s.relay.online, s.relay.lastError = online, errText
	s.relay.mu.Unlock()
}

// startRelay (re)starts the relay connection from the current config; a no-op when no relay is set.
func (s *Server) startRelay(tlsCfg *tls.Config) {
	s.relay.mu.Lock()
	if s.relay.stop != nil {
		close(s.relay.stop)
		s.relay.stop = nil
	}
	base := normRelayURL(s.cfg.RelayURL)
	if base == "" {
		s.relay.online, s.relay.lastError = false, ""
		s.relay.mu.Unlock()
		return
	}
	stop := make(chan struct{})
	s.relay.stop = stop
	s.relay.mu.Unlock()

	if s.cfg.ensureRelayIdentity() {
		s.cfg.Save()
	}
	ln := newRelayListener()
	go http.Serve(tls.NewListener(ln, tlsCfg), s.mux)
	go func() {
		<-stop
		ln.Close()
	}()
	go s.relayLoop(base, ln, stop)
	log.Printf("relay:       %s (hub id %s)", base, s.cfg.RelayID)
}

func (s *Server) relayLoop(base string, ln *relayListener, stop chan struct{}) {
	backoff := 2 * time.Second
	for {
		err := s.relayControlOnce(base, ln, stop)
		select {
		case <-stop:
			s.setRelayStatus(false, "")
			return
		default:
		}
		msg := "disconnected"
		if err != nil {
			msg = err.Error()
		}
		s.setRelayStatus(false, msg)
		select {
		case <-stop:
			return
		case <-time.After(backoff):
		}
		if backoff < time.Minute {
			backoff *= 2
		}
	}
}

func relayDialer() *websocket.Dialer {
	return &websocket.Dialer{HandshakeTimeout: 20 * time.Second, Proxy: http.ProxyFromEnvironment}
}

func dialErr(resp *http.Response, err error) error {
	if resp != nil {
		b, _ := io.ReadAll(io.LimitReader(resp.Body, 300))
		return errors.New(strings.TrimSpace(resp.Status + " " + string(b)))
	}
	return err
}

func (s *Server) relayControlOnce(base string, ln *relayListener, stop chan struct{}) error {
	u := base + "/v1/hub/" + s.cfg.RelayID + "?s=" + url.QueryEscape(s.cfg.RelaySecret) + "&j=" + url.QueryEscape(s.cfg.RelayJoin)
	ws, resp, err := relayDialer().Dial(u, nil)
	if err != nil {
		return dialErr(resp, err)
	}
	defer ws.Close()
	s.setRelayStatus(true, "")

	var wmu sync.Mutex
	done := make(chan struct{})
	defer close(done)
	go func() { // keep-alive: the relay answers "ping" with "pong" without waking up
		t := time.NewTicker(30 * time.Second)
		defer t.Stop()
		for {
			select {
			case <-done:
				return
			case <-stop:
				ws.Close()
				return
			case <-t.C:
				wmu.Lock()
				ws.SetWriteDeadline(time.Now().Add(10 * time.Second))
				ws.WriteMessage(websocket.TextMessage, []byte("ping"))
				wmu.Unlock()
			}
		}
	}()
	for {
		ws.SetReadDeadline(time.Now().Add(100 * time.Second))
		_, msg, err := ws.ReadMessage()
		if err != nil {
			return err
		}
		var m struct {
			Open string `json:"open"`
		}
		if json.Unmarshal(msg, &m) == nil && m.Open != "" {
			go s.relayAcceptData(base, m.Open, ln)
		}
	}
}

func (s *Server) relayAcceptData(base, connID string, ln *relayListener) {
	for _, ch := range connID {
		if !strings.ContainsRune("0123456789abcdef", ch) {
			return
		}
	}
	u := base + "/v1/data/" + s.cfg.RelayID + "/" + connID + "?s=" + url.QueryEscape(s.cfg.RelaySecret)
	ws, resp, err := relayDialer().Dial(u, nil)
	if err != nil {
		log.Printf("relay: data socket: %v", dialErr(resp, err))
		return
	}
	select {
	case ln.ch <- newWSConn(ws):
	case <-ln.done:
		ws.Close()
	case <-time.After(10 * time.Second):
		ws.Close()
	}
}

// ---------- client side (this hub dialing another hub through the relay) ----------

// dialRelay opens a byte stream to the hub `hubID` through relay `base` (any URL form).
func dialRelay(ctx context.Context, base, hubID, join string) (net.Conn, error) {
	b := normRelayURL(base)
	if b == "" || hubID == "" {
		return nil, errors.New("relay address missing")
	}
	ws, resp, err := relayDialer().DialContext(ctx, b+"/v1/connect/"+hubID+"?t="+url.QueryEscape(join), nil)
	if err != nil {
		return nil, dialErr(resp, err)
	}
	return newWSConn(ws), nil
}

// relayLinkURL is the address-book key for a hub reached through the relay.
func relayLinkURL(hubID string) string { return "https://" + hubID + ".relay.aria:443" }

// pairLink builds the bd:// link a phone or another hub pastes to pair. host may be "" when the
// hub should only be reached through the relay.
func pairLink(c *Config, host string, fp string) string {
	if host == "" {
		host = "relay"
	}
	q := url.Values{}
	q.Set("key", c.AccessKey)
	q.Set("fp", fp)
	if r := normRelayURL(c.RelayURL); r != "" && c.RelayID != "" {
		q.Set("relay", strings.TrimPrefix(strings.TrimPrefix(r, "wss://"), "ws://"))
		q.Set("rid", c.RelayID)
		q.Set("rt", c.RelayJoin)
	}
	return "bd://" + net.JoinHostPort(host, strconv.Itoa(c.LANPort)) + "?" + q.Encode()
}
