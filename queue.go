package opngw

// Queues (opngw ADR-0090), like Cloudflare Queues: a producer binding (Send, SendBatch), pull
// consumers (Pull, Ack) and the MessageBatch a push consumer gets through Invocations.Queue.

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/url"
	"time"
)

// Limits of queues (Cloudflare's).
const (
	QueueMaxMessage    = 128 << 10
	QueueMaxBatch      = 100
	QueueMaxBatchBytes = 256 << 10
	QueueMaxDelay      = 12 * time.Hour
)

// Content types of messages.
const (
	ContentJSON  = "json"
	ContentText  = "text"
	ContentBytes = "bytes"
)

// Queue is a queue binding. It is safe for concurrent use.
//
//	jobs, err := env.Queue("jobs")
//	_, err = jobs.Send(ctx, map[string]any{"order": 7}, nil)
type Queue struct {
	env      *Env
	name     string
	override string
}

// QueueMessage is a message to send. Body is a []byte (content type bytes), a string with
// ContentType text, or any value json.Marshal takes (json, the default).
type QueueMessage struct {
	Body        any
	ContentType string
	// Delay before the message can be delivered (whole seconds, at most 12 h).
	Delay time.Duration
}

// SendOptions tune Send.
type SendOptions struct {
	ContentType string
	Delay       time.Duration
}

// PullOptions tune Pull.
type PullOptions struct {
	// BatchSize is 1–100; 0 means 10.
	BatchSize int
	// VisibilityTimeout before an unacknowledged message is delivered again; 0 means 30 s.
	VisibilityTimeout time.Duration
}

// Message is a delivered message: pulled (LeaseID set) or part of a pushed batch.
type Message struct {
	ID          string
	LeaseID     string
	Timestamp   time.Time
	Attempts    int
	ContentType string
	// Body is the message as it travelled: JSON for json, a JSON string for text and bytes
	// (base64). Read it with Decode, Text or Bytes.
	Body json.RawMessage

	decide func(decision)
}

type decision struct {
	ack   bool
	delay *time.Duration
}

// Decode unmarshals a json message's body into v.
func (m *Message) Decode(v any) error { return json.Unmarshal(m.Body, v) }

// Text returns a text message's body.
func (m *Message) Text() string {
	var s string
	_ = json.Unmarshal(m.Body, &s)
	return s
}

// Bytes returns a bytes message's body, or the raw text of other messages.
func (m *Message) Bytes() []byte {
	switch m.ContentType {
	case ContentBytes:
		b, _ := base64.StdEncoding.DecodeString(m.Text())
		return b
	case ContentText:
		return []byte(m.Text())
	}
	return m.Body
}

// Ack acknowledges a message of a pushed batch (the first decision wins).
func (m *Message) Ack() {
	if m.decide != nil {
		m.decide(decision{ack: true})
	}
}

// Retry returns a message of a pushed batch to the queue after delay (0: the consumer's
// retry_delay).
func (m *Message) Retry(delay time.Duration) {
	if m.decide != nil {
		var d *time.Duration
		if delay > 0 {
			d = &delay
		}
		m.decide(decision{delay: d})
	}
}

// Queue returns the queue of that name. It fails with ErrBindingNotFound or ErrWrongKind.
func (e *Env) Queue(name string) (*Queue, error) {
	b, err := e.binding(name, KindQueue, func(c BindingConfig) (any, error) {
		return &Queue{env: e, name: name, override: c.URL}, nil
	})
	if err != nil {
		return nil, err
	}
	return b.(*Queue), nil
}

// Name returns the binding's name.
func (q *Queue) Name() string { return q.name }

type wireMessage struct {
	Body         json.RawMessage `json:"body"`
	ContentType  string          `json:"content_type"`
	DelaySeconds *int64          `json:"delay_seconds,omitempty"`
}

