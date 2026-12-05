package opngw

// Email bindings (opngw ADR-0117 §4, ADR-0108 §8): Cloudflare's send_email binding. Send takes
// Cloudflare's message builder (*EmailMessageBuilder) or a raw MIME message (*RawEmail, like
// Cloudflare's EmailMessage(from, to, raw)) and answers the message's Message-ID; refusals are
// an *Error in the category ErrEmail whose Code is Cloudflare's E_* code. Status reads a
// message's delivery (opngw's). Receiving mail is EmailMessage and Invocations.Email (email.go).

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
	"regexp"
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

// Dispositions of an [Attachment].
const (
	DispositionAttachment = "attachment"
	DispositionInline     = "inline"
)

// EmailBinding is an email binding (kind email), Cloudflare's send_email binding. Its policy
// (allowed senders and recipients) is the manifest's; the binding holds no key. It is safe for
// concurrent use.
//
//	mail, err := env.Email("mail")
//	sent, err := mail.Send(ctx, &opngw.EmailMessageBuilder{
//		From:    opngw.EmailAddress{Email: "noreply@example.com", Name: "Shop"},
//		To:      []opngw.EmailAddress{{Email: "a@example.org"}},
//		Subject: "Hi", Text: "Hello",
//	})
//	// sent.MessageID: "<…@example.com>"
//	var e *opngw.Error
//	if errors.As(err, &e) && e.Code == "E_RECIPIENT_SUPPRESSED" { … }
type EmailBinding struct {
	env      *Env
	name     string
	override string
}

// OutgoingMessage is what Send takes: an *EmailMessageBuilder, a *RawEmail or a deprecated
// *OutgoingEmail.
type OutgoingMessage interface {
	emailRequest() (call string, body any, idempotencyKey string, err error)
}

// EmailAddress is an address, like Cloudflare's EmailAddress. Without Name it is sent as Email
// alone, which may then also be "Shop <noreply@example.com>".
type EmailAddress struct {
	Email string
	Name  string
}

// Attachment is a file attached to an [EmailMessageBuilder], like Cloudflare's.
type Attachment struct {
	// Content is the file; the SDK base64-encodes it.
	Content  []byte
	Filename string
	// Type is the media type (image/png, …).
	Type string
	// Disposition is DispositionAttachment (the default when empty) or DispositionInline
	// (with ContentID, for images the HTML references as cid:).
	Disposition string
	ContentID   string
}

// EmailMessageBuilder is Cloudflare's message builder: opngw builds, signs and sends the MIME
// message. At least one recipient in To, Cc or Bcc (together at most 50), Text, HTML or both,
// at most 32 attachments, custom headers by Cloudflare's rules (opngw ADR-0117 §5).
type EmailMessageBuilder struct {
	From    EmailAddress
	To      []EmailAddress
	Cc      []EmailAddress
	Bcc     []EmailAddress
	ReplyTo *EmailAddress
	Subject string
	HTML    string
	Text    string
	// Headers are custom headers (X-…, In-Reply-To, References, List-Unsubscribe, …).
	Headers     map[string]string
	Attachments []Attachment
	// Unsubscribe (opngw) adds one-click unsubscribe (RFC 8058) to a message with exactly one
	// recipient.
	Unsubscribe bool
	// IdempotencyKey (opngw) sends the message at most once per key (1–255 characters) within 24
	// hours; empty sends none.
	IdempotencyKey string
}

// Addresses turns plain addresses into a recipient list.
func Addresses(emails ...string) []EmailAddress {
	out := make([]EmailAddress, len(emails))
	for i, e := range emails {
		out[i] = EmailAddress{Email: e}
	}
	return out
}

// OutgoingEmail is ADR-0108's structured message.
//
// Deprecated: use [EmailMessageBuilder]; OutgoingEmail is removed in 0.3.0.
type OutgoingEmail struct {
	From           string
	To             []string
	Cc             []string
	Bcc            []string
	ReplyTo        string
	Subject        string
	Text           string
	HTML           string
	Headers        map[string]string
	Attachments    []OutgoingAttachment
	Unsubscribe    bool
	IdempotencyKey string
}

// OutgoingAttachment is ADR-0108's attachment; ContentType defaults to
// application/octet-stream, Disposition to attachment.
//
// Deprecated: use [Attachment]; OutgoingAttachment is removed in 0.3.0.
type OutgoingAttachment struct {
	Filename    string
	Content     []byte
	ContentType string
	Disposition string
	ContentID   string
}

// RawEmail is a raw message, like Cloudflare's EmailMessage(from, to, raw): the whole MIME
// message as the application built it, with its envelope (From must be the address of its From
// header).
type RawEmail struct {
	From string
	To   []string
	Raw  []byte
	// IdempotencyKey (opngw) sends the message at most once per key (1–255 characters).
	IdempotencyKey string
}

