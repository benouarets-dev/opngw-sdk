package opngw

// Email bindings (opngw ADR-0108 §8, §9): send mail from code through opngw's email service and
// read a message's delivery status. Send takes a structured message (OutgoingEmail) or a raw
// MIME message (RawEmail). Receiving mail is EmailMessage and Invocations.Email (email.go).

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"strings"
)

// emailMaxIdempotencyKey is the longest idempotency key.
const emailMaxIdempotencyKey = 255

// Message statuses of an email binding. Status may carry others a newer opngw adds.
const (
	EmailQueued   = "queued"
	EmailDeferred = "deferred"
	EmailSent     = "sent"
	EmailFailed   = "failed"
)

// EmailBinding is an email binding (kind email). Its policy (allowed senders and recipients) is
// the manifest's; the binding holds no key. It is safe for concurrent use.
//
//	mail, err := env.Email("mail")
//	sent, err := mail.Send(ctx, &opngw.OutgoingEmail{From: "noreply@example.com", To: []string{"a@example.org"}, Subject: "Hi", Text: "Hello"})
//	status, err := mail.Status(ctx, sent.ID)
type EmailBinding struct {
	env      *Env
	name     string
	override string
}

// OutgoingMessage is what Send takes: an *OutgoingEmail or a *RawEmail.
type OutgoingMessage interface {
	emailRequest() (body any, idempotencyKey string, err error)
}

// OutgoingEmail is a structured message: opngw builds, signs and sends the MIME message.
type OutgoingEmail struct {
	// From is the sender, noreply@example.com or "Example <noreply@example.com>".
	From    string
	To      []string
	Cc      []string
	Bcc     []string
	ReplyTo string
	Subject string
	// Text and HTML are the bodies; one of them or both.
	Text string
	HTML string
	// Headers are extra headers (X-…, In-Reply-To, References, …).
	Headers     map[string]string
	Attachments []OutgoingAttachment
	// Unsubscribe adds one-click unsubscribe (RFC 8058) to a message with exactly one recipient.
	Unsubscribe bool
	// IdempotencyKey sends the message at most once per key (1–255 characters); empty sends none.
	IdempotencyKey string
}

// OutgoingAttachment is a file attached to an OutgoingEmail.
type OutgoingAttachment struct {
	Filename string
	// Content is the file; the SDK base64-encodes it.
	Content []byte
	// ContentType defaults to application/octet-stream.
	ContentType string
	// Disposition is "attachment" (the default) or "inline" (with ContentID, for images the HTML
	// references as cid:).
	Disposition string
	ContentID   string
}

// RawEmail is a raw message: the whole MIME message as the application built it, with its
// envelope (From must be the address of its From header).
type RawEmail struct {
	From string
	To   []string
	Raw  []byte
	// IdempotencyKey sends the message at most once per key (1–255 characters); empty sends none.
	IdempotencyKey string
}

// EmailSendResult is what Send returns: the message as opngw queued it.
type EmailSendResult struct {
	ID string
	// Status is one of the Email… constants.
	Status string
	// From is the envelope sender, Recipients the envelope recipients (To, Cc and Bcc).
	From       string
	Recipients []string
	// Size is the message's size in bytes.
	Size      int64
	Attempts  int64
	LastError string
	CreatedAt string
	SentAt    string
	// Replayed reports that the idempotency key was used before: this is the message sent then.
	Replayed bool
	// View is the whole answer, with fields this SDK does not name.
	View json.RawMessage
}

// EmailStatus is what Status returns: the message and its delivery events.
type EmailStatus struct {
	ID         string
	Status     string
	From       string
	Recipients []string
	Size       int64
	Attempts   int64
	LastError  string
	CreatedAt  string
	SentAt     string
	Events     []EmailEvent
	// View is the whole answer, with fields this SDK does not name.
	View json.RawMessage
}

// EmailEvent is one delivery event of a message.
type EmailEvent struct {
	ID string `json:"id"`
	// Type is queued, sent, deferred, failed, delivered, bounced, complained, …
	Type      string `json:"type"`
	Recipient string `json:"recipient,omitempty"`
	Detail    string `json:"detail,omitempty"`
	CreatedAt string `json:"created_at"`
}

