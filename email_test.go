package opngw

import (
	"context"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"
)

func TestInvocationsEmail(t *testing.T) {
	mail := func(subject string) string {
		return `{"version":1,"id":"m1","from":"alice@example.org","to":"orders+42@example.com",` +
			`"domain":"example.com","received_at":"2026-12-04T10:00:00Z",` +
			`"headers":[["Subject","` + subject + `"]],"subject":"Order 42","message_id":"<abc@example.org>",` +
			`"text":"hello","attachments":[{"filename":"a.pdf","content_type":"application/pdf","size":3}],` +
			`"raw":"U3ViamVjdDogT3JkZXIgNDINCg0KaGVsbG8=","raw_size":26,"truncated":false,` +
			`"auth":{"spf":"pass","dkim":"pass","dmarc":"pass","dmarc_policy":"none"}}`
	}
	handler := func(_ context.Context, m *EmailMessage) error {
		switch m.Header("subject") {
		case "spam":
			m.SetReject("no spam")
			_ = m.Forward("me@example.net", nil)
			return nil
		case "boom":
			return errors.New("mail boom")
		case "raw":
			return m.Reply(EmailReply{Raw: []byte("Subject: x\r\n\r\nhi")})
		}
		raw, _ := io.ReadAll(m.RawReader())
		if err := m.Forward("me@example.net", map[string]string{"x-ticket": strconv.Itoa(len(raw))}); err != nil {
			return err
		}
		if err := m.Forward("x@example.net", map[string]string{"Subject": "no"}); err == nil {
			t.Error("a non-X header was taken")
		}
		if err := m.Reply(EmailReply{Subject: "Re: " + m.Subject, Text: m.From + ">" + m.To + ":" + m.Auth.DMARC}); err != nil {
			return err
		}
		if err := m.Reply(EmailReply{Text: "twice"}); !errors.Is(err, ErrReplied) {
			t.Errorf("second reply = %v", err)
		}
		if m.RawSize != 26 || m.Attachments[0].Filename != "a.pdf" || m.ReceivedAt.Year() != 2026 || m.MessageID != "<abc@example.org>" {
			t.Errorf("message = %+v", m)
		}
		return nil
	}
	serve := func(h func(context.Context, *EmailMessage) error, subject, token string) (int, string) {
		inv := &Invocations{Token: "t0ken", Email: h}
		req := httptest.NewRequest(http.MethodPost, EmailPath, strings.NewReader(mail(subject)))
		req.Header.Set("authorization", "Bearer "+token)
		rec := httptest.NewRecorder()
		inv.ServeHTTP(rec, req)
		return rec.Code, strings.TrimSpace(rec.Body.String())
	}
	cases := []struct {
		subject string
		code    int
		body    string
	}{
		{"Order 42", 200, `{"forward":[{"to":"me@example.net","headers":{"X-Ticket":"26"}}],"reply":[{"subject":"Re: Order 42","text":"alice@example.org>orders+42@example.com:pass"}]}`},
		{"raw", 200, `{"reply":[{"raw":"U3ViamVjdDogeA0KDQpoaQ=="}]}`},
		{"spam", 200, `{"reject":"no spam"}`},
	}
	for _, c := range cases {
		if code, body := serve(handler, c.subject, "t0ken"); code != c.code || body != c.body {
			t.Errorf("%s: %d %s", c.subject, code, body)
		}
	}
	if code, body := serve(handler, "boom", "t0ken"); code != 500 || !strings.Contains(body, "mail boom") {
		t.Errorf("boom: %d %s", code, body)
	}
	if code, body := serve(func(context.Context, *EmailMessage) error { return nil }, "x", "t0ken"); code != 200 || body != `{}` {
		t.Errorf("quiet: %d %s", code, body)
	}
	if code, _ := serve(nil, "x", "t0ken"); code != 501 {
		t.Errorf("no handler = %d", code)
	}
	if code, _ := serve(handler, "x", "nope"); code != 401 {
		t.Errorf("token = %d", code)
	}
}
