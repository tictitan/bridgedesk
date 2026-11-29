package main

import (
	"bufio"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/hex"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

// fakeRelay implements the same three endpoints as relay/src/index.js, in memory.
type fakeRelay struct {
	mu      sync.Mutex
	secret  string
	join    string
	control *websocket.Conn
	clients map[string]*websocket.Conn
	up      websocket.Upgrader
}

func pipeWS(a, b *websocket.Conn) {
	defer a.Close()
	defer b.Close()
	for {
		mt, m, err := a.ReadMessage()
		if err != nil {
			return
		}
		if b.WriteMessage(mt, m) != nil {
			return
		}
	}
}

func (f *fakeRelay) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	parts := strings.Split(strings.Trim(r.URL.Path, "/"), "/")
	q := r.URL.Query()
	switch {
	case len(parts) == 3 && parts[1] == "hub":
		f.mu.Lock()
		if f.secret != "" && f.secret != q.Get("s") {
			f.mu.Unlock()
			http.Error(w, "taken", 403)
			return
		}
		f.secret, f.join = q.Get("s"), q.Get("j")
		f.mu.Unlock()
		c, err := f.up.Upgrade(w, r, nil)
		if err != nil {
			return
		}
		f.mu.Lock()
		f.control = c
		f.mu.Unlock()
		for {
			if _, _, err := c.ReadMessage(); err != nil {
				return
			}
		}
	case len(parts) == 3 && parts[1] == "connect":
		f.mu.Lock()
		ok := f.join != "" && q.Get("t") == f.join && f.control != nil
		ctl := f.control
		f.mu.Unlock()
		if !ok {
			http.Error(w, "no", 403)
			return
		}
		c, err := f.up.Upgrade(w, r, nil)
		if err != nil {
			return
		}
		id := randHex(8)
		f.mu.Lock()
		f.clients[id] = c
		f.mu.Unlock()
		ctl.WriteMessage(websocket.TextMessage, []byte(`{"open":"`+id+`"}`))
	case len(parts) == 4 && parts[1] == "data":
		f.mu.Lock()
		cl := f.clients[parts[3]]
		delete(f.clients, parts[3])
		ok := q.Get("s") == f.secret && cl != nil
		f.mu.Unlock()
		if !ok {
			http.Error(w, "no", 403)
			return
		}
		d, err := f.up.Upgrade(w, r, nil)
		if err != nil {
			return
		}
		go pipeWS(cl, d)
		go pipeWS(d, cl)
	default:
		http.NotFound(w, r)
	}
}

func testCert(t *testing.T) (tls.Certificate, string) {
	t.Helper()
	k, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	tpl := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "hub"},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour)}
	der, err := x509.CreateCertificate(rand.Reader, tpl, tpl, &k.PublicKey, k)
	if err != nil {
		t.Fatal(err)
	}
	sum := sha256.Sum256(der)
	return tls.Certificate{Certificate: [][]byte{der}, PrivateKey: k}, strings.ToUpper(hex.EncodeToString(sum[:]))
}

