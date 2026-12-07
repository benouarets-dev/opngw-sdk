package dev

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	opngw "github.com/benouarets-dev/opngw-sdk"
)

// maxObject is the largest object the dev runtime keeps (it holds bodies in SQLite).
const maxObject = 512 << 20

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("content-type", "application/json")
	w.WriteHeader(status)
	enc := json.NewEncoder(w)
	enc.SetEscapeHTML(false)
	_ = enc.Encode(v)
}

func writeError(w http.ResponseWriter, r *http.Request, err error) {
	var e *rpcError
	if !errors.As(err, &e) {
		var s *sqlError
		if errors.As(err, &s) {
			e = fail(400, "sql", s.Error())
		} else {
			e = fail(502, "unavailable", err.Error())
		}
	}
	for k, v := range e.headers {
		w.Header().Set(k, v)
	}
	if e.status == 304 {
		w.WriteHeader(304)
		return
	}
	w.Header().Set("x-opngw-error", e.code)
	if r.Method == http.MethodHead {
		w.WriteHeader(e.status)
		return
	}
	writeJSON(w, e.status, map[string]any{"error": map[string]string{"code": e.code, "message": e.message}})
}

func methodNotAllowed(allow string) *rpcError {
	e := fail(405, "method_not_allowed", "use "+allow)
	e.headers = map[string]string{"allow": allow}
	return e
}

func unknownCall() *rpcError { return fail(404, "unknown_call", "no such call") }

func readJSON(r *http.Request, v any) error {
	body, err := io.ReadAll(io.LimitReader(r.Body, 4<<20))
	if err != nil {
		return err
	}
	dec := json.NewDecoder(bytes.NewReader(body))
	dec.UseNumber()
	if err := dec.Decode(v); err != nil {
		return invalid("the body is not valid JSON")
	}
	return nil
}

func limitParam(q url.Values, name string, def, most int) (int, error) {
	text := q.Get(name)
	if text == "" {
		return def, nil
	}
	n, err := strconv.Atoi(text)
	if err != nil || n < 1 || n > most {
		return 0, invalid(name + " must be 1-" + strconv.Itoa(most))
	}
	return n, nil
}

// ServeHTTP answers the bindings RPC, version 1 (opngw ADR-0083 and its additions), for the
// runtime's bindings: point OPNGW_BINDINGS_URL of any SDK or container at it.
func (r *Runtime) ServeHTTP(w http.ResponseWriter, req *http.Request) {
	if err := r.serve(w, req); err != nil {
		writeError(w, req, err)
	}
}

func (r *Runtime) serve(w http.ResponseWriter, req *http.Request) error {
	rest, ok := strings.CutPrefix(req.URL.EscapedPath(), "/v1/")
	if !ok {
		return unknownCall()
	}
	if rest == "bindings" {
		if req.Method != http.MethodGet {
			return methodNotAllowed("GET")
		}
		writeJSON(w, 200, map[string]any{"version": 1, "bindings": r.discovery()})
		return nil
	}
	area, rest, _ := strings.Cut(rest, "/")
	if area == "browser" {
		// Browsers run on opngw runners only (ADR-0130).
		return fail(501, "unsupported_in_dev", "browsers run on opngw runners (ADR-0130); use a deployed environment")
	}
	if area == "realtime" {
		// TURN, the SFU and meetings run on opngw (ADR-0156).
		return fail(501, "unsupported_in_dev", "realtime bindings run on opngw (ADR-0156); use a deployed environment")
	}
	if area == "stream" || area == "media" {
		// Videos and media jobs live on opngw's control plane (ADR-0131 §7): low fidelity.
		return fail(501, "unsupported_in_dev", area+" bindings run on opngw's control plane (ADR-0131); use a deployed environment")
	}
	escapedName, tail, hasTail := strings.Cut(rest, "/")
	name, err := url.PathUnescape(escapedName)
	if err != nil {
		return invalid("the binding name is not valid")
	}
	kinds := map[string]opngw.Kind{"sqlite": opngw.KindSQLite, "buckets": opngw.KindBucket, "postgres": opngw.KindPostgres,
		"service": opngw.KindService, "kv": opngw.KindKV, "queue": opngw.KindQueue, "workflow": opngw.KindWorkflow, "email": opngw.KindEmail,
		"vectorize": opngw.KindVectorize, "images": opngw.KindImages, "analytics_engine": opngw.KindAnalyticsEngine}
	kind, ok := kinds[area]
	if !ok {
		return unknownCall()
	}
	b, err := r.lookup(name, kind)
	if err != nil {
		return err
	}
	switch kind {
	case opngw.KindSQLite:
		return r.serveSQLite(w, req, b, tail)
	case opngw.KindBucket:
		return r.serveBucket(w, req, b, tail, hasTail)
	case opngw.KindPostgres:
		return r.servePostgres(w, req, b, hasTail)
	case opngw.KindService:
		return r.serveService(w, req, b, tail)
	case opngw.KindKV:
		return r.serveKV(w, req, b, tail)
	case opngw.KindQueue:
		return r.serveQueue(w, req, b, tail)
	case opngw.KindEmail:
		return r.serveEmail(w, req, b, tail)
	case opngw.KindVectorize:
		return r.serveVectorize(w, req, b, tail)
	case opngw.KindImages:
		return r.serveImages(w, req, tail)
	case opngw.KindAnalyticsEngine:
		return r.serveAnalyticsEngine(w, req, b, tail)
	default:
		return r.serveWorkflow(w, req, b, tail)
	}
}

