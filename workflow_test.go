package opngw

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

const testToken = "invocation-token"

// fakeEngine is a copy of the control plane's workflow engine (opngw workflows.rs: replay and
// apply) on a virtual clock, calling the component over HTTP as the runner does.
type fakeEngine struct {
	t       *testing.T
	url     string
	retries int
	now     time.Time

	status   string
	output   json.RawMessage
	errText  string
	attempt  int
	nextAt   time.Time
	waitStep string
	waitType string
	steps    map[string]*fakeStep
	order    []string
	events   []fakeEvent
	answers  []WorkflowAnswer
	params   any
	calls    int
}

// The engine's limits (opngw ADR-0087 addendum "Limits the engine enforces").
const (
	fakeMinRetryDelay  = time.Second
	fakeMaxRetryDelay  = time.Hour
	fakeMaxStepRetries = 100
)

type fakeStep struct {
	status   string
	output   json.RawMessage
	err      *string
	attempts int
}

type fakeEvent struct {
	kind    string
	payload json.RawMessage
}

func newFakeEngine(t *testing.T, handler http.Handler, params any) *fakeEngine {
	srv := httptest.NewServer(handler)
	t.Cleanup(srv.Close)
	return &fakeEngine{t: t, url: srv.URL, retries: 3, now: time.Date(2026, 12, 4, 10, 0, 0, 0, time.UTC),
		status: "queued", steps: map[string]*fakeStep{}, params: params}
}

func (e *fakeEngine) record(name string, s *fakeStep) {
	if _, ok := e.steps[name]; !ok {
		e.order = append(e.order, name)
	}
	e.steps[name] = s
}

func (e *fakeEngine) attempts(name string) int {
	if s, ok := e.steps[name]; ok {
		return s.attempts + 1
	}
	return 1
}

func (e *fakeEngine) take(kind string) (json.RawMessage, bool) {
	for i, ev := range e.events {
		if ev.kind == kind {
			e.events = append(e.events[:i], e.events[i+1:]...)
			return ev.payload, true
		}
	}
	return nil, false
}

func (e *fakeEngine) send(kind string, payload any) {
	raw, _ := json.Marshal(payload)
	e.events = append(e.events, fakeEvent{kind, raw})
}

func (e *fakeEngine) ended() bool {
	return e.status == "complete" || e.status == "errored"
}

