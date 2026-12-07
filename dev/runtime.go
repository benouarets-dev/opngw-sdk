package dev

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	opngw "github.com/benouarets-dev/opngw-sdk"
)

// Binding is one binding of the dev runtime.
type Binding struct {
	Kind opngw.Kind

	// File is a SQLite binding's database file; default <Dir>/<name>.sqlite, or an in-memory
	// database without Dir.
	File string

	// Versioning keeps every version of a bucket's objects (opngw ADR-0107, "Enabled").
	Versioning bool

	// Consumer delivers a queue's messages to the runtime's invocations target in batches, as
	// opngw's dispatcher does; without it the queue is pulled. Retries, RetryDelay and
	// DeadLetter of the consumer apply to pulled messages too.
	Consumer *Consumer
	// DeliveryDelay delays every message of a queue that names no delay of its own.
	DeliveryDelay time.Duration

	// Workflow is a workflow binding's workflow name in each call; default the binding's name.
	Workflow string
	// Retries is the workflow component's workflow.retries; nil means 3.
	Retries *int

	// Target (a URL) or Handler is what a service binding reaches.
	Target  string
	Handler http.Handler

	// ConnectionString (and OwnerConnectionString for role=owner) is what a PostgreSQL binding
	// answers.
	ConnectionString      string
	OwnerConnectionString string

	// AllowedSenderAddresses are the senders an email binding allows (addresses, or domains for
	// any address there); empty allows any. Every message is kept (<Dir>/email/<name>/<id>.eml,
	// else in memory) and logged instead of sent.
	AllowedSenderAddresses []string
	// DestinationAddress is the one recipient every message of an email binding must go to; it
	// excludes AllowedDestinationAddresses.
	DestinationAddress string
	// AllowedDestinationAddresses are the recipients an email binding allows; empty allows any.
	AllowedDestinationAddresses []string

	// Dimensions (1–1536) fix a vector index's dimensions (kind vectorize, opngw ADR-0126); 0
	// lets the first write fix them. Metric is cosine (the default), euclidean or dot-product.
	// MetadataIndexes are the manifest's metadata indexes, property (a dot path) to type
	// (string, number or boolean): what a query's returnMetadata "indexed" returns. Vectors are
	// kept in the state database and searched exhaustively.
	Dimensions      int
	Metric          string
	MetadataIndexes map[string]string

	// Dataset is an Analytics Engine binding's dataset (kind analytics_engine, opngw ADR-0140);
	// default the binding's name. Data points are kept in the state database's data_points.
	Dataset string
}

// Consumer is a queue's consumer (the manifest's triggers.queues entry).
type Consumer struct {
	// BatchSize is 1–100; default 10.
	BatchSize int
	// Retries is how often a message is retried before it is dead; nil means 3.
	Retries *int
	// RetryDelay delays a retried message that names no delay of its own.
	RetryDelay time.Duration
	// DeadLetter is the queue that dead messages move to; without it they are deleted.
	DeadLetter string
}

// Options configure [Start].
type Options struct {
	// Dir keeps the state (state.sqlite for buckets, KV and queues; <name>.sqlite per SQLite
	// binding) across runs; empty keeps everything in memory. Workflow instances always live in
	// memory.
	Dir string
	// Bindings by name.
	Bindings map[string]Binding
	// Crons are cron expressions (five fields, UTC) fired at the invocations target.
	Crons []string
	// Invocations is the component in this process that cron fires, queue batches and workflow
	// calls reach (scheduled, queue and workflows handlers).
	Invocations *opngw.Invocations
	// Target is a component's URL (for example a container's http://localhost:8080) that
	// answers POST /.opngw/v1/{scheduled,queue,workflow}, when Invocations is nil.
	Target string
	// Token is the invocation token sent as a bearer; default OPNGW_INVOCATION_TOKEN, else
	// Invocations.Token, else a random one (also set as Invocations.Token when that is empty).
	Token string
	// Clock is the runtime's time; default the real clock. A virtual clock (NewClock) lets tests
	// move time with Advance and Drain.
	Clock *Clock
	// Addr is where the bindings RPC listens; default 127.0.0.1:0 (a free loopback port). Use
	// 0.0.0.0:<port> to serve containers on another network.
	Addr string
}

