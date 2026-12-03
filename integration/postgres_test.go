package integration

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"strconv"
	"testing"
	"time"

	_ "github.com/jackc/pgx/v5/stdlib"

	opngw "github.com/benouarets-dev/opngw-sdk"
)

// devServer returns the PostgreSQL server of OPNGW_SDK_TEST_PG_URL (scripts/check.sh fills it
// from ~/.config/opngw-dev-pg-url), or skips the test.
func devServer(t *testing.T) opngw.ConnInfo {
	t.Helper()
	raw := os.Getenv("OPNGW_SDK_TEST_PG_URL")
	if raw == "" {
		t.Skip("OPNGW_SDK_TEST_PG_URL is not set")
	}
	info, err := opngw.ParseConnectionString(raw)
	if err != nil {
		t.Fatal(err)
	}
	return info
}

func check(t *testing.T, ctx context.Context, p *opngw.Postgres, want opngw.ConnInfo) {
	t.Helper()
	db, err := p.Open(ctx, "pgx", opngw.RoleApp)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	var user, database string
	var answer int64
	if err := db.QueryRowContext(ctx, "select current_user, current_database(), $1::bigint", int64(9007199254740993)).Scan(&user, &database, &answer); err != nil {
		t.Fatal(err)
	}
	if user != want.User || database != want.Database || answer != 9007199254740993 {
		t.Fatalf("connected as %s to %s (%d), want %s to %s", user, database, answer, want.User, want.Database)
	}
}

// The way a runner describes an application's own instance: OPNGW_BINDINGS plus the password
// variable, no call to the proxy.
func TestPostgresFromTheEnvironment(t *testing.T) {
	server := devServer(t)
	entry, _ := json.Marshal(map[string]any{"db": map[string]any{
		"kind": "postgres", "host": server.Host, "port": server.Port, "database": server.Database, "user": server.User,
	}})
	env, err := opngw.New(opngw.Options{LookupEnv: func(k string) (string, bool) {
		switch k {
		case "OPNGW_BINDINGS":
			return string(entry), true
		case opngw.PasswordVariable("db"):
			return server.Password, true
		}
		return "", false
	}})
	if err != nil {
		t.Fatal(err)
	}
	p, err := env.Postgres("db")
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	check(t, ctx, p, server)
}

// The way a binding to a standalone database works: the proxy answers GET /v1/postgres/{name}.
func TestPostgresThroughTheProxyAnswer(t *testing.T) {
	server := devServer(t)
	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/v1/postgres/db" || r.URL.Query().Get("role") != "app" {
			w.WriteHeader(404)
			return
		}
		w.Header().Set("content-type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"connection_string": server.ConnectionString,
			"host":              server.Host, "port": server.Port, "database": server.Database,
			"user": server.User, "password": server.Password,
		})
	}))
	defer proxy.Close()
	env, err := opngw.New(opngw.Options{URL: proxy.URL, Bindings: map[string]opngw.BindingConfig{"db": {Kind: opngw.KindPostgres}}})
	if err != nil {
		t.Fatal(err)
	}
	p, err := env.Postgres("db")
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	info, err := p.Info(ctx, opngw.RoleApp)
	if err != nil {
		t.Fatal(err)
	}
	if info.Host != server.Host || strconv.Itoa(info.Port) != strconv.Itoa(server.Port) {
		t.Fatalf("info %+v", info)
	}
	check(t, ctx, p, server)
}