func (e *fakeEngine) call() {
	e.calls++
	if e.waitStep != "" {
		switch e.status {
		case "sleeping":
			e.record(e.waitStep, &fakeStep{status: "complete", output: json.RawMessage("null"), attempts: 1})
		case "waiting":
			if p, ok := e.take(e.waitType); ok {
				e.record(e.waitStep, &fakeStep{status: "complete", output: p, attempts: 1})
			} else if !e.nextAt.After(e.now) {
				timeout := "timeout"
				e.record(e.waitStep, &fakeStep{status: "failed", err: &timeout, attempts: 1})
			} else {
				return
			}
		}
		e.waitStep, e.waitType = "", ""
	}
	replay := map[string]any{}
	for name, s := range e.steps {
		switch {
		case s.status == "complete":
			replay[name] = map[string]any{"output": s.output}
		case s.status == "failed" && s.err == nil:
			replay[name] = map[string]any{"attempts": s.attempts}
		case s.status == "failed":
			replay[name] = map[string]any{"error": *s.err, "attempts": s.attempts}
		}
	}
	body, _ := json.Marshal(map[string]any{
		"version": 1, "workflow": "checkout",
		"instance": map[string]any{"id": "i-1", "params": e.params, "created_at": "2026-12-04T10:00:00.000Z"},
		"steps":    replay,
	})
	req, _ := http.NewRequest("POST", e.url+WorkflowPath, bytes.NewReader(body))
	req.Header.Set("authorization", "Bearer "+testToken)
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		e.t.Fatal(err)
	}
	data, _ := io.ReadAll(res.Body)
	res.Body.Close()
	var answer WorkflowAnswer
	if res.StatusCode != 200 || json.Unmarshal(data, &answer) != nil || answer.Next.Kind == "" {
		e.attempt++
		e.errText = fmt.Sprintf("status %d: %s", res.StatusCode, data)
		if e.attempt > e.retries {
			e.status = "errored"
		} else {
			e.status, e.nextAt = "retrying", e.now.Add(10*time.Second<<(e.attempt-1))
		}
		return
	}
	e.answers = append(e.answers, answer)
	e.attempt = 0
	finished := 0
	for _, done := range answer.Steps {
		if s, ok := e.steps[done.Name]; ok && s.status == "complete" {
			continue
		}
		e.record(done.Name, &fakeStep{status: "complete", output: done.Output, attempts: e.attempts(done.Name)})
		finished++
	}
	n := answer.Next
	switch n.Kind {
	case "continue":
		e.status, e.nextAt = "queued", e.now
		if finished == 0 {
			e.nextAt = e.now.Add(fakeMinRetryDelay)
		}
	case "sleep":
		until, err := time.Parse(time.RFC3339Nano, n.Until)
		if err != nil {
			e.t.Fatalf("until %q: %v", n.Until, err)
		}
		if until.Before(e.now) {
			until = e.now
		}
		e.record(n.Name, &fakeStep{status: "sleeping", attempts: e.attempts(n.Name)})
		e.status, e.nextAt, e.waitStep = "sleeping", until, n.Name
	case "wait":
		if p, ok := e.take(n.Event); ok {
			e.record(n.Name, &fakeStep{status: "complete", output: p, attempts: e.attempts(n.Name)})
			e.status, e.nextAt = "queued", e.now
			return
		}
		timeout := 24 * time.Hour
		if n.TimeoutMs != nil {
			timeout = time.Duration(*n.TimeoutMs) * time.Millisecond
		}
		e.record(n.Name, &fakeStep{status: "waiting", attempts: e.attempts(n.Name)})
		e.status, e.nextAt, e.waitStep, e.waitType = "waiting", e.now.Add(timeout), n.Name, n.Event
	case "retry":
		if s, ok := e.steps[n.Name]; ok && s.status == "failed" && s.err != nil {
			// The recorded error was not thrown: no further attempt, whatever the answer asks.
			e.status = "errored"
			e.errText = fmt.Sprintf("retries_exhausted: step %q failed for good after %d attempts and was answered with retry again: %s", n.Name, s.attempts, n.Error)
			return
		}
		failed := e.attempts(n.Name)
		limit, delay, backoff := e.retries, 10*time.Second, BackoffExponential
		if n.Retries != nil {
			if n.Retries.Limit != nil {
				limit = *n.Retries.Limit
			}
			if n.Retries.DelayMs != nil {
				delay = time.Duration(*n.Retries.DelayMs) * time.Millisecond
			}
			if n.Retries.Backoff != "" {
				backoff = n.Retries.Backoff
			}
		}
		limit = min(limit, fakeMaxStepRetries)
		delay = min(max(delay, fakeMinRetryDelay), fakeMaxRetryDelay)
		s := &fakeStep{status: "failed", attempts: failed}
		if failed > limit {
			msg := n.Error
			s.err = &msg
			e.record(n.Name, s)
			e.status, e.nextAt = "queued", e.now
			return
		}
		e.record(n.Name, s)
		switch backoff {
		case BackoffLinear:
			delay *= time.Duration(failed)
		case BackoffExponential:
			delay <<= min(failed-1, 30)
		}
		delay = min(max(delay, fakeMinRetryDelay), fakeMaxRetryDelay)
		e.status, e.nextAt, e.errText = "retrying", e.now.Add(delay), n.Error
	case "complete":
		e.status, e.output = "complete", n.Output
	case "fail":
		e.status, e.errText = "errored", n.Error
	default:
		e.t.Fatalf("unknown next %q", n.Kind)
	}
}

// run calls until the instance ends or waits for an event that has not come; timeouts lets
// waits run out.
func (e *fakeEngine) run(timeouts bool) {
	for range 1000 {
		if e.ended() {
			return
		}
		if e.status == "waiting" {
			_, has := e.peek(e.waitType)
			if !has && e.nextAt.After(e.now) && !timeouts {
				return
			}
		}
		if e.nextAt.After(e.now) {
			e.now = e.nextAt
		}
		e.call()
	}
	e.t.Fatal("more than 1000 calls")
}

func (e *fakeEngine) peek(kind string) (json.RawMessage, bool) {
	for _, ev := range e.events {
		if ev.kind == kind {
			return ev.payload, true
		}
	}
	return nil, false
}

