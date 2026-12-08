package opngw

import (
	"bufio"
	"bytes"
	"crypto/tls"
	"encoding/json"
	"encoding/pem"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"testing"
	"time"
)

// mtlsVectors is testdata/identity/mtls.json, shared by every SDK.
type mtlsVectors struct {
	Application string `json:"application"`
	Environment string `json:"environment"`
	Callers     string `json:"callers"`
	Server      []struct {
		Name   string  `json:"name"`
		Server string  `json:"server"`
		Client *string `json:"client"`
		Mode   string  `json:"mode"`
		Expect string  `json:"expect"`
		Peer   *struct {
			Kind string `json:"kind"`
			ID   string `json:"id"`
		} `json:"peer"`
	} `json:"server"`
	Client []struct {
		Name      string `json:"name"`
		Server    string `json:"server"`
		Client    string `json:"client"`
		Component string `json:"component"`
		Expect    string `json:"expect"`
	} `json:"client"`
	Rotation struct {
		Server    string `json:"server"`
		Renewed   string `json:"renewed"`
		Client    string `json:"client"`
		Component string `json:"component"`
	} `json:"rotation"`
}

const mtlsDir = "testdata/identity/mtls"

func readMTLSVectors(t *testing.T) mtlsVectors {
	t.Helper()
	data, err := os.ReadFile("testdata/identity/mtls.json")
	if err != nil {
		t.Fatal(err)
	}
	var v mtlsVectors
	if err := json.Unmarshal(data, &v); err != nil {
		t.Fatal(err)
	}
	return v
}

func keyPair(t *testing.T, dir string) tls.Certificate {
	t.Helper()
	cert, err := tls.LoadX509KeyPair(filepath.Join(dir, "tls.crt"), filepath.Join(dir, "tls.key"))
	if err != nil {
		t.Fatal(err)
	}
	return cert
}

func leafDER(t *testing.T, dir string) []byte {
	t.Helper()
	data, err := os.ReadFile(filepath.Join(dir, "tls.crt"))
	if err != nil {
		t.Fatal(err)
	}
	b, _ := pem.Decode(data)
	return b.Bytes
}

// serveOnce accepts one connection, completes the handshake and reports its result.
type handshakeResult struct {
	state *tls.ConnectionState
	err   error
}

func serveOnce(t *testing.T, cfg *tls.Config) (string, <-chan handshakeResult) {
	t.Helper()
	ln, err := tls.Listen("tcp", "127.0.0.1:0", cfg)
	if err != nil {
		t.Fatal(err)
	}
	out := make(chan handshakeResult, 1)
	go func() {
		defer ln.Close()
		conn, err := ln.Accept()
		if err != nil {
			out <- handshakeResult{err: err}
			return
		}
		defer conn.Close()
		tc := conn.(*tls.Conn)
		_ = tc.SetDeadline(time.Now().Add(10 * time.Second))
		if err := tc.Handshake(); err != nil {
			out <- handshakeResult{err: err}
			return
		}
		state := tc.ConnectionState()
		_, _ = tc.Write([]byte("ok\n"))
		out <- handshakeResult{state: &state}
	}()
	return ln.Addr().String(), out
}

