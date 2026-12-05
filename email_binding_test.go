package opngw

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"sync"
	"testing"
)

// fakeEmail answers the email calls of the bindings RPC; answer, when set, overrides a send.
type fakeEmail struct {
	mu       sync.Mutex
	requests []recorded
	answer   func(w http.ResponseWriter, r *http.Request) bool
}

var emailView = map[string]any{
	"id": "m-1", "status": "queued", "from": "noreply@example.com", "recipients": []string{"a@example.org"},
	"size": 321, "attempts": 0, "last_error": nil, "idempotency_key": nil, "created_at": "2026-12-05T10:00:00Z",
	"sent_at": nil,
}

func (f *fakeEmail) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	body, _ := io.ReadAll(r.Body)
	f.mu.Lock()
	f.requests = append(f.requests, recorded{Method: r.Method, RawPath: r.URL.EscapedPath(), Header: r.Header.Clone(), Body: body})
	answer := f.answer
	f.mu.Unlock()
	if answer != nil && answer(w, r) {
		return
	}
	switch path := r.URL.Path; {
	case path == "/v1/email/mail/messages" && r.Method == http.MethodPost:
		writeJSON(w, 202, emailView)
	case path == "/v1/email/mail/messages/m-1" && r.Method == http.MethodGet:
		view := map[string]any{}
		for k, v := range emailView {
			view[k] = v
		}
		view["status"], view["sent_at"] = "sent", "2026-12-05T10:00:01Z"
		view["events"] = []map[string]any{
			{"id": "e1", "type": "queued", "recipient": nil, "detail": nil, "created_at": "t1"},
			{"id": "e2", "type": "sent", "recipient": "a@example.org", "detail": "250 ok", "created_at": "t2"},
		}
		writeJSON(w, 200, view)
	case strings.HasPrefix(path, "/v1/email/mail/messages/"):
		fail(w, r, 404, "message_not_found", "no such message")
	default:
		fail(w, r, 404, "unknown_call", "no such call")
	}
}

func (f *fakeEmail) seen() []recorded {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]recorded(nil), f.requests...)
}

