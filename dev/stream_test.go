package dev_test

import (
	"context"
	"errors"
	"strings"
	"testing"

	opngw "github.com/benouarets-dev/opngw-sdk"
	"github.com/benouarets-dev/opngw-sdk/dev"
)

// TestStreamAndMediaAreUnsupportedInDev: the kinds stream and media are listed, their calls
// answer 501 unsupported_in_dev (low fidelity, ADR-0131 §7).
func TestStreamAndMediaAreUnsupportedInDev(t *testing.T) {
	_, env := start(t, dev.Options{Bindings: map[string]dev.Binding{
		"STREAM": {Kind: opngw.KindStream}, "MEDIA": {Kind: opngw.KindMedia},
	}})
	if kind, ok := env.Kind("STREAM"); !ok || kind != opngw.KindStream {
		t.Fatalf("kind = %q %v", kind, ok)
	}
	s, err := env.Stream("STREAM")
	if err != nil {
		t.Fatal(err)
	}
	_, err = s.Videos().List(context.Background(), opngw.StreamListParams{})
	var se *opngw.StreamError
	if !errors.As(err, &se) || se.StatusCode != 501 || se.Name != opngw.StreamInternalError || !strings.Contains(se.Message, "control plane") {
		t.Fatalf("list = %v", err)
	}
	m, err := env.Media("MEDIA")
	if err != nil {
		t.Fatal(err)
	}
	_, err = m.Input(strings.NewReader("x")).Output(context.Background(), opngw.MediaOutput{})
	var e *opngw.Error
	if !errors.As(err, &e) || e.Status != 501 || e.Code != "unsupported_in_dev" {
		t.Fatalf("media = %v", err)
	}
}
