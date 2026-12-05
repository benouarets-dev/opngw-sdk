package dev

// The dev runtime's email binding (opngw ADR-0117 §4, ADR-0108 §8): the calls send and send_raw
// (email_send.go) and the deprecated call messages (ADR-0108, removed in 0.3.0), the binding's
// policy as opngw applies it (AllowedSenderAddresses, DestinationAddress,
// AllowedDestinationAddresses), and every message kept instead of sent: an .eml file under the
// state directory and one log line.

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"
)

// maxEmailBody is the largest request body the dev runtime takes for a message.
const maxEmailBody = 52 << 20

// mailbox holds one email binding's messages.
type mailbox struct {
	mu       sync.Mutex
	messages map[string]*storedEmail
	keys     map[string]storedKey
	// sent holds the answers of send and send_raw by idempotency key.
	sent map[string]sentKey
	// aliases are other names of a message: its id without dashes and its Message-ID (lower
	// case).
	aliases map[string]string
}

type sentKey struct {
	body   []byte
	answer map[string]any
}

type storedEmail struct {
	view   map[string]any
	events []map[string]any
}

type storedKey struct {
	body []byte
	id   string
}

func newMailbox() *mailbox {
	return &mailbox{messages: map[string]*storedEmail{}, keys: map[string]storedKey{},
		sent: map[string]sentKey{}, aliases: map[string]string{}}
}

// checkEmailPolicy checks an email binding's fields when the runtime starts.
func checkEmailPolicy(name string, b Binding) error {
	if b.DestinationAddress != "" && len(b.AllowedDestinationAddresses) > 0 {
		return fmt.Errorf("dev: binding %s: destination_address and allowed_destination_addresses exclude each other", name)
	}
	return nil
}

// addressOf is the address of "Name <local@domain>" or "local@domain", lower case.
func addressOf(text string) string {
	text = strings.TrimSpace(text)
	if i := strings.LastIndex(text, "<"); i >= 0 && strings.HasSuffix(text, ">") {
		text = text[i+1 : len(text)-1]
	}
	return strings.ToLower(strings.TrimSpace(text))
}

// addresses reads a string or a list of strings.
func addresses(raw json.RawMessage, what string) ([]string, error) {
	if len(raw) == 0 || string(raw) == "null" {
		return nil, nil
	}
	var one string
	if json.Unmarshal(raw, &one) == nil {
		raw, _ = json.Marshal([]string{one})
	}
	var list []string
	if err := json.Unmarshal(raw, &list); err != nil {
		return nil, invalid(what + " is an address or a list of addresses")
	}
	for _, a := range list {
		if strings.TrimSpace(a) == "" {
			return nil, invalid(what + " is an address or a list of addresses")
		}
	}
	return list, nil
}

type emailRequest struct {
	From        *string           `json:"from"`
	To          json.RawMessage   `json:"to"`
	Cc          json.RawMessage   `json:"cc"`
	Bcc         json.RawMessage   `json:"bcc"`
	ReplyTo     *string           `json:"reply_to"`
	Subject     *string           `json:"subject"`
	Text        *string           `json:"text"`
	HTML        *string           `json:"html"`
	Headers     map[string]string `json:"headers"`
	Attachments []struct {
		Filename    *string `json:"filename"`
		Content     string  `json:"content"`
		ContentType string  `json:"content_type"`
		Disposition string  `json:"disposition"`
		ContentID   string  `json:"content_id"`
	} `json:"attachments"`
	Raw *string `json:"raw"`
}

func (r *Runtime) serveEmail(w http.ResponseWriter, req *http.Request, b *binding, tail string) error {
	if tail == "send" || tail == "send_raw" {
		if req.Method != http.MethodPost {
			return methodNotAllowed("POST")
		}
		return r.sendCloudflare(w, req, b, tail == "send_raw")
	}
	if tail == "messages" {
		if req.Method != http.MethodPost {
			return methodNotAllowed("POST")
		}
		return r.sendEmail(w, req, b)
	}
	escaped, ok := strings.CutPrefix(tail, "messages/")
	if !ok || escaped == "" || strings.Contains(escaped, "/") {
		return unknownCall()
	}
	if req.Method != http.MethodGet {
		return methodNotAllowed("GET")
	}
	id, err := url.PathUnescape(escaped)
	if err != nil {
		return invalid("the message id is not valid")
	}
	b.mailbox.mu.Lock()
	if alias, ok := b.mailbox.aliases[strings.ToLower(id)]; ok {
		id = alias
	}
	stored, ok := b.mailbox.messages[id]
	b.mailbox.mu.Unlock()
	if !ok {
		return fail(404, "message_not_found", "no message "+id)
	}
	view := map[string]any{}
	for k, v := range stored.view {
		view[k] = v
	}
	view["events"] = stored.events
	writeJSON(w, 200, view)
	return nil
}

