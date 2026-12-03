package opngw

import (
	"context"
	"errors"
	"reflect"
	"strings"
	"testing"
)

func TestFromEnvReadsTheRunnersVariables(t *testing.T) {
	t.Setenv("OPNGW_BINDINGS_URL", "http://opngw-bindings")
	t.Setenv("OPNGW_BINDINGS", `{"cache": {"kind": "sqlite"}, "files": {"kind": "bucket"},
		"db": {"kind": "postgres", "host": "db", "port": 5432, "database": "shop", "user": "shop_app"}}`)
	env, err := FromEnv()
	if err != nil {
		t.Fatal(err)
	}
	if got := env.Names(); !reflect.DeepEqual(got, []string{"cache", "db", "files"}) {
		t.Fatalf("names %v", got)
	}
	if k, ok := env.Kind("db"); !ok || k != KindPostgres {
		t.Fatalf("kind %v %v", k, ok)
	}
	db, err := env.SQLite("cache")
	if err != nil {
		t.Fatal(err)
	}
	again, _ := env.SQLite("cache")
	if db != again || db.Name() != "cache" {
		t.Fatal("bindings are not cached")
	}
}

func TestMissingAndWrongBindings(t *testing.T) {
	env, err := New(Options{LookupEnv: lookupFrom(map[string]string{
		"OPNGW_BINDINGS_URL": "http://opngw-bindings",
		"OPNGW_BINDINGS":     `{"files": {"kind": "bucket"}, "cache": {"kind": "sqlite"}}`,
	})})
	if err != nil {
		t.Fatal(err)
	}
	_, err = env.SQLite("nope")
	if !errors.Is(err, ErrBindingNotFound) || !strings.Contains(err.Error(), "cache, files") {
		t.Fatalf("missing: %v", err)
	}
	var e *Error
	if !errors.As(err, &e) || e.Code != "binding_not_found" || e.Binding != "nope" {
		t.Fatalf("missing: %#v", e)
	}
	if _, err := env.SQLite("files"); !errors.Is(err, ErrWrongKind) {
		t.Fatalf("wrong kind: %v", err)
	}

	empty, err := New(Options{LookupEnv: lookupFrom(nil)})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := empty.SQLite("cache"); !errors.Is(err, ErrBindingNotFound) || !strings.Contains(err.Error(), "OPNGW_BINDINGS is not set") {
		t.Fatalf("empty: %v", err)
	}
}

func TestInvalidConfiguration(t *testing.T) {
	for _, text := range []string{"not json", "[]", `{"cache": {}}`, `{"cache": "sqlite"}`, "null"} {
		_, err := New(Options{LookupEnv: lookupFrom(map[string]string{"OPNGW_BINDINGS": text})})
		if !errors.Is(err, ErrConfiguration) {
			t.Fatalf("%s: %v", text, err)
		}
	}
	// Without an endpoint a binding exists but cannot be called.
	env, err := New(Options{LookupEnv: lookupFrom(map[string]string{"OPNGW_BINDINGS": `{"cache": {"kind": "sqlite"}}`})})
	if err != nil {
		t.Fatal(err)
	}
	db, err := env.SQLite("cache")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.Prepare("select 1").All(context.Background()); !errors.Is(err, ErrConfiguration) {
		t.Fatalf("no URL: %v", err)
	}
	// Local targets of the TypeScript SDK are refused.
	env, _ = New(Options{Bindings: map[string]BindingConfig{"local": {Kind: KindSQLite, File: "dev.db"}}})
	if _, err := env.SQLite("local"); !errors.Is(err, ErrConfiguration) {
		t.Fatalf("file: %v", err)
	}
}

func TestOptionsOverrideTheEnvironment(t *testing.T) {
	env, err := New(Options{
		URL:       "http://elsewhere",
		Bindings:  map[string]BindingConfig{"cache": {Kind: KindBucket}},
		LookupEnv: lookupFrom(map[string]string{"OPNGW_BINDINGS_URL": "http://opngw-bindings", "OPNGW_BINDINGS": `{"cache": {"kind": "sqlite"}}`}),
	})
	if err != nil {
		t.Fatal(err)
	}
	if k, _ := env.Kind("cache"); k != KindBucket {
		t.Fatalf("kind %v", k)
	}
	if env.url != "http://elsewhere" {
		t.Fatalf("url %s", env.url)
	}
}

func TestDiscover(t *testing.T) {
	f, srv := newFake(t)
	f.bind("cache", "sqlite")
	f.bind("files", "bucket")
	env, err := New(Options{URL: srv.URL + "/", Bindings: map[string]BindingConfig{"files": {Kind: KindBucket, URL: "http://other"}}, LookupEnv: lookupFrom(nil)})
	if err != nil {
		t.Fatal(err)
	}
	if err := env.Discover(context.Background()); err != nil {
		t.Fatal(err)
	}
	if got := env.Names(); !reflect.DeepEqual(got, []string{"cache", "files"}) {
		t.Fatalf("names %v", got)
	}
	if f.last().RawPath != "/v1/bindings" {
		t.Fatalf("path %s", f.last().RawPath)
	}
	env.mu.Lock()
	kept := env.configs["files"].URL
	env.mu.Unlock()
	if kept != "http://other" {
		t.Fatal("discovery replaced an explicit configuration")
	}

	noURL, _ := New(Options{LookupEnv: lookupFrom(nil)})
	if err := noURL.Discover(context.Background()); !errors.Is(err, ErrConfiguration) {
		t.Fatalf("no URL: %v", err)
	}
}

func TestPasswordVariable(t *testing.T) {
	if got := PasswordVariable("main-db"); got != "OPNGW_BINDING_MAIN_DB_PASSWORD" {
		t.Fatal(got)
	}
}