type binding struct {
	name   string
	config Binding
	sqlite *sqliteDB
	engine *WorkflowEngine
	// mailbox keeps an email binding's messages.
	mailbox *mailbox
	// vectors are a vector index's settings.
	vectors *vectorIndex
}

func (b *binding) queueSettings() queueSettings {
	s := queueSettings{retries: 3, deliveryDelay: b.config.DeliveryDelay}
	if c := b.config.Consumer; c != nil {
		if c.Retries != nil {
			s.retries = *c.Retries
		}
		s.retryDelay, s.deadLetter = c.RetryDelay, c.DeadLetter
	}
	return s
}

// Runtime is a local opngw for development and tests: SQLite bindings on files or in memory, a
// bucket with conditions, ranges, metadata and versions, KV with expiration, queues with
// consumers, retries and dead-letter queues, a workflow engine, cron, service, PostgreSQL,
// email, vector index and images bindings (images low fidelity: headers read, images passed
// through; browser, stream and media listed but answered 501 unsupported_in_dev), all behind a bindings RPC server, so the SDK in this process
// ([Runtime.Env]), any other SDK, or a container (OPNGW_BINDINGS_URL from [Runtime.Environ]) uses
// it unchanged.
type Runtime struct {
	opts     Options
	clock    *Clock
	state    *state
	token    string
	crons    []*Cron
	listener net.Listener
	server   *http.Server
	url      string

	mu       sync.Mutex
	bindings map[string]*binding
	fired    map[string]time.Time
	kick     chan struct{}
	closed   bool
}

// Start opens the runtime's state and serves its bindings RPC.
func Start(opts Options) (*Runtime, error) {
	r := &Runtime{opts: opts, clock: opts.Clock, bindings: map[string]*binding{}, fired: map[string]time.Time{}, kick: make(chan struct{}, 1)}
	if r.clock == nil {
		r.clock = RealClock()
	}
	for _, expr := range opts.Crons {
		c, err := ParseCron(expr)
		if err != nil {
			return nil, err
		}
		r.crons = append(r.crons, c)
	}
	r.token = opts.Token
	if r.token == "" {
		r.token = os.Getenv(opngw.TokenVariable)
	}
	if r.token == "" && opts.Invocations != nil {
		r.token = opts.Invocations.Token
	}
	if r.token == "" {
		var b [24]byte
		_, _ = rand.Read(b[:])
		r.token = hex.EncodeToString(b[:])
	}
	if inv := opts.Invocations; inv != nil && inv.Token == "" && os.Getenv(opngw.TokenVariable) != r.token {
		inv.Token = r.token
	}
	st, err := openState(opts.Dir, r.clock.Now)
	if err != nil {
		return nil, err
	}
	r.state = st
	names := make([]string, 0, len(opts.Bindings))
	for name := range opts.Bindings {
		names = append(names, name)
	}
	sort.Strings(names)
	for _, name := range names {
		if err := r.add(name, opts.Bindings[name]); err != nil {
			r.Close()
			return nil, err
		}
	}
	addr := opts.Addr
	if addr == "" {
		addr = "127.0.0.1:0"
	}
	r.listener, err = net.Listen("tcp", addr)
	if err != nil {
		r.Close()
		return nil, fmt.Errorf("dev: listen %s: %w", addr, err)
	}
	host := r.listener.Addr().String()
	if tcp, ok := r.listener.Addr().(*net.TCPAddr); ok && tcp.IP.IsUnspecified() {
		host = fmt.Sprintf("127.0.0.1:%d", tcp.Port)
	}
	r.url = "http://" + host
	r.server = &http.Server{Handler: r, ReadHeaderTimeout: 10 * time.Second}
	go func() { _ = r.server.Serve(r.listener) }()
	return r, nil
}

