package opngw

// Durable workflows (opngw ADR-0087), shaped like Cloudflare Workflows: Run(ctx, event, step)
// with Do, Sleep, SleepUntil and WaitForEvent marking the durable points. The control plane
// keeps all state; each call carries the recorded steps, RunWorkflow runs the workflow from the
// start, returns recorded outputs without running the step again, runs new steps until the first
// one that sleeps, waits or fails, and answers with the steps it finished and what comes next.
//
// Code outside Do runs on every call: keep side effects and anything non-deterministic (time,
// random values) inside steps.

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"runtime"
	"sync"
	"time"
)

// Limits of workflows.
const (
	// MaxStepName is the longest step name.
	MaxStepName = 256
	// MaxStepOutput is the largest output of one step (JSON); the answer must fit in 1 MiB.
	MaxStepOutput = MaxInvocationBody - 4096
	// callOutputBudget: once new steps of a call produced this much output, the next new step
	// waits for a new call.
	callOutputBudget = 256 << 10
)

// Workflow is a durable workflow: Run is called for every piece of work and replays the steps
// recorded so far. Its result (JSON) is the instance's output; an error fails the instance.
type Workflow interface {
	Run(ctx context.Context, event WorkflowEvent, step *Step) (any, error)
}

// WorkflowFunc adapts a function to [Workflow].
type WorkflowFunc func(ctx context.Context, event WorkflowEvent, step *Step) (any, error)

// Run implements [Workflow].
func (f WorkflowFunc) Run(ctx context.Context, event WorkflowEvent, step *Step) (any, error) {
	return f(ctx, event, step)
}

// WorkflowEvent is what Run gets: the instance and its params.
type WorkflowEvent struct {
	InstanceID string
	// Workflow is the workflow's (the component's) name.
	Workflow string
	// Payload is the instance's params as JSON.
	Payload json.RawMessage
	// Timestamp is when the instance was created.
	Timestamp time.Time
}

// Decode unmarshals the params into v.
func (e WorkflowEvent) Decode(v any) error { return json.Unmarshal(e.Payload, v) }

// NonRetryableError fails a step without retries; returned from Run it fails the instance.
type NonRetryableError struct{ Err error }

func (e *NonRetryableError) Error() string { return e.Err.Error() }
func (e *NonRetryableError) Unwrap() error { return e.Err }

// NonRetryable wraps err so its step is not retried.
func NonRetryable(err error) error { return &NonRetryableError{Err: err} }

// StepError is a step that failed for good (its retries are used up, or its wait timed out),
// returned again in every later call at the step's place; Run may handle it.
type StepError struct {
	Step     string
	Message  string
	Attempts int
}

func (e *StepError) Error() string { return fmt.Sprintf("step %s: %s", e.Step, e.Message) }

// ErrWaitTimeout is what a StepError of a wait that ran out matches with errors.Is.
var ErrWaitTimeout = errors.New("opngw: the wait for an event timed out")

// Is makes errors.Is(err, ErrWaitTimeout) true for a timed out wait.
func (e *StepError) Is(target error) bool { return target == ErrWaitTimeout && e.Message == "timeout" }

// Backoff says how a step's retry delay grows.
type Backoff string

// Backoffs of the engine.
const (
	BackoffConstant    Backoff = "constant"
	BackoffLinear      Backoff = "linear"
	BackoffExponential Backoff = "exponential"
)

// StepOption configures one step of [Do].
type StepOption func(*stepConfig)

type stepConfig struct {
	retries *wireRetries
	timeout time.Duration
}

// WithRetries sets the step's own retries: at most limit retries (the engine allows 100) after
// delay (0: the engine's 10 s; the engine waits at least 1 s), growing by backoff ("":
// exponential). Without it the component's workflow.retries applies.
func WithRetries(limit int, delay time.Duration, backoff Backoff) StepOption {
	return func(c *stepConfig) {
		r := &wireRetries{Limit: &limit, Backoff: backoff}
		if delay > 0 {
			ms := delay.Milliseconds()
			r.DelayMs = &ms
		}
		c.retries = r
	}
}

// WithTimeout bounds one attempt of the step; a slower attempt fails (and is retried).
func WithTimeout(d time.Duration) StepOption { return func(c *stepConfig) { c.timeout = d } }

type wireRetries struct {
	Limit   *int    `json:"limit,omitempty"`
	DelayMs *int64  `json:"delay_ms,omitempty"`
	Backoff Backoff `json:"backoff,omitempty"`
}

