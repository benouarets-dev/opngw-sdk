package opngw

// Workflow bindings (opngw ADR-0091): start and steer instances of a workflow of the same
// application and environment from code, like Cloudflare Workflows' binding. Writing the
// workflow itself is Workflow and Invocations (workflow.go, invocations.go).

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
	"strings"
)

// Limits of workflow bindings.
const (
	// WorkflowMaxID is the longest instance id (Cloudflare's limit).
	WorkflowMaxID = 100
	// WorkflowMaxBatch is the most instances CreateBatch takes at once.
	WorkflowMaxBatch = 100
	// WorkflowMaxJSON is the largest params, event payload or output as JSON.
	WorkflowMaxJSON = 1 << 20
	// WorkflowMaxEventType is the longest event type.
	WorkflowMaxEventType = 256
)

// Instance statuses (Cloudflare's words). Status may carry others a newer engine adds.
const (
	InstanceQueued          = "queued"
	InstanceRunning         = "running"
	InstanceWaiting         = "waiting"
	InstancePaused          = "paused"
	InstanceWaitingForPause = "waitingForPause"
	InstanceComplete        = "complete"
	InstanceErrored         = "errored"
	InstanceTerminated      = "terminated"
)

// WorkflowBinding is a workflow binding (kind workflow). It is safe for concurrent use.
//
//	checkout, err := env.Workflow("checkout")
//	instance, err := checkout.Create(ctx, &opngw.WorkflowCreateOptions{ID: "order-7", Params: order})
//	status, err := instance.Status(ctx)
type WorkflowBinding struct {
	env      *Env
	name     string
	override string
}

// WorkflowCreateOptions are the options of Create.
type WorkflowCreateOptions struct {
	// ID is 1–100 characters of [A-Za-z0-9_-], not starting with -; empty means the engine's
	// UUID.
	ID string
	// Params are the instance's params (anything json.Marshal takes, at most 1 MiB; a
	// json.RawMessage is sent as it is); nil sends none.
	Params any
}

// WorkflowInstance is an instance of a workflow.
type WorkflowInstance struct {
	// ID is the instance's id.
	ID string

	binding *WorkflowBinding
}

// InstanceStatus is what Status returns.
type InstanceStatus struct {
	// Status is one of the Instance… constants.
	Status string
	// Output is the workflow's result (JSON) once it is complete, else nil.
	Output json.RawMessage
	// Error says why it failed once it errored, else nil.
	Error *InstanceError
}

// InstanceError is the error of an errored instance.
type InstanceError struct {
	Name    string `json:"name"`
	Message string `json:"message"`
}

// Workflow returns the workflow binding of that name. It fails with ErrBindingNotFound or
// ErrWrongKind.
func (e *Env) Workflow(name string) (*WorkflowBinding, error) {
	b, err := e.binding(name, KindWorkflow, func(c BindingConfig) (any, error) {
		return &WorkflowBinding{env: e, name: name, override: c.URL}, nil
	})
	if err != nil {
		return nil, err
	}
	return b.(*WorkflowBinding), nil
}

// Name returns the binding's name.
func (w *WorkflowBinding) Name() string { return w.name }

// ValidInstanceID reports whether id can be an instance's id: 1–100 characters of
// [A-Za-z0-9_-], not starting with -.
func ValidInstanceID(id string) bool {
	if id == "" || len(id) > WorkflowMaxID || id[0] == '-' {
		return false
	}
	for i := 0; i < len(id); i++ {
		c := id[i]
		if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '-') {
			return false
		}
	}
	return true
}

func (w *WorkflowBinding) checkID(id string) error {
	if !ValidInstanceID(id) {
		return invalid(w.name, "an instance id has 1–100 characters of [A-Za-z0-9_-] and does not start with -")
	}
	return nil
}

// marshal encodes a value of params or a payload and checks its size.
func (w *WorkflowBinding) marshal(v any, what string) (json.RawMessage, error) {
	data, err := json.Marshal(v)
	if err != nil {
		return nil, invalid(w.name, "%s is not JSON: %v", what, err)
	}
	if len(data) > WorkflowMaxJSON {
		return nil, newError(w.name, "too_large", what+" has at most 1 MiB as JSON", ErrTooLarge)
	}
	return data, nil
}

// call sends one workflow call; rest follows /v1/workflow/{name}/instances. A nil in sends no
// body (GET); out nil discards the answer.
func (w *WorkflowBinding) call(ctx context.Context, method, rest string, in, out any) error {
	r, err := w.env.rpc(w.name, w.override)
	if err != nil {
		return err
	}
	req := call{
		binding: w.name,
		method:  method,
		url:     r.base + "/v1/workflow/" + url.PathEscape(w.name) + "/instances" + rest,
	}
	if in != nil {
		data, err := json.Marshal(in)
		if err != nil {
			return invalid(w.name, "cannot encode the request: %v", err)
		}
		req.header = http.Header{"Content-Type": {"application/json"}}
		req.body = bytes.NewReader(data)
		req.length = int64(len(data))
	}
	res, err := r.do(ctx, req)
	if err != nil {
		return err
	}
	if res.StatusCode >= 300 {
		return responseError(res, req)
	}
	if out == nil {
		_, _ = io.Copy(io.Discard, res.Body)
		return res.Body.Close()
	}
	return decodeJSON(res, w.name, out)
}

type wireInstance struct {
	ID     string `json:"id"`
	Status string `json:"status"`
}

type wireCreate struct {
	ID     string          `json:"id,omitempty"`
	Params json.RawMessage `json:"params,omitempty"`
}