func (r *Runtime) serveSQLite(w http.ResponseWriter, req *http.Request, b *binding, tail string) error {
	if tail != "query" {
		return unknownCall()
	}
	if req.Method != http.MethodPost {
		return methodNotAllowed("POST")
	}
	if session := req.Header.Get("x-opngw-session"); session != "" && !validSession.MatchString(session) {
		return invalid("x-opngw-session is first-primary, first-unconstrained or a bookmark")
	}
	var body struct {
		wireStatement
		Batch []wireStatement `json:"batch"`
	}
	if err := readJSON(req, &body); err != nil {
		return err
	}
	statements := body.Batch
	if statements == nil {
		statements = []wireStatement{body.wireStatement}
	}
	if len(statements) == 0 || len(statements) > 100 {
		return invalid("1 to 100 statements")
	}
	for _, s := range statements {
		if strings.TrimSpace(s.SQL) == "" {
			return invalid("sql is missing")
		}
	}
	results, bookmark, err := b.sqlite.query(req.Context(), statements)
	if err != nil {
		return err
	}
	writeJSON(w, 200, map[string]any{"results": results, "bookmark": bookmark})
	return nil
}

func (r *Runtime) serveBucket(w http.ResponseWriter, req *http.Request, b *binding, tail string, hasTail bool) error {
	q := req.URL.Query()
	switch {
	case !hasTail:
		return unknownCall()
	case tail == "objects":
		if req.Method != http.MethodGet {
			return methodNotAllowed("GET")
		}
		limit, err := limitParam(q, "limit", 1000, 1000)
		if err != nil {
			return err
		}
		l, err := r.state.bucketList(b.name, q.Get("prefix"), q.Get("delimiter"), q.Get("cursor"), limit)
		if err != nil {
			return err
		}
		writeJSON(w, 200, l)
		return nil
	case tail == "versions":
		if req.Method != http.MethodGet {
			return methodNotAllowed("GET")
		}
		limit, err := limitParam(q, "limit", 1000, 1000)
		if err != nil {
			return err
		}
		l, err := r.state.bucketVersions(b.name, q.Get("prefix"), q.Get("cursor"), limit)
		if err != nil {
			return err
		}
		writeJSON(w, 200, l)
		return nil
	}
	raw, ok := strings.CutPrefix(tail, "objects/")
	if !ok {
		return unknownCall()
	}
	key, err := url.PathUnescape(raw)
	if err != nil {
		return invalid("the key is not valid percent-encoding")
	}
	if key == "" || len(key) > 1024 {
		return invalid("a key has 1 to 1024 bytes")
	}
	versionID := ""
	if q.Has("version_id") {
		versionID = q.Get("version_id")
		if versionID == "" || len(versionID) > 1024 {
			return invalid("version_id is 1 to 1024 bytes")
		}
	}
	versioned := b.config.Versioning
	switch req.Method {
	case http.MethodGet, http.MethodHead:
		got, err := r.state.bucketGet(b.name, key, versionID, req.Header.Get("range"), conditionsOf(req.Header), versioned)
		if err != nil {
			return err
		}
		o := got.object
		h := w.Header()
		h.Set("etag", `"`+o.etag+`"`)
		h.Set("last-modified", httpDate(o.uploaded))
		h.Set("content-length", strconv.Itoa(len(got.body)))
		h.Set("accept-ranges", "bytes")
		for _, name := range httpMetadataHeaders {
			if v := o.http[name]; v != "" {
				h.Set(name, v)
			}
		}
		for k, v := range o.custom {
			h.Set("x-opngw-meta-"+k, v)
		}
		if got.versioned {
			h.Set("x-opngw-version-id", o.versionID())
		}
		status := 200
		if got.ranged {
			status = 206
			h.Set("content-range", "bytes "+strconv.FormatInt(got.start, 10)+"-"+strconv.FormatInt(got.end, 10)+"/"+strconv.FormatInt(o.size, 10))
		}
		w.WriteHeader(status)
		if req.Method == http.MethodGet {
			_, _ = w.Write(got.body)
		}
		return nil
	case http.MethodPut:
		httpMeta := map[string]string{}
		for _, name := range httpMetadataHeaders {
			if v := req.Header.Get(name); v != "" {
				httpMeta[name] = v
			}
		}
		custom := map[string]string{}
		size := 0
		for name, values := range req.Header {
			lower := strings.ToLower(name)
			if meta, ok := strings.CutPrefix(lower, "x-opngw-meta-"); ok {
				v := strings.Join(values, ", ")
				for _, c := range v {
					if c > 0x7e || (c < 0x20 && c != '\t') {
						return invalid("metadata values are ASCII")
					}
				}
				custom[meta] = v
				size += len(meta) + len(v)
			}
		}
		if size > 2048 {
			return fail(413, "too_large", "custom metadata has at most 2 KiB")
		}
		body, err := io.ReadAll(io.LimitReader(req.Body, maxObject+1))
		if err != nil {
			return err
		}
		if len(body) > maxObject {
			return fail(413, "too_large", "the dev runtime keeps objects of at most 512 MiB")
		}
		res, err := r.state.bucketPut(b.name, key, body, httpMeta, custom, conditionsOf(req.Header), versioned)
		if err != nil {
			return err
		}
		if res.VersionID != nil {
			w.Header().Set("x-opngw-version-id", *res.VersionID)
		}
		writeJSON(w, 200, res)
		return nil
	case http.MethodDelete:
		id, marker, err := r.state.bucketDelete(b.name, key, versionID, versioned)
		if err != nil {
			return err
		}
		if id != "" {
			w.Header().Set("x-opngw-version-id", id)
		}
		if marker {
			w.Header().Set("x-opngw-delete-marker", "true")
		}
		w.WriteHeader(204)
		return nil
	}
	return methodNotAllowed("GET, HEAD, PUT, DELETE")
}