// Email returns the email binding of that name. It fails with ErrBindingNotFound or
// ErrWrongKind.
func (e *Env) Email(name string) (*EmailBinding, error) {
	b, err := e.binding(name, KindEmail, func(c BindingConfig) (any, error) {
		return &EmailBinding{env: e, name: name, override: c.URL}, nil
	})
	if err != nil {
		return nil, err
	}
	return b.(*EmailBinding), nil
}

// Name returns the binding's name.
func (m *EmailBinding) Name() string { return m.name }

func checkEnvelope(from string, to []string) error {
	if strings.TrimSpace(from) == "" {
		return invalid("", "a message needs a from address")
	}
	if len(to) == 0 {
		return invalid("", "a message needs at least one to address")
	}
	for _, r := range to {
		if strings.TrimSpace(r) == "" {
			return invalid("", "a message needs at least one to address")
		}
	}
	return nil
}

func checkIdempotencyKey(key string) error {
	if len([]rune(key)) > emailMaxIdempotencyKey {
		return invalid("", "an idempotency key has 1–255 characters")
	}
	return nil
}

type wireAttachment struct {
	Filename    string `json:"filename"`
	Content     string `json:"content"`
	ContentType string `json:"content_type,omitempty"`
	Disposition string `json:"disposition,omitempty"`
	ContentID   string `json:"content_id,omitempty"`
}

type wireStructured struct {
	From        string            `json:"from"`
	To          []string          `json:"to"`
	Cc          []string          `json:"cc,omitempty"`
	Bcc         []string          `json:"bcc,omitempty"`
	ReplyTo     string            `json:"reply_to,omitempty"`
	Subject     string            `json:"subject"`
	Text        string            `json:"text,omitempty"`
	HTML        string            `json:"html,omitempty"`
	Headers     map[string]string `json:"headers,omitempty"`
	Attachments []wireAttachment  `json:"attachments,omitempty"`
	Unsubscribe bool              `json:"unsubscribe,omitempty"`
}

type wireRaw struct {
	From string   `json:"from"`
	To   []string `json:"to"`
	Raw  string   `json:"raw"`
}

func (o *OutgoingEmail) emailRequest() (any, string, error) {
	if err := checkEnvelope(o.From, o.To); err != nil {
		return nil, "", err
	}
	if err := checkIdempotencyKey(o.IdempotencyKey); err != nil {
		return nil, "", err
	}
	body := wireStructured{
		From: o.From, To: o.To, Cc: o.Cc, Bcc: o.Bcc, ReplyTo: o.ReplyTo, Subject: o.Subject,
		Text: o.Text, HTML: o.HTML, Headers: o.Headers, Unsubscribe: o.Unsubscribe,
	}
	for _, a := range o.Attachments {
		body.Attachments = append(body.Attachments, wireAttachment{
			Filename:    a.Filename,
			Content:     base64.StdEncoding.EncodeToString(a.Content),
			ContentType: a.ContentType,
			Disposition: a.Disposition,
			ContentID:   a.ContentID,
		})
	}
	return body, o.IdempotencyKey, nil
}

func (r *RawEmail) emailRequest() (any, string, error) {
	if err := checkEnvelope(r.From, r.To); err != nil {
		return nil, "", err
	}
	if err := checkIdempotencyKey(r.IdempotencyKey); err != nil {
		return nil, "", err
	}
	if len(r.Raw) == 0 {
		return nil, "", invalid("", "a raw message is empty")
	}
	return wireRaw{From: r.From, To: r.To, Raw: base64.StdEncoding.EncodeToString(r.Raw)}, r.IdempotencyKey, nil
}

// wireEmailView is the message view of the RPC.
type wireEmailView struct {
	ID         string      `json:"id"`
	Status     string      `json:"status"`
	From       string      `json:"from"`
	Recipients []string    `json:"recipients"`
	Size       int64       `json:"size"`
	Attempts   int64       `json:"attempts"`
	LastError  *string     `json:"last_error"`
	CreatedAt  string      `json:"created_at"`
	SentAt     *string     `json:"sent_at"`
	Events     []wireEvent `json:"events"`
}

type wireEvent struct {
	ID        string  `json:"id"`
	Type      string  `json:"type"`
	Recipient *string `json:"recipient"`
	Detail    *string `json:"detail"`
	CreatedAt string  `json:"created_at"`
}

func deref(s *string) string {
	if s == nil {
		return ""
	}
	return *s
}

