// Package objects runs Durable Object classes written in Go in a class host (opngw ADR-0121):
// the component's program, run once more by the runner with OPNGW_OBJECT_HOST=1, hosting the
// classes of the environment's namespaces whose component it is.
//
//	type Counter struct{ state *objects.State }
//
//	func NewCounter(state *objects.State, env *opngw.Env) objects.DurableObject {
//		return &Counter{state: state}
//	}
//
//	// Increment is the RPC method "increment" (stub.increment(…) in JavaScript).
//	func (c *Counter) Increment(ctx context.Context, by int) (int, error) {
//		var n int
//		if _, err := c.state.Storage().Get("count", &n); err != nil {
//			return 0, err
//		}
//		n += by
//		return n, c.state.Storage().Put("count", n)
//	}
//
//	env, _ := opngw.FromEnv()
//	classes := objects.New(env).Register("Counter", NewCounter)
//	http.ListenAndServe(":8080", &opngw.Invocations{Objects: classes, Next: app})
//
// The registry serves the object protocol (ADR-0121 §4) under /.opngw/v1/objects with the
// invocation token: the registry of classes, the alarms, and the events fetch, RPC, alarm and
// WebSocket message, close and error. Storage is one SQLite file per object in workerd's layout
// (ADR-0121 §5), under OPNGW_OBJECTS_DIR or /var/lib/opngw-objects.
//
// This is a module of its own (with the pure-Go SQLite driver modernc.org/sqlite), so the SDK's
// main module stays without dependencies.
package objects

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"runtime/debug"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	opngw "github.com/benouarets-dev/opngw-sdk"
)

// DurableObject is an instance of a class. Its exported methods are its RPC methods, named with
// the first letter lowercased (Increment → "increment"); each may take a context.Context first
// and return a value, an error, or both. The handlers of the platform are optional interfaces:
// [Fetcher], [Alarmer], [WebSocketMessageHandler], [WebSocketCloseHandler] and
// [WebSocketErrorHandler]; their methods are no RPC methods.
type DurableObject any

// Constructor makes an instance on the object's first event. It may call
// [State.BlockConcurrencyWhile] to hold the first event until its setup is done.
type Constructor func(state *State, env *opngw.Env) DurableObject

// Fetcher answers the object's fetch events. Its request carries the caller's method, URL,
// header and body; its context carries the event's object chain, so calls made with it reach
// objects of the chain at once.
type Fetcher interface {
	Fetch(w http.ResponseWriter, r *http.Request)
}

// AlarmInfo describes an alarm event.
type AlarmInfo struct {
	// RetryCount is how often this alarm was retried before (0 on its first run).
	RetryCount int
	// IsRetry reports whether this is a retry after alarm() failed.
	IsRetry bool
}

// Alarmer runs the object's alarm. An error leaves the alarm in place, and the proxy retries it
// (2 s, 4 s, 8 s, … at most 6 times).
type Alarmer interface {
	Alarm(ctx context.Context, info AlarmInfo) error
}

// WebSocketMessageHandler receives the messages of the object's accepted WebSockets: message is
// a string (text) or a []byte (binary).
type WebSocketMessageHandler interface {
	WebSocketMessage(ctx context.Context, ws *WebSocket, message any) error
}

// WebSocketCloseHandler is told when a client closed one of the object's WebSockets.
type WebSocketCloseHandler interface {
	WebSocketClose(ctx context.Context, ws *WebSocket, code int, reason string, wasClean bool) error
}

// WebSocketErrorHandler is told when one of the object's WebSockets failed.
type WebSocketErrorHandler interface {
	WebSocketError(ctx context.Context, ws *WebSocket, err error) error
}

// Paths and headers of the object protocol (opngw ADR-0121 §4, §18).
const (
	headerNamespace     = "x-opngw-object-namespace"
	headerName          = "x-opngw-object-name"
	headerChain         = "x-opngw-object-chain"
	headerURL           = "x-opngw-object-url"
	headerAuthorization = "x-opngw-object-authorization"
	headerWebSocketID   = "x-opngw-websocket-id"
	headerAccept        = "x-opngw-websocket-accept"
	headerAlarm         = "x-opngw-alarm"
)

