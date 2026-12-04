package opngw

// The Durable Object client (opngw ADR-0091, ADR-0121 §6): ids computed from the namespace's
// unique key as workerd computes them, stubs whose fetch and RPC calls go through the bindings
// proxy (/v1/objects/{binding}/{id}/…), which routes them to the object's host, an isolate's
// or a class host's.

import (
	"bufio"
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
)

// Headers of the object routes and the object protocol (opngw ADR-0121 §18).
const (
	objectNameHeader  = "x-opngw-object-name"
	objectChainHeader = "x-opngw-object-chain"
	objectURLHeader   = "x-opngw-object-url"
)

// DurableObjectNamespace is the client of a Durable Object namespace (opngw ADR-0121 §6), the
// same for classes in isolates and in class hosts. It is safe for concurrent use.
//
//	counters, err := env.DurableObject("counters")
//	stub := counters.GetByName("lobby")
//	res, err := stub.Call(ctx, "increment", 1)
//	var n int
//	err = res.Decode(&n)
type DurableObjectNamespace struct {
	name      string
	className string
	component string
	runtime   string
	uniqueKey string
	key       []byte // SHA-256 of the unique key
	base      string // the proxy's /v1/objects/{binding}
	client    *http.Client
}

// Name returns the binding's name.
func (d *DurableObjectNamespace) Name() string { return d.name }

// ClassName returns the class the namespace runs.
func (d *DurableObjectNamespace) ClassName() string { return d.className }

// Component returns the component whose class it is.
func (d *DurableObjectNamespace) Component() string { return d.component }

// Runtime returns where the class runs: "isolate" (workerd) or "container" (a class host).
func (d *DurableObjectNamespace) Runtime() string { return d.runtime }

// UniqueKey returns the namespace's storage key (<application id>-<environment>-<class>).
func (d *DurableObjectNamespace) UniqueKey() string { return d.uniqueKey }

// DurableObject returns the Durable Object namespace binding of that name (KindDurableObject).
// It fails with ErrBindingNotFound, ErrWrongKind, or ErrConfiguration when OPNGW_BINDINGS has no
// unique_key for it (a runner before agent 0.1.6).
func (e *Env) DurableObject(name string) (*DurableObjectNamespace, error) {
	b, err := e.binding(name, KindDurableObject, func(c BindingConfig) (any, error) {
		if c.UniqueKey == "" {
			return nil, newError(name, "not_configured",
				"OPNGW_BINDINGS has no unique_key for this namespace (the runner's agent is older than 0.1.6)",
				ErrConfiguration)
		}
		r, err := e.rpc(name, c.URL)
		if err != nil {
			return nil, err
		}
		return newNamespace(name, c, r.base, r.client), nil
	})
	if err != nil {
		return nil, err
	}
	return b.(*DurableObjectNamespace), nil
}

func newNamespace(name string, c BindingConfig, base string, client *http.Client) *DurableObjectNamespace {
	key := sha256.Sum256([]byte(c.UniqueKey))
	return &DurableObjectNamespace{
		name: name, className: c.ClassName, component: c.Component, runtime: c.Runtime,
		uniqueKey: c.UniqueKey, key: key[:],
		base: base + "/v1/objects/" + url.PathEscape(name), client: client,
	}
}

// DurableObjectID is an object's id: 64 lowercase hex digits, and the name it was made from.
type DurableObjectID struct {
	hex  string
	name string
}

// ObjectIDOf makes an id from its hex form and name without checking it; class hosts use it for
// the ids the proxy delivers. Clients use the namespace's IDFromName, NewUniqueID and
// IDFromString.
func ObjectIDOf(hexID, name string) DurableObjectID { return DurableObjectID{hex: hexID, name: name} }

// String returns the id's 64 hex digits.
func (id DurableObjectID) String() string { return id.hex }

// Name returns the name the id was made from, or "" for ids not made by name.
func (id DurableObjectID) Name() string { return id.name }

// Equals reports whether both are the same object's id.
func (id DurableObjectID) Equals(other DurableObjectID) bool { return id.hex == other.hex }

func (d *DurableObjectNamespace) mac(data []byte) []byte {
	m := hmac.New(sha256.New, d.key)
	m.Write(data)
	return m.Sum(nil)[:16]
}

// IDFromName returns the id of the object with that name, the same id workerd computes.
func (d *DurableObjectNamespace) IDFromName(name string) DurableObjectID {
	first := d.mac([]byte(name))
	return DurableObjectID{hex: hex.EncodeToString(append(first, d.mac(first)...)), name: name}
}

// NewUniqueID returns the id of a new object: 16 random bytes and their check.
func (d *DurableObjectNamespace) NewUniqueID() DurableObjectID {
	first := make([]byte, 16)
	_, _ = rand.Read(first)
	return DurableObjectID{hex: hex.EncodeToString(append(first, d.mac(first)...))}
}