type reservation struct {
	ID int       `json:"id"`
	At time.Time `json:"at"`
}

type checkout struct {
	mu  sync.Mutex
	log []string
}

func (c *checkout) note(s string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.log = append(c.log, s)
}

func (c *checkout) Run(ctx context.Context, event WorkflowEvent, step *Step) (any, error) {
	c.note("run")
	var params struct {
		Order int `json:"order"`
	}
	if err := event.Decode(&params); err != nil {
		return nil, err
	}
	r, err := Do(step, "reserve", func(context.Context) (reservation, error) {
		c.note("reserve")
		return reservation{ID: params.Order * 10, At: time.Unix(0, 0).UTC()}, nil
	})
	if err != nil {
		return nil, err
	}
	if err := step.Sleep("cool-off", 10*time.Minute); err != nil {
		return nil, err
	}
	approval, err := WaitForEvent[struct {
		By string `json:"by"`
	}](step, "approval", "approved", 24*time.Hour)
	if err != nil {
		return nil, err
	}
	paid, err := Do(step, "pay", func(context.Context) (string, error) {
		c.note("pay")
		return fmt.Sprintf("paid %d by %s", r.ID, approval.By), nil
	})
	if err != nil {
		return nil, err
	}
	return map[string]any{"paid": paid, "instance": event.InstanceID}, nil
}

func invocations(wf Workflow) *Invocations {
	return &Invocations{Workflow: wf, Token: testToken}
}

func TestWorkflowReplaysSleepsWaitsAndCompletes(t *testing.T) {
	wf := &checkout{}
	e := newFakeEngine(t, invocations(wf), map[string]int{"order": 7})
	e.run(false)
	if e.status != "waiting" {
		t.Fatalf("status %s (%s)", e.status, e.errText)
	}
	if got := strings.Join(wf.log, ","); got != "run,reserve,run" {
		t.Errorf("log %s", got)
	}
	first := e.answers[0]
	if first.Next.Kind != "sleep" || first.Next.Name != "cool-off" || len(first.Steps) != 1 ||
		string(first.Steps[0].Output) != `{"id":70,"at":"1970-01-01T00:00:00Z"}` {
		t.Errorf("first answer %+v", first)
	}
	if n := e.answers[1].Next; n.Kind != "wait" || n.Event != "approved" || n.TimeoutMs == nil || *n.TimeoutMs != 86_400_000 {
		t.Errorf("second answer %+v", n)
	}
	e.send("approved", map[string]string{"by": "ada"})
	e.run(false)
	if e.status != "complete" || string(e.output) != `{"instance":"i-1","paid":"paid 70 by ada"}` {
		t.Fatalf("status %s output %s (%s)", e.status, e.output, e.errText)
	}
	if got := strings.Join(wf.log, ","); got != "run,reserve,run,run,pay" {
		t.Errorf("log %s", got)
	}
	if strings.Join(e.order, ",") != "reserve,cool-off,approval,pay" {
		t.Errorf("steps %v", e.order)
	}
}

func TestWorkflowSleepUntilComesFromTheClock(t *testing.T) {
	start := time.Date(2026, 12, 4, 10, 0, 0, 0, time.UTC)
	body := []byte(`{"version":1,"workflow":"checkout","instance":{"id":"i","params":{"order":1},"created_at":"2026-12-04T10:00:00Z"},"steps":{"reserve":{"output":{"id":10}}}}`)
	answer, err := runWorkflow(context.Background(), &checkout{}, body, func() time.Time { return start })
	if err != nil {
		t.Fatal(err)
	}
	if answer.Next.Kind != "sleep" || answer.Next.Until != "2026-12-04T10:10:00Z" || len(answer.Steps) != 0 {
		t.Errorf("answer %+v", answer)
	}
}