// DefaultDir is where the runner mounts the environment's objects directory.
const DefaultDir = "/var/lib/opngw-objects"

// Timings of instances, as workerd's.
var (
	evictAfter   = 10 * time.Second
	blockTimeout = 30 * time.Second
)

var objectID = regexp.MustCompile(`^[0-9a-f]{64}$`)

// Registry is the set of classes a class host serves; it implements [opngw.ObjectHost] for
// [opngw.Invocations]. It is safe for concurrent use.
type Registry struct {
	env     *opngw.Env
	dir     string
	mu      sync.Mutex
	classes map[string]Constructor
	live    map[string]*instance // "<unique key>/<id>" → instance
	metas   map[string]*sql.DB   // unique key → metadata.sqlite
	seen    map[string]bool      // unique keys that had events
}

// New returns an empty registry whose instances get env. The objects directory is
// OPNGW_OBJECTS_DIR, or /var/lib/opngw-objects.
func New(env *opngw.Env) *Registry {
	dir := os.Getenv("OPNGW_OBJECTS_DIR")
	if dir == "" {
		dir = DefaultDir
	}
	return &Registry{
		env: env, dir: dir, classes: map[string]Constructor{}, live: map[string]*instance{},
		metas: map[string]*sql.DB{}, seen: map[string]bool{},
	}
}

// Register adds a class under its name (the manifest's class_name) and returns the registry, so
// registrations chain. Registering a name again replaces it.
func (r *Registry) Register(name string, ctor Constructor) *Registry {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.classes[name] = ctor
	return r
}

// Classes returns the registered class names, sorted.
func (r *Registry) Classes() []string {
	r.mu.Lock()
	defer r.mu.Unlock()
	names := make([]string, 0, len(r.classes))
	for n := range r.classes {
		names = append(names, n)
	}
	sort.Strings(names)
	return names
}

// Close evicts every instance and closes the namespaces' metadata databases.
func (r *Registry) Close() error {
	r.mu.Lock()
	live := r.live
	metas := r.metas
	r.live = map[string]*instance{}
	r.metas = map[string]*sql.DB{}
	r.mu.Unlock()
	for _, inst := range live {
		inst.close()
	}
	for _, db := range metas {
		_ = db.Close()
	}
	return nil
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("content-type", "application/json")
	w.WriteHeader(status)
	enc := json.NewEncoder(w)
	enc.SetEscapeHTML(false)
	_ = enc.Encode(v)
}

func problem(w http.ResponseWriter, status int, code, message string) {
	writeJSON(w, status, map[string]any{"error": map[string]string{"code": code, "message": message}})
}

// exception is the JSON of a thrown error.
func exception(err error) map[string]any {
	name, message := "Error", err.Error()
	if oe, ok := err.(*opngw.ObjectError); ok {
		if oe.Name != "" {
			name = oe.Name
		}
		message = oe.Message
	}
	return map[string]any{"exception": map[string]string{"name": name, "message": message}}
}

