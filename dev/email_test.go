package dev_test

import (
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"

	opngw "github.com/benouarets-dev/opngw-sdk"
	"github.com/benouarets-dev/opngw-sdk/dev"
)

func TestEmailKeepsMessagesAndAppliesThePolicy(t *testing.T) {
	ctx := context.Background()
	dir := t.TempDir()
	_, env := start(t, dev.Options{Dir: dir, Bindings: map[string]dev.Binding{
		"mail": {Kind: opngw.KindEmail, AllowedSenderAddresses: []string{"noreply@example.com", "example.net"},
			AllowedDestinationAddresses: []string{"ops@example.org", "dev@example.org"}},
		"fixed": {Kind: opngw.KindEmail, DestinationAddress: "ops@example.org"},
	}})
	mail, err := env.Email("mail")
	if err != nil {
		t.Fatal(err)
	}
	msg := &opngw.EmailMessageBuilder{
		From: opngw.EmailAddress{Email: "NoReply@example.com", Name: "Example"}, To: opngw.Addresses("ops@example.org"),
		Bcc: opngw.Addresses("dev@example.org"), Subject: "Report", Text: "All good", HTML: "<p>All good</p>",
		Headers:        map[string]string{"X-Report": "1", "List-Unsubscribe": "<https://example.com/u>"},
		Attachments:    []opngw.Attachment{{Content: []byte("a,b\n1,2\n"), Filename: "r.csv", Type: "text/csv"}},
		IdempotencyKey: "report-1",
	}
	sent, err := mail.Send(ctx, msg)
	if err != nil {
		t.Fatal(err)
	}
	if !regexp.MustCompile(`^<[0-9a-f]{32}@example\.com>$`).MatchString(sent.MessageID) {
		t.Fatalf("sent = %+v", sent)
	}
	status, err := mail.Status(ctx, sent.MessageID)
	if err != nil || strings.Join(status.Recipients, ",") != "ops@example.org,dev@example.org" || len(status.Events) != 2 {
		t.Fatalf("status = %+v, %v", status, err)
	}
	eml, err := os.ReadFile(filepath.Join(dir, "email", "mail", status.ID+".eml"))
	if err != nil {
		t.Fatal(err)
	}
	text := string(eml)
	for _, want := range []string{`From: "Example" <NoReply@example.com>` + "\r\n", "Subject: Report\r\n", "To: ops@example.org\r\n",
		"Message-ID: " + sent.MessageID + "\r\n", "X-Report: 1\r\n", `Content-Disposition: attachment; filename="r.csv"`,
		base64.StdEncoding.EncodeToString([]byte("a,b\n1,2\n"))} {
		if !strings.Contains(text, want) {
			t.Fatalf("the message lacks %q:\n%s", want, text)
		}
	}
	if strings.Contains(text, "dev@example.org") || int64(len(eml)) != status.Size {
		t.Fatalf("size %d, message:\n%s", status.Size, text)
	}

	again, err := mail.Send(ctx, msg)
	if err != nil || *again != *sent {
		t.Fatalf("again = %+v, %v", again, err)
	}
	other := *msg
	other.Subject = "Other"
	_, err = mail.Send(ctx, &other)
	var e *opngw.Error
	if !errors.As(err, &e) || e.Code != "E_VALIDATION_ERROR" || e.Status != 409 {
		t.Fatalf("err = %v", err)
	}

	raw, err := mail.SendRaw(ctx, "x@example.net", []string{"dev@example.org"}, []byte("From: x@example.net\r\nSubject: raw\r\n\r\nbody\r\n"))
	if err != nil {
		t.Fatal(err)
	}
	rawStatus, err := mail.Status(ctx, raw.MessageID)
	if err != nil {
		t.Fatal(err)
	}
	want := "Message-ID: " + raw.MessageID + "\r\nFrom: x@example.net\r\nSubject: raw\r\n\r\nbody\r\n"
	if data, _ := os.ReadFile(filepath.Join(dir, "email", "mail", rawStatus.ID+".eml")); string(data) != want {
		t.Fatalf("raw = %q", data)
	}
	kept, err := mail.SendRaw(ctx, "x@example.net", []string{"dev@example.org"}, []byte("Message-ID: <own@example.net>\r\nFrom: x@example.net\r\n\r\nbody\r\n"))
	if err != nil || kept.MessageID != "<own@example.net>" {
		t.Fatalf("kept = %+v, %v", kept, err)
	}

	_, err = mail.Send(ctx, &opngw.EmailMessageBuilder{From: opngw.EmailAddress{Email: "other@example.com"}, To: opngw.Addresses("ops@example.org"), Subject: "x", Text: "y"})
	if !errors.As(err, &e) || e.Code != "E_SENDER_NOT_VERIFIED" || e.Status != 403 || !errors.Is(err, opngw.ErrEmail) {
		t.Fatalf("err = %v", err)
	}
	_, err = mail.Send(ctx, &opngw.EmailMessageBuilder{From: opngw.EmailAddress{Email: "noreply@example.com"}, To: opngw.Addresses("stranger@example.org"), Subject: "x", Text: "y"})
	if !errors.As(err, &e) || e.Code != "E_RECIPIENT_NOT_ALLOWED" || e.Status != 403 {
		t.Fatalf("err = %v", err)
	}
	fixed, _ := env.Email("fixed")
	mime := []byte("From: a@example.com\r\n\r\nx")
	if _, err := fixed.SendRaw(ctx, "a@example.com", []string{"ops@example.org", "dev@example.org"}, mime); !errors.As(err, &e) || e.Code != "E_RECIPIENT_NOT_ALLOWED" {
		t.Fatalf("err = %v", err)
	}
	if _, err := fixed.SendRaw(ctx, "a@example.com", []string{"OPS@example.org"}, mime); err != nil {
		t.Fatal(err)
	}
	// The deprecated shape goes to send as well.
	//lint:ignore SA1019 the deprecated shape is tested on purpose
	_, err = mail.Send(ctx, &opngw.OutgoingEmail{From: "other@example.com", To: []string{"ops@example.org"}, Subject: "x", Text: "y"})
	if !errors.As(err, &e) || e.Code != "E_SENDER_NOT_VERIFIED" {
		t.Fatalf("err = %v", err)
	}
	if _, err := mail.Status(ctx, "missing"); !errors.Is(err, opngw.ErrMessageNotFound) {
		t.Fatalf("err = %v", err)
	}
}