func TestRelayEndToEnd(t *testing.T) {
	fr := &fakeRelay{clients: map[string]*websocket.Conn{}}
	rs := httptest.NewServer(fr)
	defer rs.Close()

	cert, fp := testCert(t)
	mux := http.NewServeMux()
	big := strings.Repeat("aria-", 200000) // ~1 MB: exercises coalescing + many TLS records
	mux.HandleFunc("/who", func(w http.ResponseWriter, r *http.Request) {
		if isLoopbackReq(r) {
			w.Write([]byte("LOOPBACK"))
			return
		}
		w.Write([]byte("remote:" + r.RemoteAddr))
	})
	mux.HandleFunc("/big", func(w http.ResponseWriter, r *http.Request) { w.Write([]byte(big)) })
	echoUp := websocket.Upgrader{}
	mux.HandleFunc("/echo", func(w http.ResponseWriter, r *http.Request) {
		c, err := echoUp.Upgrade(w, r, nil)
		if err != nil {
			return
		}
		defer c.Close()
		for {
			mt, m, err := c.ReadMessage()
			if err != nil || c.WriteMessage(mt, m) != nil {
				return
			}
		}
	})

	cfg := &Config{RelayURL: rs.URL, RelayID: "abcdef0123456789abcd", RelaySecret: strings.Repeat("s", 48), RelayJoin: strings.Repeat("j", 32), LANPort: 47810, AccessKey: "KEY"}
	s := &Server{cfg: cfg, mux: mux}
	s.startRelay(&tls.Config{Certificates: []tls.Certificate{cert}})
	defer func() { cfg.RelayURL = ""; s.startRelay(nil) }()

	deadline := time.Now().Add(5 * time.Second)
	for {
		if on, _ := s.relayStatus(); on {
			break
		}
		if time.Now().After(deadline) {
			_, e := s.relayStatus()
			t.Fatalf("hub never registered with relay: %s", e)
		}
		time.Sleep(20 * time.Millisecond)
	}

	get := func(path, pin, join string) (string, error) {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		raw, err := dialRelay(ctx, rs.URL, cfg.RelayID, join)
		if err != nil {
			return "", err
		}
		defer raw.Close()
		tc := tls.Client(raw, &tls.Config{InsecureSkipVerify: true,
			VerifyPeerCertificate: func(c [][]byte, _ [][]*x509.Certificate) error { return verifyPinned(c, pin) }})
		if err := tc.Handshake(); err != nil {
			return "", err
		}
		io.WriteString(tc, "GET "+path+" HTTP/1.1\r\nHost: hub\r\nConnection: close\r\n\r\n")
		resp, err := http.ReadResponse(bufio.NewReader(tc), nil)
		if err != nil {
			return "", err
		}
		defer resp.Body.Close()
		b, err := io.ReadAll(resp.Body)
		return string(b), err
	}

	who, err := get("/who", fp, cfg.RelayJoin)
	if err != nil {
		t.Fatal(err)
	}
	if who != "remote:cf-relay:0" {
		t.Fatalf("relayed request must not look local, got %q", who)
	}
	body, err := get("/big", fp, cfg.RelayJoin)
	if err != nil || body != big {
		t.Fatalf("big body mismatch: err=%v len=%d", err, len(body))
	}
	// A WebSocket upgraded on a relayed connection (the phone's chat and agent link) must stay open:
	// net/http interrupts its background read with a past deadline on hijack, and that must not
	// break the relayed stream.
	func() {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		raw, err := dialRelay(ctx, rs.URL, cfg.RelayID, cfg.RelayJoin)
		if err != nil {
			t.Fatal(err)
		}
		d := websocket.Dialer{
			NetDialContext:  func(context.Context, string, string) (net.Conn, error) { return raw, nil },
			TLSClientConfig: &tls.Config{InsecureSkipVerify: true, VerifyPeerCertificate: func(c [][]byte, _ [][]*x509.Certificate) error { return verifyPinned(c, fp) }},
		}
		ws, _, err := d.DialContext(ctx, "wss://hub/echo", nil)
		if err != nil {
			t.Fatalf("websocket upgrade over the relay: %v", err)
		}
		defer ws.Close()
		for i := 0; i < 3; i++ {
			time.Sleep(50 * time.Millisecond)
			msg := []byte(strings.Repeat("x", 10+i*70000))
			if err := ws.WriteMessage(websocket.TextMessage, msg); err != nil {
				t.Fatalf("write %d after upgrade: %v", i, err)
			}
			ws.SetReadDeadline(time.Now().Add(5 * time.Second))
			_, got, err := ws.ReadMessage()
			if err != nil || string(got) != string(msg) {
				t.Fatalf("echo %d after upgrade: err=%v len=%d", i, err, len(got))
			}
		}
	}()
	if _, err := get("/who", strings.Repeat("0", 64), cfg.RelayJoin); err == nil {
		t.Fatal("a wrong pinned fingerprint must fail the TLS handshake")
	}
	if _, err := get("/who", fp, "wrong-join-token"); err == nil {
		t.Fatal("a wrong join token must be refused by the relay")
	}
}

func TestNormRelayURL(t *testing.T) {
	cases := map[string]string{
		"aria-relay.x.workers.dev":            "wss://aria-relay.x.workers.dev",
		"https://aria-relay.x.workers.dev/":   "wss://aria-relay.x.workers.dev",
		"http://aria-relay.x.workers.dev/v1/": "wss://aria-relay.x.workers.dev", // never downgrade a real host
		"http://127.0.0.1:8787":               "ws://127.0.0.1:8787",
		"":                                    "",
	}
	for in, want := range cases {
		if got := normRelayURL(in); got != want {
			t.Errorf("normRelayURL(%q) = %q, want %q", in, got, want)
		}
	}
}

func TestPairLinkIncludesRelay(t *testing.T) {
	c := &Config{AccessKey: "K EY", LANPort: 47810, RelayURL: "https://r.example.workers.dev", RelayID: "id1234567890abcdef00", RelayJoin: "jt"}
	l := pairLink(c, "192.168.1.5", "AB")
	for _, want := range []string{"bd://192.168.1.5:47810?", "relay=r.example.workers.dev", "rid=id1234567890abcdef00", "rt=jt", "key=K+EY", "fp=AB"} {
		if !strings.Contains(l, want) {
			t.Errorf("pair link %q missing %q", l, want)
		}
	}
}