// ServeObject implements [opngw.ObjectHost]: the object protocol, its token already checked.
func (r *Registry) ServeObject(w http.ResponseWriter, req *http.Request) {
	rest := strings.TrimPrefix(req.URL.EscapedPath(), opngw.ObjectsPath)
	switch rest {
	case "", "/":
		if req.Method != http.MethodGet {
			problem(w, http.StatusMethodNotAllowed, "method_not_allowed", "GET only")
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{
			"sdk":     map[string]string{"language": "go", "version": sdkVersion()},
			"classes": r.Classes(),
		})
		return
	case "/alarms":
		if req.Method != http.MethodGet {
			problem(w, http.StatusMethodNotAllowed, "method_not_allowed", "GET only")
			return
		}
		alarms, err := r.alarms()
		if err != nil {
			problem(w, http.StatusInternalServerError, "failed", err.Error())
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"alarms": alarms})
		return
	}
	parts := strings.SplitN(strings.TrimPrefix(rest, "/"), "/", 4)
	if len(parts) < 3 {
		problem(w, http.StatusNotFound, "unknown_call", "not an object protocol path")
		return
	}
	class, _ := url.PathUnescape(parts[0])
	id, event := parts[1], parts[2]
	method := ""
	if len(parts) == 4 {
		method, _ = url.PathUnescape(parts[3])
	}
	r.mu.Lock()
	ctor, ok := r.classes[class]
	r.mu.Unlock()
	if !ok {
		problem(w, http.StatusNotFound, "class_not_found", fmt.Sprintf("class %s is not registered (registered: %s)", class, strings.Join(r.Classes(), ", ")))
		return
	}
	if !objectID.MatchString(id) {
		problem(w, http.StatusBadRequest, "invalid", "an object id is 64 lowercase hex digits")
		return
	}
	switch {
	case event == "fetch" && method == "":
	case event == "rpc" && method != "" && req.Method == http.MethodPost:
	case event == "alarm" && method == "" && req.Method == http.MethodPost:
	case event == "websocket" && (method == "message" || method == "close" || method == "error") && req.Method == http.MethodPost:
	default:
		problem(w, http.StatusNotFound, "unknown_call", "not an object protocol path")
		return
	}
	uniqueKey, binding, err := r.namespaceOf(class, req.Header.Get(headerNamespace))
	if err != nil {
		problem(w, http.StatusBadRequest, "invalid", err.Error())
		return
	}
	name := ""
	if raw := req.Header.Get(headerName); raw != "" {
		if decoded, err := url.PathUnescape(raw); err == nil {
			name = decoded
		}
	}
	chain := req.Header.Get(headerChain)
	r.deliver(w, req, eventOf{class: class, ctor: ctor, uniqueKey: uniqueKey, binding: binding, id: id, name: name, chain: chain, kind: event, method: method})
}

type eventOf struct {
	class, uniqueKey, id, name, chain, kind, method string
	binding                                         *opngw.DurableObjectNamespace
	ctor                                            Constructor
}

// namespaceOf finds the namespace of an event: its unique key (the event's header, or the
// OPNGW_BINDINGS entry of the class) and the binding that names it for callbacks.
func (r *Registry) namespaceOf(class, uniqueKey string) (string, *opngw.DurableObjectNamespace, error) {
	component := os.Getenv("OPNGW_COMPONENT")
	var byClass *opngw.DurableObjectNamespace
	for _, n := range r.env.Names() {
		if k, _ := r.env.Kind(n); k != opngw.KindDurableObject {
			continue
		}
		ns, err := r.env.DurableObject(n)
		if err != nil {
			continue
		}
		if uniqueKey != "" && ns.UniqueKey() == uniqueKey {
			return uniqueKey, ns, nil
		}
		if ns.ClassName() == class && ns.Runtime() == "container" && (component == "" || ns.Component() == component) {
			byClass = ns
		}
	}
	if uniqueKey == "" && byClass != nil {
		uniqueKey = byClass.UniqueKey()
	}
	if uniqueKey == "" || uniqueKey == "." || uniqueKey == ".." || strings.ContainsAny(uniqueKey, "/\\\x00") {
		return "", nil, fmt.Errorf("the event names no valid namespace (x-opngw-object-namespace)")
	}
	return uniqueKey, byClass, nil
}

func sdkVersion() string {
	info, ok := debug.ReadBuildInfo()
	if !ok {
		return "devel"
	}
	for _, dep := range info.Deps {
		if dep.Path == "github.com/benouarets-dev/opngw-sdk/objects" || dep.Path == "github.com/benouarets-dev/opngw-sdk" {
			if dep.Replace == nil && dep.Version != "" && dep.Version != "(devel)" {
				return strings.TrimPrefix(dep.Version, "v")
			}
		}
	}
	return "devel"
}

// instance is one live object.
type instance struct {
	key    string
	reg    *Registry
	state  *State
	obj    DurableObject
	ready  chan struct{} // closed when the constructor returned
	err    error         // the constructor's failure
	mu     sync.Mutex
	active int
	busy   int // WaitUntil work
	gate   chan struct{}
	dead   bool
	timer  *time.Timer
}