func (r *Runtime) servePostgres(w http.ResponseWriter, req *http.Request, b *binding, hasTail bool) error {
	if hasTail {
		return unknownCall()
	}
	if req.Method != http.MethodGet {
		return methodNotAllowed("GET")
	}
	role := req.URL.Query().Get("role")
	text := b.config.ConnectionString
	switch role {
	case "", "app":
	case "owner":
		if b.config.OwnerConnectionString != "" {
			text = b.config.OwnerConnectionString
		}
	default:
		return invalid("role is app or owner")
	}
	if text == "" {
		return fail(502, "unavailable", "the binding has no connection string")
	}
	u, err := url.Parse(text)
	if err != nil {
		return fail(502, "unavailable", "the connection string is not a URL")
	}
	port, _ := strconv.Atoi(u.Port())
	if port == 0 {
		port = 5432
	}
	password, _ := u.User.Password()
	writeJSON(w, 200, map[string]any{
		"connection_string": text, "host": u.Hostname(), "port": port,
		"database": strings.TrimPrefix(u.Path, "/"), "user": u.User.Username(), "password": password,
	})
	return nil
}

func (r *Runtime) serveService(w http.ResponseWriter, req *http.Request, b *binding, tail string) error {
	target := "/" + tail
	if req.URL.RawQuery != "" {
		target += "?" + req.URL.RawQuery
	}
	out := req.Clone(req.Context())
	out.Header.Set("x-opngw-caller", "dev/local")
	out.RequestURI = ""
	if b.config.Handler != nil {
		u, _ := url.Parse(target)
		out.URL = u
		out.Host = b.name
		b.config.Handler.ServeHTTP(w, out)
		return nil
	}
	if b.config.Target == "" {
		return fail(503, "unavailable", "the service binding has no target")
	}
	u, err := url.Parse(strings.TrimRight(b.config.Target, "/") + target)
	if err != nil {
		return fail(503, "unavailable", err.Error())
	}
	out.URL, out.Host = u, u.Host
	client := &http.Client{CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	res, err := client.Do(out)
	if err != nil {
		return fail(503, "unavailable", err.Error())
	}
	defer res.Body.Close()
	for k, v := range res.Header {
		w.Header()[k] = v
	}
	w.WriteHeader(res.StatusCode)
	_, _ = io.Copy(w, res.Body)
	return nil
}

func (r *Runtime) serveKV(w http.ResponseWriter, req *http.Request, b *binding, tail string) error {
	q := req.URL.Query()
	if tail == "keys" {
		if req.Method != http.MethodGet {
			return methodNotAllowed("GET")
		}
		limit, err := limitParam(q, "limit", 1000, 1000)
		if err != nil {
			return err
		}
		l, err := r.state.kvList(b.name, q.Get("prefix"), q.Get("cursor"), limit)
		if err != nil {
			return err
		}
		writeJSON(w, 200, l)
		return nil
	}
	raw, ok := strings.CutPrefix(tail, "values/")
	if !ok {
		return unknownCall()
	}
	key, err := url.PathUnescape(raw)
	if err != nil || key == "" || len(key) > 512 || strings.ContainsRune(key, 0) {
		return invalid("a key has 1 to 512 bytes of UTF-8 and no NUL")
	}
	switch req.Method {
	case http.MethodGet:
		e, err := r.state.kvGet(b.name, key)
		if err != nil {
			return err
		}
		if e.metadata.Valid {
			w.Header().Set("x-opngw-kv-metadata", url.PathEscape(e.metadata.String))
		}
		if e.expiration.Valid {
			w.Header().Set("x-opngw-kv-expiration", strconv.FormatInt(e.expiration.Int64, 10))
		}
		w.Header().Set("content-type", "application/octet-stream")
		w.WriteHeader(200)
		_, _ = w.Write(e.value)
		return nil
	case http.MethodPut:
		var expiration, ttl int64
		if v := q.Get("expiration"); v != "" {
			if expiration, err = strconv.ParseInt(v, 10, 64); err != nil {
				return invalid("expiration is seconds since the epoch")
			}
		}
		if v := q.Get("expiration_ttl"); v != "" {
			if ttl, err = strconv.ParseInt(v, 10, 64); err != nil {
				return invalid("expiration_ttl is seconds")
			}
		}
		metadata := req.Header.Get("x-opngw-kv-metadata")
		if metadata != "" {
			if metadata, err = url.PathUnescape(metadata); err != nil {
				return invalid("x-opngw-kv-metadata is percent-encoded JSON")
			}
		}
		value, err := io.ReadAll(io.LimitReader(req.Body, kvMaxValue+1))
		if err != nil {
			return err
		}
		if err := r.state.kvPut(b.name, key, value, metadata, expiration, ttl); err != nil {
			return err
		}
		w.WriteHeader(204)
		return nil
	case http.MethodDelete:
		if err := r.state.kvDelete(b.name, key); err != nil {
			return err
		}
		w.WriteHeader(204)
		return nil
	}
	return methodNotAllowed("GET, PUT, DELETE")
}

func (r *Runtime) serveQueue(w http.ResponseWriter, req *http.Request, b *binding, tail string) error {
	if req.Method != http.MethodPost {
		return methodNotAllowed("POST")
	}
	settings := b.queueSettings()
	switch tail {
	case "messages":
		var body struct {
			Messages []wireSend `json:"messages"`
		}
		if err := readJSON(req, &body); err != nil {
			return err
		}
		ids, err := r.state.queueSend(b.name, body.Messages, settings)
		if err != nil {
			return err
		}
		writeJSON(w, 200, map[string]any{"ids": ids})
		r.wake()
		return nil
	case "pull":
		var body struct {
			BatchSize         *int   `json:"batch_size"`
			VisibilityTimeout *int64 `json:"visibility_timeout_ms"`
		}
		if err := readJSON(req, &body); err != nil {
			return err
		}
		size, visibility := 10, 30*time.Second
		if body.BatchSize != nil {
			if *body.BatchSize < 1 || *body.BatchSize > 100 {
				return invalid("batch_size is 1 to 100")
			}
			size = *body.BatchSize
		}
		if body.VisibilityTimeout != nil {
			if *body.VisibilityTimeout < 1 || *body.VisibilityTimeout > 12*3600*1000 {
				return invalid("visibility_timeout_ms is at most 12 hours")
			}
			visibility = time.Duration(*body.VisibilityTimeout) * time.Millisecond
		}
		msgs, err := r.state.queuePull(b.name, size, visibility, settings)
		if err != nil {
			return err
		}
		writeJSON(w, 200, map[string]any{"messages": msgs})
		return nil
	case "ack":
		var body struct {
			Acks    []string     `json:"acks"`
			Retries []queueRetry `json:"retries"`
		}
		if err := readJSON(req, &body); err != nil {
			return err
		}
		acked, retried, err := r.state.queueAck(b.name, body.Acks, body.Retries, settings)
		if err != nil {
			return err
		}
		writeJSON(w, 200, map[string]any{"acked": acked, "retried": retried})
		return nil
	}
	return unknownCall()
}

// wireStatus is an engine status as the bindings RPC reports it (Cloudflare's names).
func wireStatus(s WorkflowStatus) string {
	switch s {
	case WorkflowRetrying:
		return "running"
	case WorkflowSleeping:
		return "waiting"
	}
	return string(s)
}

func instanceError(err error) error {
	switch {
	case errors.Is(err, opngw.ErrInstanceExists):
		return fail(409, "instance_exists", err.Error())
	case errors.Is(err, opngw.ErrInstanceFinished):
		return fail(409, "instance_finished", err.Error())
	case errors.Is(err, opngw.ErrBusy):
		return fail(409, "busy", err.Error())
	case errors.Is(err, opngw.ErrInvalid):
		return invalid(err.Error())
	}
	return err
}

func (r *Runtime) serveWorkflow(w http.ResponseWriter, req *http.Request, b *binding, tail string) error {
	engine := b.engine
	parts := strings.Split(tail, "/")
	if parts[0] != "instances" {
		return unknownCall()
	}
	if len(parts) == 1 {
		if req.Method != http.MethodPost {
			return methodNotAllowed("POST")
		}
		var body struct {
			ID     string          `json:"id"`
			Params json.RawMessage `json:"params"`
		}
		if err := readJSON(req, &body); err != nil {
			return err
		}
		if len(body.Params) > 1<<20 {
			return fail(413, "too_large", "params have at most 1 MiB")
		}
		var params any = body.Params
		if body.Params == nil {
			params = nil
		}
		inst, err := engine.Create(body.ID, params)
		if err != nil {
			return instanceError(err)
		}
		writeJSON(w, 201, map[string]any{"id": inst.ID(), "status": wireStatus(inst.Status())})
		r.wake()
		return nil
	}
	id, err := url.PathUnescape(parts[1])
	if err != nil {
		return invalid("the instance id is not valid")
	}
	inst := engine.Instance(id)
	if inst == nil {
		return fail(404, "instance_not_found", "no instance "+id)
	}
	if len(parts) == 2 {
		if req.Method != http.MethodGet {
			return methodNotAllowed("GET")
		}
		out := map[string]any{"id": id, "status": wireStatus(inst.Status())}
		switch inst.Status() {
		case WorkflowComplete:
			out["output"] = inst.Output()
		case WorkflowErrored:
			out["error"] = map[string]string{"name": "Error", "message": inst.Error()}
		}
		writeJSON(w, 200, out)
		return nil
	}
	if len(parts) != 3 {
		return unknownCall()
	}
	if req.Method != http.MethodPost {
		return methodNotAllowed("POST")
	}
	switch parts[2] {
	case "events":
		var body struct {
			Type    string          `json:"type"`
			Payload json.RawMessage `json:"payload"`
		}
		if err := readJSON(req, &body); err != nil {
			return err
		}
		if body.Type == "" || len(body.Type) > 256 {
			return invalid("type has 1 to 256 characters")
		}
		var payload any = body.Payload
		if body.Payload == nil {
			payload = nil
		}
		if err := inst.SendEvent(body.Type, payload); err != nil {
			return instanceError(err)
		}
		w.WriteHeader(204)
		r.wake()
		return nil
	case "pause", "resume", "terminate", "restart":
		actions := map[string]func() error{"pause": inst.Pause, "resume": inst.Resume, "terminate": inst.Terminate, "restart": inst.Restart}
		if err := actions[parts[2]](); err != nil {
			return instanceError(err)
		}
		writeJSON(w, 200, map[string]any{"id": id, "status": wireStatus(inst.Status())})
		r.wake()
		return nil
	}
	return unknownCall()
}

var _ = context.Background
