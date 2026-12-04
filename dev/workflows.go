package dev

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"sort"
	"sync"
	"time"

	opngw "github.com/benouarets-dev/opngw-sdk"
)

// Clock is the dev runtime's time: the real clock, or a virtual one that tests set and advance.
type Clock struct {
	mu   sync.Mutex
	t    time.Time
	real bool
}

// NewClock is a virtual clock that starts at t and moves only with Set and Advance.
func NewClock(t time.Time) *Clock { return &Clock{t: t} }

// RealClock is the wall clock.
func RealClock() *Clock { return &Clock{real: true} }

// Now returns the clock's time.
func (c *Clock) Now() time.Time {
	if c.real {
		return time.Now()
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.t
}

// Virtual reports whether the clock moves only with Set and Advance.
func (c *Clock) Virtual() bool { return !c.real }

// Set moves a virtual clock to t (never backwards); it does nothing to the real clock.
func (c *Clock) Set(t time.Time) {
	if c.real {
		return
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if t.After(c.t) {
		c.t = t
	}
}

// Advance moves a virtual clock by d.
func (c *Clock) Advance(d time.Duration) { c.Set(c.Now().Add(d)) }

// WorkflowStatus is the status of an instance in the engine. The bindings RPC reports sleeping
// and waiting as "waiting" and retrying as "running".
type WorkflowStatus string

// The statuses of a [WorkflowInstance].
const (
	WorkflowQueued     WorkflowStatus = "queued"
	WorkflowRunning    WorkflowStatus = "running"
	WorkflowSleeping   WorkflowStatus = "sleeping"
	WorkflowWaiting    WorkflowStatus = "waiting"
	WorkflowRetrying   WorkflowStatus = "retrying"
	WorkflowPaused     WorkflowStatus = "paused"
	WorkflowComplete   WorkflowStatus = "complete"
	WorkflowErrored    WorkflowStatus = "errored"
	WorkflowTerminated WorkflowStatus = "terminated"
)

// WorkflowStep is a step as the engine recorded it.
type WorkflowStep struct {
	Name     string
	Status   string // complete, failed, sleeping or waiting
	Output   json.RawMessage
	Error    string
	Attempts int
	failed   bool // Error is set: the step failed for good
}

// WorkflowCaller sends one engine call (the body of POST /.opngw/v1/workflow) and returns the
// answer's status and body.
type WorkflowCaller func(ctx context.Context, body []byte) (int, []byte, error)

// WorkflowEngineOptions configure a [WorkflowEngine].
type WorkflowEngineOptions struct {
	// Name is the workflow's name in each call; default "workflow".
	Name string
	// Retries is the component's workflow.retries; nil means 3.
	Retries *int
	// Clock is the engine's time; default a virtual clock at the current time.
	Clock *Clock
}

// Engine limits, as opngw's workflow engine has them.
const (
	retryDelay       = 10 * time.Second
	minRetryDelay    = time.Second
	maxRetryDelay    = time.Hour
	maxStepRetries   = 100
	maxInstanceCalls = 10_000
	waitTimeout      = 24 * time.Hour
	maxSleep         = 365 * 24 * time.Hour
)

// WorkflowEngine is a local stand-in for opngw's workflow engine: it keeps each instance's steps,
// calls the workflow the way the engine does (replay plus new work), and applies the answer's
// next (sleeps, waits, retries with backoff). On a virtual clock a test sees a workflow through
// to its end in milliseconds.
type WorkflowEngine struct {
	name    string
	retries int
	clock   *Clock
	call    WorkflowCaller

	mu        sync.Mutex
	instances map[string]*WorkflowInstance
}

// NewWorkflowEngine runs wf in this process (opngw.RunWorkflowWithClock on the engine's clock).
func NewWorkflowEngine(wf opngw.Workflow, opts WorkflowEngineOptions) *WorkflowEngine {
	e := newEngine(nil, opts)
	e.call = func(ctx context.Context, body []byte) (int, []byte, error) {
		answer, err := opngw.RunWorkflowWithClock(ctx, wf, body, e.clock.Now)
		if err != nil {
			return 0, nil, err
		}
		out, err := json.Marshal(answer)
		return 200, out, err
	}
	return e
}

// NewWorkflowEngineCaller sends every call through call (for example to a component over HTTP).
func NewWorkflowEngineCaller(call WorkflowCaller, opts WorkflowEngineOptions) *WorkflowEngine {
	return newEngine(call, opts)
}

func newEngine(call WorkflowCaller, opts WorkflowEngineOptions) *WorkflowEngine {
	e := &WorkflowEngine{name: opts.Name, retries: 3, clock: opts.Clock, call: call, instances: map[string]*WorkflowInstance{}}
	if e.name == "" {
		e.name = "workflow"
	}
	if opts.Retries != nil {
		e.retries = *opts.Retries
	}
	if e.clock == nil {
		e.clock = NewClock(time.Now())
	}
	return e
}

// Clock returns the engine's clock.
func (e *WorkflowEngine) Clock() *Clock { return e.clock }

// Create starts an instance with params (any JSON value); an empty id gets a random UUID. A
// taken id fails with opngw.ErrInstanceExists.
func (e *WorkflowEngine) Create(id string, params any) (*WorkflowInstance, error) {
	raw, err := json.Marshal(params)
	if err != nil {
		return nil, fmt.Errorf("dev: workflow params: %w", err)
	}
	if id == "" {
		id = uuid4()
	} else if !opngw.ValidInstanceID(id) {
		return nil, fmt.Errorf("dev: %q is not an instance id: %w", id, opngw.ErrInvalid)
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	if _, ok := e.instances[id]; ok {
		return nil, fmt.Errorf("dev: instance %s: %w", id, opngw.ErrInstanceExists)
	}
	now := e.clock.Now()
	inst := &WorkflowInstance{engine: e, id: id, params: raw, created: now, status: WorkflowQueued, nextAt: now, hasNext: true, steps: map[string]*WorkflowStep{}}
	e.instances[id] = inst
	return inst, nil
}

// Instance returns the instance with that id, or nil.
func (e *WorkflowEngine) Instance(id string) *WorkflowInstance {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.instances[id]
}

// Instances returns every instance, oldest first.
func (e *WorkflowEngine) Instances() []*WorkflowInstance {
	e.mu.Lock()
	out := make([]*WorkflowInstance, 0, len(e.instances))
	for _, i := range e.instances {
		out = append(out, i)
	}
	e.mu.Unlock()
	sort.Slice(out, func(a, b int) bool { return out[a].created.Before(out[b].created) })
	return out
}

// RunDue calls every instance that is due at the engine's time, once. It returns how many it
// called.
func (e *WorkflowEngine) RunDue(ctx context.Context) (int, error) {
	n := 0
	var errs []error
	for _, inst := range e.Instances() {
		if inst.Due() {
			n++
			errs = append(errs, inst.Call(ctx))
		}
	}
	return n, errors.Join(errs...)
}

type workflowEvent struct {
	kind    string
	payload json.RawMessage
}

// WorkflowInstance is one instance of a workflow in a [WorkflowEngine].
type WorkflowInstance struct {
	engine  *WorkflowEngine
	id      string
	params  json.RawMessage
	created time.Time

	mu        sync.Mutex
	busy      bool
	status    WorkflowStatus
	paused    WorkflowStatus // the status a pause interrupted
	output    json.RawMessage
	err       string
	attempt   int
	calls     int
	nextAt    time.Time
	hasNext   bool
	waitStep  string
	waitEvent string
	steps     map[string]*WorkflowStep
	order     []string
	events    []workflowEvent
	answers   []opngw.WorkflowAnswer
}

// ID returns the instance's id.
func (i *WorkflowInstance) ID() string { return i.id }

// Status returns the instance's status.
func (i *WorkflowInstance) Status() WorkflowStatus {
	i.mu.Lock()
	defer i.mu.Unlock()
	return i.status
}

// Output returns the output of a complete instance.
func (i *WorkflowInstance) Output() json.RawMessage {
	i.mu.Lock()
	defer i.mu.Unlock()
	return i.output
}

// Error returns why the instance errored, or the error of its current retry.
func (i *WorkflowInstance) Error() string {
	i.mu.Lock()
	defer i.mu.Unlock()
	return i.err
}

// Calls returns how many calls the instance had.
func (i *WorkflowInstance) Calls() int {
	i.mu.Lock()
	defer i.mu.Unlock()
	return i.calls
}

// NextAt returns when the instance is due next; ok is false when nothing is scheduled.
func (i *WorkflowInstance) NextAt() (time.Time, bool) {
	i.mu.Lock()
	defer i.mu.Unlock()
	return i.nextAt, i.hasNext
}

// Steps returns the recorded steps in the order they were first recorded.
func (i *WorkflowInstance) Steps() []WorkflowStep {
	i.mu.Lock()
	defer i.mu.Unlock()
	out := make([]WorkflowStep, 0, len(i.order))
	for _, name := range i.order {
		out = append(out, *i.steps[name])
	}
	return out
}

// Answers returns every call's answer, in order.
func (i *WorkflowInstance) Answers() []opngw.WorkflowAnswer {
	i.mu.Lock()
	defer i.mu.Unlock()
	return append([]opngw.WorkflowAnswer(nil), i.answers...)
}

func ended(s WorkflowStatus) bool {
	return s == WorkflowComplete || s == WorkflowErrored || s == WorkflowTerminated
}

// Ended reports whether the instance has ended (complete, errored or terminated).
func (i *WorkflowInstance) Ended() bool { return ended(i.Status()) }

// Due reports whether the instance should be called at the engine's time.
func (i *WorkflowInstance) Due() bool {
	i.mu.Lock()
	defer i.mu.Unlock()
	if i.busy || ended(i.status) || i.status == WorkflowPaused || !i.hasNext {
		return false
	}
	return !i.nextAt.After(i.engine.clock.Now())
}

// SendEvent delivers an event, as POST …/instances/{id}/events does.
func (i *WorkflowInstance) SendEvent(eventType string, payload any) error {
	raw, err := json.Marshal(payload)
	if err != nil {
		return fmt.Errorf("dev: event payload: %w", err)
	}
	i.mu.Lock()
	defer i.mu.Unlock()
	if ended(i.status) {
		return fmt.Errorf("dev: instance %s: %w", i.id, opngw.ErrInstanceFinished)
	}
	i.events = append(i.events, workflowEvent{eventType, raw})
	if i.status == WorkflowWaiting && i.waitEvent == eventType {
		i.nextAt = i.engine.clock.Now()
	}
	return nil
}

// Pause holds the instance after its current call; Resume lets it go on.
func (i *WorkflowInstance) Pause() error {
	i.mu.Lock()
	defer i.mu.Unlock()
	if ended(i.status) {
		return fmt.Errorf("dev: instance %s: %w", i.id, opngw.ErrInstanceFinished)
	}
	if i.status != WorkflowPaused {
		i.paused, i.status = i.status, WorkflowPaused
	}
	return nil
}

// Resume lets a paused instance go on.
func (i *WorkflowInstance) Resume() error {
	i.mu.Lock()
	defer i.mu.Unlock()
	if ended(i.status) {
		return fmt.Errorf("dev: instance %s: %w", i.id, opngw.ErrInstanceFinished)
	}
	if i.status == WorkflowPaused {
		i.status = i.paused
	}
	return nil
}

// Terminate ends the instance.
func (i *WorkflowInstance) Terminate() error {
	i.mu.Lock()
	defer i.mu.Unlock()
	if ended(i.status) {
		return fmt.Errorf("dev: instance %s: %w", i.id, opngw.ErrInstanceFinished)
	}
	i.status, i.hasNext = WorkflowTerminated, false
	return nil
}

// Restart drops steps and events and queues the instance again with its params.
func (i *WorkflowInstance) Restart() error {
	i.mu.Lock()
	defer i.mu.Unlock()
	if i.busy {
		return fmt.Errorf("dev: instance %s: %w", i.id, opngw.ErrBusy)
	}
	i.status, i.output, i.err, i.attempt, i.calls = WorkflowQueued, nil, "", 0, 0
	i.nextAt, i.hasNext, i.waitStep, i.waitEvent = i.engine.clock.Now(), true, "", ""
	i.steps, i.order, i.events, i.answers = map[string]*WorkflowStep{}, nil, nil, nil
	return nil
}

func (i *WorkflowInstance) record(step WorkflowStep) error {
	if _, ok := i.steps[step.Name]; !ok {
		i.order = append(i.order, step.Name)
	}
	i.steps[step.Name] = &step
	if len(i.steps) > 1024 {
		return errors.New("more than 1024 steps")
	}
	return nil
}

func (i *WorkflowInstance) takeEvent(kind string) (json.RawMessage, bool) {
	for n, e := range i.events {
		if e.kind == kind {
			i.events = append(i.events[:n], i.events[n+1:]...)
			return e.payload, true
		}
	}
	return nil, false
}

func (i *WorkflowInstance) finish(s WorkflowStatus) {
	i.status, i.hasNext = s, false
}

func clampDelay(d time.Duration) time.Duration {
	return min(max(d, minRetryDelay), maxRetryDelay)
}

func backoffDelay(base time.Duration, backoff opngw.Backoff, attempt int) time.Duration {
	n := max(attempt, 1)
	start := clampDelay(base)
	switch backoff {
	case opngw.BackoffConstant:
		return start
	case opngw.BackoffLinear:
		return clampDelay(start * time.Duration(n))
	}
	return clampDelay(time.Duration(float64(start) * math.Pow(2, float64(min(n-1, 30)))))
}

type callBody struct {
	Version  int    `json:"version"`
	Workflow string `json:"workflow"`
	Instance struct {
		ID        string          `json:"id"`
		Params    json.RawMessage `json:"params"`
		CreatedAt string          `json:"created_at"`
	} `json:"instance"`
	Steps map[string]map[string]any `json:"steps"`
}

// Call makes one call of the engine and applies what follows from its answer.
func (i *WorkflowInstance) Call(ctx context.Context) error {
	i.mu.Lock()
	if i.busy || ended(i.status) || i.status == WorkflowPaused {
		i.mu.Unlock()
		return nil
	}
	now := i.engine.clock.Now()
	if i.calls >= maxInstanceCalls {
		i.err = fmt.Sprintf("invocation_limit: the instance was called %d times, the most one instance may be called; retry or restart it to go on", i.calls)
		i.finish(WorkflowErrored)
		i.mu.Unlock()
		return nil
	}
	if i.waitStep != "" {
		name := i.waitStep
		switch i.status {
		case WorkflowSleeping:
			_ = i.record(WorkflowStep{Name: name, Status: "complete", Output: json.RawMessage("null"), Attempts: 1})
		case WorkflowWaiting:
			if payload, ok := i.takeEvent(i.waitEvent); ok {
				_ = i.record(WorkflowStep{Name: name, Status: "complete", Output: payload, Attempts: 1})
			} else if i.hasNext && !i.nextAt.After(now) {
				_ = i.record(WorkflowStep{Name: name, Status: "failed", Error: "timeout", Attempts: 1, failed: true})
			} else {
				i.mu.Unlock()
				return nil
			}
		}
		i.waitStep, i.waitEvent = "", ""
	}
	i.calls++
	i.busy = true
	i.status = WorkflowRunning
	var body callBody
	body.Version = 1
	body.Workflow = i.engine.name
	body.Instance.ID = i.id
	body.Instance.Params = i.params
	body.Instance.CreatedAt = i.created.UTC().Format("2006-01-02T15:04:05.000Z")
	body.Steps = map[string]map[string]any{}
	for _, s := range i.steps {
		switch {
		case s.Status == "complete":
			out := s.Output
			if out == nil {
				out = json.RawMessage("null")
			}
			body.Steps[s.Name] = map[string]any{"output": out}
		case s.Status == "failed" && s.failed:
			body.Steps[s.Name] = map[string]any{"error": s.Error, "attempts": s.Attempts}
		case s.Status == "failed":
			body.Steps[s.Name] = map[string]any{"attempts": s.Attempts}
		}
	}
	data, err := json.Marshal(body)
	i.mu.Unlock()
	var status int
	var reply []byte
	if err == nil {
		status, reply, err = i.engine.call(ctx, data)
	}
	i.mu.Lock()
	defer i.mu.Unlock()
	i.busy = false
	if i.status == WorkflowTerminated {
		return nil
	}
	var answer opngw.WorkflowAnswer
	problem := ""
	switch {
	case err != nil:
		problem = err.Error()
	case status != 200:
		problem = fmt.Sprintf("status %d: %s", status, reply)
	default:
		if e := json.Unmarshal(reply, &answer); e != nil || answer.Next.Kind == "" {
			problem = "invalid answer"
		}
	}
	paused := i.status == WorkflowPaused
	if problem != "" {
		i.attempt++
		i.err = problem
		if i.attempt > i.engine.retries {
			i.finish(WorkflowErrored)
		} else {
			i.status = WorkflowRetrying
			i.nextAt, i.hasNext = now.Add(backoffDelay(retryDelay, opngw.BackoffExponential, i.attempt)), true
		}
		i.repause(paused)
		return nil
	}
	i.answers = append(i.answers, answer)
	i.attempt = 0
	i.err = ""
	if err := i.apply(answer, now); err != nil {
		i.err = err.Error()
		i.finish(WorkflowErrored)
	}
	i.repause(paused)
	return nil
}

// repause keeps a pause that came during a call.
func (i *WorkflowInstance) repause(paused bool) {
	if paused && !ended(i.status) {
		i.paused, i.status = i.status, WorkflowPaused
	}
}

func (i *WorkflowInstance) apply(answer opngw.WorkflowAnswer, now time.Time) error {
	attempts := func(name string) int {
		if s, ok := i.steps[name]; ok {
			return s.Attempts + 1
		}
		return 1
	}
	finished := 0
	for _, done := range answer.Steps {
		if s, ok := i.steps[done.Name]; ok && s.Status == "complete" {
			continue
		}
		out := done.Output
		if out == nil {
			out = json.RawMessage("null")
		}
		if err := i.record(WorkflowStep{Name: done.Name, Status: "complete", Output: out, Attempts: attempts(done.Name)}); err != nil {
			return err
		}
		finished++
	}
	next := answer.Next
	switch next.Kind {
	case "continue":
		i.status, i.hasNext = WorkflowQueued, true
		i.nextAt = now
		if finished == 0 {
			i.nextAt = now.Add(minRetryDelay)
		}
	case "sleep":
		until, err := time.Parse(time.RFC3339Nano, next.Until)
		if err != nil {
			return fmt.Errorf("sleep until %q: %w", next.Until, err)
		}
		if until.Before(now) {
			until = now
		}
		if limit := now.Add(maxSleep); until.After(limit) {
			until = limit
		}
		if err := i.record(WorkflowStep{Name: next.Name, Status: "sleeping", Attempts: attempts(next.Name)}); err != nil {
			return err
		}
		i.status, i.nextAt, i.hasNext, i.waitStep = WorkflowSleeping, until, true, next.Name
	case "wait":
		if payload, ok := i.takeEvent(next.Event); ok {
			if err := i.record(WorkflowStep{Name: next.Name, Status: "complete", Output: payload, Attempts: attempts(next.Name)}); err != nil {
				return err
			}
			i.status, i.nextAt, i.hasNext = WorkflowQueued, now, true
			return nil
		}
		if err := i.record(WorkflowStep{Name: next.Name, Status: "waiting", Attempts: attempts(next.Name)}); err != nil {
			return err
		}
		timeout := waitTimeout
		if next.TimeoutMs != nil {
			timeout = time.Duration(*next.TimeoutMs) * time.Millisecond
		}
		i.status, i.nextAt, i.hasNext = WorkflowWaiting, now.Add(min(timeout, maxSleep)), true
		i.waitStep, i.waitEvent = next.Name, next.Event
	case "retry":
		previous, ok := i.steps[next.Name]
		if ok && previous.Status == "failed" && previous.failed {
			return fmt.Errorf("retries_exhausted: step %q failed for good after %d attempts and was answered with retry again: %s", next.Name, previous.Attempts, next.Error)
		}
		if ok && previous.Status == "complete" {
			return fmt.Errorf("step %q finished already and cannot be retried", next.Name)
		}
		failed := attempts(next.Name)
		limit := i.engine.retries
		delay, backoff := retryDelay, opngw.BackoffExponential
		if r := next.Retries; r != nil {
			if r.Limit != nil {
				limit = *r.Limit
			}
			if r.DelayMs != nil {
				delay = time.Duration(*r.DelayMs) * time.Millisecond
			}
			if r.Backoff != "" {
				backoff = r.Backoff
			}
		}
		limit = min(limit, maxStepRetries)
		exhausted := failed > limit
		step := WorkflowStep{Name: next.Name, Status: "failed", Attempts: failed}
		if exhausted {
			step.Error, step.failed = next.Error, true
		}
		if err := i.record(step); err != nil {
			return err
		}
		if exhausted {
			i.status, i.nextAt, i.hasNext = WorkflowQueued, now, true
		} else {
			i.status, i.err, i.hasNext = WorkflowRetrying, next.Error, true
			i.nextAt = now.Add(backoffDelay(delay, backoff, failed))
		}
	case "complete":
		i.output = next.Output
		if i.output == nil {
			i.output = json.RawMessage("null")
		}
		i.finish(WorkflowComplete)
	case "fail":
		i.err = next.Error
		i.finish(WorkflowErrored)
	default:
		return fmt.Errorf("unknown next kind %q", next.Kind)
	}
	return nil
}

// RunOptions configure [WorkflowInstance.Run].
type RunOptions struct {
	// Timeouts lets a wait for an event that has not come run into its timeout.
	Timeouts bool
	// MaxCalls bounds the calls; default the engine's limit plus one.
	MaxCalls int
}

// Run calls the instance until it ends or waits for an event that has not come. On a virtual
// clock it moves the clock to each sleep's or retry's end; on the real clock it waits for them.
func (i *WorkflowInstance) Run(ctx context.Context, opts RunOptions) error {
	limit := opts.MaxCalls
	if limit <= 0 {
		limit = maxInstanceCalls + 1
	}
	clock := i.engine.clock
	for n := 0; n < limit; n++ {
		i.mu.Lock()
		status, next, hasNext, waitEvent := i.status, i.nextAt, i.hasNext, i.waitEvent
		pending := false
		for _, e := range i.events {
			pending = pending || e.kind == waitEvent
		}
		i.mu.Unlock()
		if ended(status) || status == WorkflowPaused {
			return nil
		}
		if status == WorkflowWaiting && !pending && !opts.Timeouts && (!hasNext || next.After(clock.Now())) {
			return nil
		}
		if hasNext && next.After(clock.Now()) && !(status == WorkflowWaiting && pending) {
			if clock.Virtual() {
				clock.Set(next)
			} else {
				select {
				case <-ctx.Done():
					return ctx.Err()
				case <-time.After(time.Until(next)):
				}
			}
		}
		if err := i.Call(ctx); err != nil {
			return err
		}
	}
	if i.Ended() {
		return nil
	}
	return fmt.Errorf("dev: the workflow made more than %d calls", limit)
}