// IDFromString parses an id's hex form (from DurableObjectID.String) and checks that it belongs
// to this namespace; it fails with ErrInvalid otherwise.
func (d *DurableObjectNamespace) IDFromString(s string) (DurableObjectID, error) {
	raw, err := hex.DecodeString(s)
	if err != nil || len(raw) != 32 {
		return DurableObjectID{}, invalid(d.name, "an object id is 64 hex digits")
	}
	if !hmac.Equal(raw[16:], d.mac(raw[:16])) {
		return DurableObjectID{}, invalid(d.name, "the id does not belong to this namespace")
	}
	return DurableObjectID{hex: strings.ToLower(s)}, nil
}

// Endpoint returns the proxy's URL of the object with that id, /v1/objects/{binding}/{id}: the
// root of its fetch and RPC routes and of a class host's WebSocket callbacks (opngw ADR-0121 §7).
func (d *DurableObjectNamespace) Endpoint(id DurableObjectID) string { return d.base + "/" + id.hex }

// HTTPClient returns the client the namespace's calls use.
func (d *DurableObjectNamespace) HTTPClient() *http.Client { return d.client }

// Get returns the stub of the object with that id. It makes no call.
func (d *DurableObjectNamespace) Get(id DurableObjectID) *DurableObjectStub {
	return &DurableObjectStub{ns: d, id: id}
}

// GetByName returns the stub of the object with that name: Get(IDFromName(name)).
func (d *DurableObjectNamespace) GetByName(name string) *DurableObjectStub {
	return d.Get(d.IDFromName(name))
}

// DurableObjectStub calls one object. It is safe for concurrent use; the proxy delivers its
// calls to the object one at a time (opngw ADR-0121 §3).
type DurableObjectStub struct {
	ns *DurableObjectNamespace
	id DurableObjectID
}

// ID returns the object's id.
func (s *DurableObjectStub) ID() DurableObjectID { return s.id }

// Name returns the name of an object reached by name, else "".
func (s *DurableObjectStub) Name() string { return s.id.name }

// RPCResult is the result of an RPC call: tagged JSON (opngw ADR-0121 §4).
type RPCResult struct {
	raw json.RawMessage
}

// Raw returns the result's tagged JSON as the proxy sent it.
func (r *RPCResult) Raw() json.RawMessage { return r.raw }

// Decode reads the result into v, as [DecodeValue] does (a *any gets the generic value).
func (r *RPCResult) Decode(v any) error { return DecodeValue(r.raw, v) }

// encodeObjectName percent-encodes every byte outside RFC 3986's unreserved characters.
func encodeObjectName(name string) string {
	var b strings.Builder
	for i := 0; i < len(name); i++ {
		c := name[i]
		if c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '.' || c == '_' || c == '~' {
			b.WriteByte(c)
		} else {
			fmt.Fprintf(&b, "%%%02X", c)
		}
	}
	return b.String()
}

func (s *DurableObjectStub) headers(ctx context.Context, h http.Header) {
	if s.id.name != "" {
		h.Set(objectNameHeader, encodeObjectName(s.id.name))
	}
	if chain := ObjectChain(ctx); chain != "" {
		h.Set(objectChainHeader, chain)
	}
}

// Call calls the object's method with args (each encoded by [EncodeValue]) and returns its
// result. A method that threw fails with an *[ObjectError] carrying the remote name and message;
// failures of the call itself are an *[Error]: ErrUnsupported for a value §4 cannot carry,
// ErrBindingNotFound, ErrInvalid, ErrUnavailable (the host is not running, or overloaded),
// ErrTimeout.
func (s *DurableObjectStub) Call(ctx context.Context, method string, args ...any) (*RPCResult, error) {
	var body bytes.Buffer
	body.WriteString(`{"args":[`)
	for i, a := range args {
		if i > 0 {
			body.WriteByte(',')
		}
		data, err := EncodeValue(a)
		if err != nil {
			if e, ok := err.(*Error); ok {
				e.Binding = s.ns.name
			}
			return nil, err
		}
		body.Write(data)
	}
	body.WriteString("]}")
	req := call{
		binding: s.ns.name, method: http.MethodPost,
		url:    s.ns.base + "/" + s.id.hex + "/rpc/" + url.PathEscape(method),
		header: http.Header{"Content-Type": {"application/json"}},
		body:   &body, length: int64(body.Len()),
	}
	s.headers(ctx, req.header)
	res, err := send(ctx, s.ns.client, req)
	if err != nil {
		return nil, err
	}
	if res.StatusCode != http.StatusOK {
		return nil, responseError(res, req)
	}
	var answer struct {
		Result    json.RawMessage `json:"result"`
		Exception *ObjectError    `json:"exception"`
	}
	if err := decodeJSON(res, s.ns.name, &answer); err != nil {
		return nil, err
	}
	if answer.Exception != nil {
		return nil, answer.Exception
	}
	if answer.Result == nil {
		answer.Result = json.RawMessage(`{"$opngw":"undefined"}`)
	}
	return &RPCResult{raw: answer.Result}, nil
}

