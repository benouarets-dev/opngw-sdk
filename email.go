package opngw

// Received mail for a component's email handler (opngw ADR-0111 §6), like Cloudflare Email
// Workers: a routing rule with action: worker sends a message to a component that declares
// triggers.email: true, and the control plane calls POST /.opngw/v1/email with it. The handler
// rejects it, forwards it to verified destinations or replies to its sender; the calls are
// collected and carried out by the control plane after the handler returns.

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/textproto"
	"strings"
	"sync"
	"time"
)

// EmailPath is the path of a received message.
const EmailPath = "/.opngw/v1/email"

// EmailAuth holds SPF, DKIM and DMARC of a received message, as the edge checked them.
type EmailAuth struct {
	SPF   string `json:"spf"`
	DKIM  string `json:"dkim"`
	DMARC string `json:"dmarc"`
	// DMARCPolicy is the From domain's policy (none, quarantine, reject), when it has one.
	DMARCPolicy string `json:"dmarc_policy,omitempty"`
}

// EmailAttachment describes an attachment of a received message (its content is in Raw).
type EmailAttachment struct {
	Filename    string `json:"filename,omitempty"`
	ContentType string `json:"content_type"`
	Size        int64  `json:"size"`
}

// EmailReply is a reply to a received message's envelope sender: either Raw (a whole MIME
// message whose From is the original recipient) or the structured fields, from which opngw
// writes the message.
type EmailReply struct {
	Subject string            `json:"subject,omitempty"`
	Text    string            `json:"text,omitempty"`
	HTML    string            `json:"html,omitempty"`
	Headers map[string]string `json:"headers,omitempty"`
	// Raw is a whole MIME message; it is sent base64-encoded.
	Raw []byte `json:"raw,omitempty"`
}

// EmailForward is one forward of an [EmailAnswer].
type EmailForward struct {
	To      string            `json:"to"`
	Headers map[string]string `json:"headers"`
}

// EmailAnswer is the answer to the control plane; the zero value means handled with nothing
// else to do.
type EmailAnswer struct {
	Reject  *string        `json:"reject,omitempty"`
	Forward []EmailForward `json:"forward,omitempty"`
	Reply   []EmailReply   `json:"reply,omitempty"`
}

// EmailMessage is a received message, like ForwardableEmailMessage on Workers. Its methods
// record what the handler decides; they are safe for concurrent use.
type EmailMessage struct {
	// ID is the message's id in opngw's activity log.
	ID string `json:"id"`
	// From is the envelope sender ("" for a bounce).
	From string `json:"from"`
	// To is the one recipient this call is for.
	To string `json:"to"`
	// Domain is the routing domain the message came in for.
	Domain     string    `json:"domain"`
	ReceivedAt time.Time `json:"received_at"`
	// Headers are the message's header fields in order, as name and value.
	Headers [][2]string `json:"headers"`
	Subject string      `json:"subject,omitempty"`
	// MessageID is the Message-ID header, with its angle brackets.
	MessageID string `json:"message_id,omitempty"`
	// Text and HTML are the bodies; empty when the message had none or was Truncated.
	Text        string            `json:"text,omitempty"`
	HTML        string            `json:"html,omitempty"`
	Attachments []EmailAttachment `json:"attachments"`
	// Raw is the whole message as received.
	Raw []byte `json:"raw"`
	// RawSize is the size of Raw in bytes.
	RawSize int64 `json:"raw_size"`
	// Truncated reports that Text and HTML were left out to keep the call within 1 MiB.
	Truncated bool      `json:"truncated"`
	Auth      EmailAuth `json:"auth"`

	mu     sync.Mutex
	answer EmailAnswer
}

// NewEmailMessage reads a call's JSON body.
func NewEmailMessage(body []byte) (*EmailMessage, error) {
	var m EmailMessage
	if err := json.Unmarshal(body, &m); err != nil {
		return nil, err
	}
	if m.RawSize == 0 {
		m.RawSize = int64(len(m.Raw))
	}
	return &m, nil
}

// Header returns the first value of the header field name (case-insensitive), or "".
func (m *EmailMessage) Header(name string) string {
	for _, h := range m.Headers {
		if strings.EqualFold(h[0], name) {
			return h[1]
		}
	}
	return ""
}

// RawReader reads Raw.
func (m *EmailMessage) RawReader() io.Reader { return bytes.NewReader(m.Raw) }

// SetReject rejects the message: the sender gets 550 5.7.1 <reason>, forwards and the reply are
// dropped.
func (m *EmailMessage) SetReject(reason string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.answer.Reject = &reason
}

// Forward forwards the message to rcptTo, which must be a verified destination of the tenant,
// with extra X- headers (not X-Opngw-). It is carried out after the handler returns.
func (m *EmailMessage) Forward(rcptTo string, headers map[string]string) error {
	fields := make(map[string]string, len(headers))
	for name, value := range headers {
		lower := strings.ToLower(name)
		if !strings.HasPrefix(lower, "x-") || strings.HasPrefix(lower, "x-opngw-") {
			return fmt.Errorf("opngw: Forward takes only X- headers, not %s", name)
		}
		if strings.ContainsAny(value, "\r\n") || strings.ContainsAny(name, " :\r\n") {
			return fmt.Errorf("opngw: header %s is not valid", name)
		}
		fields[textproto.CanonicalMIMEHeaderKey(name)] = value
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	m.answer.Forward = append(m.answer.Forward, EmailForward{To: rcptTo, Headers: fields})
	return nil
}

// ErrReplied is returned by a second [EmailMessage.Reply].
var ErrReplied = errors.New("opngw: Reply can be called once")

// Reply replies to the envelope sender, at most once, through opngw's send queue after the
// handler returns (never to a bounce, an automatic message or a sender that failed DMARC).
func (m *EmailMessage) Reply(reply EmailReply) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	if len(m.answer.Reply) > 0 {
		return ErrReplied
	}
	m.answer.Reply = append(m.answer.Reply, reply)
	return nil
}

// Answer is what the handler's calls make; a reject wins over everything else.
func (m *EmailMessage) Answer() EmailAnswer {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.answer.Reject != nil {
		return EmailAnswer{Reject: m.answer.Reject}
	}
	return m.answer
}

// MarshalJSON writes a reply as the answer carries it: raw as base64, or the structured fields.
func (r EmailReply) MarshalJSON() ([]byte, error) {
	type plain EmailReply
	var value any = plain(r)
	if r.Raw != nil {
		value = map[string]string{"raw": base64.StdEncoding.EncodeToString(r.Raw)}
	}
	var out bytes.Buffer
	enc := json.NewEncoder(&out)
	enc.SetEscapeHTML(false)
	if err := enc.Encode(value); err != nil {
		return nil, err
	}
	return bytes.TrimRight(out.Bytes(), "\n"), nil
}