// call sends one email call and decodes its answer; it reports whether it was a replay.
func (m *EmailBinding) call(ctx context.Context, method, rest string, in any, key string) (*wireEmailView, json.RawMessage, bool, error) {
	r, err := m.env.rpc(m.name, m.override)
	if err != nil {
		return nil, nil, false, err
	}
	req := call{
		binding: m.name,
		method:  method,
		url:     r.base + "/v1/email/" + url.PathEscape(m.name) + "/messages" + rest,
	}
	if in != nil {
		data, err := json.Marshal(in)
		if err != nil {
			return nil, nil, false, invalid(m.name, "cannot encode the request: %v", err)
		}
		req.header = http.Header{"Content-Type": {"application/json"}}
		if key != "" {
			req.header.Set("Idempotency-Key", key)
		}
		req.body = bytes.NewReader(data)
		req.length = int64(len(data))
	}
	res, err := r.do(ctx, req)
	if err != nil {
		return nil, nil, false, err
	}
	if res.StatusCode >= 300 {
		return nil, nil, false, responseError(res, req)
	}
	replayed := res.StatusCode == http.StatusOK || strings.EqualFold(res.Header.Get("Idempotent-Replayed"), "true")
	data, err := io.ReadAll(io.LimitReader(res.Body, 4<<20))
	_ = res.Body.Close()
	var view wireEmailView
	if err == nil {
		err = json.Unmarshal(data, &view)
	}
	if err != nil {
		e := newError(m.name, "unavailable", "the answer is not the expected JSON: "+err.Error(), ErrUnavailable)
		e.Err, e.Status = err, res.StatusCode
		return nil, nil, false, e
	}
	return &view, data, replayed, nil
}

// withoutEvents returns the view's JSON without its events.
func withoutEvents(data json.RawMessage) json.RawMessage {
	var fields map[string]json.RawMessage
	if json.Unmarshal(data, &fields) != nil {
		return data
	}
	delete(fields, "events")
	out, err := json.Marshal(fields)
	if err != nil {
		return data
	}
	return out
}

// Send sends a structured message (*OutgoingEmail) or a raw one (*RawEmail) and answers once
// opngw has queued it; Status follows its delivery. It fails with ErrRejected when the binding's
// policy or the domain refuses it, ErrRateLimited when too many are on their way, ErrInvalid
// for an incomplete message.
func (m *EmailBinding) Send(ctx context.Context, msg OutgoingMessage) (*EmailSendResult, error) {
	if msg == nil {
		return nil, invalid(m.name, "Send takes a message")
	}
	body, key, err := msg.emailRequest()
	if err != nil {
		if e, ok := err.(*Error); ok {
			e.Binding = m.name
		}
		return nil, err
	}
	view, data, replayed, err := m.call(ctx, http.MethodPost, "", body, key)
	if err != nil {
		return nil, err
	}
	return &EmailSendResult{
		ID: view.ID, Status: view.Status, From: view.From, Recipients: view.Recipients,
		Size: view.Size, Attempts: view.Attempts, LastError: deref(view.LastError),
		CreatedAt: view.CreatedAt, SentAt: deref(view.SentAt), Replayed: replayed, View: data,
	}, nil
}

// SendRaw sends a raw MIME message; from must be the address of its From header.
func (m *EmailBinding) SendRaw(ctx context.Context, from string, to []string, raw []byte) (*EmailSendResult, error) {
	return m.Send(ctx, &RawEmail{From: from, To: to, Raw: raw})
}

// Status returns the message and its delivery events. It fails with ErrMessageNotFound for an
// unknown id.
func (m *EmailBinding) Status(ctx context.Context, id string) (*EmailStatus, error) {
	if id == "" {
		return nil, invalid(m.name, "Status needs a message id")
	}
	view, data, _, err := m.call(ctx, http.MethodGet, "/"+url.PathEscape(id), nil, "")
	if err != nil {
		return nil, err
	}
	status := &EmailStatus{
		ID: view.ID, Status: view.Status, From: view.From, Recipients: view.Recipients,
		Size: view.Size, Attempts: view.Attempts, LastError: deref(view.LastError),
		CreatedAt: view.CreatedAt, SentAt: deref(view.SentAt), Events: []EmailEvent{},
		View: withoutEvents(data),
	}
	for _, e := range view.Events {
		status.Events = append(status.Events, EmailEvent{
			ID: e.ID, Type: e.Type, Recipient: deref(e.Recipient), Detail: deref(e.Detail), CreatedAt: e.CreatedAt,
		})
	}
	return status, nil
}