func TestMTLSServerVectors(t *testing.T) {
	v := readMTLSVectors(t)
	for _, c := range v.Server {
		t.Run(c.Name, func(t *testing.T) {
			id := NewCallerIdentity(CallerIdentityOptions{
				Dir:       filepath.Join(mtlsDir, c.Server),
				LookupEnv: envOf(map[string]string{"OPNGW_CALLERS": v.Callers, "OPNGW_MTLS": c.Mode}),
			})
			mode, err := id.MTLSMode()
			if err != nil || string(mode) != c.Mode {
				t.Fatalf("mode %q %v", mode, err)
			}
			cfg, err := id.ServerTLSConfig(mode)
			if err != nil {
				t.Fatal(err)
			}
			addr, result := serveOnce(t, cfg)
			clientCfg := &tls.Config{InsecureSkipVerify: true} //nolint:gosec // the test client checks nothing
			if c.Client != nil {
				clientCfg.Certificates = []tls.Certificate{keyPair(t, filepath.Join(mtlsDir, *c.Client))}
			}
			if conn, err := tls.Dial("tcp", addr, clientCfg); err == nil {
				_ = conn.SetDeadline(time.Now().Add(10 * time.Second))
				_, _ = io.ReadAll(conn)
				conn.Close()
			}
			r := <-result
			if c.Expect == "refused" {
				if r.err == nil {
					t.Fatal("handshake accepted")
				}
				return
			}
			if r.err != nil {
				t.Fatalf("handshake: %v", r.err)
			}
			peer, err := id.PeerCaller(r.state)
			if c.Expect == "unauthorized" {
				var e *Error
				if !errors.As(err, &e) || e.Code != "unauthorized" || !errors.Is(err, ErrRejected) {
					t.Fatalf("peer %v, error %v", peer, err)
				}
				return
			}
			if err != nil {
				t.Fatal(err)
			}
			switch c.Peer.Kind {
			case "none":
				if peer != nil {
					t.Fatalf("peer %+v", *peer)
				}
			case "gateway", "component":
				if peer == nil || peer.ID != c.Peer.ID || peer.IsGateway() != (c.Peer.Kind == "gateway") {
					t.Fatalf("peer %+v", peer)
				}
				if c.Peer.Kind == "component" && (peer.Application != v.Application || peer.Environment != v.Environment) {
					t.Fatalf("peer %+v", *peer)
				}
			default:
				t.Fatalf("kind %s", c.Peer.Kind)
			}
		})
	}
}

func TestMTLSClientVectors(t *testing.T) {
	v := readMTLSVectors(t)
	for _, c := range v.Client {
		t.Run(c.Name, func(t *testing.T) {
			addr, result := serveOnce(t, &tls.Config{Certificates: []tls.Certificate{keyPair(t, filepath.Join(mtlsDir, c.Server))}})
			id := NewCallerIdentity(CallerIdentityOptions{Dir: filepath.Join(mtlsDir, c.Client), LookupEnv: envOf(nil)})
			cfg, err := id.ClientTLSConfig(c.Component)
			if err != nil {
				t.Fatal(err)
			}
			conn, err := tls.Dial("tcp", addr, cfg)
			if err == nil {
				conn.Close()
			}
			<-result
			switch {
			case c.Expect == "ok" && err != nil:
				t.Fatalf("handshake: %v", err)
			case c.Expect == "refused" && err == nil:
				t.Fatal("handshake accepted")
			}
		})
	}
}

func copyIdentity(t *testing.T, from, to string, mod time.Time) {
	t.Helper()
	for _, name := range []string{"tls.crt", "tls.key", "ca.pem"} {
		data, err := os.ReadFile(filepath.Join(from, name))
		if err != nil {
			t.Fatal(err)
		}
		path := filepath.Join(to, name)
		if err := os.WriteFile(path, data, 0o600); err != nil {
			t.Fatal(err)
		}
		if err := os.Chtimes(path, mod, mod); err != nil {
			t.Fatal(err)
		}
	}
}

