package opngw

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"regexp"
	"strings"
	"sync"
	"testing"
)

// fakeWorkflows answers the workflow calls of the bindings RPC with instances in memory, like
// the control plane's stand-in of opngw-agent's test server.
type fakeWorkflows struct {
	mu        sync.Mutex
	instances map[string]*fakeInstance
	next      int
	requests  []recorded
}

type fakeInstance struct {
	status string
	params json.RawMessage
	events []json.RawMessage
}

var workflowPath = regexp.MustCompile(`^/v1/workflow/([^/]+)/instances(?:/([^/]+))?(?:/([^/]+))?$`)

func (f *fakeWorkflows) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	body, _ := io.ReadAll(r.Body)
	f.mu.Lock()
	defer f.mu.Unlock()
	f.requests = append(f.requests, recorded{Method: r.Method, RawPath: r.URL.EscapedPath(), Header: r.Header.Clone(), Body: body})
	m := workflowPath.FindStringSubmatch(r.URL.Path)
	if m == nil {
		fail(w, r, 404, "unknown_call", "no such call")
		return
	}
	if m[1] == "gone" {
		fail(w, r, 404, "workflow_not_found", "no live deployment has the workflow")
		return
	}
	id, action := m[2], m[3]
	if id == "" {
		var in struct {
			ID     string          `json:"id"`
			Params json.RawMessage `json:"params"`
		}
		_ = json.Unmarshal(body, &in)
		if in.ID == "" {
			f.next++
			in.ID = fmt.Sprintf("generated-%d", f.next)
		}
		if _, ok := f.instances[in.ID]; ok {
			fail(w, r, 409, "instance_exists", "taken")
			return
		}
		f.instances[in.ID] = &fakeInstance{status: InstanceQueued, params: in.Params}
		writeJSON(w, 201, map[string]any{"id": in.ID, "status": InstanceQueued})
		return
	}
	instance, ok := f.instances[id]
	if !ok {
		fail(w, r, 404, "instance_not_found", "no instance "+id)
		return
	}
	finished := instance.status == InstanceTerminated
	switch action {
	case "":
		switch id {
		case "failed":
			writeJSON(w, 200, map[string]any{"id": id, "status": InstanceErrored, "error": map[string]any{"name": "Error", "message": "boom"}})
		default:
			params := instance.params
			if params == nil {
				params = json.RawMessage("null")
			}
			events := instance.events
			if events == nil {
				events = []json.RawMessage{}
			}
			writeJSON(w, 200, map[string]any{"id": id, "status": instance.status, "output": map[string]any{"params": params, "events": events}})
		}
		return
	case "events":
		instance.events = append(instance.events, json.RawMessage(body))
		w.WriteHeader(204)
		return
	case "pause", "resume":
		if finished {
			fail(w, r, 409, "instance_finished", "the instance has ended")
			return
		}
		instance.status = map[string]string{"pause": InstancePaused, "resume": InstanceQueued}[action]
	case "restart":
		if id == "held" {
			fail(w, r, 409, "busy", "a call holds the instance")
			return
		}
		instance.status = InstanceQueued
	case "terminate":
		instance.status = InstanceTerminated
	}
	writeJSON(w, 200, map[string]any{"id": id, "status": instance.status})
}