func (r *Runtime) add(name string, b Binding) error {
	if name == "" {
		return errors.New("dev: a binding needs a name")
	}
	nb := &binding{name: name, config: b}
	switch b.Kind {
	case opngw.KindSQLite:
		file := b.File
		if file == "" && r.opts.Dir != "" {
			file = filepath.Join(r.opts.Dir, name+".sqlite")
		}
		db, err := openDB(file)
		if err != nil {
			return fmt.Errorf("dev: binding %s: %w", name, err)
		}
		nb.sqlite = &sqliteDB{db: db}
	case opngw.KindWorkflow:
		nb.engine = r.workflowEngine(name, b)
	case opngw.KindEmail:
		if err := checkEmailPolicy(name, b); err != nil {
			return err
		}
		nb.mailbox = newMailbox()
	case opngw.KindVectorize:
		ix, err := newVectorIndex(name, b)
		if err != nil {
			return err
		}
		nb.vectors = ix
	case opngw.KindAnalyticsEngine:
		if nb.config.Dataset == "" {
			nb.config.Dataset = name
		}
	case opngw.KindBucket, opngw.KindKV, opngw.KindQueue, opngw.KindService, opngw.KindPostgres, opngw.KindImages:
	case opngw.KindBrowser, opngw.KindStream, opngw.KindMedia, opngw.KindRealtime:
		// Listed for discovery; their calls answer 501 unsupported_in_dev (ADR-0130, ADR-0131).
	default:
		return fmt.Errorf("dev: binding %s: kind %q is not served by the dev runtime", name, b.Kind)
	}
	if b.Consumer != nil && b.Kind != opngw.KindQueue {
		return fmt.Errorf("dev: binding %s: only a queue has a consumer", name)
	}
	r.mu.Lock()
	r.bindings[name] = nb
	r.mu.Unlock()
	return nil
}

func (r *Runtime) workflowEngine(name string, b Binding) *WorkflowEngine {
	workflow := b.Workflow
	if workflow == "" {
		workflow = name
	}
	opts := WorkflowEngineOptions{Name: workflow, Retries: b.Retries, Clock: r.clock}
	if inv := r.opts.Invocations; inv != nil {
		wf := inv.Workflows[workflow]
		if wf == nil {
			wf = inv.Workflow
		}
		if wf != nil {
			return NewWorkflowEngine(wf, opts)
		}
	}
	return NewWorkflowEngineCaller(func(ctx context.Context, body []byte) (int, []byte, error) {
		return r.invoke(ctx, opngw.WorkflowPath, body)
	}, opts)
}

func (r *Runtime) lookup(name string, kind opngw.Kind) (*binding, error) {
	r.mu.Lock()
	b, ok := r.bindings[name]
	r.mu.Unlock()
	if !ok {
		return nil, fail(404, "binding_not_found", "no binding "+name)
	}
	if b.config.Kind != kind {
		return nil, fail(409, "wrong_kind", fmt.Sprintf("%s is a %s binding", name, b.config.Kind))
	}
	return b, nil
}

func (r *Runtime) discovery() map[string]any {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := map[string]any{}
	for name, b := range r.bindings {
		entry := map[string]any{"kind": b.config.Kind}
		if b.config.Kind == opngw.KindWorkflow {
			entry["workflow"] = b.engine.name
		}
		if b.config.Kind == opngw.KindVectorize {
			entry["dimensions"], entry["metric"] = nil, b.vectors.metric
			if b.vectors.dimensions != 0 {
				entry["dimensions"] = b.vectors.dimensions
			}
		}
		if b.config.Kind == opngw.KindAnalyticsEngine {
			entry["dataset"] = b.config.Dataset
		}
		out[name] = entry
	}
	return out
}

// URL is the bindings RPC endpoint (OPNGW_BINDINGS_URL).
func (r *Runtime) URL() string { return r.url }

// Token is the invocation token the runtime sends (OPNGW_INVOCATION_TOKEN of the target).
func (r *Runtime) Token() string { return r.token }

