package opngw

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"sort"
	"strings"
	"sync"
)

// Kind is the kind of a binding.
type Kind string

// The kinds of bindings this SDK uses.
const (
	KindSQLite   Kind = "sqlite"
	KindBucket   Kind = "bucket"
	KindPostgres Kind = "postgres"
	KindService  Kind = "service"
	KindKV       Kind = "kv"
	KindQueue    Kind = "queue"
	KindWorkflow Kind = "workflow"
	// KindEmail is an email binding (opngw ADR-0108): [Env.Email].
	KindEmail Kind = "email"
	// KindVectorize is a vector index like Cloudflare Vectorize (opngw ADR-0126):
	// [Env.Vectorize].
	KindVectorize Kind = "vectorize"
	// KindImages is an images binding like Cloudflare's (opngw ADR-0131): [Env.Images].
	KindImages Kind = "images"
	// KindBrowser is a headless browser binding like Cloudflare Browser Rendering (opngw
	// ADR-0130): [Env.Browser].
	KindBrowser Kind = "browser"
	// KindStream is a video streaming binding like Cloudflare's stream binding (opngw ADR-0131
	// §7): [Env.Stream].
	KindStream Kind = "stream"
	// KindMedia is a media transformations binding like Cloudflare's media binding (opngw
	// ADR-0131 §7): [Env.Media].
	KindMedia Kind = "media"
	// KindRealtime is a realtime binding: TURN credentials, SFU calls and meetings (opngw
	// ADR-0156).
	KindRealtime Kind = "realtime"
	// KindAnalyticsEngine is an Analytics Engine dataset like Cloudflare's
	// analytics_engine_datasets (opngw ADR-0140): [Env.AnalyticsEngine].
	KindAnalyticsEngine Kind = "analytics_engine"
	// KindDurableObject is a Durable Object namespace (opngw ADR-0091, ADR-0121):
	// [Env.DurableObject].
	KindDurableObject Kind = "durable_object"
)

// BindingConfig says how one binding is reached. An entry of OPNGW_BINDINGS decodes into it
// (the JSON names are those of the TypeScript SDK, so one local configuration serves both).
// Kind alone uses the bindings RPC, which is what the runner injects; the other fields are for
// local development and tests.
type BindingConfig struct {
	Kind Kind `json:"kind"`
	// URL overrides the bindings RPC endpoint (OPNGW_BINDINGS_URL) for this binding.
	URL string `json:"url,omitempty"`

	// PostgreSQL: the application role's connection values, which OPNGW_BINDINGS carries for
	// PostgreSQL entries. Password comes from OPNGW_BINDING_<NAME>_PASSWORD. With all of them
	// set, the connection string is built without a call.
	Host     string `json:"host,omitempty"`
	Port     int    `json:"port,omitempty"`
	Database string `json:"database,omitempty"`
	User     string `json:"user,omitempty"`
	Password string `json:"-"`
	// ConnectionString points a PostgreSQL binding at a server reached directly, e.g. a local
	// container (postgres://user:password@host:port/database).
	ConnectionString string `json:"connectionString,omitempty"`

	// QueryURL and Token reach a SQLite database through a database node's query API directly
	// (ADR-0064; the manifest's <r>-url and <r>-token values).
	QueryURL string `json:"queryUrl,omitempty"`
	Token    string `json:"token,omitempty"`

	// Target points a service binding at a server reached directly, e.g. the other
	// application running locally (http://localhost:8081); the request's path and query are
	// appended to it.
	Target string `json:"target,omitempty"`

	// ClassName and Component describe a Durable Object namespace (KindDurableObject): the class
	// and the component whose class it is; Runtime is where it runs ("isolate" or "container")
	// and UniqueKey its storage key, from which the SDK computes object ids (ADR-0121 §6).
	ClassName string `json:"class_name,omitempty"`
	Component string `json:"component,omitempty"`
	Runtime   string `json:"runtime,omitempty"`
	UniqueKey string `json:"unique_key,omitempty"`

	// File (a SQLite binding on a local file, ":memory:" for an in-memory database) and Memory
	// (an in-memory bucket, KV namespace or queue) are local targets for development and tests.
	// The dev runtime serves them: import github.com/benouarets-dev/opngw-sdk/dev (it registers
	// itself with RegisterLocalTargets); without it they fail with ErrConfiguration.
	File   string `json:"file,omitempty"`
	Memory bool   `json:"memory,omitempty"`

	// Dataset is an Analytics Engine binding's dataset (KindAnalyticsEngine); the dev runtime
	// defaults it to the binding's name.
	Dataset string `json:"dataset,omitempty"`
}