// EmailSendResult is what Send returns, like Cloudflare's.
type EmailSendResult struct {
	// MessageID is the message's Message-ID header (<…@domain>); Status takes it.
	MessageID string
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

func checkIdempotencyKey(key string) error {
	if len([]rune(key)) > emailMaxIdempotencyKey {
		return invalid("", "an idempotency key has 1–255 characters")
	}
	return nil
}

// wireAddress is an address as the RPC takes it: a string, or {address, name}.
func wireAddress(a EmailAddress, field string) (any, error) {
	if strings.TrimSpace(a.Email) == "" {
		return nil, invalid("", "%s needs an email address", field)
	}
	if a.Name == "" {
		return a.Email, nil
	}
	return map[string]string{"address": a.Email, "name": a.Name}, nil
}

func wireAddresses(list []EmailAddress, field string) ([]any, error) {
	out := make([]any, 0, len(list))
	for _, a := range list {
		w, err := wireAddress(a, field)
		if err != nil {
			return nil, err
		}
		out = append(out, w)
	}
	return out, nil
}

type wireAttachment struct {
	Content     string `json:"content"`
	Filename    string `json:"filename"`
	Type        string `json:"type"`
	Disposition string `json:"disposition"`
	ContentID   string `json:"content_id,omitempty"`
}

type wireBuilder struct {
	From        any               `json:"from"`
	To          []any             `json:"to,omitempty"`
	Cc          []any             `json:"cc,omitempty"`
	Bcc         []any             `json:"bcc,omitempty"`
	ReplyTo     any               `json:"reply_to,omitempty"`
	Subject     string            `json:"subject"`
	Text        string            `json:"text,omitempty"`
	HTML        string            `json:"html,omitempty"`
	Headers     map[string]string `json:"headers,omitempty"`
	Attachments []wireAttachment  `json:"attachments,omitempty"`
	Unsubscribe bool              `json:"unsubscribe,omitempty"`
}

type wireRaw struct {
	From        string   `json:"from"`
	Recipients  []string `json:"recipients"`
	MimeMessage string   `json:"mime_message"`
}

func (o *EmailMessageBuilder) emailRequest() (string, any, string, error) {
	if err := checkIdempotencyKey(o.IdempotencyKey); err != nil {
		return "", nil, "", err
	}
	from, err := wireAddress(o.From, "From")
	if err != nil {
		return "", nil, "", err
	}
	body := wireBuilder{From: from, Subject: o.Subject, Text: o.Text, HTML: o.HTML, Headers: o.Headers, Unsubscribe: o.Unsubscribe}
	if body.To, err = wireAddresses(o.To, "To"); err != nil {
		return "", nil, "", err
	}
	if body.Cc, err = wireAddresses(o.Cc, "Cc"); err != nil {
		return "", nil, "", err
	}
	if body.Bcc, err = wireAddresses(o.Bcc, "Bcc"); err != nil {
		return "", nil, "", err
	}
	if len(body.To)+len(body.Cc)+len(body.Bcc) == 0 {
		return "", nil, "", invalid("", "a message needs at least one recipient in To, Cc or Bcc")
	}
	if o.ReplyTo != nil {
		if body.ReplyTo, err = wireAddress(*o.ReplyTo, "ReplyTo"); err != nil {
			return "", nil, "", err
		}
	}
	for i, a := range o.Attachments {
		disposition := a.Disposition
		if disposition == "" {
			disposition = DispositionAttachment
		}
		switch {
		case a.Filename == "":
			return "", nil, "", invalid("", "attachment %d needs a Filename", i)
		case a.Type == "":
			return "", nil, "", invalid("", "attachment %d needs a Type", i)
		case disposition != DispositionAttachment && disposition != DispositionInline:
			return "", nil, "", invalid("", "attachment %d: Disposition is attachment or inline", i)
		case disposition == DispositionInline && a.ContentID == "":
			return "", nil, "", invalid("", "attachment %d: an inline attachment needs a ContentID", i)
		}
		body.Attachments = append(body.Attachments, wireAttachment{
			Content: base64.StdEncoding.EncodeToString(a.Content), Filename: a.Filename, Type: a.Type,
			Disposition: disposition, ContentID: a.ContentID,
		})
	}
	return "send", body, o.IdempotencyKey, nil
}

func (o *OutgoingEmail) emailRequest() (string, any, string, error) {
	b := &EmailMessageBuilder{
		From: EmailAddress{Email: o.From}, To: Addresses(o.To...), Cc: Addresses(o.Cc...),
		Bcc: Addresses(o.Bcc...), Subject: o.Subject, Text: o.Text, HTML: o.HTML, Headers: o.Headers,
		Unsubscribe: o.Unsubscribe, IdempotencyKey: o.IdempotencyKey,
	}
	if o.ReplyTo != "" {
		b.ReplyTo = &EmailAddress{Email: o.ReplyTo}
	}
	for _, a := range o.Attachments {
		t := a.ContentType
		if t == "" {
			t = "application/octet-stream"
		}
		b.Attachments = append(b.Attachments, Attachment{Content: a.Content, Filename: a.Filename,
			Type: t, Disposition: a.Disposition, ContentID: a.ContentID})
	}
	return b.emailRequest()
}

func (r *RawEmail) emailRequest() (string, any, string, error) {
	if strings.TrimSpace(r.From) == "" {
		return "", nil, "", invalid("", "a message needs a From address")
	}
	if len(r.To) == 0 {
		return "", nil, "", invalid("", "a message needs at least one recipient")
	}
	for _, to := range r.To {
		if strings.TrimSpace(to) == "" {
			return "", nil, "", invalid("", "a message needs at least one recipient")
		}
	}
	if err := checkIdempotencyKey(r.IdempotencyKey); err != nil {
		return "", nil, "", err
	}
	if len(r.Raw) == 0 {
		return "", nil, "", invalid("", "a raw message is empty")
	}
	return "send_raw", wireRaw{From: r.From, Recipients: r.To, MimeMessage: string(r.Raw)}, r.IdempotencyKey, nil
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

// call sends one email call and returns its answer.
func (m *EmailBinding) call(ctx context.Context, method, rest string, in any, key string) (json.RawMessage, error) {
	r, err := m.env.rpc(m.name, m.override)
	if err != nil {
		return nil, err
	}
	req := call{
		binding: m.name,
		method:  method,
		url:     r.base + "/v1/email/" + url.PathEscape(m.name) + "/" + rest,
	}
	if in != nil {
		data, err := json.Marshal(in)
		if err != nil {
			return nil, invalid(m.name, "cannot encode the request: %v", err)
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
		return nil, err
	}
	if res.StatusCode >= 300 {
		return nil, responseError(res, req)
	}
	data, err := io.ReadAll(io.LimitReader(res.Body, 4<<20))
	_ = res.Body.Close()
	if err == nil && !json.Valid(data) {
		err = errors.New("not JSON")
	}
	if err != nil {
		e := newError(m.name, "unavailable", "the answer is not the expected JSON: "+err.Error(), ErrUnavailable)
		e.Err, e.Status = err, res.StatusCode
		return nil, e
	}
	return data, nil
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

// Send sends Cloudflare's message builder (*EmailMessageBuilder), a raw message (*RawEmail) or
// a deprecated *OutgoingEmail and answers once opngw has queued it. The email service's refusals
// are an *Error in the category ErrEmail with Cloudflare's E_* code (E_RATE_LIMIT_EXCEEDED also
// matches ErrRateLimited, with RetryAfter); a message that does not match the interface (no
// recipient, an address without Email, an attachment without Filename or Type) fails with
// ErrInvalid before any request.
func (m *EmailBinding) Send(ctx context.Context, msg OutgoingMessage) (*EmailSendResult, error) {
	if msg == nil {
		return nil, invalid(m.name, "Send takes a message")
	}
	rest, body, key, err := msg.emailRequest()
	if err != nil {
		if e, ok := err.(*Error); ok {
			e.Binding = m.name
		}
		return nil, err
	}
	data, err := m.call(ctx, http.MethodPost, rest, body, key)
	if err != nil {
		var e *Error
		if errors.As(err, &e) && e.Code == "too_large" {
			// The proxy's own size limit, before the email service saw the message.
			e.Code, e.kind = "E_CONTENT_TOO_LARGE", ErrEmail
		}
		return nil, err
	}
	var sent struct {
		MessageID string `json:"message_id"`
	}
	if json.Unmarshal(data, &sent) != nil || sent.MessageID == "" {
		return nil, newError(m.name, "unavailable", "the answer has no message_id", ErrUnavailable)
	}
	return &EmailSendResult{MessageID: sent.MessageID}, nil
}

// SendRaw sends a raw MIME message; from must be the address of its From header. It is
// Send(ctx, &RawEmail{From: from, To: to, Raw: raw}).
func (m *EmailBinding) SendRaw(ctx context.Context, from string, to []string, raw []byte) (*EmailSendResult, error) {
	return m.Send(ctx, &RawEmail{From: from, To: to, Raw: raw})
}

// opngwMessageID matches a Message-ID of opngw's form, <{uuid without dashes}@domain>.
var opngwMessageID = regexp.MustCompile(`^<?([0-9a-fA-F]{32})@[^<>@\s]+>?$`)

// Status (opngw's) returns the message, by its MessageID or opngw's id, and its delivery
// events. It fails with ErrMessageNotFound for an unknown one.
func (m *EmailBinding) Status(ctx context.Context, id string) (*EmailStatus, error) {
	if id == "" {
		return nil, invalid(m.name, "Status needs a message id")
	}
	if g := opngwMessageID.FindStringSubmatch(id); g != nil {
		id = strings.ToLower(g[1])
	}
	data, err := m.call(ctx, http.MethodGet, "messages/"+url.PathEscape(id), nil, "")
	if err != nil {
		return nil, err
	}
	var view wireEmailView
	if err := json.Unmarshal(data, &view); err != nil {
		return nil, newError(m.name, "unavailable", "the answer is not a message: "+err.Error(), ErrUnavailable)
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