// Clock returns the runtime's clock.
func (r *Runtime) Clock() *Clock { return r.clock }

// BindingsJSON is the value for OPNGW_BINDINGS.
func (r *Runtime) BindingsJSON() string {
	data, _ := json.Marshal(r.discovery())
	return string(data)
}

// Environ returns the variables a component (a container, another process) needs to use the
// runtime: OPNGW_BINDINGS_URL, OPNGW_BINDINGS and OPNGW_INVOCATION_TOKEN. A container reaches a
// runtime on the host through host.docker.internal: start it with Addr 0.0.0.0:<port> and
// replace the host of the URL.
func (r *Runtime) Environ() []string {
	return []string{
		"OPNGW_BINDINGS_URL=" + r.url,
		"OPNGW_BINDINGS=" + r.BindingsJSON(),
		opngw.TokenVariable + "=" + r.token,
	}
}

// Env returns an SDK environment whose bindings are the runtime's.
func (r *Runtime) Env() (*opngw.Env, error) {
	r.mu.Lock()
	configs := map[string]opngw.BindingConfig{}
	for name, b := range r.bindings {
		c := opngw.BindingConfig{Kind: b.config.Kind}
		if b.config.Kind == opngw.KindPostgres {
			c.ConnectionString = b.config.ConnectionString
		}
		configs[name] = c
	}
	r.mu.Unlock()
	return opngw.New(opngw.Options{URL: r.url, Bindings: configs, LookupEnv: func(string) (string, bool) { return "", false }})
}

// Workflow returns the engine of a workflow binding, or nil.
func (r *Runtime) Workflow(name string) *WorkflowEngine {
	b, err := r.lookup(name, opngw.KindWorkflow)
	if err != nil {
		return nil
	}
	return b.engine
}

// invoke sends an invocation to the target: the Invocations in this process or Target's URL.
func (r *Runtime) invoke(ctx context.Context, path string, body []byte) (int, []byte, error) {
	if r.opts.Invocations == nil && r.opts.Target == "" {
		return 0, nil, errors.New("dev: no invocations target (Options.Invocations or Options.Target)")
	}
	var req *http.Request
	var err error
	if r.opts.Invocations != nil {
		req = httptest.NewRequestWithContext(ctx, http.MethodPost, path, bytes.NewReader(body))
	} else {
		req, err = http.NewRequestWithContext(ctx, http.MethodPost, strings.TrimRight(r.opts.Target, "/")+path, bytes.NewReader(body))
		if err != nil {
			return 0, nil, err
		}
	}
	req.Header.Set("content-type", "application/json")
	req.Header.Set("authorization", "Bearer "+r.token)
	if r.opts.Invocations != nil {
		rec := httptest.NewRecorder()
		r.opts.Invocations.ServeHTTP(rec, req)
		return rec.Code, rec.Body.Bytes(), nil
	}
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		return 0, nil, err
	}
	defer res.Body.Close()
	data, err := io.ReadAll(io.LimitReader(res.Body, 4<<20))
	return res.StatusCode, data, err
}

// Scheduled fires a cron trigger now, as opngw's scheduler does (POST /.opngw/v1/scheduled).
func (r *Runtime) Scheduled(ctx context.Context, cron string) error {
	return r.fire(ctx, cron, r.clock.Now().Truncate(time.Minute))
}

func (r *Runtime) fire(ctx context.Context, cron string, at time.Time) error {
	body, _ := json.Marshal(map[string]any{"cron": cron, "scheduled_time": at.UnixMilli()})
	status, reply, err := r.invoke(ctx, opngw.ScheduledPath, body)
	if err != nil {
		return fmt.Errorf("dev: cron %q: %w", cron, err)
	}
	if status != 200 {
		return fmt.Errorf("dev: cron %q: status %d: %s", cron, status, reply)
	}
	return nil
}

// Delivery is what one queue batch came to.
type Delivery struct {
	Messages, Acked, Retried int
	// Error is the handler's error, or why the call failed.
	Error string
}