func (q *Queue) wire(m QueueMessage) (wireMessage, int, error) {
	ct := m.ContentType
	raw, isBytes := m.Body.([]byte)
	if ct == "" || ct == "v8" {
		ct = ContentJSON
		if isBytes {
			ct = ContentBytes
		}
	}
	var body json.RawMessage
	var size int
	switch ct {
	case ContentBytes:
		if !isBytes {
			return wireMessage{}, 0, invalid(q.name, "a bytes message's body is a []byte")
		}
		body, _ = json.Marshal(base64.StdEncoding.EncodeToString(raw))
		size = len(raw)
	case ContentText:
		text, ok := m.Body.(string)
		if !ok {
			return wireMessage{}, 0, invalid(q.name, "a text message's body is a string")
		}
		body, _ = json.Marshal(text)
		size = len(text)
	case ContentJSON:
		data, err := json.Marshal(m.Body)
		if err != nil {
			return wireMessage{}, 0, invalid(q.name, "the body is not JSON: %v", err)
		}
		body, size = data, len(data)
	default:
		return wireMessage{}, 0, invalid(q.name, "content type %s is not json, text or bytes", ct)
	}
	if size > QueueMaxMessage {
		return wireMessage{}, 0, newError(q.name, "too_large", "a message has at most 128 KiB", ErrTooLarge)
	}
	out := wireMessage{Body: body, ContentType: ct}
	if m.Delay != 0 {
		if m.Delay < 0 || m.Delay > QueueMaxDelay {
			return wireMessage{}, 0, invalid(q.name, "a delay is 0 to 12 hours")
		}
		seconds := int64(m.Delay / time.Second)
		out.DelaySeconds = &seconds
	}
	return out, size, nil
}

func (q *Queue) post(ctx context.Context, path string, in, out any) error {
	r, err := q.env.rpc(q.name, q.override)
	if err != nil {
		return err
	}
	data, err := json.Marshal(in)
	if err != nil {
		return invalid(q.name, "cannot encode the request: %v", err)
	}
	req := call{
		binding: q.name,
		method:  http.MethodPost,
		url:     r.base + "/v1/queue/" + url.PathEscape(q.name) + "/" + path,
		header:  http.Header{"Content-Type": {"application/json"}},
		body:    bytes.NewReader(data),
		length:  int64(len(data)),
	}
	res, err := r.do(ctx, req)
	if err != nil {
		return err
	}
	if res.StatusCode >= 300 {
		return responseError(res, req)
	}
	return decodeJSON(res, q.name, out)
}

// Send sends one message and returns its id; it is stored durably when Send returns.
func (q *Queue) Send(ctx context.Context, body any, opts *SendOptions) (string, error) {
	m := QueueMessage{Body: body}
	if opts != nil {
		m.ContentType, m.Delay = opts.ContentType, opts.Delay
	}
	ids, err := q.SendBatch(ctx, []QueueMessage{m})
	if err != nil {
		return "", err
	}
	if len(ids) == 0 {
		return "", newError(q.name, "unavailable", "the proxy returned no id", ErrUnavailable)
	}
	return ids[0], nil
}

// SendBatch sends up to 100 messages (256 KiB together), all or none, and returns their ids.
func (q *Queue) SendBatch(ctx context.Context, messages []QueueMessage) ([]string, error) {
	if len(messages) == 0 {
		return nil, nil
	}
	if len(messages) > QueueMaxBatch {
		return nil, newError(q.name, "too_large", "a batch has at most 100 messages", ErrTooLarge)
	}
	wire := make([]wireMessage, 0, len(messages))
	total := 0
	for _, m := range messages {
		w, size, err := q.wire(m)
		if err != nil {
			return nil, err
		}
		wire = append(wire, w)
		total += size
	}
	if total > QueueMaxBatchBytes {
		return nil, newError(q.name, "too_large", "a batch has at most 256 KiB", ErrTooLarge)
	}
	var out struct {
		IDs []string `json:"ids"`
	}
	if err := q.post(ctx, "messages", map[string]any{"messages": wire}, &out); err != nil {
		return nil, err
	}
	return out.IDs, nil
}

// Pull leases up to BatchSize messages for a pull consumer; acknowledge them with Ack.
func (q *Queue) Pull(ctx context.Context, opts *PullOptions) ([]Message, error) {
	in := map[string]int64{}
	if opts != nil {
		if opts.BatchSize != 0 {
			in["batch_size"] = int64(opts.BatchSize)
		}
		if opts.VisibilityTimeout > 0 {
			in["visibility_timeout_ms"] = opts.VisibilityTimeout.Milliseconds()
		}
	}
	var out struct {
		Messages []struct {
			ID          string          `json:"id"`
			LeaseID     string          `json:"lease_id"`
			Timestamp   int64           `json:"timestamp"`
			Attempts    int             `json:"attempts"`
			ContentType string          `json:"content_type"`
			Body        json.RawMessage `json:"body"`
		} `json:"messages"`
	}
	if err := q.post(ctx, "pull", in, &out); err != nil {
		return nil, err
	}
	messages := make([]Message, 0, len(out.Messages))
	for _, m := range out.Messages {
		messages = append(messages, Message{
			ID: m.ID, LeaseID: m.LeaseID, Timestamp: time.UnixMilli(m.Timestamp).UTC(),
			Attempts: m.Attempts, ContentType: m.ContentType, Body: m.Body,
		})
	}
	return messages, nil
}