func workflowEnv(t *testing.T) (*Env, *fakeWorkflows) {
	t.Helper()
	f := &fakeWorkflows{instances: map[string]*fakeInstance{}}
	srv := httptest.NewServer(f)
	t.Cleanup(srv.Close)
	env, err := New(Options{
		LookupEnv: func(name string) (string, bool) {
			switch name {
			case "OPNGW_BINDINGS_URL":
				return srv.URL, true
			case "OPNGW_BINDINGS":
				return `{"checkout":{"kind":"workflow","workflow":"checkout"},"gone":{"kind":"workflow"},"cache":{"kind":"sqlite"}}`, true
			}
			return "", false
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	return env, f
}

func (f *fakeWorkflows) seen() []recorded {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]recorded(nil), f.requests...)
}

func TestWorkflowCreateAndStatus(t *testing.T) {
	ctx := context.Background()
	env, f := workflowEnv(t)
	checkout, err := env.Workflow("checkout")
	if err != nil {
		t.Fatal(err)
	}
	instance, err := checkout.Create(ctx, &WorkflowCreateOptions{ID: "order-7", Params: map[string]int{"order": 7}})
	if err != nil || instance.ID != "order-7" {
		t.Fatalf("create = %+v, %v", instance, err)
	}
	first := f.seen()[0]
	if first.Method != http.MethodPost || first.RawPath != "/v1/workflow/checkout/instances" || string(first.Body) != `{"id":"order-7","params":{"order":7}}` || first.Header.Get("content-type") != "application/json" {
		t.Fatalf("request = %+v (%s)", first, first.Body)
	}
	status, err := instance.Status(ctx)
	if err != nil || status.Status != InstanceQueued || string(status.Output) != `{"events":[],"params":{"order":7}}` || status.Error != nil {
		t.Fatalf("status = %+v (%s), %v", status, status.Output, err)
	}
	if got := f.seen()[1]; got.Method != http.MethodGet || got.RawPath != "/v1/workflow/checkout/instances/order-7" {
		t.Fatalf("status request = %+v", got)
	}
	generated, err := checkout.Create(ctx, nil)
	if err != nil || generated.ID != "generated-1" || string(f.seen()[2].Body) != "{}" {
		t.Fatalf("generated = %+v, %v (%s)", generated, err, f.seen()[2].Body)
	}
	failed, _ := checkout.Create(ctx, &WorkflowCreateOptions{ID: "failed"})
	if s, err := failed.Status(ctx); err != nil || s.Status != InstanceErrored || s.Error == nil || *s.Error != (InstanceError{Name: "Error", Message: "boom"}) || s.Output != nil {
		t.Fatalf("failed = %+v, %v", s, err)
	}
	if got, err := checkout.Get(ctx, "order-7"); err != nil || got.ID != "order-7" {
		t.Fatalf("get = %+v, %v", got, err)
	}
}

func TestWorkflowSteeringAndEvents(t *testing.T) {
	ctx := context.Background()
	env, f := workflowEnv(t)
	checkout, _ := env.Workflow("checkout")
	instance, err := checkout.Create(ctx, &WorkflowCreateOptions{ID: "a_1"})
	if err != nil {
		t.Fatal(err)
	}
	expect := func(want string) {
		t.Helper()
		if s, err := instance.Status(ctx); err != nil || s.Status != want {
			t.Fatalf("status = %+v, %v; want %s", s, err, want)
		}
	}
	if err := instance.Pause(ctx); err != nil {
		t.Fatal(err)
	}
	expect(InstancePaused)
	if err := instance.Resume(ctx); err != nil {
		t.Fatal(err)
	}
	expect(InstanceQueued)
	if err := instance.SendEvent(ctx, "approved", map[string]string{"by": "ops"}); err != nil {
		t.Fatal(err)
	}
	if err := instance.SendEvent(ctx, "nudge", nil); err != nil {
		t.Fatal(err)
	}
	s, _ := instance.Status(ctx)
	if string(s.Output) != `{"events":[{"type":"approved","payload":{"by":"ops"}},{"type":"nudge"}],"params":null}` {
		t.Fatalf("output = %s", s.Output)
	}
	if err := instance.Restart(ctx); err != nil {
		t.Fatal(err)
	}
	if err := instance.Terminate(ctx); err != nil {
		t.Fatal(err)
	}
	expect(InstanceTerminated)
	if err := instance.Pause(ctx); !errors.Is(err, ErrInstanceFinished) {
		t.Fatalf("pause after the end: %v", err)
	}
	if err := instance.Resume(ctx); !errors.Is(err, ErrInstanceFinished) {
		t.Fatalf("resume after the end: %v", err)
	}
	var actions []string
	for _, r := range f.seen() {
		if r.Method == http.MethodPost && strings.Contains(r.RawPath, "/a_1/") {
			actions = append(actions, r.RawPath[strings.LastIndex(r.RawPath, "/")+1:]+" "+string(r.Body))
		}
	}
	want := []string{"pause {}", "resume {}", `events {"type":"approved","payload":{"by":"ops"}}`, `events {"type":"nudge"}`, "restart {}", "terminate {}", "pause {}", "resume {}"}
	if strings.Join(actions, "|") != strings.Join(want, "|") {
		t.Fatalf("actions = %q", actions)
	}
}

func TestWorkflowErrors(t *testing.T) {
	ctx := context.Background()
	env, f := workflowEnv(t)
	checkout, _ := env.Workflow("checkout")
	if _, err := checkout.Create(ctx, &WorkflowCreateOptions{ID: "taken"}); err != nil {
		t.Fatal(err)
	}
	_, err := checkout.Create(ctx, &WorkflowCreateOptions{ID: "taken"})
	var e *Error
	if !errors.Is(err, ErrInstanceExists) || !errors.As(err, &e) || e.Status != 409 || e.Code != "instance_exists" {
		t.Fatalf("taken: %v", err)
	}
	if _, err := checkout.Get(ctx, "nothing"); !errors.Is(err, ErrInstanceNotFound) {
		t.Fatalf("missing: %v", err)
	}
	gone, _ := env.Workflow("gone")
	if _, err := gone.Create(ctx, nil); !errors.Is(err, ErrWorkflowNotFound) {
		t.Fatalf("gone: %v", err)
	}
	held, _ := checkout.Create(ctx, &WorkflowCreateOptions{ID: "held"})
	if err := held.Restart(ctx); !errors.Is(err, ErrBusy) {
		t.Fatalf("busy: %v", err)
	}
	if _, err := env.Workflow("cache"); !errors.Is(err, ErrWrongKind) {
		t.Fatalf("wrong kind: %v", err)
	}
	if _, err := env.SQLite("checkout"); !errors.Is(err, ErrWrongKind) {
		t.Fatalf("wrong kind: %v", err)
	}

	// Checked without a request.
	before := len(f.seen())
	for _, id := range []string{"-a", "a/b", "ä", strings.Repeat("a", 101)} {
		if ValidInstanceID(id) {
			t.Fatalf("%q is valid", id)
		}
		if _, err := checkout.Create(ctx, &WorkflowCreateOptions{ID: id}); !errors.Is(err, ErrInvalid) {
			t.Fatalf("create %q: %v", id, err)
		}
		if _, err := checkout.Get(ctx, id); !errors.Is(err, ErrInvalid) {
			t.Fatalf("get %q: %v", id, err)
		}
	}
	if _, err := checkout.Get(ctx, ""); !errors.Is(err, ErrInvalid) {
		t.Fatalf("get empty: %v", err)
	}
	for _, id := range []string{"a", "_a-", "A9", strings.Repeat("a", 100)} {
		if !ValidInstanceID(id) {
			t.Fatalf("%q is not valid", id)
		}
	}
	if _, err := checkout.Create(ctx, &WorkflowCreateOptions{Params: strings.Repeat("x", 1<<20)}); !errors.Is(err, ErrTooLarge) {
		t.Fatalf("large params: %v", err)
	}
	if _, err := checkout.Create(ctx, &WorkflowCreateOptions{Params: func() {}}); !errors.Is(err, ErrInvalid) {
		t.Fatalf("params not JSON: %v", err)
	}
	if _, err := checkout.CreateBatch(ctx, make([]WorkflowCreateOptions, 101)); !errors.Is(err, ErrInvalid) {
		t.Fatalf("large batch: %v", err)
	}
	if _, err := checkout.CreateBatch(ctx, []WorkflowCreateOptions{{ID: "ok"}, {ID: "-bad"}}); !errors.Is(err, ErrInvalid) {
		t.Fatalf("bad id in a batch: %v", err)
	}
	if err := held.SendEvent(ctx, " ", nil); !errors.Is(err, ErrInvalid) {
		t.Fatalf("empty type: %v", err)
	}
	if err := held.SendEvent(ctx, strings.Repeat("t", 257), nil); !errors.Is(err, ErrInvalid) {
		t.Fatalf("long type: %v", err)
	}
	if err := held.SendEvent(ctx, "big", strings.Repeat("x", 1<<20)); !errors.Is(err, ErrTooLarge) {
		t.Fatalf("large payload: %v", err)
	}
	if after := len(f.seen()); after != before {
		t.Fatalf("%d requests sent", after-before)
	}
}

func TestWorkflowCreateBatch(t *testing.T) {
	ctx := context.Background()
	env, f := workflowEnv(t)
	checkout, _ := env.Workflow("checkout")
	if _, err := checkout.Create(ctx, &WorkflowCreateOptions{ID: "first", Params: 1}); err != nil {
		t.Fatal(err)
	}
	batch, err := checkout.CreateBatch(ctx, []WorkflowCreateOptions{{ID: "first", Params: 2}, {ID: "second", Params: 3}, {Params: 4}})
	if err != nil {
		t.Fatal(err)
	}
	var ids []string
	for _, i := range batch {
		ids = append(ids, i.ID)
	}
	if strings.Join(ids, ",") != "first,second,generated-1" {
		t.Fatalf("ids = %v", ids)
	}
	var bodies []string
	for _, r := range f.seen() {
		bodies = append(bodies, string(r.Body))
	}
	if strings.Join(bodies, "|") != `{"id":"first","params":1}|{"id":"first","params":2}|{"id":"second","params":3}|{"params":4}` {
		t.Fatalf("bodies = %q", bodies)
	}
	if s, err := batch[0].Status(ctx); err != nil || string(s.Output) != `{"events":[],"params":1}` {
		t.Fatalf("first = %+v, %v", s, err)
	}
	if out, err := checkout.CreateBatch(ctx, nil); err != nil || len(out) != 0 {
		t.Fatalf("empty batch = %v, %v", out, err)
	}
	gone, _ := env.Workflow("gone")
	if out, err := gone.CreateBatch(ctx, []WorkflowCreateOptions{{ID: "x"}}); !errors.Is(err, ErrWorkflowNotFound) || len(out) != 0 {
		t.Fatalf("gone batch = %v, %v", out, err)
	}
}