// acquire returns the live instance of an event, constructed on its first event, and counts the
// event as active once no blockConcurrencyWhile holds it.
func (r *Registry) acquire(ev eventOf) (*instance, error) {
	key := ev.uniqueKey + "/" + ev.id
	for {
		r.mu.Lock()
		r.seen[ev.uniqueKey] = true
		inst, ok := r.live[key]
		if !ok {
			inst = &instance{key: key, reg: r, ready: make(chan struct{})}
			r.live[key] = inst
		}
		r.mu.Unlock()
		if !ok {
			r.construct(inst, ev)
		}
		<-inst.ready
		if inst.err != nil {
			r.drop(inst)
			return nil, inst.err
		}
		inst.mu.Lock()
		for inst.gate != nil && !inst.dead {
			g := inst.gate
			inst.mu.Unlock()
			<-g
			inst.mu.Lock()
		}
		if inst.dead {
			inst.mu.Unlock()
			continue
		}
		inst.active++
		if inst.timer != nil {
			inst.timer.Stop()
			inst.timer = nil
		}
		inst.mu.Unlock()
		return inst, nil
	}
}

func (r *Registry) construct(inst *instance, ev eventOf) {
	defer close(inst.ready)
	storage, err := r.openStorage(ev.uniqueKey, ev.id, ev.name)
	if err != nil {
		inst.err = err
		return
	}
	inst.state = &State{inst: inst, id: opngw.ObjectIDOf(ev.id, ev.name), storage: storage, binding: ev.binding}
	err = safely(func() error {
		inst.obj = ev.ctor(inst.state, r.env)
		return nil
	})
	if err == nil && inst.obj == nil {
		err = fmt.Errorf("the constructor of %s returned nil", ev.class)
	}
	if err == nil {
		err = inst.state.failure()
	}
	if err != nil {
		inst.err = err
		storage.close()
	}
}

// drop removes an instance from the live set.
func (r *Registry) drop(inst *instance) {
	r.mu.Lock()
	if r.live[inst.key] == inst {
		delete(r.live, inst.key)
	}
	r.mu.Unlock()
}

// release ends an event: a failed blockConcurrencyWhile resets the object; an idle instance is
// evicted after evictAfter.
func (inst *instance) release() {
	inst.mu.Lock()
	inst.active--
	idle := inst.active == 0 && inst.busy == 0
	dead := inst.dead
	if idle && !dead {
		inst.timer = time.AfterFunc(evictAfter, inst.evict)
	}
	inst.mu.Unlock()
	if dead && idle {
		inst.state.storage.close()
	}
}

func (inst *instance) evict() {
	inst.mu.Lock()
	if inst.active > 0 || inst.busy > 0 || inst.dead {
		inst.mu.Unlock()
		return
	}
	inst.dead = true
	inst.mu.Unlock()
	inst.reg.drop(inst)
	inst.state.storage.close()
}

// reset drops the instance after a failed blockConcurrencyWhile; its storage closes when its
// last event ends.
func (inst *instance) reset() {
	inst.mu.Lock()
	inst.dead = true
	inst.mu.Unlock()
	inst.reg.drop(inst)
}

func (inst *instance) close() {
	inst.mu.Lock()
	inst.dead = true
	if inst.timer != nil {
		inst.timer.Stop()
	}
	inst.mu.Unlock()
	<-inst.ready
	if inst.state != nil {
		inst.state.storage.close()
	}
}

func safely(fn func() error) (err error) {
	defer func() {
		if p := recover(); p != nil {
			err = &opngw.ObjectError{Name: "Error", Message: fmt.Sprintf("panic: %v", p)}
		}
	}()
	return fn()
}

