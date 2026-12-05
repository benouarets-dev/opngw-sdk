package dev_test

import (
	"context"
	"encoding/base64"
	"errors"
	"os"
	"path/filepath"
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
	msg := &opngw.OutgoingEmail{
		From: "Example <NoReply@example.com>", To: []string{"ops@example.org"}, Bcc: []string{"dev@example.org"},
		Subject: "Report", Text: "All good", HTML: "<p>All good</p>",
		Attachments:    []opngw.OutgoingAttachment{{Filename: "r.csv", Content: []byte("a,b\n1,2\n"), ContentType: "text/csv"}},
		IdempotencyKey: "report-1",
	}
	sent, err := mail.Send(ctx, msg)
	if err != nil {
		t.Fatal(err)
	}
	if sent.Status != opngw.EmailSent || sent.Attempts != 1 || sent.Replayed || strings.Join(sent.Recipients, ",") != "ops@example.org,dev@example.org" {
		t.Fatalf("sent = %+v", sent)
	}
	eml, err := os.ReadFile(filepath.Join(dir, "email", "mail", sent.ID+".eml"))
	if err != nil {
		t.Fatal(err)
	}
	text := string(eml)
	for _, want := range []string{"Subject: Report\r\n", "To: ops@example.org\r\n", `Content-Disposition: attachment; filename="r.csv"`, base64.StdEncoding.EncodeToString([]byte("a,b\n1,2\n"))} {
		if !strings.Contains(text, want) {
			t.Fatalf("the message lacks %q:\n%s", want, text)
		}
	}
	if strings.Contains(text, "dev@example.org") || int64(len(eml)) != sent.Size {
		t.Fatalf("size %d, message:\n%s", sent.Size, text)
	}

	again, err := mail.Send(ctx, msg)
	if err != nil || again.ID != sent.ID || !again.Replayed {
		t.Fatalf("again = %+v, %v", again, err)
	}
	_, err = mail.Send(ctx, &opngw.OutgoingEmail{From: "noreply@example.com", To: []string{"ops@example.org"}, Subject: "x", Text: "y", IdempotencyKey: "report-1"})
	var e *opngw.Error
	if !errors.As(err, &e) || e.Code != "idempotency_conflict" || e.Status != 409 {
		t.Fatalf("err = %v", err)
	}

	raw, err := mail.SendRaw(ctx, "x@example.net", []string{"dev@example.org"}, []byte("Subject: raw\r\n\r\nbody\r\n"))
	if err != nil {
		t.Fatal(err)
	}
	if data, _ := os.ReadFile(filepath.Join(dir, "email", "mail", raw.ID+".eml")); string(data) != "Subject: raw\r\n\r\nbody\r\n" {
		t.Fatalf("raw = %q", data)
	}

	_, err = mail.Send(ctx, &opngw.OutgoingEmail{From: "other@example.com", To: []string{"ops@example.org"}, Subject: "x", Text: "y"})
	if !errors.Is(err, opngw.ErrRejected) {
		t.Fatalf("err = %v", err)
	}
	_, err = mail.Send(ctx, &opngw.OutgoingEmail{From: "noreply@example.com", To: []string{"stranger@example.org"}, Subject: "x", Text: "y"})
	if !errors.As(err, &e) || e.Code != "destination_not_allowed" || e.Status != 403 {
		t.Fatalf("err = %v", err)
	}
	fixed, _ := env.Email("fixed")
	if _, err := fixed.SendRaw(ctx, "a@example.com", []string{"ops@example.org", "dev@example.org"}, []byte("x")); !errors.Is(err, opngw.ErrRejected) {
		t.Fatalf("err = %v", err)
	}
	if _, err := fixed.SendRaw(ctx, "a@example.com", []string{"OPS@example.org"}, []byte("x")); err != nil {
		t.Fatal(err)
	}
	_, err = mail.Send(ctx, &opngw.OutgoingEmail{From: "noreply@example.com", To: []string{"ops@example.org"}, Text: "y"})
	if !errors.Is(err, opngw.ErrInvalid) {
		t.Fatalf("err = %v", err)
	}

	status, err := mail.Status(ctx, sent.ID)
	if err != nil || len(status.Events) != 2 || status.Events[0].Type != "queued" || status.Events[1].Type != "sent" {
		t.Fatalf("status = %+v, %v", status, err)
	}
	if _, err := mail.Status(ctx, "missing"); !errors.Is(err, opngw.ErrMessageNotFound) {
		t.Fatalf("err = %v", err)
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