// Options configure [New].
type Options struct {
	// URL is the bindings RPC endpoint; default OPNGW_BINDINGS_URL.
	URL string
	// Bindings are added to (and override) the entries of OPNGW_BINDINGS.
	Bindings map[string]BindingConfig
	// HTTPClient sends the RPC calls; default a client that ignores HTTP_PROXY and has no
	// overall timeout (bodies stream: bound calls with their context).
	HTTPClient *http.Client
	// LookupEnv reads the environment; default os.LookupEnv.
	LookupEnv func(string) (string, bool)
}

// Env is the set of bindings of an environment. It is safe for concurrent use; bindings are
// built on first use and kept.
type Env struct {
	url    string
	client *http.Client
	lookup func(string) (string, bool)

	mu       sync.Mutex
	configs  map[string]BindingConfig
	bindings map[string]any
	rpcs     map[string]*rpc
}

// FromEnv builds the environment's bindings from OPNGW_BINDINGS_URL and OPNGW_BINDINGS, the
// variables the runner injects into every component. It makes no call; a binding that is not
// there fails when it is asked for.
func FromEnv() (*Env, error) { return New(Options{}) }

// New builds an Env from the process environment and opts.
func New(opts Options) (*Env, error) {
	lookup := opts.LookupEnv
	if lookup == nil {
		lookup = os.LookupEnv
	}
	e := &Env{
		client:   opts.HTTPClient,
		lookup:   lookup,
		configs:  map[string]BindingConfig{},
		bindings: map[string]any{},
		rpcs:     map[string]*rpc{},
	}
	e.url = opts.URL
	if e.url == "" {
		e.url, _ = lookup("OPNGW_BINDINGS_URL")
	}
	if text, ok := lookup("OPNGW_BINDINGS"); ok && strings.TrimSpace(text) != "" {
		parsed, err := ParseBindings(text)
		if err != nil {
			return nil, err
		}
		for name, c := range parsed {
			e.configs[name] = c
		}
	}
	for name, c := range opts.Bindings {
		e.configs[name] = c
	}
	return e, nil
}

// ParseBindings parses the value of OPNGW_BINDINGS: {"<name>": {"kind": …}, …}.
func ParseBindings(text string) (map[string]BindingConfig, error) {
	var raw map[string]json.RawMessage
	if err := json.Unmarshal([]byte(text), &raw); err != nil || raw == nil {
		return nil, newError("", "invalid", "OPNGW_BINDINGS is not a JSON object", ErrConfiguration)
	}
	out := make(map[string]BindingConfig, len(raw))
	for name, value := range raw {
		var c BindingConfig
		if err := json.Unmarshal(value, &c); err != nil || c.Kind == "" {
			return nil, newError(name, "invalid", "OPNGW_BINDINGS: the entry has no kind or is not valid", ErrConfiguration)
		}
		out[name] = c
	}
	return out, nil
}

// PasswordVariable is the variable that carries a PostgreSQL entry's password:
// OPNGW_BINDING_<NAME>_PASSWORD, the name in upper case with - as _.
func PasswordVariable(name string) string {
	upper := strings.ToUpper(strings.NewReplacer("-", "_", ".", "_").Replace(name))
	return "OPNGW_BINDING_" + upper + "_PASSWORD"
}

// Names returns the names of the configured bindings, sorted.
func (e *Env) Names() []string {
	e.mu.Lock()
	defer e.mu.Unlock()
	names := make([]string, 0, len(e.configs))
	for name := range e.configs {
		names = append(names, name)
	}
	sort.Strings(names)
	return names
}

// Kind returns the kind of a binding, and whether there is one of that name.
func (e *Env) Kind(name string) (Kind, bool) {
	e.mu.Lock()
	defer e.mu.Unlock()
	c, ok := e.configs[name]
	return c.Kind, ok
}

