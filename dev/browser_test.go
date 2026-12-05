package dev_test

import (
	"context"
	"errors"
	"testing"

	opngw "github.com/benouarets-dev/opngw-sdk"
	"github.com/benouarets-dev/opngw-sdk/dev"
)

// TestBrowserIsUnsupportedInDev: the kind browser is listed, its calls answer 501.
func TestBrowserIsUnsupportedInDev(t *testing.T) {
	_, env := start(t, dev.Options{Bindings: map[string]dev.Binding{"web": {Kind: opngw.KindBrowser}}})
	if kind, ok := env.Kind("web"); !ok || kind != opngw.KindBrowser {
		t.Fatalf("kind = %q %v", kind, ok)
	}
	b, err := env.Browser("web")
	if err != nil {
		t.Fatal(err)
	}
	_, err = b.Acquire(context.Background(), 0)
	var e *opngw.Error
	if !errors.As(err, &e) || e.Status != 501 || e.Code != "unsupported_in_dev" {
		t.Fatalf("acquire = %v", err)
	}
	_, err = b.Content(context.Background(), map[string]any{"url": "https://example.com"})
	if !errors.As(err, &e) || e.Status != 501 || e.Code != "unsupported_in_dev" {
		t.Fatalf("content = %v", err)
	}
}