// WorkflowNext is what comes after a call.
type WorkflowNext struct {
	Kind      string          `json:"kind"`
	Name      string          `json:"name,omitempty"`
	Until     string          `json:"until,omitempty"`
	Event     string          `json:"event,omitempty"`
	TimeoutMs *int64          `json:"timeout_ms,omitempty"`
	Error     string          `json:"error,omitempty"`
	Retries   *wireRetries    `json:"retries,omitempty"`
	Output    json.RawMessage `json:"output,omitempty"`
}

// MarshalJSON writes output: null for a completion without one.
func (n WorkflowNext) MarshalJSON() ([]byte, error) {
	type plain WorkflowNext
	if n.Kind == "complete" && len(n.Output) == 0 {
		n.Output = json.RawMessage("null")
	}
	return json.Marshal(plain(n))
}

// WorkflowStepResult is a step finished in a call.
type WorkflowStepResult struct {
	Name   string          `json:"name"`
	Output json.RawMessage `json:"output"`
}

// WorkflowAnswer is the answer to a workflow call.
type WorkflowAnswer struct {
	Steps []WorkflowStepResult `json:"steps"`
	Next  WorkflowNext         `json:"next"`
}

type recordedStep struct {
	Output   *json.RawMessage `json:"output"`
	Error    *string          `json:"error"`
	Attempts int              `json:"attempts"`
}

// UnmarshalJSON keeps "output": null apart from a missing output.
func (r *recordedStep) UnmarshalJSON(data []byte) error {
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(data, &fields); err != nil {
		return err
	}
	if out, ok := fields["output"]; ok {
		r.Output = &out
	}
	if e, ok := fields["error"]; ok {
		var s string
		if err := json.Unmarshal(e, &s); err != nil {
			return err
		}
		r.Error = &s
	}
	if a, ok := fields["attempts"]; ok {
		_ = json.Unmarshal(a, &r.Attempts)
	}
	return nil
}

type workflowCall struct {
	Version  int    `json:"version"`
	Workflow string `json:"workflow"`
	Instance struct {
		ID        string          `json:"id"`
		Params    json.RawMessage `json:"params"`
		CreatedAt string          `json:"created_at"`
	} `json:"instance"`
	Steps map[string]recordedStep `json:"steps"`
}

// Step is a call's view of the instance's steps; its methods are safe for concurrent use.
type Step struct {
	ctx      context.Context
	recorded map[string]recordedStep
	now      func() time.Time

	mu        sync.Mutex
	done      []WorkflowStepResult
	outputs   map[string]json.RawMessage
	started   map[string]chan struct{}
	spent     int
	next      *WorkflowNext
	suspended chan struct{}
	running   sync.WaitGroup
}

func checkStepName(name string) error {
	if name == "" || len(name) > MaxStepName {
		return fmt.Errorf("opngw: step names have 1–%d bytes", MaxStepName)
	}
	return nil
}

// suspend records what comes next (the first one wins) and ends the calling goroutine; its
// deferred calls run, Run's caller answers.
func (s *Step) suspend(next WorkflowNext) {
	s.mu.Lock()
	if s.next == nil {
		s.next = &next
		close(s.suspended)
	}
	s.mu.Unlock()
	runtime.Goexit()
}

// replayed returns the recorded output of a step, or its recorded error.
func (s *Step) replayed(name string) (json.RawMessage, bool, error) {
	s.mu.Lock()
	out, ok := s.outputs[name]
	s.mu.Unlock()
	if ok {
		return out, true, nil
	}
	r, ok := s.recorded[name]
	switch {
	case !ok:
		return nil, false, nil
	case r.Output != nil:
		return *r.Output, true, nil
	case r.Error != nil:
		attempts := r.Attempts
		if attempts == 0 {
			attempts = 1
		}
		return nil, false, &StepError{Step: name, Message: *r.Error, Attempts: attempts}
	}
	return nil, false, nil
}

// Do runs fn once as the step name (with retries) and returns its output; later calls return
// the recorded output without calling fn. A step whose retries are used up returns a
// *StepError here, in this and every later call. The output goes through JSON, so the first
// run returns what a replay will.
func Do[T any](step *Step, name string, fn func(ctx context.Context) (T, error), opts ...StepOption) (T, error) {
	var zero T
	if err := checkStepName(name); err != nil {
		return zero, err
	}
	raw, err := step.do(name, func(ctx context.Context) (any, error) { return fn(ctx) }, opts)
	if err != nil {
		return zero, err
	}
	var out T
	if err := json.Unmarshal(raw, &out); err != nil {
		return zero, fmt.Errorf("opngw: step %s: the recorded output does not fit %T: %w", name, out, err)
	}
	return out, nil
}