func TestMTLSRotation(t *testing.T) {
	v := readMTLSVectors(t)
	r := v.Rotation
	dir := t.TempDir()
	copyIdentity(t, filepath.Join(mtlsDir, r.Server), dir, time.Now().Add(-time.Hour))
	server := NewCallerIdentity(CallerIdentityOptions{Dir: dir, LookupEnv: envOf(map[string]string{"OPNGW_CALLERS": v.Callers})})
	cfg, err := server.ServerTLSConfig(MTLSRequired)
	if err != nil {
		t.Fatal(err)
	}
	ln, err := tls.Listen("tcp", "127.0.0.1:0", cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			go func() { defer conn.Close(); _, _ = io.Copy(conn, conn) }()
		}
	}()
	client := NewCallerIdentity(CallerIdentityOptions{Dir: filepath.Join(mtlsDir, r.Client), LookupEnv: envOf(nil)})
	clientCfg, err := client.ClientTLSConfig(r.Component)
	if err != nil {
		t.Fatal(err)
	}
	dial := func(want []byte) (*tls.Conn, *bufio.Reader) {
		conn, err := tls.Dial("tcp", ln.Addr().String(), clientCfg)
		if err != nil {
			t.Fatal(err)
		}
		if !bytes.Equal(conn.ConnectionState().PeerCertificates[0].Raw, want) {
			t.Fatal("the server presented another certificate")
		}
		return conn, bufio.NewReader(conn)
	}
	echo := func(conn *tls.Conn, rd *bufio.Reader, text string) {
		if _, err := conn.Write([]byte(text + "\n")); err != nil {
			t.Fatal(err)
		}
		line, err := rd.ReadString('\n')
		if err != nil || line != text+"\n" {
			t.Fatalf("echo %q %v", line, err)
		}
	}
	first, firstRd := dial(leafDER(t, filepath.Join(mtlsDir, r.Server)))
	defer first.Close()
	echo(first, firstRd, "before")
	copyIdentity(t, filepath.Join(mtlsDir, r.Renewed), dir, time.Now())
	second, secondRd := dial(leafDER(t, filepath.Join(mtlsDir, r.Renewed)))
	defer second.Close()
	echo(second, secondRd, "renewed")
	echo(first, firstRd, "still open")
}

func TestMTLSModeAndHelpers(t *testing.T) {
	for value, want := range map[string]MTLSMode{"": MTLSOff, "optional": MTLSOptional, "required": MTLSRequired} {
		id := NewCallerIdentity(CallerIdentityOptions{LookupEnv: envOf(map[string]string{"OPNGW_MTLS": value})})
		if got, err := id.MTLSMode(); err != nil || got != want {
			t.Fatalf("%q: %q %v", value, got, err)
		}
	}
	id := NewCallerIdentity(CallerIdentityOptions{LookupEnv: envOf(map[string]string{"OPNGW_MTLS": "sometimes"})})
	if _, err := id.MTLSMode(); !errors.Is(err, ErrConfiguration) {
		t.Fatalf("invalid mode: %v", err)
	}
	t.Setenv("OPNGW_MTLS", "")
	if _, err := MTLSServerConfig(); !errors.Is(err, ErrConfiguration) {
		t.Fatalf("server without OPNGW_MTLS: %v", err)
	}
	if peer, err := PeerCaller(nil); peer != nil || err != nil {
		t.Fatalf("no state: %v %v", peer, err)
	}
	if (Caller{ID: "spiffe://opngw/gateway/n"}).IsGateway() != true || (Caller{ID: componentIDPrefix + "a/b/c"}).IsGateway() {
		t.Fatal("IsGateway")
	}

	// An HTTP server and client over mTLS.
	v := readMTLSVectors(t)
	server := NewCallerIdentity(CallerIdentityOptions{Dir: filepath.Join(mtlsDir, "pay"), LookupEnv: envOf(map[string]string{"OPNGW_CALLERS": v.Callers})})
	cfg, err := server.ServerTLSConfig(MTLSRequired)
	if err != nil {
		t.Fatal(err)
	}
	ln, err := tls.Listen("tcp", "127.0.0.1:0", cfg)
	if err != nil {
		t.Fatal(err)
	}
	srv := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		peer, err := server.PeerCaller(r.TLS)
		if err != nil || peer == nil {
			http.Error(w, "who?", http.StatusUnauthorized)
			return
		}
		_, _ = w.Write([]byte(peer.Component))
	})}
	go func() { _ = srv.Serve(ln) }()
	defer srv.Close()
	client := NewCallerIdentity(CallerIdentityOptions{Dir: filepath.Join(mtlsDir, "api"), LookupEnv: envOf(nil)})
	hc, err := client.HTTPClient("pay")
	if err != nil {
		t.Fatal(err)
	}
	res, err := hc.Get("https://" + ln.Addr().String() + "/")
	if err != nil {
		t.Fatal(err)
	}
	body, _ := io.ReadAll(res.Body)
	res.Body.Close()
	if res.StatusCode != 200 || string(body) != "api" {
		t.Fatalf("%d %s", res.StatusCode, body)
	}
}
