package opngw

// The bindings RPC, version 1 (opngw ADR-0083, "SDK endpoint"): the HTTP plumbing and the error
// shape every binding shares. Paths and bodies of each kind live with the binding (sqlite.go,
// bucket.go, postgres.go).

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"time"
)

// errorHeader carries the error code of an answer, which is all a HEAD answer has.
const errorHeader = "x-opngw-error"

// maxErrorBody bounds how much of an error answer is read.
const maxErrorBody = 64 << 10

// defaultClient talks to the proxy inside the environment's network: never through an HTTP
// proxy from the environment (HTTP_PROXY would otherwise catch http://opngw-bindings), without
// transparent decompression (objects stored with content-encoding come back as stored), and with
// enough idle connections for concurrent calls. No overall timeout: bodies stream; use contexts.
var defaultClient = func() *http.Client {
	t := http.DefaultTransport.(*http.Transport).Clone()
	t.Proxy = nil
	t.DisableCompression = true
	t.MaxIdleConnsPerHost = 64
	// Conditional PUTs send Expect: 100-continue; wait this long for the proxy's answer before
	// sending the body anyway.
	t.ExpectContinueTimeout = time.Second
	return &http.Client{Transport: t}
}()

type rpc struct {
	base   string // e.g. http://opngw-bindings, without a trailing slash
	client *http.Client
}

func newRPC(base string, client *http.Client) *rpc {
	if client == nil {
		client = defaultClient
	}
	return &rpc{base: strings.TrimRight(base, "/"), client: client}
}

// call describes one request.
type call struct {
	binding string
	method  string
	url     string
	header  http.Header
	body    io.Reader
	length  int64 // > 0: content-length; otherwise what net/http infers from body
	sqlite  bool  // a SQLite call: unknown codes are SQLite errors
	object  bool  // a call on a bucket object: a bare 404 means the object
	key     bool  // a call on a KV key: a bare 404 means the key
}

// do sends the request and returns the answer, or the error of a failed call.
func (c *rpc) do(ctx context.Context, req call) (*http.Response, error) {
	return send(ctx, c.client, req)
}

func send(ctx context.Context, client *http.Client, req call) (*http.Response, error) {
	if client == nil {
		client = defaultClient
	}
	r, err := http.NewRequestWithContext(ctx, req.method, req.url, req.body)
	if err != nil {
		return nil, invalid(req.binding, "cannot build the request: %v", err)
	}
	for name, values := range req.header {
		r.Header[name] = values
	}
	if req.length > 0 {
		r.ContentLength = req.length
	}
	res, err := client.Do(r)
	if err != nil {
		return nil, networkError(ctx, req.binding, err)
	}
	return res, nil
}

func networkError(ctx context.Context, binding string, err error) *Error {
	switch {
	case errors.Is(ctx.Err(), context.DeadlineExceeded) || errors.Is(err, context.DeadlineExceeded):
		e := newError(binding, "timeout", "the call's deadline passed", ErrTimeout)
		e.Err = err
		return e
	case errors.Is(ctx.Err(), context.Canceled) || errors.Is(err, context.Canceled):
		e := newError(binding, "canceled", "the call was canceled", nil)
		e.Err = err
		return e
	}
	var ne net.Error
	if errors.As(err, &ne) && ne.Timeout() {
		e := newError(binding, "timeout", err.Error(), ErrTimeout)
		e.Err = err
		return e
	}
	e := newError(binding, "unavailable", "the bindings proxy was not reached: "+err.Error(), ErrUnavailable)
	e.Err = err
	return e
}

var unsatisfiedRange = regexp.MustCompile(`^bytes \*/(\d+)$`)