func TestEmailLimitsAndHeaderRules(t *testing.T) {
	ctx := context.Background()
	_, env := start(t, dev.Options{Bindings: map[string]dev.Binding{"mail": {Kind: opngw.KindEmail}}})
	mail, err := env.Email("mail")
	if err != nil {
		t.Fatal(err)
	}
	var many []string
	for i := 0; i < 51; i++ {
		many = append(many, fmt.Sprintf("r%d@example.org", i))
	}
	base := func(change func(m *opngw.EmailMessageBuilder)) *opngw.EmailMessageBuilder {
		m := &opngw.EmailMessageBuilder{From: opngw.EmailAddress{Email: "a@example.com"}, To: opngw.Addresses("b@example.org"), Subject: "s", Text: "t"}
		change(m)
		return m
	}
	headers := func(h map[string]string) *opngw.EmailMessageBuilder {
		return base(func(m *opngw.EmailMessageBuilder) { m.Headers = h })
	}
	attachment := opngw.Attachment{Content: []byte("hi"), Filename: "a.txt", Type: "text/plain"}
	big := map[string]string{}
	for i := 0; i < 9; i++ {
		big[fmt.Sprintf("X-H%d", i)] = strings.Repeat("v", 2000)
	}
	listed := map[string]string{"Precedence": "bulk"}
	for _, h := range []string{"List-Id", "List-Archive", "List-Help", "List-Owner", "List-Post", "List-Subscribe",
		"Keywords", "Comments", "Organization", "Expires", "Reply-By", "Archived-At", "In-Reply-To", "References",
		"Thread-Index", "Thread-Topic", "Auto-Submitted", "Content-Language", "Require-Recipient-Valid-Since", "OTP-Token"} {
		listed[h] = "v"
	}
	cases := []struct {
		msg  *opngw.EmailMessageBuilder
		code string
	}{
		{base(func(m *opngw.EmailMessageBuilder) { m.To = opngw.Addresses(many...) }), "E_TOO_MANY_RECIPIENTS"},
		{base(func(m *opngw.EmailMessageBuilder) {
			m.To, m.Cc, m.Bcc = opngw.Addresses(many[:20]...), opngw.Addresses(many[20:40]...), opngw.Addresses(many[40:]...)
		}), "E_TOO_MANY_RECIPIENTS"},
		{base(func(m *opngw.EmailMessageBuilder) {
			for i := 0; i < 33; i++ {
				m.Attachments = append(m.Attachments, attachment)
			}
		}), "E_TOO_MANY_ATTACHMENTS"},
		{base(func(m *opngw.EmailMessageBuilder) { m.Subject = "" }), "E_VALIDATION_ERROR"},
		{base(func(m *opngw.EmailMessageBuilder) { m.Subject = strings.Repeat("x", 999) }), "E_VALIDATION_ERROR"},
		{base(func(m *opngw.EmailMessageBuilder) { m.Text = "" }), "E_VALIDATION_ERROR"},
		{base(func(m *opngw.EmailMessageBuilder) { m.To = opngw.Addresses("not an address") }), "E_VALIDATION_ERROR"},
		{headers(map[string]string{"Received": "x"}), "E_HEADER_NOT_ALLOWED"},
		{headers(map[string]string{"Message-ID": "<x@y>"}), "E_HEADER_NOT_ALLOWED"},
		{headers(map[string]string{"X-Opngw-Tenant": "x"}), "E_HEADER_NOT_ALLOWED"},
		{headers(map[string]string{"OTP-Token": "1", "otp-token": "2"}), "E_HEADER_NOT_ALLOWED"},
		{headers(map[string]string{"Subject": "x"}), "E_HEADER_USE_API_FIELD"},
		{headers(map[string]string{"reply-to": "x@y.z"}), "E_HEADER_USE_API_FIELD"},
		{headers(map[string]string{"X-A": "a\r\nBcc: x@y.z"}), "E_HEADER_VALUE_INVALID"},
		{headers(map[string]string{"X-A": " "}), "E_HEADER_VALUE_INVALID"},
		{headers(map[string]string{"Importance": "extreme"}), "E_HEADER_VALUE_INVALID"},
		{headers(map[string]string{"List-Unsubscribe": "<http://x.test/u>"}), "E_HEADER_VALUE_INVALID"},
		{headers(map[string]string{"List-Unsubscribe-Post": "List-Unsubscribe=One-Click"}), "E_HEADER_VALUE_INVALID"},
		{headers(map[string]string{"X-A": strings.Repeat("v", 2049)}), "E_HEADER_VALUE_TOO_LONG"},
		{headers(map[string]string{"X-Ä": "v"}), "E_HEADER_NAME_INVALID"},
		{headers(map[string]string{"X-a.b": "v"}), "E_HEADER_NAME_INVALID"},
		{headers(map[string]string{"X-" + strings.Repeat("n", 99): "v"}), "E_HEADER_NAME_INVALID"},
		{headers(big), "E_HEADERS_TOO_LARGE"},
		{headers(listed), "E_HEADERS_TOO_MANY"},
		{base(func(m *opngw.EmailMessageBuilder) {
			m.Attachments = []opngw.Attachment{{Content: make([]byte, 26<<20), Filename: "big.bin", Type: "application/octet-stream"}}
		}), "E_CONTENT_TOO_LARGE"},
	}
	for i, c := range cases {
		_, err := mail.Send(ctx, c.msg)
		var e *opngw.Error
		if !errors.As(err, &e) || e.Code != c.code || !errors.Is(err, opngw.ErrEmail) {
			t.Fatalf("case %d (%s): %v", i, c.code, err)
		}
	}
	var thirtyTwo []opngw.Attachment
	for i := 0; i < 32; i++ {
		thirtyTwo = append(thirtyTwo, attachment)
	}
	if _, err := mail.Send(ctx, base(func(m *opngw.EmailMessageBuilder) {
		m.To = opngw.Addresses(many[:50]...)
		m.Attachments = thirtyTwo
		m.Headers = map[string]string{
			"List-Unsubscribe":      "<https://example.com/u>, <mailto:u@example.com>",
			"List-Unsubscribe-Post": "List-Unsubscribe=One-Click", "Precedence": "Bulk", "X-Ok_1": "v",
		}
	})); err != nil {
		t.Fatal(err)
	}
	for _, c := range []struct {
		to   []string
		mime string
		code string
	}{
		{[]string{"b@example.org"}, "no headers here", "E_VALIDATION_ERROR"},
		{[]string{"b@example.org"}, "Subject: x\r\n\r\nbody", "E_FIELD_MISSING"},
		{many, "From: a@example.com\r\n\r\nx", "E_TOO_MANY_RECIPIENTS"},
	} {
		_, err := mail.SendRaw(ctx, "a@example.com", c.to, []byte(c.mime))
		var e *opngw.Error
		if !errors.As(err, &e) || e.Code != c.code {
			t.Fatalf("%s: %v", c.code, err)
		}
	}
}

func TestEmailDestinationFieldsExcludeEachOther(t *testing.T) {
	_, err := dev.Start(dev.Options{Bindings: map[string]dev.Binding{
		"mail": {Kind: opngw.KindEmail, DestinationAddress: "a@example.org", AllowedDestinationAddresses: []string{"a@example.org"}},
	}})
	if err == nil || !strings.Contains(err.Error(), "exclude each other") {
		t.Fatalf("err = %v", err)
	}
}
