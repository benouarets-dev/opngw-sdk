package opngw

import (
	"errors"
	"reflect"
	"strings"
	"testing"
)

const componentsExample = `{"version": 1, "extra": true, "components": {
	"api": {"host": "api", "port": 8080, "protocol": "http", "url": "http://api:8080", "weight": 3},
	"rpc": {"host": "rpc", "port": 9090, "protocol": "grpc", "url": "https://rpc:9090", "tls": true},
	"cache": {"host": "cache", "port": 6379, "protocol": "tcp"}}}`

func TestParseComponents(t *testing.T) {
	all, err := ParseComponents(componentsExample)
	if err != nil {
		t.Fatal(err)
	}
	want := map[string]Component{
		"api":   {Host: "api", Port: 8080, Protocol: "http", URL: "http://api:8080"},
		"rpc":   {Host: "rpc", Port: 9090, Protocol: "grpc", URL: "https://rpc:9090", TLS: true},
		"cache": {Host: "cache", Port: 6379, Protocol: "tcp"},
	}
	if !reflect.DeepEqual(all, want) {
		t.Fatalf("components %#v", all)
	}
	if got := all["rpc"].Address(); got != "rpc:9090" {
		t.Fatalf("address %q", got)
	}
}

func TestParseComponentsEmpty(t *testing.T) {
	for _, text := range []string{"", "  "} {
		all, err := ParseComponents(text)
		if err != nil || len(all) != 0 || all == nil {
			t.Fatalf("%q: %v %v", text, all, err)
		}
	}
	t.Setenv("OPNGW_COMPONENTS", "")
	if all, err := Components(); err != nil || len(all) != 0 {
		t.Fatalf("unset: %v %v", all, err)
	}
}

func TestParseComponentsRefusesNewerVersionAndMalformedJSON(t *testing.T) {
	for _, text := range []string{`{"version": 2, "components": {}}`, `{not json`} {
		_, err := ParseComponents(text)
		if !errors.Is(err, ErrConfiguration) || !strings.Contains(err.Error(), "OPNGW_COMPONENTS") {
			t.Fatalf("%q: %v", text, err)
		}
	}
}

func TestLookupComponent(t *testing.T) {
	t.Setenv("OPNGW_COMPONENTS", componentsExample)
	c, err := LookupComponent("api")
	if err != nil || c.Address() != "api:8080" || c.URL != "http://api:8080" {
		t.Fatalf("api: %#v %v", c, err)
	}
	_, err = LookupComponent("nope")
	var e *Error
	if !errors.Is(err, ErrConfiguration) || !errors.As(err, &e) || e.Code != "component_not_found" ||
		!strings.Contains(err.Error(), "OPNGW_COMPONENTS") {
		t.Fatalf("unknown: %v", err)
	}
}