// DeliverQueue hands one batch of a queue with a consumer to the invocations target, with
// opngw's semantics: ids in neither ack nor retry are acknowledged, any answer but 200 retries
// the whole batch, a message retried after its last allowed attempt moves to the dead-letter
// queue. Without visible messages it returns a zero Delivery.
func (r *Runtime) DeliverQueue(ctx context.Context, name string) (Delivery, error) {
	b, err := r.lookup(name, opngw.KindQueue)
	if err != nil {
		return Delivery{}, err
	}
	if b.config.Consumer == nil {
		return Delivery{}, fmt.Errorf("dev: queue %s has no consumer", name)
	}
	size := b.config.Consumer.BatchSize
	if size <= 0 {
		size = 10
	}
	settings := b.queueSettings()
	msgs, err := r.state.queuePull(name, min(size, 100), 15*time.Minute, settings)
	if err != nil || len(msgs) == 0 {
		return Delivery{}, err
	}
	leases := map[string]string{}
	wire := make([]pulled, len(msgs))
	for i, m := range msgs {
		leases[m.ID] = m.LeaseID
		wire[i] = m
		wire[i].LeaseID = ""
	}
	body, _ := json.Marshal(map[string]any{"version": 1, "queue": name, "messages": wire})
	status, reply, callErr := r.invoke(ctx, opngw.QueuePath, body)
	var answer opngw.QueueAnswer
	d := Delivery{Messages: len(msgs)}
	switch {
	case callErr != nil:
		d.Error = callErr.Error()
	case status != 200:
		d.Error = fmt.Sprintf("status %d: %s", status, reply)
	default:
		if err := json.Unmarshal(reply, &answer); err != nil {
			d.Error = "the answer is not a queue answer"
		}
	}
	var acks []string
	var retries []queueRetry
	if d.Error != "" {
		for _, m := range msgs {
			retries = append(retries, queueRetry{LeaseID: m.LeaseID})
		}
	} else {
		d.Error = answer.Error
		retried := map[string]bool{}
		for _, rt := range answer.Retry {
			if lease, ok := leases[rt.ID]; ok && !retried[rt.ID] {
				retried[rt.ID] = true
				retries = append(retries, queueRetry{LeaseID: lease, DelaySeconds: rt.DelaySeconds})
			}
		}
		for _, m := range msgs {
			if !retried[m.ID] {
				acks = append(acks, m.LeaseID)
			}
		}
	}
	d.Acked, d.Retried, err = r.state.queueAck(name, acks, retries, settings)
	return d, err
}

// Tick does the work that is due at the runtime's time, once: cron fires of the current minute,
// one batch per queue with a consumer and visible messages, and one call of every due workflow
// instance. It returns whether it did anything and the errors it met (a failed fire or batch
// does not stop the others).
func (r *Runtime) Tick(ctx context.Context) (bool, error) {
	var errs []error
	did := false
	now := r.clock.Now()
	minute := now.Truncate(time.Minute)
	for _, c := range r.crons {
		r.mu.Lock()
		last, seen := r.fired[c.expr]
		r.fired[c.expr] = minute
		r.mu.Unlock()
		// The first tick only notes the minute: a fire is due at the start of its minute.
		if !seen {
			continue
		}
		for t := last.Add(time.Minute); !t.After(minute); t = t.Add(time.Minute) {
			if minute.Sub(t) > 5*time.Minute {
				continue // opngw catches up fires of the last five minutes only
			}
			if c.Matches(t) {
				did = true
				errs = append(errs, r.fire(ctx, c.expr, t))
			}
		}
	}
	r.mu.Lock()
	var queues []string
	var engines []*WorkflowEngine
	for name, b := range r.bindings {
		if b.config.Consumer != nil {
			queues = append(queues, name)
		}
		if b.engine != nil {
			engines = append(engines, b.engine)
		}
	}
	r.mu.Unlock()
	sort.Strings(queues)
	for _, q := range queues {
		d, err := r.DeliverQueue(ctx, q)
		if err != nil {
			errs = append(errs, err)
		}
		if d.Messages > 0 {
			did = true
		}
	}
	for _, e := range engines {
		n, err := e.RunDue(ctx)
		errs = append(errs, err)
		did = did || n > 0
	}
	return did, errors.Join(errs...)
}

