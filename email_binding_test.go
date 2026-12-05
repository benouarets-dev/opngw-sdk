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

const sentMessageID = "<0193aa00bb11cc22dd33ee44ff550066@example.com>"

var emailView = map[string]any{
	"id": "0193aa00-bb11-cc22-dd33-ee44ff550066", "status": "queued", "from": "noreply@example.com", "recipients": []string{"a@example.org"},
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
	case (path == "/v1/email/mail/send" || path == "/v1/email/mail/send_raw") && r.Method == http.MethodPost:
		writeJSON(w, 200, map[string]any{"message_id": sentMessageID, "queued": []string{"a@example.org"}, "suppressed_recipients": []string{}})
	case path == "/v1/email/mail/messages/0193aa00bb11cc22dd33ee44ff550066" && r.Method == http.MethodGet:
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

func TestEmailSendBuilder(t *testing.T) {
	mail, _, f := emailEnv(t)
	sent, err := mail.Send(context.Background(), &EmailMessageBuilder{
		From:    EmailAddress{Email: "noreply@example.com", Name: "Example"},
		To:      []EmailAddress{{Email: "a@example.org"}, {Email: "b@example.org", Name: "B"}},
		Cc:      Addresses("c@example.org"),
		ReplyTo: &EmailAddress{Email: "help@example.com", Name: "Help"},
		Subject: "Hi", Text: "Hello", HTML: "<p>Hello</p>",
		Headers: map[string]string{"X-Campaign": "7"},
		Attachments: []Attachment{
			{Content: []byte("hi"), Filename: "a.txt", Type: "text/plain"},
			{Content: []byte{1, 2, 3}, Filename: "logo.png", Type: "image/png", Disposition: DispositionInline, ContentID: "logo"},
		},
		IdempotencyKey: "order-7",
	})
	if err != nil {
		t.Fatal(err)
	}
	if *sent != (EmailSendResult{MessageID: sentMessageID}) {
		t.Fatalf("sent = %+v", sent)
	}
	req := f.seen()[0]
	if req.Method != http.MethodPost || req.RawPath != "/v1/email/mail/send" || req.Header.Get("Idempotency-Key") != "order-7" {
		t.Fatalf("request = %s %s %v", req.Method, req.RawPath, req.Header)
	}
	var body map[string]any
	if err := json.Unmarshal(req.Body, &body); err != nil {
		t.Fatal(err)
	}
	want := map[string]any{
		"from":     map[string]any{"address": "noreply@example.com", "name": "Example"},
		"to":       []any{"a@example.org", map[string]any{"address": "b@example.org", "name": "B"}},
		"cc":       []any{"c@example.org"},
		"reply_to": map[string]any{"address": "help@example.com", "name": "Help"},
		"subject":  "Hi", "text": "Hello", "html": "<p>Hello</p>",
		"headers": map[string]any{"X-Campaign": "7"},
		"attachments": []any{
			map[string]any{"content": "aGk=", "filename": "a.txt", "type": "text/plain", "disposition": "attachment"},
			map[string]any{"content": "AQID", "filename": "logo.png", "type": "image/png", "disposition": "inline", "content_id": "logo"},
		},
	}
	if !reflect.DeepEqual(body, want) {
		t.Fatalf("body = %v", body)
	}
}

func TestEmailSendDeprecatedShape(t *testing.T) {
	mail, _, f := emailEnv(t)
	if _, err := mail.Send(context.Background(), &OutgoingEmail{
		From: "a@example.com", To: []string{"b@example.org"}, Subject: "s", Text: "t", Unsubscribe: true,
		Attachments: []OutgoingAttachment{{Filename: "a.txt", Content: []byte("hällo")}},
	}); err != nil {
		t.Fatal(err)
	}
	var body map[string]any
	_ = json.Unmarshal(f.seen()[0].Body, &body)
	want := map[string]any{
		"from": "a@example.com", "to": []any{"b@example.org"}, "subject": "s", "text": "t", "unsubscribe": true,
		"attachments": []any{map[string]any{"content": base64.StdEncoding.EncodeToString([]byte("hällo")),
			"filename": "a.txt", "type": "application/octet-stream", "disposition": "attachment"}},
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
	sent, err := mail.Send(ctx, &RawEmail{From: "a@example.com", To: []string{"b@example.org", "c@example.org"}, Raw: []byte(mime), IdempotencyKey: "k"})
	if err != nil || sent.MessageID != sentMessageID {
		t.Fatalf("sent = %+v, %v", sent, err)
	}
	seen := f.seen()
	for i, want := range [][]any{{"b@example.org"}, {"b@example.org", "c@example.org"}} {
		var body map[string]any
		_ = json.Unmarshal(seen[i].Body, &body)
		if seen[i].RawPath != "/v1/email/mail/send_raw" || !reflect.DeepEqual(body, map[string]any{"from": "a@example.com", "recipients": want, "mime_message": mime}) {
			t.Fatalf("request %d = %s %v", i, seen[i].RawPath, body)
		}
	}
	if seen[0].Header.Get("Idempotency-Key") != "" || seen[1].Header.Get("Idempotency-Key") != "k" {
		t.Fatal("idempotency keys")
	}
}

func TestEmailStatus(t *testing.T) {
	mail, _, f := emailEnv(t)
	ctx := context.Background()
	status, err := mail.Status(ctx, sentMessageID)
	if err != nil {
		t.Fatal(err)
	}
	if f.seen()[0].RawPath != "/v1/email/mail/messages/0193aa00bb11cc22dd33ee44ff550066" {
		t.Fatalf("path %s", f.seen()[0].RawPath)
	}
	want := []EmailEvent{{ID: "e1", Type: "queued", CreatedAt: "t1"}, {ID: "e2", Type: "sent", Recipient: "a@example.org", Detail: "250 ok", CreatedAt: "t2"}}
	if status.Status != EmailSent || status.SentAt != "2026-12-05T10:00:01Z" || !reflect.DeepEqual(status.Events, want) || strings.Contains(string(status.View), "events") {
		t.Fatalf("status = %+v", status)
	}
	if _, err := mail.Status(ctx, "nope"); !errors.Is(err, ErrMessageNotFound) {
		t.Fatalf("missing: %v", err)
	}
}

func TestEmailErrors(t *testing.T) {
	ctx := context.Background()
	msg := &EmailMessageBuilder{From: EmailAddress{Email: "a@example.com"}, To: Addresses("b@example.org"), Subject: "s", Text: "t"}
	for _, c := range []struct {
		status int
		code   string
	}{
		{400, "E_VALIDATION_ERROR"}, {400, "E_TOO_MANY_RECIPIENTS"}, {400, "E_TOO_MANY_ATTACHMENTS"},
		{400, "E_HEADER_NOT_ALLOWED"}, {400, "E_CONTENT_TOO_LARGE"}, {400, "E_RECIPIENT_SUPPRESSED"},
		{403, "E_SENDER_NOT_VERIFIED"}, {403, "E_RECIPIENT_NOT_ALLOWED"}, {403, "E_SENDER_DOMAIN_NOT_AVAILABLE"},
		{409, "E_EMAIL_SENDING_NOT_READY"}, {500, "E_INTERNAL_SERVER_ERROR"},
	} {
		mail, _, f := emailEnv(t)
		f.answer = func(w http.ResponseWriter, r *http.Request) bool {
			fail(w, r, c.status, c.code, c.code+" happened")
			return true
		}
		_, err := mail.Send(ctx, msg)
		var e *Error
		if !errors.As(err, &e) || !errors.Is(err, ErrEmail) || e.Code != c.code || e.Status != c.status || e.Message != c.code+" happened" {
			t.Fatalf("%s: %v", c.code, err)
		}
		if errors.Is(err, ErrRateLimited) {
			t.Fatalf("%s is not rate limited", c.code)
		}
	}
	mail, _, f := emailEnv(t)
	f.answer = func(w http.ResponseWriter, r *http.Request) bool {
		w.Header().Set("Retry-After", "30")
		fail(w, r, 429, "E_RATE_LIMIT_EXCEEDED", "slow down")
		return true
	}
	_, err := mail.SendRaw(ctx, "a@example.com", []string{"b@example.org"}, []byte("x"))
	var e *Error
	if !errors.As(err, &e) || !errors.Is(err, ErrEmail) || !errors.Is(err, ErrRateLimited) || e.RetryAfter.Seconds() != 30 {
		t.Fatalf("rate limited: %v", err)
	}
	f.answer = func(w http.ResponseWriter, r *http.Request) bool {
		fail(w, r, 413, "too_large", "the request is larger than 50 MiB")
		return true
	}
	if _, err := mail.Send(ctx, msg); !errors.As(err, &e) || e.Code != "E_CONTENT_TOO_LARGE" || !errors.Is(err, ErrEmail) {
		t.Fatalf("too large: %v", err)
	}
	f.answer = func(w http.ResponseWriter, r *http.Request) bool {
		fail(w, r, 404, "binding_not_found", "no binding")
		return true
	}
	if _, err := mail.Send(ctx, msg); !errors.Is(err, ErrBindingNotFound) {
		t.Fatalf("binding: %v", err)
	}
}

func TestEmailRefusesMessagesThatDoNotMatchTheInterface(t *testing.T) {
	mail, env, f := emailEnv(t)
	ctx := context.Background()
	ok := func() *EmailMessageBuilder {
		return &EmailMessageBuilder{From: EmailAddress{Email: "a@example.com"}, To: Addresses("b@example.org"), Subject: "s", Text: "t"}
	}
	var bad []OutgoingMessage
	for _, change := range []func(*EmailMessageBuilder){
		func(m *EmailMessageBuilder) { m.From = EmailAddress{} },
		func(m *EmailMessageBuilder) { m.To = nil },
		func(m *EmailMessageBuilder) { m.To = []EmailAddress{{Name: "x"}} },
		func(m *EmailMessageBuilder) { m.ReplyTo = &EmailAddress{} },
		func(m *EmailMessageBuilder) { m.Attachments = []Attachment{{Content: []byte("x"), Type: "text/plain"}} },
		func(m *EmailMessageBuilder) { m.Attachments = []Attachment{{Content: []byte("x"), Filename: "a"}} },
		func(m *EmailMessageBuilder) {
			m.Attachments = []Attachment{{Content: []byte("x"), Filename: "a", Type: "text/plain", Disposition: "x"}}
		},
		func(m *EmailMessageBuilder) {
			m.Attachments = []Attachment{{Content: []byte("x"), Filename: "a", Type: "text/plain", Disposition: DispositionInline}}
		},
		func(m *EmailMessageBuilder) { m.IdempotencyKey = strings.Repeat("k", 256) },
	} {
		m := ok()
		change(m)
		bad = append(bad, m)
	}
	bad = append(bad, &RawEmail{From: "a@example.com", Raw: []byte("x")}, &RawEmail{From: "a@example.com", To: []string{"b@example.org"}}, nil)
	for i, m := range bad {
		_, err := mail.Send(ctx, m)
		var e *Error
		if !errors.Is(err, ErrInvalid) || !errors.As(err, &e) || e.Code != "invalid" || e.Binding != "mail" {
			t.Fatalf("message %d: %v", i, err)
		}
	}
	if _, err := mail.Status(ctx, ""); !errors.Is(err, ErrInvalid) {
		t.Fatalf("status: %v", err)
	}
	if len(f.seen()) != 0 {
		t.Fatalf("requests: %d", len(f.seen()))
	}
	if _, err := env.Email("cache"); !errors.Is(err, ErrWrongKind) {
		t.Fatalf("kind: %v", err)
	}
}
