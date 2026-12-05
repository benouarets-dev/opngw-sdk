package dev

// The calls send and send_raw of the dev runtime's email binding (opngw ADR-0117 §1, §2, §4,
// §5): Cloudflare's builder and raw messages with the email service's checks and E_* codes (50
// recipients, 32 attachments, 25 MiB, Cloudflare's header rules), answered {message_id, queued,
// suppressed_recipients}. The binding's policy refuses with E_SENDER_NOT_VERIFIED and
// E_RECIPIENT_NOT_ALLOWED.

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"regexp"
	"sort"
	"strings"
	"time"
	"unicode/utf8"
)

// Limits of the email service (ADR-0117 §5).
const (
	maxMessageBytes  = 25 << 20
	maxRecipients    = 50
	maxAttachments   = 32
	maxHeaderValue   = 2048
	maxHeadersBytes  = 16 * 1024
	maxListedHeaders = 20
	maxXHeaderName   = 100
)

// allowedHeaders are the headers a message may carry besides X-… ones (Cloudflare's allowlist).
var allowedHeaders = map[string]bool{
	"in-reply-to": true, "references": true, "thread-index": true, "thread-topic": true,
	"list-unsubscribe": true, "list-unsubscribe-post": true, "list-id": true, "list-archive": true,
	"list-help": true, "list-owner": true, "list-post": true, "list-subscribe": true,
	"precedence": true, "auto-submitted": true, "content-language": true, "keywords": true,
	"comments": true, "importance": true, "priority": true, "sensitivity": true,
	"organization": true, "require-recipient-valid-since": true, "expires": true, "reply-by": true,
	"archived-at": true, "otp-token": true,
}

// apiFieldHeaders are set by the builder's own fields.
var apiFieldHeaders = map[string]bool{"from": true, "to": true, "cc": true, "bcc": true, "subject": true, "reply-to": true}

// headerValues are the words some headers take (compared without case).
var headerValues = map[string][]string{
	"precedence":  {"bulk", "list", "junk"},
	"importance":  {"high", "normal", "low"},
	"priority":    {"normal", "non-urgent", "urgent"},
	"sensitivity": {"personal", "private", "company-confidential"},
}

var (
	headerName      = regexp.MustCompile(`^[\x21-\x39\x3b-\x7e]+$`)
	xHeaderName     = regexp.MustCompile(`^x-[a-z0-9_-]+$`)
	unsubscribeURI  = regexp.MustCompile(`(?i)^<(https://|mailto:)[^<>\s]+>$`)
	httpsURI        = regexp.MustCompile(`(?i)<https://`)
	plainAddress    = regexp.MustCompile(`^[^\s@<>(),;:"]+@[^\s@<>(),;:"]+$`)
	namedAddress    = regexp.MustCompile(`^\s*(.*?)\s*<([^<>]+)>\s*$`)
	headerLine      = regexp.MustCompile(`^[\x21-\x39\x3b-\x7e]+:`)
	blankLine       = regexp.MustCompile(`\r?\n\r?\n`)
	lineBreak       = regexp.MustCompile(`\r?\n`)
	base64Text      = regexp.MustCompile(`^[A-Za-z0-9+/\s]*={0,2}\s*$`)
	base64Spaces    = regexp.MustCompile(`\s+`)
	notBoundaryChar = regexp.MustCompile(`[^A-Za-z0-9]`)
)

// refuse is a refusal with the email service's code, 400 unless status says otherwise.
func refuse(code, message string, status ...int) error {
	s := 400
	if len(status) > 0 {
		s = status[0]
	}
	return fail(s, code, message)
}