func TestWorkflowRetriesWithTheStepsOwnSettings(t *testing.T) {
	tries := 0
	wf := WorkflowFunc(func(ctx context.Context, _ WorkflowEvent, step *Step) (any, error) {
		return Do(step, "flaky", func(context.Context) (int, error) {
			tries++
			if tries < 3 {
				return 0, fmt.Errorf("try %d failed", tries)
			}
			return tries, nil
		}, WithRetries(3, 2*time.Second, BackoffLinear))
	})
	e := newFakeEngine(t, invocations(wf), nil)
	start := e.now
	e.run(false)
	if e.status != "complete" || string(e.output) != "3" {
		t.Fatalf("status %s output %s (%s)", e.status, e.output, e.errText)
	}
	n := e.answers[0].Next
	if n.Kind != "retry" || n.Error != "try 1 failed" || *n.Retries.Limit != 3 || *n.Retries.DelayMs != 2000 || n.Retries.Backoff != BackoffLinear {
		t.Errorf("first answer %+v", n)
	}
	if got := e.now.Sub(start); got != 6*time.Second {
		t.Errorf("waited %s, want 6s (2 s, then 4 s)", got)
	}
}

func TestWorkflowStepErrorsAndNonRetryable(t *testing.T) {
	var seen *StepError
	wf := WorkflowFunc(func(ctx context.Context, _ WorkflowEvent, step *Step) (any, error) {
		_, err := Do(step, "ship", func(context.Context) (string, error) {
			return "", errors.New("no stock")
		}, WithRetries(1, time.Second, BackoffConstant))
		if errors.As(err, &seen) {
			return Do(step, "refund", func(context.Context) (string, error) { return "refunded", nil })
		}
		return "shipped", err
	})
	e := newFakeEngine(t, invocations(wf), nil)
	e.run(false)
	if e.status != "complete" || string(e.output) != `"refunded"` {
		t.Fatalf("status %s output %s (%s)", e.status, e.output, e.errText)
	}
	if seen == nil || seen.Step != "ship" || seen.Message != "no stock" || seen.Attempts != 2 {
		t.Errorf("step error %+v", seen)
	}

	calls := 0
	hard := WorkflowFunc(func(ctx context.Context, _ WorkflowEvent, step *Step) (any, error) {
		return Do(step, "check", func(context.Context) (int, error) {
			calls++
			return 0, NonRetryable(errors.New("invalid order"))
		})
	})
	e = newFakeEngine(t, invocations(hard), nil)
	e.run(false)
	if calls != 1 || e.status != "errored" || e.errText != "step check: invalid order" {
		t.Errorf("calls %d status %s error %q", calls, e.status, e.errText)
	}
	if r := e.answers[0].Next.Retries; r == nil || *r.Limit != 0 {
		t.Errorf("non-retryable answer %+v", e.answers[0].Next)
	}

	boom := WorkflowFunc(func(context.Context, WorkflowEvent, *Step) (any, error) { panic("boom") })
	e = newFakeEngine(t, invocations(boom), nil)
	e.run(false)
	if e.status != "errored" || e.answers[0].Next.Kind != "fail" || e.errText != "panic: boom" {
		t.Errorf("panic: %s %q", e.status, e.errText)
	}
}

func TestWorkflowNeverRetriesAStepWhoseRetriesAreUsedUp(t *testing.T) {
	tries := 0
	wf := WorkflowFunc(func(ctx context.Context, _ WorkflowEvent, step *Step) (any, error) {
		_, err := Do(step, "pay", func(context.Context) (string, error) {
			tries++
			return "", errors.New("card declined")
		}, WithRetries(2, time.Millisecond, BackoffConstant))
		if err != nil {
			// Running the step again under the same name returns the recorded error again.
			_, err = Do(step, "pay", func(context.Context) (string, error) { return "paid", nil })
		}
		return nil, err
	})
	e := newFakeEngine(t, invocations(wf), nil)
	start := e.now
	e.run(false)
	var kinds []string
	for _, a := range e.answers {
		kinds = append(kinds, a.Next.Kind)
	}
	if got := strings.Join(kinds, ","); tries != 3 || got != "retry,retry,retry,fail" {
		t.Fatalf("tries %d answers %s", tries, got)
	}
	if e.status != "errored" || e.errText != "step pay: card declined" || e.calls != 4 {
		t.Errorf("status %s error %q calls %d", e.status, e.errText, e.calls)
	}
	// A delay below a second is a second; the throw follows the last attempt at once.
	if d := e.now.Sub(start); d != 2*time.Second {
		t.Errorf("took %s", d)
	}

	// A component that answers retry again after the limit ends the instance.
	raw := http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = io.WriteString(w, `{"steps":[],"next":{"kind":"retry","name":"pay","error":"x","retries":{"limit":1}}}`)
	})
	e = newFakeEngine(t, raw, nil)
	e.run(false)
	if e.status != "errored" || e.calls != 3 || !strings.HasPrefix(e.errText, `retries_exhausted: step "pay" failed for good after 2 attempts`) {
		t.Errorf("status %s calls %d error %q", e.status, e.calls, e.errText)
	}
}

