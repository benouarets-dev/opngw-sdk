package opngw

// Service bindings (opngw ADR-0087): an HTTP request to another application's component of the
// same tenant, without a public route, like a Workers service binding. The request goes through
// the bindings proxy (ANY /v1/service/{name}/{path}) and over the gateways to a ready instance
// of the target, which sees host: <component> and x-opngw-caller: <application id>/<environment>.

import (
	"net/http"
	"net/url"
	"strings"
)

// serviceFailures are the codes only the proxy answers on a service call; every other answer
// is the target's.
var serviceFailures = map[string]bool{
	"binding_not_found": true,
	"wrong_kind":        true,
	"unknown_call":      true,
	"invalid":           true,
	"unavailable":       true,
	"timeout":           true,
}

// Service is a service binding. It is safe for concurrent use.
//
//	payments, err := env.Service("payments")
//	req, _ := http.NewRequestWithContext(ctx, "POST", "http://payments/charges", body)
//	res, err := payments.Do(req)
//
// Service implements [http.RoundTripper], so any HTTP client can use it:
// payments.Client().Get("http://payments/health").
type Service struct {
	name   string
	base   *url.URL // the proxy's /v1/service/{name}, or a local target
	viaRPC bool
	client *http.Client
}

// Service returns the service binding of that name. It fails with ErrBindingNotFound or
// ErrWrongKind.
func (e *Env) Service(name string) (*Service, error) {
	b, err := e.binding(name, KindService, func(c BindingConfig) (any, error) {
		client := e.client
		if client == nil {
			client = defaultClient
		}
		if c.Target != "" {
			base, err := url.Parse(strings.TrimRight(c.Target, "/"))
			if err != nil || base.Scheme == "" || base.Host == "" {
				return nil, newError(name, "invalid", "the service binding's target is not an absolute URL", ErrConfiguration)
			}
			return &Service{name: name, base: base, client: client}, nil
		}
		r, err := e.rpc(name, c.URL)
		if err != nil {
			return nil, err
		}
		base, err := url.Parse(r.base + "/v1/service/" + url.PathEscape(name))
		if err != nil {
			return nil, newError(name, "invalid", "the bindings URL is invalid", ErrConfiguration)
		}
		return &Service{name: name, base: base, viaRPC: true, client: client}, nil
	})
	if err != nil {
		return nil, err
	}
	return b.(*Service), nil
}

// Name returns the binding's name.
func (s *Service) Name() string { return s.name }

// Do sends req to the bound component. Only the path and query of req.URL count (its scheme and
// host are ignored: http://payments/charges is the usual form); the method, header and body are
// passed on and the body streams. Redirects are not followed. The target's answers, error
// statuses included, come back as they are; failures of the binding itself are an *Error:
// ErrBindingNotFound, ErrWrongKind, or ErrUnavailable when no instance of the target became
// ready within 30 s or the proxy was not reached. The caller closes the answer's body.
func (s *Service) Do(req *http.Request) (*http.Response, error) {
	out := req.Clone(req.Context())
	target := *s.base
	path := req.URL.EscapedPath()
	if path == "" {
		path = "/"
	}
	target.Path = s.base.Path + req.URL.Path
	target.RawPath = s.base.EscapedPath() + path
	if target.Path == "" {
		target.Path = "/"
	}
	target.RawQuery = req.URL.RawQuery
	target.Fragment = ""
	out.URL = &target
	out.Host = ""
	out.RequestURI = ""
	client := *s.client
	client.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	res, err := client.Do(out)
	if err != nil {
		return nil, networkError(req.Context(), s.name, err)
	}
	if s.viaRPC {
		if code := res.Header.Get(errorHeader); serviceFailures[code] {
			return nil, responseError(res, call{binding: s.name, method: req.Method})
		}
	}
	return res, nil
}

// RoundTrip implements [http.RoundTripper] with [Service.Do].
func (s *Service) RoundTrip(req *http.Request) (*http.Response, error) { return s.Do(req) }

// Client returns an HTTP client that sends every request through the binding, whatever its
// host. It follows redirects as any client does (each through the binding).
func (s *Service) Client() *http.Client { return &http.Client{Transport: s} }