// checkHeaders applies Cloudflare's header rules (ADR-0117 §5).
func checkHeaders(headers map[string]any) error {
	names := make([]string, 0, len(headers))
	for name := range headers {
		names = append(names, name)
	}
	sort.Strings(names)
	total, listed, otp := 0, 0, 0
	unsubscribe, unsubscribePost := "", false
	for _, name := range names {
		if !headerName.MatchString(name) {
			return refuse("E_HEADER_NAME_INVALID", fmt.Sprintf("invalid header name %q", name))
		}
		lower := strings.ToLower(name)
		switch {
		case apiFieldHeaders[lower]:
			return refuse("E_HEADER_USE_API_FIELD", "set "+name+" with the message's own field")
		case strings.HasPrefix(lower, "x-"):
			if strings.HasPrefix(lower, "x-opngw-") {
				return refuse("E_HEADER_NOT_ALLOWED", name+": X-Opngw-* headers are reserved")
			}
			if !xHeaderName.MatchString(lower) || len(name) > maxXHeaderName {
				return refuse("E_HEADER_NAME_INVALID", "invalid header name "+name)
			}
		case allowedHeaders[lower]:
			listed++
			if lower == "otp-token" {
				otp++
				if otp > 1 {
					return refuse("E_HEADER_NOT_ALLOWED", "at most one OTP-Token header")
				}
			}
		default:
			return refuse("E_HEADER_NOT_ALLOWED", "header "+name+" is not allowed")
		}
		value, ok := headers[name].(string)
		if !ok || strings.TrimSpace(value) == "" || strings.ContainsAny(value, "\r\n") {
			return refuse("E_HEADER_VALUE_INVALID", name+": a value is one non-empty line")
		}
		if len(value) > maxHeaderValue {
			return refuse("E_HEADER_VALUE_TOO_LONG", name+": a value has at most 2048 bytes")
		}
		if words, ok := headerValues[lower]; ok {
			found := false
			for _, w := range words {
				if strings.EqualFold(strings.TrimSpace(value), w) {
					found = true
				}
			}
			if !found {
				return refuse("E_HEADER_VALUE_INVALID", name+" is one of "+strings.Join(words, ", "))
			}
		}
		switch lower {
		case "list-unsubscribe":
			for _, uri := range strings.Split(value, ",") {
				if !unsubscribeURI.MatchString(strings.TrimSpace(uri)) {
					return refuse("E_HEADER_VALUE_INVALID", name+" lists <https://…> or <mailto:…> URIs")
				}
			}
			unsubscribe = value
		case "list-unsubscribe-post":
			if strings.TrimSpace(value) != "List-Unsubscribe=One-Click" {
				return refuse("E_HEADER_VALUE_INVALID", name+" is List-Unsubscribe=One-Click")
			}
			unsubscribePost = true
		}
		total += len(name) + len(value)
	}
	if unsubscribePost && !httpsURI.MatchString(unsubscribe) {
		return refuse("E_HEADER_VALUE_INVALID", "List-Unsubscribe-Post needs an https List-Unsubscribe")
	}
	if total > maxHeadersBytes {
		return refuse("E_HEADERS_TOO_LARGE", "custom headers have at most 16 KB together")
	}
	if listed > maxListedHeaders {
		return refuse("E_HEADERS_TOO_MANY", "at most 20 headers besides X-… ones")
	}
	return nil
}

// mailAddress is one address of a message: the address and how a header shows it.
type mailAddress struct {
	address, display string
}