// Discover asks the proxy for the environment's bindings (GET /v1/bindings) and adds those not
// configured yet. Useful where OPNGW_BINDINGS is missing; an application's own PostgreSQL
// instance is only in OPNGW_BINDINGS, never in the answer.
func (e *Env) Discover(ctx context.Context) error {
	r, err := e.rpc("", "")
	if err != nil {
		return err
	}
	found, err := r.listBindings(ctx)
	if err != nil {
		return err
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	for name, c := range found.Bindings {
		if _, ok := e.configs[name]; !ok {
			e.configs[name] = c
		}
	}
	return nil
}

// rpc returns the RPC client for an endpoint override, or the environment's endpoint.
func (e *Env) rpc(name, override string) (*rpc, error) {
	url := override
	if url == "" {
		url = e.url
	}
	if url == "" {
		return nil, newError(name, "not_configured",
			"OPNGW_BINDINGS_URL is not set; outside opngw, configure the binding locally (Options.Bindings or an OPNGW_BINDINGS entry with connectionString or queryUrl)",
			ErrConfiguration)
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	r, ok := e.rpcs[url]
	if !ok {
		r = newRPC(url, e.client)
		e.rpcs[url] = r
	}
	return r, nil
}

var (
	localMu      sync.Mutex
	localTargets func(name string, c BindingConfig) (string, error)
)

// RegisterLocalTargets installs what serves bindings configured with File or Memory: serve
// returns the URL of a bindings RPC endpoint that holds the binding (under the same name). The
// dev runtime (github.com/benouarets-dev/opngw-sdk/dev) registers itself when imported.
func RegisterLocalTargets(serve func(name string, c BindingConfig) (url string, err error)) {
	localMu.Lock()
	defer localMu.Unlock()
	localTargets = serve
}

func registeredLocalTargets() func(string, BindingConfig) (string, error) {
	localMu.Lock()
	defer localMu.Unlock()
	return localTargets
}

// binding returns the cached binding of that name or builds it with build.
func (e *Env) binding(name string, kind Kind, build func(BindingConfig) (any, error)) (any, error) {
	e.mu.Lock()
	c, ok := e.configs[name]
	cached, isCached := e.bindings[name]
	known := make([]string, 0, len(e.configs))
	for n := range e.configs {
		known = append(known, n)
	}
	e.mu.Unlock()
	if !ok {
		sort.Strings(known)
		msg := "no binding of that name; this environment has no bindings (OPNGW_BINDINGS is not set)"
		if len(known) > 0 {
			msg = "no binding of that name; this environment has " + strings.Join(known, ", ")
		}
		return nil, newError(name, "binding_not_found", msg, ErrBindingNotFound)
	}
	if c.Kind != kind {
		return nil, newError(name, "wrong_kind", fmt.Sprintf("it is a %s binding, not %s", c.Kind, kind), ErrWrongKind)
	}
	if isCached {
		return cached, nil
	}
	if c.File != "" || c.Memory {
		serve := registeredLocalTargets()
		if serve == nil {
			return nil, newError(name, "unsupported", "local files and in-memory bindings need the dev runtime: import _ \"github.com/benouarets-dev/opngw-sdk/dev\"", ErrConfiguration)
		}
		url, err := serve(name, c)
		if err != nil {
			return nil, newError(name, "unsupported", err.Error(), ErrConfiguration)
		}
		c.URL, c.File, c.Memory = url, "", false
	}
	b, err := build(c)
	if err != nil {
		return nil, err
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	if cached, ok := e.bindings[name]; ok {
		return cached, nil
	}
	e.bindings[name] = b
	return b, nil
}

// SQLite returns the SQLite binding of that name (D1-like). It fails with ErrBindingNotFound or
// ErrWrongKind.
func (e *Env) SQLite(name string) (*SQLite, error) {
	b, err := e.binding(name, KindSQLite, func(c BindingConfig) (any, error) {
		if c.QueryURL != "" {
			return &SQLite{name: name, exec: &directSQLite{url: c.QueryURL, token: c.Token, client: e.client}}, nil
		}
		return &SQLite{name: name, exec: &rpcSQLite{env: e, name: name, override: c.URL}}, nil
	})
	if err != nil {
		return nil, err
	}
	return b.(*SQLite), nil
}