// deliver runs one event on its instance.
func (r *Registry) deliver(w http.ResponseWriter, req *http.Request, ev eventOf) {
	inst, err := r.acquire(ev)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, exception(err))
		return
	}
	defer inst.release()
	ctx := opngw.WithObjectChain(req.Context(), ev.chain)
	state := inst.state
	answer := func(status int, v any) {
		if err := state.failure(); err != nil {
			status, v = http.StatusInternalServerError, exception(err)
		}
		w.Header().Set(headerAlarm, state.storage.alarmHeader())
		if v == nil {
			w.WriteHeader(status)
			return
		}
		writeJSON(w, status, v)
	}
	switch ev.kind {
	case "fetch":
		r.fetch(w, req, ctx, inst)
	case "rpc":
		var body struct {
			Args []json.RawMessage `json:"args"`
		}
		dec := json.NewDecoder(req.Body)
		if err := dec.Decode(&body); err != nil {
			answer(http.StatusBadRequest, map[string]any{"error": map[string]string{"code": "invalid", "message": "the body is not {\"args\": [...]}"}})
			return
		}
		result, err := callMethod(ctx, inst.obj, ev.method, body.Args)
		if err != nil {
			answer(http.StatusOK, exception(err))
			return
		}
		answer(http.StatusOK, map[string]json.RawMessage{"result": result})
	case "alarm":
		var body struct {
			RetryCount int  `json:"retry_count"`
			IsRetry    bool `json:"is_retry"`
		}
		_ = json.NewDecoder(req.Body).Decode(&body)
		before, _ := state.storage.alarmNanos()
		if h, ok := inst.obj.(Alarmer); ok {
			err := safely(func() error { return h.Alarm(ctx, AlarmInfo{RetryCount: body.RetryCount, IsRetry: body.IsRetry}) })
			if err != nil {
				answer(http.StatusInternalServerError, exception(err))
				return
			}
		}
		if after, ok := state.storage.alarmNanos(); ok && after == before {
			_ = state.storage.DeleteAlarm()
		}
		answer(http.StatusNoContent, nil)
	case "websocket":
		var body struct {
			WebSocket struct {
				ID         string          `json:"id"`
				Tags       []string        `json:"tags"`
				Attachment json.RawMessage `json:"attachment"`
			} `json:"websocket"`
			Message  json.RawMessage `json:"message"`
			Code     int             `json:"code"`
			Reason   string          `json:"reason"`
			WasClean bool            `json:"was_clean"`
			Error    string          `json:"error"`
		}
		if err := json.NewDecoder(req.Body).Decode(&body); err != nil || body.WebSocket.ID == "" {
			answer(http.StatusBadRequest, map[string]any{"error": map[string]string{"code": "invalid", "message": "the body names no websocket"}})
			return
		}
		ws := state.socket(body.WebSocket.ID, body.WebSocket.Tags, body.WebSocket.Attachment)
		err := safely(func() error {
			switch ev.method {
			case "message":
				h, ok := inst.obj.(WebSocketMessageHandler)
				if !ok {
					return nil
				}
				var message any
				if err := opngw.DecodeValue(body.Message, &message); err != nil {
					return err
				}
				if _, isText := message.(string); !isText {
					if _, isBinary := message.([]byte); !isBinary {
						return fmt.Errorf("a WebSocket message is text or bytes")
					}
				}
				return h.WebSocketMessage(ctx, ws, message)
			case "close":
				if h, ok := inst.obj.(WebSocketCloseHandler); ok {
					return h.WebSocketClose(ctx, ws, body.Code, body.Reason, body.WasClean)
				}
			case "error":
				if h, ok := inst.obj.(WebSocketErrorHandler); ok {
					return h.WebSocketError(ctx, ws, &opngw.ObjectError{Name: "Error", Message: body.Error})
				}
			}
			return nil
		})
		if err != nil {
			answer(http.StatusInternalServerError, exception(err))
			return
		}
		answer(http.StatusNoContent, nil)
	}
}

type contextKey int

const (
	keyWebSocketID contextKey = iota
	keyFetchWriter
)