// parseAddress reads a string ("a@x", "Name <a@x>") or {address|email, name?}.
func parseAddress(value any, field string) (mailAddress, error) {
	var address, name string
	switch v := value.(type) {
	case string:
		if m := namedAddress.FindStringSubmatch(v); m != nil {
			address, name = strings.TrimSpace(m[2]), strings.Trim(m[1], `"`)
		} else {
			address = strings.TrimSpace(v)
		}
	case map[string]any:
		a, ok := v["address"].(string)
		if !ok {
			a, ok = v["email"].(string)
		}
		if !ok {
			return mailAddress{}, refuse("E_VALIDATION_ERROR", field+" needs an address")
		}
		switch n := v["name"].(type) {
		case nil:
		case string:
			name = n
		default:
			return mailAddress{}, refuse("E_VALIDATION_ERROR", field+": name is a string")
		}
		address = strings.TrimSpace(a)
	default:
		return mailAddress{}, refuse("E_VALIDATION_ERROR", field+" is an address")
	}
	if !plainAddress.MatchString(address) {
		return mailAddress{}, refuse("E_VALIDATION_ERROR", fmt.Sprintf("%s: %q is not an address", field, address))
	}
	display := address
	if name != "" {
		display = `"` + strings.NewReplacer(`\`, `\\`, `"`, `\"`).Replace(name) + `" <` + address + ">"
	}
	return mailAddress{address, display}, nil
}

// parseAddresses reads one address or a list of them.
func parseAddresses(value any, field string) ([]mailAddress, error) {
	if value == nil {
		return nil, nil
	}
	items, ok := value.([]any)
	if !ok {
		items = []any{value}
	}
	out := make([]mailAddress, 0, len(items))
	for _, item := range items {
		a, err := parseAddress(item, field)
		if err != nil {
			return nil, err
		}
		out = append(out, a)
	}
	return out, nil
}

// distinctRecipients drops repeated addresses (without case) and applies the 1–50 rule.
func distinctRecipients(addresses []string) ([]string, error) {
	seen := map[string]bool{}
	var out []string
	for _, a := range addresses {
		if k := strings.ToLower(a); !seen[k] {
			seen[k] = true
			out = append(out, a)
		}
	}
	if len(out) == 0 {
		return nil, refuse("E_VALIDATION_ERROR", "a message needs at least one recipient")
	}
	if len(out) > maxRecipients {
		return nil, refuse("E_TOO_MANY_RECIPIENTS", fmt.Sprintf("at most %d recipients", maxRecipients))
	}
	return out, nil
}

// parsedEmail is a checked message: its envelope and how to write it with a Message-ID.
type parsedEmail struct {
	from       string
	recipients []string
	messageID  string
	mime       func(messageID string) []byte
}

type mimePart struct {
	headers []string
	body    string
}

func wrap76(encoded string) string {
	var lines strings.Builder
	for len(encoded) > 76 {
		lines.WriteString(encoded[:76] + "\r\n")
		encoded = encoded[76:]
	}
	if encoded != "" {
		lines.WriteString(encoded + "\r\n")
	}
	return lines.String()
}

func attachmentPart(value any, i int) (mimePart, error) {
	field := fmt.Sprintf("attachments[%d]", i)
	a, ok := value.(map[string]any)
	if !ok {
		return mimePart{}, refuse("E_VALIDATION_ERROR", field+" is an object")
	}
	filename, _ := a["filename"].(string)
	contentType, _ := a["type"].(string)
	disposition, _ := a["disposition"].(string)
	contentID, hasID := a["content_id"].(string)
	content, isText := a["content"].(string)
	switch {
	case strings.TrimSpace(filename) == "":
		return mimePart{}, refuse("E_VALIDATION_ERROR", field+" needs a filename")
	case strings.TrimSpace(contentType) == "":
		return mimePart{}, refuse("E_VALIDATION_ERROR", field+" needs a type")
	case disposition != "attachment" && disposition != "inline":
		return mimePart{}, refuse("E_VALIDATION_ERROR", field+": disposition is attachment or inline")
	case disposition == "inline" && contentID == "":
		return mimePart{}, refuse("E_VALIDATION_ERROR", field+": an inline attachment needs a content_id")
	case !isText || !base64Text.MatchString(content):
		return mimePart{}, refuse("E_VALIDATION_ERROR", field+": content is base64")
	}
	data, err := base64.StdEncoding.DecodeString(base64Spaces.ReplaceAllString(content, ""))
	if err != nil {
		return mimePart{}, refuse("E_VALIDATION_ERROR", field+": content is base64")
	}
	h := []string{"Content-Type: " + contentType,
		fmt.Sprintf(`Content-Disposition: %s; filename="%s"`, disposition, strings.ReplaceAll(filename, `"`, ""))}
	if hasID && contentID != "" {
		h = append(h, "Content-ID: <"+contentID+">")
	}
	h = append(h, "Content-Transfer-Encoding: base64")
	return mimePart{h, wrap76(base64.StdEncoding.EncodeToString(data))}, nil
}

func mimeOf(head []string, parts []mimePart, messageID string) []byte {
	var out strings.Builder
	if len(parts) == 1 {
		out.WriteString(strings.Join(append(head, parts[0].headers...), "\r\n") + "\r\n\r\n" + crlf(parts[0].body))
		return []byte(out.String())
	}
	boundary := "opngw-" + notBoundaryChar.ReplaceAllString(messageID, "")
	out.WriteString(strings.Join(append(head, `Content-Type: multipart/mixed; boundary="`+boundary+`"`), "\r\n") + "\r\n\r\n")
	for _, p := range parts {
		out.WriteString("--" + boundary + "\r\n" + strings.Join(p.headers, "\r\n") + "\r\n\r\n" + crlf(p.body) + "\r\n")
	}
	out.WriteString("--" + boundary + "--\r\n")
	return []byte(out.String())
}

// parseBuilder checks Cloudflare's builder (ADR-0117 §1).
func parseBuilder(m map[string]any, now time.Time) (*parsedEmail, error) {
	from, err := parseAddress(m["from"], "from")
	if err != nil {
		return nil, err
	}
	var lists [3][]mailAddress
	var all []string
	for i, field := range []string{"to", "cc", "bcc"} {
		if lists[i], err = parseAddresses(m[field], field); err != nil {
			return nil, err
		}
		for _, a := range lists[i] {
			all = append(all, a.address)
		}
	}
	recipients, err := distinctRecipients(all)
	if err != nil {
		return nil, err
	}
	var replyTo *mailAddress
	if v, ok := m["reply_to"]; ok && v != nil {
		a, err := parseAddress(v, "reply_to")
		if err != nil {
			return nil, err
		}
		replyTo = &a
	}
	subject, ok := m["subject"].(string)
	if !ok || strings.TrimSpace(subject) == "" || utf8.RuneCountInString(subject) > 998 || strings.ContainsAny(subject, "\r\n") {
		return nil, refuse("E_VALIDATION_ERROR", "subject is one line of 1–998 characters")
	}
	var bodies [2]string
	for i, field := range []string{"text", "html"} {
		if v, ok := m[field]; ok && v != nil {
			s, ok := v.(string)
			if !ok {
				return nil, refuse("E_VALIDATION_ERROR", field+" is a string")
			}
			bodies[i] = s
		}
	}
	if bodies[0] == "" && bodies[1] == "" {
		return nil, refuse("E_VALIDATION_ERROR", "a message needs text or html")
	}
	headers := map[string]any{}
	if v, ok := m["headers"]; ok && v != nil {
		h, ok := v.(map[string]any)
		if !ok {
			return nil, refuse("E_VALIDATION_ERROR", "headers is an object")
		}
		if err := checkHeaders(h); err != nil {
			return nil, err
		}
		headers = h
	}
	var attachments []any
	if v, ok := m["attachments"]; ok && v != nil {
		if attachments, ok = v.([]any); !ok {
			return nil, refuse("E_VALIDATION_ERROR", "attachments is a list")
		}
	}
	if len(attachments) > maxAttachments {
		return nil, refuse("E_TOO_MANY_ATTACHMENTS", fmt.Sprintf("at most %d attachments", maxAttachments))
	}
	var parts []mimePart
	if bodies[0] != "" {
		parts = append(parts, mimePart{[]string{"Content-Type: text/plain; charset=utf-8", "Content-Transfer-Encoding: 8bit"}, bodies[0]})
	}
	if bodies[1] != "" {
		parts = append(parts, mimePart{[]string{"Content-Type: text/html; charset=utf-8", "Content-Transfer-Encoding: 8bit"}, bodies[1]})
	}
	for i, a := range attachments {
		p, err := attachmentPart(a, i)
		if err != nil {
			return nil, err
		}
		parts = append(parts, p)
	}
	if v, ok := m["unsubscribe"]; ok && v != nil {
		u, ok := v.(bool)
		if !ok {
			return nil, refuse("E_VALIDATION_ERROR", "unsubscribe is a boolean")
		}
		if u && len(recipients) != 1 {
			return nil, refuse("E_VALIDATION_ERROR", "unsubscribe needs exactly one recipient")
		}
	}
	join := func(list []mailAddress) string {
		shown := make([]string, len(list))
		for i, a := range list {
			shown[i] = a.display
		}
		return strings.Join(shown, ", ")
	}
	names := make([]string, 0, len(headers))
	for k := range headers {
		names = append(names, k)
	}
	sort.Strings(names)
	return &parsedEmail{
		from:       from.address,
		recipients: recipients,
		mime: func(messageID string) []byte {
			head := []string{"From: " + from.display}
			if len(lists[0]) > 0 {
				head = append(head, "To: "+join(lists[0]))
			}
			if len(lists[1]) > 0 {
				head = append(head, "Cc: "+join(lists[1]))
			}
			if replyTo != nil {
				head = append(head, "Reply-To: "+replyTo.display)
			}
			head = append(head, "Subject: "+subject, "Date: "+now.Format(time.RFC1123Z),
				"Message-ID: "+messageID, "MIME-Version: 1.0")
			for _, k := range names {
				head = append(head, k+": "+headers[k].(string))
			}
			return mimeOf(head, parts, messageID)
		},
	}, nil
}

// parseRaw checks a raw message {from, recipients, mime_message} (ADR-0117 §2).
func parseRaw(m map[string]any) (*parsedEmail, error) {
	fromText, ok := m["from"].(string)
	if !ok {
		return nil, refuse("E_VALIDATION_ERROR", "from is an address")
	}
	from, err := parseAddress(fromText, "from")
	if err != nil {
		return nil, err
	}
	list, ok := m["recipients"].([]any)
	if !ok {
		return nil, refuse("E_VALIDATION_ERROR", "recipients is a list of addresses")
	}
	var all []string
	for _, r := range list {
		s, ok := r.(string)
		if !ok {
			return nil, refuse("E_VALIDATION_ERROR", "recipients is a list of addresses")
		}
		a, err := parseAddress(s, "recipients")
		if err != nil {
			return nil, err
		}
		all = append(all, a.address)
	}
	recipients, err := distinctRecipients(all)
	if err != nil {
		return nil, err
	}
	mime, ok := m["mime_message"].(string)
	if !ok || mime == "" {
		return nil, refuse("E_VALIDATION_ERROR", "mime_message is the MIME message")
	}
	if len(mime) > maxMessageBytes {
		return nil, refuse("E_CONTENT_TOO_LARGE", "the message is larger than 25 MiB")
	}
	head := mime
	if loc := blankLine.FindStringIndex(mime); loc != nil {
		head = mime[:loc[0]]
	}
	lines := lineBreak.Split(head, -1)
	if !headerLine.MatchString(lines[0]) {
		return nil, refuse("E_VALIDATION_ERROR", "mime_message is not a MIME message")
	}
	hasFrom, existing := false, ""
	for _, line := range lines {
		if !headerLine.MatchString(line) && !strings.HasPrefix(line, " ") && !strings.HasPrefix(line, "\t") {
			return nil, refuse("E_VALIDATION_ERROR", "mime_message is not a MIME message")
		}
		lower := strings.ToLower(line)
		if strings.HasPrefix(lower, "from:") {
			hasFrom = true
		}
		if strings.HasPrefix(lower, "message-id:") && existing == "" {
			existing = strings.TrimSpace(line[len("message-id:"):])
		}
	}
	if !hasFrom {
		return nil, refuse("E_FIELD_MISSING", "the message has no From header")
	}
	return &parsedEmail{
		from:       from.address,
		recipients: recipients,
		messageID:  existing,
		mime: func(messageID string) []byte {
			if existing != "" {
				return []byte(mime)
			}
			return []byte("Message-ID: " + messageID + "\r\n" + mime)
		},
	}, nil
}

// sendCloudflare serves send and send_raw: key, JSON, checks, policy, keeping and the answer.
func (r *Runtime) sendCloudflare(w http.ResponseWriter, req *http.Request, b *binding, raw bool) error {
	body, err := io.ReadAll(io.LimitReader(req.Body, maxEmailBody+1))
	if err != nil {
		return err
	}
	if len(body) > maxEmailBody {
		return refuse("E_CONTENT_TOO_LARGE", "the request is too large", 413)
	}
	key, hasKey := req.Header.Get("Idempotency-Key"), len(req.Header.Values("Idempotency-Key")) > 0
	if hasKey && (key == "" || utf8.RuneCountInString(key) > 255) {
		return refuse("E_VALIDATION_ERROR", "Idempotency-Key has 1 to 255 characters")
	}
	box := b.mailbox
	box.mu.Lock()
	defer box.mu.Unlock()
	if hasKey {
		if seen, ok := box.sent[key]; ok {
			if !bytes.Equal(seen.body, body) {
				return refuse("E_VALIDATION_ERROR", "the key was used for another message", 409)
			}
			w.Header().Set("Idempotent-Replayed", "true")
			writeJSON(w, 200, seen.answer)
			return nil
		}
	}
	var m map[string]any
	if err := json.Unmarshal(body, &m); err != nil || m == nil {
		return refuse("E_VALIDATION_ERROR", "the body is not a JSON object")
	}
	now := r.clock.Now().UTC()
	var parsed *parsedEmail
	if raw {
		parsed, err = parseRaw(m)
	} else {
		parsed, err = parseBuilder(m, now)
	}
	if err != nil {
		return err
	}
	id := uuid4()
	simple := strings.ReplaceAll(id, "-", "")
	messageID := parsed.messageID
	if messageID == "" {
		messageID = "<" + simple + "@" + parsed.from[strings.LastIndex(parsed.from, "@")+1:] + ">"
	}
	message := parsed.mime(messageID)
	if len(message) > maxMessageBytes {
		return refuse("E_CONTENT_TOO_LARGE", "the message is larger than 25 MiB")
	}
	if err := checkEmail(b, parsed.from, parsed.recipients, true); err != nil {
		return err
	}
	if err := r.keepEmail(b, id, parsed.from, parsed.recipients, message, key, hasKey, now, map[string]any{"message_id": messageID}); err != nil {
		return err
	}
	box.aliases[simple] = id
	box.aliases[strings.ToLower(messageID)] = id
	answer := map[string]any{"message_id": messageID, "queued": parsed.recipients, "suppressed_recipients": []string{}}
	if hasKey {
		box.sent[key] = sentKey{body: body, answer: answer}
	}
	writeJSON(w, 200, answer)
	return nil
}