func (s *Step) do(name string, fn func(ctx context.Context) (any, error), opts []StepOption) (json.RawMessage, error) {
	for {
		out, ok, err := s.replayed(name)
		if err != nil || ok {
			return out, err
		}
		s.mu.Lock()
		if s.next != nil {
			s.mu.Unlock()
			runtime.Goexit()
		}
		if wait, ok := s.started[name]; ok {
			// The same name runs in another goroutine: its outcome is this one's.
			s.mu.Unlock()
			select {
			case <-wait:
				continue
			case <-s.suspended:
				runtime.Goexit()
			}
		}
		if s.spent >= callOutputBudget {
			s.mu.Unlock()
			s.suspend(WorkflowNext{Kind: "continue"})
		}
		finished := make(chan struct{})
		s.started[name] = finished
		s.running.Add(1)
		s.mu.Unlock()
		return s.attempt(name, fn, opts, finished)
	}
}

func (s *Step) attempt(name string, fn func(ctx context.Context) (any, error), opts []StepOption, finished chan struct{}) (json.RawMessage, error) {
	var config stepConfig
	for _, o := range opts {
		o(&config)
	}
	ctx := s.ctx
	cancel := func() {}
	if config.timeout > 0 {
		ctx, cancel = context.WithTimeout(ctx, config.timeout)
	}
	type result struct {
		value any
		err   error
	}
	results := make(chan result, 1)
	go func() {
		var r result
		r.err = safely(func() error {
			var err error
			r.value, err = fn(ctx)
			return err
		})
		results <- r
	}()
	var value any
	var err error
	select {
	case r := <-results:
		value, err = r.value, r.err
		if err == nil && config.timeout > 0 && errors.Is(ctx.Err(), context.DeadlineExceeded) {
			err = fmt.Errorf("step %s took longer than %s", name, config.timeout)
		}
	case <-ctx.Done():
		// The attempt's deadline (or the call's end): the function is left to notice its context.
		err = fmt.Errorf("step %s took longer than %s", name, config.timeout)
		if config.timeout == 0 {
			err = ctx.Err()
		}
	}
	cancel()
	var raw json.RawMessage
	if err == nil {
		raw, err = json.Marshal(value)
		switch {
		case err != nil:
			err = NonRetryable(fmt.Errorf("the output of step %s is not JSON: %w", name, err))
		case len(raw) > MaxStepOutput:
			err = NonRetryable(fmt.Errorf("the output of step %s is larger than 1 MiB", name))
		}
	}
	s.mu.Lock()
	if err == nil {
		// Kept even when another step suspended the call meanwhile: it ran.
		s.done = append(s.done, WorkflowStepResult{Name: name, Output: raw})
		s.outputs[name] = raw
		s.spent += len(raw)
	}
	s.mu.Unlock()
	close(finished)
	s.running.Done()
	if err == nil {
		return raw, nil
	}
	next := WorkflowNext{Kind: "retry", Name: name, Error: errorText(err), Retries: config.retries}
	var nonRetryable *NonRetryableError
	if errors.As(err, &nonRetryable) {
		// Limit 0: the engine records the error at once and the next call returns it here.
		zero := 0
		next.Retries = &wireRetries{Limit: &zero}
	}
	s.suspend(next)
	return nil, nil // not reached
}

// Sleep sleeps for d (at most 365 days); nothing runs meanwhile.
func (s *Step) Sleep(name string, d time.Duration) error {
	if err := checkStepName(name); err != nil {
		return err
	}
	if _, ok, err := s.replayed(name); ok || err != nil {
		return err
	}
	return s.SleepUntil(name, s.now().Add(d))
}

// SleepUntil sleeps until t.
func (s *Step) SleepUntil(name string, t time.Time) error {
	if err := checkStepName(name); err != nil {
		return err
	}
	if _, ok, err := s.replayed(name); ok || err != nil {
		return err
	}
	s.suspend(WorkflowNext{Kind: "sleep", Name: name, Until: t.UTC().Format(time.RFC3339Nano)})
	return nil
}

