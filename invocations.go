package opngw

// The calls opngw makes to a component (opngw ADR-0087, ADR-0090, ADR-0111): cron fires
// (POST /.opngw/v1/scheduled), workflow calls (POST /.opngw/v1/workflow), queue batches
// (POST /.opngw/v1/queue) and received mail (POST /.opngw/v1/email). The runner sends them to the component's own
// port, never through a route, with authorization: Bearer $OPNGW_INVOCATION_TOKEN.

import (
	"context"
	"crypto/subtle"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"strings"
	"time"
)

// Paths and limits of invocations.
const (
	ScheduledPath = "/.opngw/v1/scheduled"
	WorkflowPath  = "/.opngw/v1/workflow"
	QueuePath     = "/.opngw/v1/queue"
	// ObjectsPath is the root of the object protocol a class host serves (opngw ADR-0121 §4).
	ObjectsPath = "/.opngw/v1/objects"
	// TokenVariable holds the token the runner sends.
	TokenVariable = "OPNGW_INVOCATION_TOKEN"
	// MaxInvocationBody is the largest body of an invocation, in each direction.
	MaxInvocationBody = 1 << 20
)

// ScheduledController describes a cron fire, like ScheduledController on Workers.
type ScheduledController struct {
	// Cron is the trigger's expression, e.g. "*/15 * * * *".
	Cron string
	// ScheduledTime is the minute the fire was due.
	ScheduledTime time.Time
}

// Invocations answers opngw's invocations and passes every other request to Next:
//
//	mux := http.NewServeMux() // the application
//	http.ListenAndServe(":8080", &opngw.Invocations{
//		Scheduled: func(ctx context.Context, c opngw.ScheduledController) error { return cleanUp(ctx) },
//		Workflow:  opngw.WorkflowFunc(checkout),
//		Next:      mux,
//	})
//
// The bearer token is compared in constant time with Token (default OPNGW_INVOCATION_TOKEN, read
// per request); a missing or wrong token, or none configured, is 401. A fire answers
// 200 {"ok": true} when Scheduled returns nil and 500 with the error otherwise (a failed fire is
// not retried; the next fire is the next attempt); a missing handler is 501.
type Invocations struct {
	// Scheduled is called for cron fires.
	Scheduled func(ctx context.Context, c ScheduledController) error
	// Workflow runs the component's workflow (a kind: workflow component has one).
	Workflow Workflow
	// Workflows run workflows by name, when one handler serves several; Workflow wins.
	Workflows map[string]Workflow
	// Queue is called for batches of the queues the component consumes (triggers.queues,
	// ADR-0090). Messages it neither acknowledged nor retried are acknowledged when it returns
	// nil and retried when it returns an error.
	Queue func(ctx context.Context, batch *MessageBatch) error
	// Email is called for received mail (triggers.email: true, ADR-0111 §6). The message's
	// SetReject, Forward and Reply calls become the answer when it returns nil; an error is a
	// temporary failure (the sender delivers again, so a message may be handled more than once).
	Email func(ctx context.Context, message *EmailMessage) error
	// Objects serves the Durable Object classes of a class host (opngw ADR-0121 §2, §4): the
	// registry of github.com/benouarets-dev/opngw-sdk/objects (objects.New(env).Register(…)).
	// Requests under ObjectsPath with the token go to it; without the token they are the
	// application's (Next).
	Objects ObjectHost
	// Token is the expected token; default the variable OPNGW_INVOCATION_TOKEN.
	Token string
	// Next answers every request that is not an invocation; nil answers 404.
	Next http.Handler
}

// ObjectHost serves the object protocol (opngw ADR-0121 §4) of a class host. The package
// github.com/benouarets-dev/opngw-sdk/objects implements it; [Invocations] hands it the requests
// under ObjectsPath whose token it checked.
type ObjectHost interface {
	ServeObject(w http.ResponseWriter, r *http.Request)
}

// IsObjectHost reports whether this process is a class host (OPNGW_OBJECT_HOST=1): the
// component's program run once more to host its Durable Object classes, which may skip work
// only its serving replicas do.
func IsObjectHost() bool { return os.Getenv("OPNGW_OBJECT_HOST") == "1" }

// IsInvocation reports whether r is one of opngw's invocations (by method and path only).
func IsInvocation(r *http.Request) bool {
	return r.Method == http.MethodPost &&
		(r.URL.Path == ScheduledPath || r.URL.Path == WorkflowPath || r.URL.Path == QueuePath ||
			r.URL.Path == EmailPath)
}