func (r *Runtime) sendEmail(w http.ResponseWriter, req *http.Request, b *binding) error {
	body, err := io.ReadAll(io.LimitReader(req.Body, maxEmailBody+1))
	if err != nil {
		return err
	}
	if len(body) > maxEmailBody {
		return fail(413, "too_large", "the message is too large")
	}
	key, hasKey := req.Header.Get("Idempotency-Key"), len(req.Header.Values("Idempotency-Key")) > 0
	if hasKey && (key == "" || len([]rune(key)) > 255) {
		return invalid("Idempotency-Key has 1 to 255 characters")
	}
	box := b.mailbox
	box.mu.Lock()
	defer box.mu.Unlock()
	if hasKey {
		if seen, ok := box.keys[key]; ok {
			if !bytes.Equal(seen.body, body) {
				return fail(409, "idempotency_conflict", "the key was used for another message")
			}
			w.Header().Set("Idempotent-Replayed", "true")
			writeJSON(w, 200, box.messages[seen.id].view)
			return nil
		}
	}
	var m emailRequest
	if err := json.Unmarshal(body, &m); err != nil {
		return invalid("the body is not a valid JSON object")
	}
	if m.From == nil || strings.TrimSpace(*m.From) == "" {
		return invalid("from is missing")
	}
	to, err := addresses(m.To, "to")
	if err != nil {
		return err
	}
	if len(to) == 0 {
		return invalid("to is missing")
	}
	id := uuid4()
	now := r.clock.Now().UTC()
	var message []byte
	recipients := to
	if m.Raw != nil {
		message, err = base64.StdEncoding.DecodeString(*m.Raw)
		if err != nil {
			return invalid("raw is not base64")
		}
		if len(message) == 0 {
			return invalid("raw is empty")
		}
	} else {
		cc, err := addresses(m.Cc, "cc")
		if err != nil {
			return err
		}
		bcc, err := addresses(m.Bcc, "bcc")
		if err != nil {
			return err
		}
		recipients = append(append(append([]string{}, to...), cc...), bcc...)
		message, err = buildEmail(id, now, &m, to, cc)
		if err != nil {
			return err
		}
	}
	if err := checkEmail(b, *m.From, recipients, false); err != nil {
		return err
	}
	if err := r.keepEmail(b, id, *m.From, recipients, message, key, hasKey, now, nil); err != nil {
		return err
	}
	if hasKey {
		box.keys[key] = storedKey{body: body, id: id}
	}
	view := box.messages[id].view
	writeJSON(w, 202, view)
	return nil
}

// keepEmail records a message: its view and events, the .eml file and the log line. The
// mailbox's lock is held.
func (r *Runtime) keepEmail(b *binding, id, from string, recipients []string, message []byte, key string, hasKey bool, now time.Time, extra map[string]any) error {
	at := now.Format(time.RFC3339Nano)
	var idempotencyKey any
	if hasKey {
		idempotencyKey = key
	}
	view := map[string]any{
		"id": id, "status": "sent", "from": from, "recipients": recipients, "size": len(message),
		"attempts": 1, "last_error": nil, "idempotency_key": idempotencyKey, "created_at": at,
		"updated_at": at, "next_attempt_at": nil, "sent_at": at,
	}
	for k, v := range extra {
		view[k] = v
	}
	events := []map[string]any{
		{"id": id + "-1", "type": "queued", "recipient": nil, "detail": nil, "created_at": at},
		{"id": id + "-2", "type": "sent", "recipient": nil, "detail": nil, "created_at": at},
	}
	where := ""
	if r.opts.Dir != "" {
		dir := filepath.Join(r.opts.Dir, "email", b.name)
		path := filepath.Join(dir, id+".eml")
		if err := os.MkdirAll(dir, 0o755); err != nil {
			return err
		}
		if err := os.WriteFile(path, message, 0o644); err != nil {
			return err
		}
		where = " -> " + path
	}
	b.mailbox.messages[id] = &storedEmail{view: view, events: events}
	fmt.Fprintf(os.Stderr, "opngw dev: email %s: %s from %s to %s (%d bytes)%s\n",
		b.name, id, from, strings.Join(recipients, ", "), len(message), where)
	return nil
}