func TestWorkflowWaitTimesOut(t *testing.T) {
	wf := WorkflowFunc(func(ctx context.Context, _ WorkflowEvent, step *Step) (any, error) {
		_, err := WaitForEvent[any](step, "approval", "approved", time.Minute)
		if errors.Is(err, ErrWaitTimeout) {
			return "timed out", nil
		}
		return "approved", err
	})
	e := newFakeEngine(t, invocations(wf), nil)
	start := e.now
	e.run(false)
	if e.status != "waiting" {
		t.Fatalf("status %s", e.status)
	}
	e.run(true)
	if e.status != "complete" || string(e.output) != `"timed out"` || e.now.Sub(start) != time.Minute {
		t.Errorf("status %s output %s after %s", e.status, e.output, e.now.Sub(start))
	}
}

func TestWorkflowParallelStepsKeepTheirOutputs(t *testing.T) {
	var runs int
	var mu sync.Mutex
	wf := WorkflowFunc(func(ctx context.Context, _ WorkflowEvent, step *Step) (any, error) {
		var wg sync.WaitGroup
		results := make([]int, 3)
		for i, name := range []string{"a", "b", "a"} {
			wg.Add(1)
			go func() {
				defer wg.Done()
				v, _ := Do(step, name, func(context.Context) (int, error) {
					if name == "b" {
						time.Sleep(5 * time.Millisecond)
						return 0, errors.New("b failed")
					}
					mu.Lock()
					defer mu.Unlock()
					runs++
					return runs, nil
				})
				results[i] = v
			}()
		}
		wg.Wait()
		return results, nil
	})
	body := []byte(`{"version":1,"workflow":"w","instance":{"id":"i","params":null,"created_at":"x"},"steps":{}}`)
	answer, err := RunWorkflow(context.Background(), wf, body)
	if err != nil {
		t.Fatal(err)
	}
	if runs != 1 || len(answer.Steps) != 1 || answer.Steps[0].Name != "a" || string(answer.Steps[0].Output) != "1" {
		t.Errorf("runs %d steps %+v", runs, answer.Steps)
	}
	if answer.Next.Kind != "retry" || answer.Next.Name != "b" || answer.Next.Error != "b failed" {
		t.Errorf("next %+v", answer.Next)
	}
}

func TestWorkflowLargeOutputsAndTimeouts(t *testing.T) {
	big := strings.Repeat("x", 200<<10)
	wf := WorkflowFunc(func(ctx context.Context, _ WorkflowEvent, step *Step) (any, error) {
		for i := range 6 {
			if _, err := Do(step, fmt.Sprintf("part-%d", i), func(context.Context) (string, error) { return big, nil }); err != nil {
				return nil, err
			}
		}
		return "done", nil
	})
	e := newFakeEngine(t, invocations(wf), nil)
	e.run(false)
	if e.status != "complete" || len(e.answers) < 2 || e.answers[0].Next.Kind != "continue" {
		t.Fatalf("status %s, %d answers", e.status, len(e.answers))
	}
	for _, a := range e.answers {
		if data, _ := json.Marshal(a); len(data) > MaxInvocationBody {
			t.Errorf("answer of %d bytes", len(data))
		}
	}
	body := []byte(`{"version":1,"workflow":"w","instance":{"id":"i","params":null,"created_at":"x"}}`)
	huge := WorkflowFunc(func(ctx context.Context, _ WorkflowEvent, step *Step) (any, error) {
		return Do(step, "huge", func(context.Context) (string, error) { return strings.Repeat("y", 1<<20), nil })
	})
	answer, err := RunWorkflow(context.Background(), huge, body)
	if err != nil || answer.Next.Kind != "retry" || *answer.Next.Retries.Limit != 0 {
		t.Errorf("huge: %+v %v", answer, err)
	}
	slow := WorkflowFunc(func(ctx context.Context, _ WorkflowEvent, step *Step) (any, error) {
		return Do(step, "slow", func(context.Context) (int, error) { select {} }, WithTimeout(20*time.Millisecond))
	})
	answer, err = RunWorkflow(context.Background(), slow, body)
	if err != nil || answer.Next.Kind != "retry" || answer.Next.Error != "step slow took longer than 20ms" {
		t.Errorf("slow: %+v %v", answer.Next, err)
	}
	if _, err := RunWorkflow(context.Background(), slow, []byte(`{"version":2}`)); err == nil {
		t.Error("version 2 accepted")
	}
}

