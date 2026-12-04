package opngw

import (
	"context"
	"errors"
	"reflect"
	"strings"
	"testing"
)

func TestDurableObjectIsUnsupportedInContainers(t *testing.T) {
	env, err := New(Options{LookupEnv: lookupFrom(map[string]string{
		"OPNGW_BINDINGS_URL": "http://opngw-bindings",
		"OPNGW_BINDINGS":     `{"rooms": {"kind": "durable_object", "class_name": "ChatRoom", "component": "chat"}, "cache": {"kind": "kv"}}`,
	})})
	if err != nil {
		t.Fatal(err)
	}
	if k, ok := env.Kind("rooms"); !ok || k != KindDurableObject {
		t.Fatalf("kind %v %v", k, ok)
	}
	ns, err := env.DurableObject("rooms")
	if ns != nil || !errors.Is(err, ErrUnsupported) {
		t.Fatalf("durable object: %v %v", ns, err)
	}
	var e *Error
	if !errors.As(err, &e) || e.Code != "unsupported_in_containers" || e.Binding != "rooms" || e.Status != 0 {
		t.Fatalf("error %#v", e)
	}
	if !strings.Contains(e.Message, "isolates (opngw ADR-0091)") || !strings.Contains(e.Message, "component chat") {
		t.Fatalf("message %q", e.Message)
	}
	if _, err := env.DurableObject("cache"); !errors.Is(err, ErrWrongKind) {
		t.Fatalf("wrong kind: %v", err)
	}
	if _, err := env.KV("rooms"); !errors.Is(err, ErrWrongKind) {
		t.Fatalf("wrong kind: %v", err)
	}
	if _, err := env.DurableObject("nope"); !errors.Is(err, ErrBindingNotFound) {
		t.Fatalf("missing: %v", err)
	}
}

func TestParseBindingsReadsDurableObjects(t *testing.T) {
	got, err := ParseBindings(`{"rooms": {"kind": "durable_object", "class_name": "ChatRoom", "component": "chat"}}`)
	if err != nil {
		t.Fatal(err)
	}
	want := BindingConfig{Kind: KindDurableObject, ClassName: "ChatRoom", Component: "chat"}
	if !reflect.DeepEqual(got["rooms"], want) {
		t.Fatalf("parsed %#v", got["rooms"])
	}
}

func TestDiscoverKeepsDurableObjects(t *testing.T) {
	// The proxy does not list Durable Objects (they are no bindings of it); the OPNGW_BINDINGS
	// entry stays, and an entry in an answer would be taken as well.
	f, srv := newFake(t)
	f.bind("cache", "kv")
	f.bind("other", "durable_object")
	env, err := New(Options{URL: srv.URL, LookupEnv: lookupFrom(map[string]string{
		"OPNGW_BINDINGS": `{"rooms": {"kind": "durable_object", "class_name": "ChatRoom"}}`,
	})})
	if err != nil {
		t.Fatal(err)
	}
	if err := env.Discover(context.Background()); err != nil {
		t.Fatal(err)
	}
	if got := env.Names(); !reflect.DeepEqual(got, []string{"cache", "other", "rooms"}) {
		t.Fatalf("names %v", got)
	}
	for _, name := range []string{"rooms", "other"} {
		if _, err := env.DurableObject(name); !errors.Is(err, ErrUnsupported) {
			t.Fatalf("%s: %v", name, err)
		}
	}
}