// responseError turns an answer that is not a success into an *Error and closes its body.
func responseError(res *http.Response, req call) *Error {
	defer res.Body.Close()
	var body struct {
		Error struct {
			Code    string `json:"code"`
			Message string `json:"message"`
		} `json:"error"`
	}
	if req.method != http.MethodHead {
		data, _ := io.ReadAll(io.LimitReader(res.Body, maxErrorBody))
		_ = json.Unmarshal(data, &body)
	}
	code, message := body.Error.Code, body.Error.Message
	if code == "" {
		code = res.Header.Get(errorHeader)
	}
	if code == "" {
		code = codeOfStatus(res.StatusCode, req)
	}
	if message == "" {
		message = http.StatusText(res.StatusCode)
		if message == "" {
			message = "HTTP " + strconv.Itoa(res.StatusCode)
		}
	}
	kind := kindOf(code, req.sqlite)
	if code == "not_found" {
		// Proxies before the codes of ADR-0083 answered not_found for a missing binding and a
		// missing object alike; only object calls have objects.
		kind = ErrBindingNotFound
		if req.object && !strings.Contains(strings.ToLower(message), "binding") {
			kind = ErrObjectNotFound
		}
	}
	e := newError(req.binding, code, message, kind)
	e.Status = res.StatusCode
	if kind == ErrRateLimited || code == "E_RATE_LIMIT_EXCEEDED" {
		if seconds, err := strconv.ParseFloat(strings.TrimSpace(res.Header.Get("retry-after")), 64); err == nil && seconds >= 0 {
			e.RetryAfter = time.Duration(seconds * float64(time.Second))
		}
	}
	if m := unsatisfiedRange.FindStringSubmatch(res.Header.Get("content-range")); m != nil {
		if size, err := strconv.ParseInt(m[1], 10, 64); err == nil {
			e.Size = size
		}
	}
	return e
}

// codeOfStatus is the code of an answer that names none (a HEAD answer of an older proxy).
func codeOfStatus(status int, req call) string {
	switch status {
	case http.StatusNotModified:
		return "not_modified"
	case http.StatusBadRequest:
		if req.sqlite {
			return "sql"
		}
		return "invalid"
	case http.StatusNotFound:
		if req.object {
			return "object_not_found"
		}
		if req.key {
			return "key_not_found"
		}
		return "binding_not_found"
	case http.StatusConflict:
		return "wrong_kind"
	case http.StatusPreconditionFailed:
		return "precondition_failed"
	case http.StatusRequestEntityTooLarge:
		return "too_large"
	case http.StatusInsufficientStorage:
		return "full"
	case http.StatusTooManyRequests:
		return "rate_limited"
	case http.StatusRequestedRangeNotSatisfiable:
		return "range_not_satisfiable"
	case http.StatusBadGateway, http.StatusServiceUnavailable:
		return "unavailable"
	case http.StatusGatewayTimeout, http.StatusRequestTimeout:
		return "timeout"
	}
	return "http_" + strconv.Itoa(status)
}

// decodeJSON reads a JSON answer into v (numbers as json.Number) and closes the body.
func decodeJSON(res *http.Response, binding string, v any) error {
	defer res.Body.Close()
	dec := json.NewDecoder(res.Body)
	dec.UseNumber()
	if err := dec.Decode(v); err != nil {
		e := newError(binding, "unavailable", "the answer is not the expected JSON: "+err.Error(), ErrUnavailable)
		e.Err = err
		e.Status = res.StatusCode
		return e
	}
	return nil
}

// --- discovery --------------------------------------------------------------------------------

type listing struct {
	Version  json.Number              `json:"version"`
	Bindings map[string]BindingConfig `json:"bindings"`
}

// listBindings is GET /v1/bindings.
func (c *rpc) listBindings(ctx context.Context) (*listing, error) {
	req := call{method: http.MethodGet, url: c.base + "/v1/bindings"}
	res, err := c.do(ctx, req)
	if err != nil {
		return nil, err
	}
	if res.StatusCode != http.StatusOK {
		return nil, responseError(res, req)
	}
	var out listing
	if err := decodeJSON(res, "", &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// milliseconds turns a JSON number of milliseconds into a duration.
func milliseconds(n json.Number) time.Duration {
	f, err := n.Float64()
	if err != nil {
		return 0
	}
	return time.Duration(f * float64(time.Millisecond))
}