func (w *WorkflowBinding) createBody(opts *WorkflowCreateOptions) (wireCreate, error) {
	var body wireCreate
	if opts == nil {
		return body, nil
	}
	if opts.ID != "" {
		if err := w.checkID(opts.ID); err != nil {
			return body, err
		}
		body.ID = opts.ID
	}
	if opts.Params != nil {
		params, err := w.marshal(opts.Params, "params")
		if err != nil {
			return body, err
		}
		body.Params = params
	}
	return body, nil
}

func (w *WorkflowBinding) create(ctx context.Context, body wireCreate) (*WorkflowInstance, error) {
	var out wireInstance
	if err := w.call(ctx, http.MethodPost, "", body, &out); err != nil {
		return nil, err
	}
	if out.ID == "" {
		return nil, newError(w.name, "unavailable", "the proxy returned no instance id", ErrUnavailable)
	}
	return &WorkflowInstance{ID: out.ID, binding: w}, nil
}

// Create starts an instance (opts may be nil). It fails with ErrInstanceExists when the id is
// taken, ErrWorkflowNotFound when no live deployment has the workflow, ErrInvalid for a bad id.
func (w *WorkflowBinding) Create(ctx context.Context, opts *WorkflowCreateOptions) (*WorkflowInstance, error) {
	body, err := w.createBody(opts)
	if err != nil {
		return nil, err
	}
	return w.create(ctx, body)
}

// CreateBatch starts up to 100 instances, one after another. Like Cloudflare's createBatch it is
// idempotent: an id that exists already gives that instance instead of an error. On another
// error it returns the instances created so far with the error.
func (w *WorkflowBinding) CreateBatch(ctx context.Context, batch []WorkflowCreateOptions) ([]*WorkflowInstance, error) {
	if len(batch) > WorkflowMaxBatch {
		return nil, invalid(w.name, "CreateBatch takes at most 100 instances")
	}
	bodies := make([]wireCreate, 0, len(batch))
	for i := range batch {
		body, err := w.createBody(&batch[i])
		if err != nil {
			return nil, err
		}
		bodies = append(bodies, body)
	}
	instances := make([]*WorkflowInstance, 0, len(bodies))
	for _, body := range bodies {
		instance, err := w.create(ctx, body)
		switch {
		case err == nil:
			instances = append(instances, instance)
		case body.ID != "" && errors.Is(err, ErrInstanceExists):
			instances = append(instances, &WorkflowInstance{ID: body.ID, binding: w})
		default:
			return instances, err
		}
	}
	return instances, nil
}

// Get returns the instance of that id after asking for its status, so a missing instance fails
// with ErrInstanceNotFound.
func (w *WorkflowBinding) Get(ctx context.Context, id string) (*WorkflowInstance, error) {
	if err := w.checkID(id); err != nil {
		return nil, err
	}
	instance := &WorkflowInstance{ID: id, binding: w}
	if _, err := instance.Status(ctx); err != nil {
		return nil, err
	}
	return instance, nil
}

func (i *WorkflowInstance) path(action string) string {
	p := "/" + url.PathEscape(i.ID)
	if action != "" {
		p += "/" + action
	}
	return p
}

// Status returns the instance's status, with its output once complete and its error once
// errored. It fails with ErrInstanceNotFound for an instance that does not exist.
func (i *WorkflowInstance) Status(ctx context.Context) (*InstanceStatus, error) {
	var out struct {
		Status string          `json:"status"`
		Output json.RawMessage `json:"output"`
		Error  *InstanceError  `json:"error"`
	}
	if err := i.binding.call(ctx, http.MethodGet, i.path(""), nil, &out); err != nil {
		return nil, err
	}
	status := &InstanceStatus{Status: out.Status, Error: out.Error}
	if len(out.Output) > 0 && !bytes.Equal(bytes.TrimSpace(out.Output), []byte("null")) {
		status.Output = out.Output
	}
	return status, nil
}

func (i *WorkflowInstance) act(ctx context.Context, action string) error {
	return i.binding.call(ctx, http.MethodPost, i.path(action), struct{}{}, &wireInstance{})
}

// Pause pauses the instance: the engine does not call it until Resume (a call in flight
// finishes first, waitingForPause). It fails with ErrInstanceFinished once the instance ended.
func (i *WorkflowInstance) Pause(ctx context.Context) error { return i.act(ctx, "pause") }

// Resume resumes a paused instance. It fails with ErrInstanceFinished once the instance ended.
func (i *WorkflowInstance) Resume(ctx context.Context) error { return i.act(ctx, "resume") }

// Terminate ends the instance as terminated.
func (i *WorkflowInstance) Terminate(ctx context.Context) error { return i.act(ctx, "terminate") }

// Restart starts the instance again with its params, dropping its steps and events (also once
// it ended). It fails with ErrBusy while a call of the engine holds the instance.
func (i *WorkflowInstance) Restart(ctx context.Context) error { return i.act(ctx, "restart") }

// SendEvent delivers an event to a WaitForEvent of that type (1–256 characters); the payload
// (anything json.Marshal takes, at most 1 MiB; nil sends none) is kept until a step waits for
// it. It fails with ErrInstanceFinished once the instance ended.
func (i *WorkflowInstance) SendEvent(ctx context.Context, eventType string, payload any) error {
	w := i.binding
	if strings.TrimSpace(eventType) == "" || len(eventType) > WorkflowMaxEventType {
		return invalid(w.name, "an event's type has 1–256 characters")
	}
	body := struct {
		Type    string          `json:"type"`
		Payload json.RawMessage `json:"payload,omitempty"`
	}{Type: eventType}
	if payload != nil {
		data, err := w.marshal(payload, "an event's payload")
		if err != nil {
			return err
		}
		body.Payload = data
	}
	return w.call(ctx, http.MethodPost, i.path("events"), body, nil)
}