func problem(w http.ResponseWriter, status int, code, message string) {
	w.Header().Set("content-type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(map[string]any{"error": map[string]string{"code": code, "message": message}})
}

// errorText cuts an error's text to 4 KiB, as the runner keeps it.
func errorText(err error) string {
	text := err.Error()
	if len(text) > 4096 {
		text = text[:4096]
	}
	return text
}

// ServeHTTP implements [http.Handler].
func (h *Invocations) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if h.Objects != nil && (r.URL.Path == ObjectsPath || strings.HasPrefix(r.URL.Path, ObjectsPath+"/")) &&
		h.validToken(r) {
		h.Objects.ServeObject(w, r)
		return
	}
	if !IsInvocation(r) {
		if h.Next != nil {
			h.Next.ServeHTTP(w, r)
		} else {
			http.NotFound(w, r)
		}
		return
	}
	if !h.validToken(r) {
		problem(w, http.StatusUnauthorized, "unauthorized", "the invocation token is missing or wrong")
		return
	}
	body, err := io.ReadAll(io.LimitReader(r.Body, MaxInvocationBody+1))
	if err != nil {
		problem(w, http.StatusBadRequest, "bad_request", "the body could not be read")
		return
	}
	if len(body) > MaxInvocationBody {
		problem(w, http.StatusRequestEntityTooLarge, "too_large", "the body is larger than 1 MiB")
		return
	}
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(body, &fields); err != nil || fields == nil {
		problem(w, http.StatusBadRequest, "bad_request", "the body is not a JSON object")
		return
	}
	switch r.URL.Path {
	case ScheduledPath:
		h.scheduled(w, r, fields)
	case QueuePath:
		h.queue(w, r, body)
	case EmailPath:
		h.email(w, r, body)
	default:
		h.workflow(w, r, body, fields)
	}
}

// validToken compares the bearer token in constant time.
func (h *Invocations) validToken(r *http.Request) bool {
	token := h.Token
	if token == "" {
		token = os.Getenv(TokenVariable)
	}
	given := r.Header.Get("authorization")
	return token != "" && subtle.ConstantTimeCompare([]byte(given), []byte("Bearer "+token)) == 1
}

func (h *Invocations) queue(w http.ResponseWriter, r *http.Request, body []byte) {
	if h.Queue == nil {
		problem(w, http.StatusNotImplemented, "no_handler", "this component has no queue handler")
		return
	}
	batch, err := NewMessageBatch(body)
	if err != nil {
		problem(w, http.StatusBadRequest, "bad_request", "the body is not a queue batch")
		return
	}
	err = safely(func() error { return h.Queue(r.Context(), batch) })
	w.Header().Set("content-type", "application/json")
	_ = json.NewEncoder(w).Encode(batch.Answer(err))
}

func (h *Invocations) email(w http.ResponseWriter, r *http.Request, body []byte) {
	if h.Email == nil {
		problem(w, http.StatusNotImplemented, "no_handler", "this component has no email handler")
		return
	}
	message, err := NewEmailMessage(body)
	if err != nil {
		problem(w, http.StatusBadRequest, "bad_request", "the body is not a received message")
		return
	}
	if err := safely(func() error { return h.Email(r.Context(), message) }); err != nil {
		problem(w, http.StatusInternalServerError, "failed", errorText(err))
		return
	}
	w.Header().Set("content-type", "application/json")
	enc := json.NewEncoder(w)
	enc.SetEscapeHTML(false)
	_ = enc.Encode(message.Answer())
}

func (h *Invocations) scheduled(w http.ResponseWriter, r *http.Request, fields map[string]json.RawMessage) {
	if h.Scheduled == nil {
		problem(w, http.StatusNotImplemented, "no_handler", "this component has no scheduled handler")
		return
	}
	var c ScheduledController
	_ = json.Unmarshal(fields["cron"], &c.Cron)
	var ms int64
	if json.Unmarshal(fields["scheduled_time"], &ms) == nil && ms > 0 {
		c.ScheduledTime = time.UnixMilli(ms).UTC()
	} else {
		c.ScheduledTime = time.Now().UTC()
	}
	if err := safely(func() error { return h.Scheduled(r.Context(), c) }); err != nil {
		problem(w, http.StatusInternalServerError, "failed", errorText(err))
		return
	}
	w.Header().Set("content-type", "application/json")
	_, _ = io.WriteString(w, `{"ok":true}`)
}

func (h *Invocations) workflow(w http.ResponseWriter, r *http.Request, body []byte, fields map[string]json.RawMessage) {
	wf := h.Workflow
	if wf == nil {
		var name string
		_ = json.Unmarshal(fields["workflow"], &name)
		wf = h.Workflows[name]
		if wf == nil && len(h.Workflows) > 0 {
			problem(w, http.StatusInternalServerError, "failed", fmt.Sprintf("no workflow named %s in this component", name))
			return
		}
	}
	if wf == nil {
		problem(w, http.StatusNotImplemented, "no_handler", "this component has no workflow handler")
		return
	}
	answer, err := RunWorkflow(r.Context(), wf, body)
	if err != nil {
		problem(w, http.StatusInternalServerError, "failed", errorText(err))
		return
	}
	w.Header().Set("content-type", "application/json")
	_ = json.NewEncoder(w).Encode(answer)
}

// safely runs fn and turns a panic into an error.
func safely(fn func() error) (err error) {
	defer func() {
		if p := recover(); p != nil {
			err = fmt.Errorf("panic: %v", p)
		}
	}()
	return fn()
}