func TestInvocationsHandler(t *testing.T) {
	var fired []ScheduledController
	h := &Invocations{
		Token: testToken,
		Scheduled: func(ctx context.Context, c ScheduledController) error {
			if c.Cron == "fail" {
				return errors.New(strings.Repeat("e", 5000))
			}
			fired = append(fired, c)
			return nil
		},
		Workflows: map[string]Workflow{"checkout": &checkout{}},
		Next:      http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { _, _ = io.WriteString(w, "app") }),
	}
	srv := httptest.NewServer(h)
	defer srv.Close()
	post := func(path, token, body string) (int, string) {
		req, _ := http.NewRequest("POST", srv.URL+path, strings.NewReader(body))
		if token != "" {
			req.Header.Set("authorization", "Bearer "+token)
		}
		res, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer res.Body.Close()
		data, _ := io.ReadAll(res.Body)
		return res.StatusCode, string(data)
	}
	if status, body := post(ScheduledPath, testToken, `{"cron":"*/5 * * * *","scheduled_time":1796356800000}`); status != 200 || body != `{"ok":true}` {
		t.Errorf("fire: %d %s", status, body)
	}
	if len(fired) != 1 || fired[0].Cron != "*/5 * * * *" || !fired[0].ScheduledTime.Equal(time.UnixMilli(1796356800000)) {
		t.Errorf("fired %+v", fired)
	}
	for _, token := range []string{"", "wrong", testToken + "x"} {
		if status, _ := post(ScheduledPath, token, `{"cron":"x"}`); status != 401 {
			t.Errorf("token %q: %d", token, status)
		}
	}
	if len(fired) != 1 {
		t.Errorf("fired without a token")
	}
	status, body := post(ScheduledPath, testToken, `{"cron":"fail"}`)
	var p struct {
		Error struct{ Code, Message string }
	}
	_ = json.Unmarshal([]byte(body), &p)
	if status != 500 || p.Error.Code != "failed" || len(p.Error.Message) != 4096 {
		t.Errorf("failed fire: %d %s", status, p.Error.Code)
	}
	if status, _ := post(ScheduledPath, testToken, `[1]`); status != 400 {
		t.Errorf("array body: %d", status)
	}
	if status, _ := post(ScheduledPath, testToken, `{"pad":"`+strings.Repeat("x", 1<<20)+`"}`); status != 413 {
		t.Errorf("large body: %d", status)
	}
	status, body = post(WorkflowPath, testToken, `{"version":1,"workflow":"checkout","instance":{"id":"i","params":{"order":1},"created_at":"2026-12-04T10:00:00Z"}}`)
	if status != 200 || !strings.Contains(body, `"kind":"sleep"`) {
		t.Errorf("workflow: %d %s", status, body)
	}
	if status, body := post(WorkflowPath, testToken, `{"version":1,"workflow":"other","instance":{"id":"i"}}`); status != 500 || !strings.Contains(body, "no workflow named other") {
		t.Errorf("unknown workflow: %d %s", status, body)
	}
	res, err := http.Get(srv.URL + ScheduledPath)
	if err != nil {
		t.Fatal(err)
	}
	data, _ := io.ReadAll(res.Body)
	res.Body.Close()
	if string(data) != "app" {
		t.Errorf("GET went to %q, want the application", data)
	}
	t.Setenv(TokenVariable, "from-env")
	none := &Invocations{}
	rec := httptest.NewRecorder()
	req := httptest.NewRequest("POST", ScheduledPath, strings.NewReader(`{}`))
	req.Header.Set("authorization", "Bearer from-env")
	none.ServeHTTP(rec, req)
	if rec.Code != 501 {
		t.Errorf("no handler: %d", rec.Code)
	}
}