// fetch delivers a fetch event: the caller's request as the object sees it, its answer buffered
// so the alarm header and an accepted WebSocket can be added.
func (r *Registry) fetch(w http.ResponseWriter, req *http.Request, ctx context.Context, inst *instance) {
	state := inst.state
	fw := &fetchWriter{header: http.Header{}}
	ctx = context.WithValue(ctx, keyFetchWriter, fw)
	if wsID := req.Header.Get(headerWebSocketID); wsID != "" {
		ctx = context.WithValue(ctx, keyWebSocketID, wsID)
	}
	in := req.Clone(ctx)
	target, err := url.Parse(req.Header.Get(headerURL))
	if err != nil || target.Host == "" {
		target = &url.URL{Scheme: "http", Host: "object", Path: "/"}
	}
	in.URL = target
	in.Host = target.Host
	in.RequestURI = ""
	in.Header.Del("authorization")
	if a := req.Header.Get(headerAuthorization); a != "" {
		in.Header.Set("authorization", a)
	}
	for k := range in.Header {
		if strings.HasPrefix(strings.ToLower(k), "x-opngw-") {
			in.Header.Del(k)
		}
	}
	err = safely(func() error {
		h, ok := inst.obj.(Fetcher)
		if !ok {
			return &opngw.ObjectError{Name: "TypeError", Message: "the object has no Fetch handler"}
		}
		h.Fetch(fw, in)
		return nil
	})
	if err == nil {
		err = state.failure()
	}
	w.Header().Set(headerAlarm, state.storage.alarmHeader())
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, exception(err))
		return
	}
	if ws := fw.accepted; ws != nil {
		ws.mu.Lock()
		accept, _ := json.Marshal(map[string]any{"tags": ws.tags, "attachment": ws.attachment})
		ws.pending = false
		ws.mu.Unlock()
		w.Header().Set(headerAccept, string(accept))
		w.WriteHeader(http.StatusOK)
		return
	}
	for k, v := range fw.header {
		w.Header()[k] = v
	}
	status := fw.status
	if status == 0 {
		status = http.StatusOK
	}
	w.Header().Set("content-length", strconv.Itoa(len(fw.body)))
	w.WriteHeader(status)
	_, _ = w.Write(fw.body)
}

// fetchWriter buffers the answer of a fetch event.
type fetchWriter struct {
	header   http.Header
	status   int
	body     []byte
	accepted *WebSocket
}

func (f *fetchWriter) Header() http.Header { return f.header }
func (f *fetchWriter) WriteHeader(status int) {
	if f.status == 0 {
		f.status = status
	}
}
func (f *fetchWriter) Write(p []byte) (int, error) {
	if f.status == 0 {
		f.status = http.StatusOK
	}
	f.body = append(f.body, p...)
	return len(p), nil
}

// alarms lists the alarms of the namespaces this host serves.
func (r *Registry) alarms() ([]map[string]any, error) {
	keys := map[string]bool{}
	component := os.Getenv("OPNGW_COMPONENT")
	r.mu.Lock()
	for k := range r.seen {
		keys[k] = true
	}
	r.mu.Unlock()
	registered := map[string]bool{}
	for _, c := range r.Classes() {
		registered[c] = true
	}
	for _, n := range r.env.Names() {
		if k, _ := r.env.Kind(n); k != opngw.KindDurableObject {
			continue
		}
		ns, err := r.env.DurableObject(n)
		if err != nil || ns.Runtime() != "container" || !registered[ns.ClassName()] {
			continue
		}
		if component == "" || ns.Component() == component {
			keys[ns.UniqueKey()] = true
		}
	}
	sorted := make([]string, 0, len(keys))
	for k := range keys {
		sorted = append(sorted, k)
	}
	sort.Strings(sorted)
	out := []map[string]any{}
	for _, uk := range sorted {
		if _, err := os.Stat(filepath.Join(r.dir, uk, "metadata.sqlite")); err != nil {
			continue
		}
		db, err := r.meta(uk)
		if err != nil {
			return nil, err
		}
		rows, err := db.Query(`SELECT actor_id, scheduled_time, actor_name FROM _cf_ALARM ORDER BY actor_id`)
		if err != nil {
			return nil, err
		}
		for rows.Next() {
			var id string
			var ns int64
			var name sql.NullString
			if err := rows.Scan(&id, &ns, &name); err != nil {
				rows.Close()
				return nil, err
			}
			entry := map[string]any{"namespace": uk, "id": id, "name": nil, "time": ns / 1e6}
			if name.Valid {
				entry["name"] = name.String
			}
			out = append(out, entry)
		}
		rows.Close()
	}
	return out, nil
}