// objectFailures are the codes only the proxy answers on an object's fetch; every other answer
// is the object's.
var objectFailures = map[string]bool{
	"binding_not_found": true, "wrong_kind": true, "unknown_call": true, "invalid": true,
	"unavailable": true, "timeout": true, "overloaded": true,
}

// Fetch sends req to the object's fetch handler. Only the path and query of req.URL count for
// the route; the whole URL reaches the object (its request's URL). The method, header and body
// are passed on. The object's answers, error statuses included, come back as they are; failures
// of the call itself are an *[Error]. The caller closes the answer's body.
func (s *DurableObjectStub) Fetch(req *http.Request) (*http.Response, error) {
	out := req.Clone(req.Context())
	path := req.URL.EscapedPath()
	if path == "" {
		path = "/"
	}
	target, err := url.Parse(s.ns.base + "/" + s.id.hex + "/fetch" + path)
	if err != nil {
		return nil, invalid(s.ns.name, "the request's path is not valid")
	}
	target.RawQuery = req.URL.RawQuery
	out.URL = target
	out.Host = ""
	out.RequestURI = ""
	original := *req.URL
	if original.Scheme == "" {
		original.Scheme = "http"
	}
	if original.Host == "" {
		original.Host = req.Host
	}
	if original.Host == "" {
		original.Host = s.ns.name
	}
	out.Header.Set(objectURLHeader, original.String())
	s.headers(req.Context(), out.Header)
	client := *s.ns.client
	client.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	res, err := client.Do(out)
	if err != nil {
		return nil, networkError(req.Context(), s.ns.name, err)
	}
	if code := res.Header.Get(errorHeader); objectFailures[code] {
		return nil, responseError(res, call{binding: s.ns.name, method: req.Method})
	}
	return res, nil
}

// RoundTrip implements [http.RoundTripper] with [DurableObjectStub.Fetch].
func (s *DurableObjectStub) RoundTrip(req *http.Request) (*http.Response, error) {
	return s.Fetch(req)
}

// ServeHTTP passes a request of the application's server to the object and its answer back: the
// helper that hands a client's WebSocket to an object (opngw ADR-0121 §7). An upgrade the object
// accepts (101) is completed towards the client and both connections are joined until either
// closes; w must support [http.Hijacker] (net/http's HTTP/1.1 server does).
func (s *DurableObjectStub) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	res, err := s.Fetch(r)
	if err != nil {
		status := http.StatusBadGateway
		if e, ok := err.(*Error); ok && e.Status != 0 {
			status = e.Status
		}
		http.Error(w, err.Error(), status)
		return
	}
	defer res.Body.Close()
	if res.StatusCode == http.StatusSwitchingProtocols {
		upstream, ok := res.Body.(io.ReadWriteCloser)
		hj, canHijack := w.(http.Hijacker)
		if !ok || !canHijack {
			http.Error(w, "the server cannot pass an upgraded connection on", http.StatusInternalServerError)
			return
		}
		conn, rw, err := hj.Hijack()
		if err != nil {
			return
		}
		defer conn.Close()
		if err := writeUpgradeAnswer(rw.Writer, res); err != nil {
			return
		}
		join(conn, rw.Reader, upstream)
		return
	}
	for k, v := range res.Header {
		w.Header()[k] = v
	}
	w.WriteHeader(res.StatusCode)
	_, _ = io.Copy(w, res.Body)
}

func writeUpgradeAnswer(w *bufio.Writer, res *http.Response) error {
	fmt.Fprintf(w, "HTTP/1.1 101 Switching Protocols\r\n")
	if err := res.Header.Write(w); err != nil {
		return err
	}
	_, _ = w.WriteString("\r\n")
	return w.Flush()
}

// join copies between the client's connection (with what its reader buffered) and the upstream
// connection until either side ends.
func join(client net.Conn, buffered io.Reader, upstream io.ReadWriteCloser) {
	var once sync.Once
	done := make(chan struct{})
	stop := func() {
		once.Do(func() {
			_ = client.Close()
			_ = upstream.Close()
			close(done)
		})
	}
	go func() { _, _ = io.Copy(upstream, buffered); stop() }()
	go func() { _, _ = io.Copy(client, upstream); stop() }()
	<-done
}

type objectChainKey struct{}

// WithObjectChain returns a context carrying the object chain of an event
// (x-opngw-object-chain, opngw ADR-0121 §3): class hosts set it for every event, and the stubs
// send it on every call made with that context, so a call back into an object of the chain is
// delivered at once instead of waiting.
func WithObjectChain(ctx context.Context, chain string) context.Context {
	return context.WithValue(ctx, objectChainKey{}, chain)
}

// ObjectChain returns the object chain the context carries, or "".
func ObjectChain(ctx context.Context) string {
	chain, _ := ctx.Value(objectChainKey{}).(string)
	return chain
}