func emailEnv(t *testing.T) (*EmailBinding, *Env, *fakeEmail) {
	t.Helper()
	f := &fakeEmail{}
	srv := httptest.NewServer(f)
	t.Cleanup(srv.Close)
	env, err := New(Options{
		LookupEnv: func(name string) (string, bool) {
			switch name {
			case "OPNGW_BINDINGS_URL":
				return srv.URL, true
			case "OPNGW_BINDINGS":
				return `{"mail":{"kind":"email"},"cache":{"kind":"sqlite"}}`, true
			}
			return "", false
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	mail, err := env.Email("mail")
	if err != nil {
		t.Fatal(err)
	}
	return mail, env, f
}

func TestEmailSendStructured(t *testing.T) {
	mail, _, f := emailEnv(t)
	sent, err := mail.Send(context.Background(), &OutgoingEmail{
		From: "Example <noreply@example.com>", To: []string{"a@example.org"}, Cc: []string{"c@example.org"},
		ReplyTo: "help@example.com", Subject: "Hi", Text: "Hello", HTML: "<p>Hello</p>",
		Headers: map[string]string{"X-Campaign": "7"},
		Attachments: []OutgoingAttachment{
			{Filename: "a.txt", Content: []byte("hällo")},
			{Filename: "logo.png", Content: []byte{1, 2, 3}, ContentType: "image/png", Disposition: "inline", ContentID: "logo"},
		},
		IdempotencyKey: "order-7",
	})
	if err != nil {
		t.Fatal(err)
	}
	if sent.ID != "m-1" || sent.Status != EmailQueued || sent.Size != 321 || sent.Replayed || sent.LastError != "" ||
		!reflect.DeepEqual(sent.Recipients, []string{"a@example.org"}) || sent.CreatedAt != "2026-12-05T10:00:00Z" {
		t.Fatalf("sent = %+v", sent)
	}
	var view map[string]any
	if err := json.Unmarshal(sent.View, &view); err != nil || view["idempotency_key"] != nil {
		t.Fatalf("view = %s", sent.View)
	}
	req := f.seen()[0]
	if req.Method != http.MethodPost || req.RawPath != "/v1/email/mail/messages" || req.Header.Get("Idempotency-Key") != "order-7" ||
		req.Header.Get("Content-Type") != "application/json" {
		t.Fatalf("request = %+v", req)
	}
	var body map[string]any
	_ = json.Unmarshal(req.Body, &body)
	want := map[string]any{
		"from": "Example <noreply@example.com>", "to": []any{"a@example.org"}, "cc": []any{"c@example.org"},
		"reply_to": "help@example.com", "subject": "Hi", "text": "Hello", "html": "<p>Hello</p>",
		"headers": map[string]any{"X-Campaign": "7"},
		"attachments": []any{
			map[string]any{"filename": "a.txt", "content": "aMOkbGxv"},
			map[string]any{"filename": "logo.png", "content": "AQID", "content_type": "image/png", "disposition": "inline", "content_id": "logo"},
		},
	}
	if !reflect.DeepEqual(body, want) {
		t.Fatalf("body = %v", body)
	}
}

func TestEmailSendRaw(t *testing.T) {
	mail, _, f := emailEnv(t)
	ctx := context.Background()
	mime := "From: a@example.com\r\nTo: b@example.org\r\nSubject: x\r\n\r\nhi\r\n"
	if _, err := mail.SendRaw(ctx, "a@example.com", []string{"b@example.org"}, []byte(mime)); err != nil {
		t.Fatal(err)
	}
	if _, err := mail.Send(ctx, &RawEmail{From: "a@example.com", To: []string{"b@example.org", "c@example.org"}, Raw: []byte(mime), IdempotencyKey: "k"}); err != nil {
		t.Fatal(err)
	}
	for i, req := range f.seen() {
		var body map[string]any
		_ = json.Unmarshal(req.Body, &body)
		if len(body) != 3 || body["raw"] != base64.StdEncoding.EncodeToString([]byte(mime)) {
			t.Fatalf("body %d = %v", i, body)
		}
	}
	if got := f.seen(); got[0].Header.Get("Idempotency-Key") != "" || got[1].Header.Get("Idempotency-Key") != "k" {
		t.Fatalf("keys = %q %q", got[0].Header.Get("Idempotency-Key"), got[1].Header.Get("Idempotency-Key"))
	}
}

func TestEmailReplayAndStatus(t *testing.T) {
	mail, _, f := emailEnv(t)
	ctx := context.Background()
	f.answer = func(w http.ResponseWriter, r *http.Request) bool {
		if r.Method != http.MethodPost {
			return false
		}
		w.Header().Set("Idempotent-Replayed", "true")
		writeJSON(w, 200, emailView)
		return true
	}
	sent, err := mail.Send(ctx, &OutgoingEmail{From: "a@example.com", To: []string{"b@example.org"}, Subject: "s", Text: "t"})
	if err != nil || !sent.Replayed {
		t.Fatalf("sent = %+v, %v", sent, err)
	}
	status, err := mail.Status(ctx, "m-1")
	if err != nil {
		t.Fatal(err)
	}
	wantEvents := []EmailEvent{
		{ID: "e1", Type: "queued", CreatedAt: "t1"},
		{ID: "e2", Type: "sent", Recipient: "a@example.org", Detail: "250 ok", CreatedAt: "t2"},
	}
	if status.Status != EmailSent || status.SentAt != "2026-12-05T10:00:01Z" || !reflect.DeepEqual(status.Events, wantEvents) {
		t.Fatalf("status = %+v", status)
	}
	if strings.Contains(string(status.View), "events") {
		t.Fatalf("view = %s", status.View)
	}
	if req := f.seen()[1]; req.Method != http.MethodGet || req.RawPath != "/v1/email/mail/messages/m-1" {
		t.Fatalf("request = %+v", req)
	}
	_, err = mail.Status(ctx, "nope")
	if !errors.Is(err, ErrMessageNotFound) {
		t.Fatalf("err = %v", err)
	}
}

func TestEmailErrors(t *testing.T) {
	mail, env, f := emailEnv(t)
	ctx := context.Background()
	msg := &OutgoingEmail{From: "a@example.com", To: []string{"b@example.org"}, Subject: "s", Text: "t"}
	cases := []struct {
		status     int
		code       string
		retryAfter string
		kind       error
		want       string
	}{
		{403, "from_not_allowed", "", ErrRejected, "from_not_allowed"},
		{403, "destination_not_allowed", "", ErrRejected, "destination_not_allowed"},
		{422, "domain_not_verified", "", ErrRejected, "domain_not_verified"},
		{422, "recipient_suppressed", "", ErrRejected, "recipient_suppressed"},
		{429, "rate_limited", "30", ErrRateLimited, "rate_limited"},
		{429, "queue_full", "", ErrRateLimited, "queue_full"},
		{429, "", "5", ErrRateLimited, "rate_limited"},
		{409, "idempotency_conflict", "", nil, "idempotency_conflict"},
		{413, "too_large", "", ErrTooLarge, "too_large"},
		{400, "invalid", "", ErrInvalid, "invalid"},
		{503, "unavailable", "", ErrUnavailable, "unavailable"},
	}
	for _, c := range cases {
		f.answer = func(w http.ResponseWriter, r *http.Request) bool {
			if c.retryAfter != "" {
				w.Header().Set("Retry-After", c.retryAfter)
			}
			if c.code == "" {
				w.WriteHeader(c.status)
				return true
			}
			fail(w, r, c.status, c.code, c.code)
			return true
		}
		_, err := mail.Send(ctx, msg)
		var e *Error
		if !errors.As(err, &e) || e.Code != c.want || e.Status != c.status || e.Binding != "mail" {
			t.Fatalf("%s: err = %#v", c.want, err)
		}
		if c.kind != nil && !errors.Is(err, c.kind) {
			t.Fatalf("%s: not %v", c.want, c.kind)
		}
		if c.kind == nil && (errors.Is(err, ErrWrongKind) || errors.Is(err, ErrInvalid)) {
			t.Fatalf("%s: categorized", c.want)
		}
		if c.retryAfter != "" && e.RetryAfter.String() != c.retryAfter+"s" || c.retryAfter == "" && e.RetryAfter != 0 {
			t.Fatalf("%s: RetryAfter = %v", c.want, e.RetryAfter)
		}
	}
	f.answer = nil
	n := len(f.seen())
	bad := []OutgoingMessage{
		&OutgoingEmail{To: []string{"b@example.org"}, Subject: "s", Text: "t"},
		&OutgoingEmail{From: "a@example.com", Subject: "s", Text: "t"},
		&OutgoingEmail{From: "a@example.com", To: []string{"b@example.org"}, Subject: "s", Text: "t", IdempotencyKey: strings.Repeat("k", 256)},
		&RawEmail{From: "a@example.com", To: []string{"b@example.org"}},
	}
	for i, m := range bad {
		if _, err := mail.Send(ctx, m); !errors.Is(err, ErrInvalid) {
			t.Fatalf("bad %d: err = %v", i, err)
		}
	}
	if _, err := mail.Status(ctx, ""); !errors.Is(err, ErrInvalid) {
		t.Fatalf("status: err = %v", err)
	}
	if len(f.seen()) != n {
		t.Fatal("an invalid message was sent")
	}
	if _, err := env.Email("cache"); !errors.Is(err, ErrWrongKind) {
		t.Fatalf("err = %v", err)
	}
	if _, err := env.Email("nope"); !errors.Is(err, ErrBindingNotFound) {
		t.Fatalf("err = %v", err)
	}
}