// checkEmail applies the binding's policy (case-insensitive); cloudflare picks ADR-0117's codes
// (E_SENDER_NOT_VERIFIED, E_RECIPIENT_NOT_ALLOWED) over ADR-0108's.
func checkEmail(b *binding, from string, recipients []string, cloudflare bool) error {
	c := b.config
	if len(c.AllowedSenderAddresses) > 0 {
		sender := addressOf(from)
		domain := sender[strings.LastIndex(sender, "@")+1:]
		allowed := false
		for _, entry := range c.AllowedSenderAddresses {
			e := strings.ToLower(strings.TrimSpace(entry))
			if strings.Contains(e, "@") && e == sender || !strings.Contains(e, "@") && e == domain {
				allowed = true
				break
			}
		}
		if !allowed {
			code := "from_not_allowed"
			if cloudflare {
				code = "E_SENDER_NOT_VERIFIED"
			}
			return fail(403, code, from+" is not an allowed sender of "+b.name)
		}
	}
	list := c.AllowedDestinationAddresses
	if c.DestinationAddress != "" {
		list = []string{c.DestinationAddress}
	}
	if len(list) > 0 {
		set := map[string]bool{}
		for _, a := range list {
			set[strings.ToLower(strings.TrimSpace(a))] = true
		}
		var refused []string
		for _, r := range recipients {
			if !set[addressOf(r)] {
				refused = append(refused, r)
			}
		}
		if len(refused) > 0 {
			code := "destination_not_allowed"
			if cloudflare {
				code = "E_RECIPIENT_NOT_ALLOWED"
			}
			return fail(403, code, strings.Join(refused, ", ")+" not allowed by "+b.name)
		}
	}
	return nil
}

func crlf(text string) string {
	return strings.ReplaceAll(strings.ReplaceAll(text, "\r\n", "\n"), "\n", "\r\n")
}

// buildEmail writes a structured message as MIME (no Bcc header).
func buildEmail(id string, now time.Time, m *emailRequest, to, cc []string) ([]byte, error) {
	if m.Subject == nil || strings.TrimSpace(*m.Subject) == "" {
		return nil, invalid("subject is missing")
	}
	if m.Text == nil && m.HTML == nil {
		return nil, invalid("text or html is missing")
	}
	head := []string{"From: " + *m.From, "To: " + strings.Join(to, ", ")}
	if len(cc) > 0 {
		head = append(head, "Cc: "+strings.Join(cc, ", "))
	}
	if m.ReplyTo != nil {
		head = append(head, "Reply-To: "+*m.ReplyTo)
	}
	head = append(head, "Subject: "+*m.Subject, "Date: "+now.Format(time.RFC1123Z),
		"Message-ID: <"+id+"@opngw.dev>", "MIME-Version: 1.0")
	names := make([]string, 0, len(m.Headers))
	for k := range m.Headers {
		names = append(names, k)
	}
	sort.Strings(names)
	for _, k := range names {
		head = append(head, k+": "+m.Headers[k])
	}
	type part struct {
		headers []string
		body    string
	}
	var parts []part
	if m.Text != nil {
		parts = append(parts, part{[]string{"Content-Type: text/plain; charset=utf-8", "Content-Transfer-Encoding: 8bit"}, *m.Text})
	}
	if m.HTML != nil {
		parts = append(parts, part{[]string{"Content-Type: text/html; charset=utf-8", "Content-Transfer-Encoding: 8bit"}, *m.HTML})
	}
	for _, a := range m.Attachments {
		if a.Filename == nil {
			return nil, invalid("an attachment needs a filename")
		}
		content, err := base64.StdEncoding.DecodeString(a.Content)
		if err != nil {
			return nil, invalid("an attachment's content is not base64")
		}
		contentType := a.ContentType
		if contentType == "" {
			contentType = "application/octet-stream"
		}
		disposition := "attachment"
		if a.Disposition == "inline" {
			disposition = "inline"
		}
		h := []string{"Content-Type: " + contentType, fmt.Sprintf("Content-Disposition: %s; filename=%q", disposition, *a.Filename)}
		if a.ContentID != "" {
			h = append(h, "Content-ID: <"+a.ContentID+">")
		}
		h = append(h, "Content-Transfer-Encoding: base64")
		encoded := base64.StdEncoding.EncodeToString(content)
		var lines strings.Builder
		for len(encoded) > 76 {
			lines.WriteString(encoded[:76] + "\r\n")
			encoded = encoded[76:]
		}
		if encoded != "" {
			lines.WriteString(encoded + "\r\n")
		}
		parts = append(parts, part{h, lines.String()})
	}
	var out strings.Builder
	if len(parts) == 1 {
		out.WriteString(strings.Join(append(head, parts[0].headers...), "\r\n") + "\r\n\r\n" + crlf(parts[0].body))
		return []byte(out.String()), nil
	}
	boundary := "opngw-" + id
	out.WriteString(strings.Join(append(head, `Content-Type: multipart/mixed; boundary="`+boundary+`"`), "\r\n") + "\r\n\r\n")
	for _, p := range parts {
		out.WriteString("--" + boundary + "\r\n" + strings.Join(p.headers, "\r\n") + "\r\n\r\n" + crlf(p.body) + "\r\n")
	}
	out.WriteString("--" + boundary + "--\r\n")
	return []byte(out.String()), nil
}