// nextDue is the earliest time something becomes due (delayed or retried messages of queues with
// a consumer, sleeping or retrying workflow instances), if any.
func (r *Runtime) nextDue() (time.Time, bool) {
	var next time.Time
	found := false
	consider := func(t time.Time) {
		if !found || t.Before(next) {
			next, found = t, true
		}
	}
	r.mu.Lock()
	var queues []string
	var engines []*WorkflowEngine
	for name, b := range r.bindings {
		if b.config.Consumer != nil {
			queues = append(queues, name)
		}
		if b.engine != nil {
			engines = append(engines, b.engine)
		}
	}
	r.mu.Unlock()
	for _, q := range queues {
		r.state.mu.Lock()
		var at *int64
		_ = r.state.db.QueryRow("SELECT min(CASE WHEN lease IS NULL THEN visible_at ELSE lease_until END) FROM messages WHERE queue = ?", q).Scan(&at)
		r.state.mu.Unlock()
		if at != nil {
			consider(time.UnixMilli(*at))
		}
	}
	for _, e := range engines {
		for _, inst := range e.Instances() {
			status := inst.Status()
			if ended(status) || status == WorkflowPaused || status == WorkflowWaiting {
				continue
			}
			if t, ok := inst.NextAt(); ok {
				consider(t)
			}
		}
	}
	return next, found
}

// Drain does all work until nothing is left but waits for events and future cron fires: it
// ticks, and on a virtual clock moves the clock to the next delayed message, retry or sleep.
// On the real clock it stops when nothing is due now. maxTicks bounds the loop (0 means 10,000).
func (r *Runtime) Drain(ctx context.Context, maxTicks int) error {
	if maxTicks <= 0 {
		maxTicks = 10_000
	}
	var errs []error
	for n := 0; n < maxTicks; n++ {
		if err := ctx.Err(); err != nil {
			return err
		}
		did, err := r.Tick(ctx)
		if err != nil {
			errs = append(errs, err)
		}
		if did {
			continue
		}
		next, ok := r.nextDue()
		if !ok || !r.clock.Virtual() || !next.After(r.clock.Now()) {
			return errors.Join(errs...)
		}
		r.clock.Set(next)
	}
	return errors.Join(append(errs, fmt.Errorf("dev: Drain did not settle within %d ticks", maxTicks))...)
}

func (r *Runtime) wake() {
	select {
	case r.kick <- struct{}{}:
	default:
	}
}

// Run ticks every 250 ms (and at once after a send, a new instance or an event) until ctx ends:
// what opngw's control plane and runners do, in this process.
func (r *Runtime) Run(ctx context.Context) error {
	ticker := time.NewTicker(250 * time.Millisecond)
	defer ticker.Stop()
	for {
		if _, err := r.Tick(ctx); err != nil && ctx.Err() == nil {
			fmt.Fprintln(os.Stderr, "opngw dev:", err)
		}
		select {
		case <-ctx.Done():
			return nil
		case <-ticker.C:
		case <-r.kick:
		}
	}
}

// Close stops the server and closes the databases.
func (r *Runtime) Close() error {
	r.mu.Lock()
	if r.closed {
		r.mu.Unlock()
		return nil
	}
	r.closed = true
	bindings := r.bindings
	r.mu.Unlock()
	var errs []error
	if r.server != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		errs = append(errs, r.server.Shutdown(ctx))
		cancel()
	}
	for _, b := range bindings {
		if b.sqlite != nil {
			errs = append(errs, b.sqlite.db.Close())
		}
	}
	if r.state != nil {
		errs = append(errs, r.state.db.Close())
	}
	return errors.Join(errs...)
}