// WaitForEvent waits for an event of eventType sent to the instance (POST
// …/instances/{id}/events) and decodes its payload into T. After timeout (0: the engine's
// 24 hours) it returns a *StepError that matches [ErrWaitTimeout].
func WaitForEvent[T any](step *Step, name, eventType string, timeout time.Duration) (T, error) {
	var zero T
	if err := checkStepName(name); err != nil {
		return zero, err
	}
	if eventType == "" || len(eventType) > MaxStepName {
		return zero, fmt.Errorf("opngw: wait %s: an event type of 1–%d bytes", name, MaxStepName)
	}
	raw, ok, err := step.replayed(name)
	if err != nil {
		return zero, err
	}
	if !ok {
		next := WorkflowNext{Kind: "wait", Name: name, Event: eventType}
		if timeout > 0 {
			ms := timeout.Milliseconds()
			next.TimeoutMs = &ms
		}
		step.suspend(next)
	}
	var out T
	if err := json.Unmarshal(raw, &out); err != nil {
		return zero, fmt.Errorf("opngw: wait %s: the payload does not fit %T: %w", name, out, err)
	}
	return out, nil
}

// RunWorkflow answers one call of the engine (the body of POST /.opngw/v1/workflow): it replays
// wf against the recorded steps and runs new work until the first step that sleeps, waits or
// fails. [Invocations] calls it; use it directly to serve the path yourself.
func RunWorkflow(ctx context.Context, wf Workflow, body []byte) (*WorkflowAnswer, error) {
	return runWorkflow(ctx, wf, body, time.Now)
}

// RunWorkflowWithClock is RunWorkflow with the time the steps see (sleeps, waits): a test
// engine's virtual clock.
func RunWorkflowWithClock(ctx context.Context, wf Workflow, body []byte, now func() time.Time) (*WorkflowAnswer, error) {
	return runWorkflow(ctx, wf, body, now)
}

func runWorkflow(ctx context.Context, wf Workflow, body []byte, now func() time.Time) (*WorkflowAnswer, error) {
	var call workflowCall
	if err := json.Unmarshal(body, &call); err != nil {
		return nil, fmt.Errorf("opngw: the workflow call is not valid JSON: %w", err)
	}
	if call.Version != 1 {
		return nil, fmt.Errorf("opngw: workflow call version %d is not supported", call.Version)
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	step := &Step{
		ctx:       ctx,
		recorded:  call.Steps,
		now:       now,
		outputs:   map[string]json.RawMessage{},
		started:   map[string]chan struct{}{},
		suspended: make(chan struct{}),
	}
	created, _ := time.Parse(time.RFC3339Nano, call.Instance.CreatedAt)
	event := WorkflowEvent{
		InstanceID: call.Instance.ID,
		Workflow:   call.Workflow,
		Payload:    call.Instance.Params,
		Timestamp:  created,
	}
	if len(event.Payload) == 0 {
		event.Payload = json.RawMessage("null")
	}
	type outcome struct {
		value any
		err   error
	}
	finished := make(chan outcome, 1)
	go func() {
		var o outcome
		returned := false
		defer func() {
			if p := recover(); p != nil {
				o = outcome{err: fmt.Errorf("panic: %v", p)}
				returned = true
			}
			// A goroutine ended by a suspension (runtime.Goexit) sends nothing.
			if returned {
				finished <- o
			}
		}()
		o.value, o.err = wf.Run(ctx, event, step)
		returned = true
	}()
	var result *outcome
	select {
	case o := <-finished:
		result = &o
	case <-step.suspended:
	}
	// Steps still running finish first, so their outputs are kept.
	step.running.Wait()

	step.mu.Lock()
	defer step.mu.Unlock()
	var next WorkflowNext
	switch {
	case step.next != nil:
		next = *step.next
	case result == nil:
		next = WorkflowNext{Kind: "continue"}
	case result.err != nil:
		next = WorkflowNext{Kind: "fail", Error: errorText(result.err)}
	default:
		raw, err := json.Marshal(result.value)
		switch {
		case err != nil:
			next = WorkflowNext{Kind: "fail", Error: "the output is not JSON: " + err.Error()}
		case len(raw) > MaxStepOutput:
			next = WorkflowNext{Kind: "fail", Error: "the output is larger than 1 MiB"}
		default:
			next = WorkflowNext{Kind: "complete", Output: raw}
		}
	}
	answer := &WorkflowAnswer{Steps: append([]WorkflowStepResult{}, step.done...), Next: next}
	// Keep the answer within 1 MiB: steps that do not fit run again in the next call.
	for len(answer.Steps) > 1 {
		data, _ := json.Marshal(answer)
		if len(data) <= MaxInvocationBody {
			break
		}
		answer.Steps = answer.Steps[:len(answer.Steps)-1]
		answer.Next = WorkflowNext{Kind: "continue"}
	}
	return answer, nil
}