// Retry names a pulled message to return to the queue after Delay.
type Retry struct {
	LeaseID string
	Delay   time.Duration
}

// Ack deletes the acknowledged pulled messages and returns retried ones to the queue; leases that
// ran out are skipped. It returns how many of each it settled.
func (q *Queue) Ack(ctx context.Context, acks []string, retries []Retry) (acked, retried int, err error) {
	type retry struct {
		LeaseID      string `json:"lease_id"`
		DelaySeconds *int64 `json:"delay_seconds,omitempty"`
	}
	wire := make([]retry, 0, len(retries))
	for _, r := range retries {
		w := retry{LeaseID: r.LeaseID}
		if r.Delay > 0 {
			seconds := int64(r.Delay / time.Second)
			w.DelaySeconds = &seconds
		}
		wire = append(wire, w)
	}
	if acks == nil {
		acks = []string{}
	}
	var out struct {
		Acked   int `json:"acked"`
		Retried int `json:"retried"`
	}
	if err := q.post(ctx, "ack", map[string]any{"acks": acks, "retries": wire}, &out); err != nil {
		return 0, 0, err
	}
	return out.Acked, out.Retried, nil
}

// MessageBatch is a batch pushed to a consumer, like Cloudflare's MessageBatch. Each message is
// acknowledged or retried once (the first decision wins); AckAll and RetryAll decide the rest.
// Undecided messages are acknowledged when the handler returns nil and retried when it fails.
type MessageBatch struct {
	Queue    string
	Messages []*Message

	decided map[string]decision
	order   []string
}

// AckAll acknowledges every message not decided yet.
func (b *MessageBatch) AckAll() {
	for _, m := range b.Messages {
		m.Ack()
	}
}

// RetryAll retries every message not decided yet after delay.
func (b *MessageBatch) RetryAll(delay time.Duration) {
	for _, m := range b.Messages {
		m.Retry(delay)
	}
}

// NewMessageBatch reads the body of POST /.opngw/v1/queue.
func NewMessageBatch(body []byte) (*MessageBatch, error) {
	var wire struct {
		Queue    string `json:"queue"`
		Messages []struct {
			ID          string          `json:"id"`
			Timestamp   int64           `json:"timestamp"`
			Attempts    int             `json:"attempts"`
			ContentType string          `json:"content_type"`
			Body        json.RawMessage `json:"body"`
		} `json:"messages"`
	}
	if err := json.Unmarshal(body, &wire); err != nil {
		return nil, err
	}
	b := &MessageBatch{Queue: wire.Queue, decided: map[string]decision{}}
	for _, m := range wire.Messages {
		id := m.ID
		b.order = append(b.order, id)
		b.Messages = append(b.Messages, &Message{
			ID: id, Timestamp: time.UnixMilli(m.Timestamp).UTC(), Attempts: m.Attempts,
			ContentType: m.ContentType, Body: m.Body,
			decide: func(d decision) {
				if _, ok := b.decided[id]; !ok {
					b.decided[id] = d
				}
			},
		})
	}
	return b, nil
}

// QueueAnswer is a consumer's answer (ADR-0090).
type QueueAnswer struct {
	Ack   []string     `json:"ack"`
	Retry []QueueRetry `json:"retry"`
	Error string       `json:"error,omitempty"`
}

// QueueRetry is one retried message of a QueueAnswer.
type QueueRetry struct {
	ID           string `json:"id"`
	DelaySeconds *int64 `json:"delay_seconds,omitempty"`
}

// Answer is the batch's answer after the handler returned err.
func (b *MessageBatch) Answer(err error) QueueAnswer {
	out := QueueAnswer{Ack: []string{}, Retry: []QueueRetry{}}
	for _, id := range b.order {
		d, ok := b.decided[id]
		if !ok {
			d = decision{ack: err == nil}
		}
		if d.ack {
			out.Ack = append(out.Ack, id)
			continue
		}
		r := QueueRetry{ID: id}
		if d.delay != nil {
			seconds := int64(*d.delay / time.Second)
			r.DelaySeconds = &seconds
		}
		out.Retry = append(out.Retry, r)
	}
	if err != nil {
		out.Error = errorText(err)
	}
	return out
}
