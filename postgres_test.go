package opngw

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"net/url"
	"sync"
	"testing"
)

func postgresEnv(t *testing.T, vars map[string]string) (*fakeProxy, *Env) {
	t.Helper()
	f, srv := newFake(t)
	f.bind("db", "postgres")
	f.bind("files", "bucket")
	if vars == nil {
		vars = map[string]string{}
	}
	vars["OPNGW_BINDINGS_URL"] = srv.URL
	env, err := New(Options{LookupEnv: lookupFrom(vars)})
	if err != nil {
		t.Fatal(err)
	}
	return f, env
}

func proxyAnswer(role string) map[string]any {
	user, password := "shop_app", "app-pw"
	if role == "owner" {
		user, password = "shop_owner", "owner-pw"
	}
	return map[string]any{
		"connection_string": "postgres://" + user + ":" + password + "@db:5432/shop?sslmode=disable",
		"host":              "db", "port": 5432, "database": "shop", "user": user, "password": password,
	}
}

func TestPostgresFromTheEnvironmentWithoutACall(t *testing.T) {
	f, env := postgresEnv(t, map[string]string{
		"OPNGW_BINDINGS":                 `{"main-db": {"kind": "postgres", "host": "main-db", "port": 5432, "database": "shop", "user": "shop_app"}}`,
		"OPNGW_BINDING_MAIN_DB_PASSWORD": "p@ss/w#rd?%",
	})
	p, err := env.Postgres("main-db")
	if err != nil {
		t.Fatal(err)
	}
	info, err := p.Info(context.Background(), "")
	if err != nil {
		t.Fatal(err)
	}
	if info.Host != "main-db" || info.Port != 5432 || info.Database != "shop" || info.User != "shop_app" || info.Password != "p@ss/w#rd?%" {
		t.Fatalf("info %+v", info)
	}
	u, err := url.Parse(info.ConnectionString)
	if err != nil {
		t.Fatal(err)
	}
	if pw, _ := u.User.Password(); pw != "p@ss/w#rd?%" || u.Host != "main-db:5432" || u.Path != "/shop" || u.Query().Get("sslmode") != "disable" {
		t.Fatalf("connection string %s", info.ConnectionString)
	}
	if cs, _ := p.ConnectionString(context.Background()); cs != info.ConnectionString {
		t.Fatalf("connection string %s", cs)
	}
	if len(f.requests) != 0 {
		t.Fatalf("calls: %+v", f.requests)
	}
}

func TestPostgresAsksTheProxyPerRoleAndKeepsTheAnswer(t *testing.T) {
	var mu sync.Mutex
	calls := map[string]int{}
	f, env := postgresEnv(t, map[string]string{
		// No password variable: the application role comes from the proxy as well.
		"OPNGW_BINDINGS": `{"db": {"kind": "postgres", "host": "db", "port": 5432, "database": "shop", "user": "shop_app"}}`,
	})
	f.postgres = func(name, role string) (int, any) {
		mu.Lock()
		defer mu.Unlock()
		calls[role]++
		return 200, proxyAnswer(role)
	}
	p, err := env.Postgres("db")
	if err != nil {
		t.Fatal(err)
	}
	ctx := context.Background()
	app, err := p.Info(ctx, RoleApp)
	if err != nil {
		t.Fatal(err)
	}
	owner, err := p.Info(ctx, RoleOwner)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := p.Info(ctx, RoleOwner); err != nil {
		t.Fatal(err)
	}
	if app.User != "shop_app" || owner.User != "shop_owner" || owner.Password != "owner-pw" ||
		owner.ConnectionString != "postgres://shop_owner:owner-pw@db:5432/shop?sslmode=disable" {
		t.Fatalf("app %+v owner %+v", app, owner)
	}
	if calls["app"] != 1 || calls["owner"] != 1 {
		t.Fatalf("calls %v", calls)
	}
	if q := f.last().Query.Get("role"); q != "owner" || f.last().RawPath != "/v1/postgres/db" {
		t.Fatalf("last %+v", f.last())
	}
	if _, err := p.Info(ctx, "superuser"); !errors.Is(err, ErrInvalid) {
		t.Fatalf("role: %v", err)
	}
}

func TestPostgresRebuildsAConnectionStringThatDoesNotParseBack(t *testing.T) {
	f, env := postgresEnv(t, map[string]string{"OPNGW_BINDINGS": `{"db": {"kind": "postgres"}}`})
	f.postgres = func(name, role string) (int, any) {
		a := proxyAnswer(role)
		a["password"] = "a/b#c"
		a["connection_string"] = "postgres://shop_app:a/b#c@db:5432/shop?sslmode=disable"
		return 200, a
	}
	p, _ := env.Postgres("db")
	info, err := p.Info(context.Background(), RoleApp)
	if err != nil {
		t.Fatal(err)
	}
	parsed, err := ParseConnectionString(info.ConnectionString)
	if err != nil || parsed.Password != "a/b#c" || parsed.User != "shop_app" || parsed.Database != "shop" {
		t.Fatalf("connection string %s: %+v %v", info.ConnectionString, parsed, err)
	}
}

func TestPostgresErrorsAreNotKept(t *testing.T) {
	f, env := postgresEnv(t, map[string]string{"OPNGW_BINDINGS": `{"db": {"kind": "postgres"}, "gone": {"kind": "postgres"}, "files": {"kind": "postgres"}}`})
	status := 502
	f.postgres = func(name, role string) (int, any) {
		if status != 200 {
			return status, map[string]any{"error": map[string]any{"code": "unavailable", "message": "the database is not reachable"}}
		}
		return 200, proxyAnswer(role)
	}
	p, _ := env.Postgres("db")
	ctx := context.Background()
	if _, err := p.ConnectionString(ctx); !errors.Is(err, ErrUnavailable) {
		t.Fatalf("502: %v", err)
	}
	status = 200
	if cs, err := p.ConnectionString(ctx); err != nil || cs == "" {
		t.Fatalf("after 502: %q %v", cs, err)
	}

	gone, _ := env.Postgres("gone")
	if _, err := gone.ConnectionString(ctx); !errors.Is(err, ErrBindingNotFound) {
		t.Fatalf("gone: %v", err)
	}
	files, _ := env.Postgres("files")
	if _, err := files.ConnectionString(ctx); !errors.Is(err, ErrWrongKind) {
		t.Fatalf("files: %v", err)
	}
	if _, err := env.SQLite("db"); !errors.Is(err, ErrWrongKind) {
		t.Fatalf("db as SQLite: %v", err)
	}
}

func TestPostgresConnectionStringForLocalDevelopment(t *testing.T) {
	env, err := New(Options{LookupEnv: lookupFrom(map[string]string{
		"OPNGW_BINDINGS": `{"db": {"kind": "postgres", "connectionString": "postgresql://dev:secret@localhost:5433/app"}, "bad": {"kind": "postgres", "connectionString": "mysql://x"}}`,
	})})
	if err != nil {
		t.Fatal(err)
	}
	p, err := env.Postgres("db")
	if err != nil {
		t.Fatal(err)
	}
	for _, role := range []Role{RoleApp, RoleOwner} {
		info, err := p.Info(context.Background(), role)
		if err != nil || info.Host != "localhost" || info.Port != 5433 || info.User != "dev" || info.Password != "secret" || info.Database != "app" ||
			info.ConnectionString != "postgresql://dev:secret@localhost:5433/app" {
			t.Fatalf("%s: %+v %v", role, info, err)
		}
	}
	if _, err := env.Postgres("bad"); !errors.Is(err, ErrConfiguration) {
		t.Fatalf("bad: %v", err)
	}
}

// recordingDriver is a database/sql driver that records the connection strings it was given.
type recordingDriver struct {
	mu   sync.Mutex
	dsns []string
}

func (d *recordingDriver) Open(dsn string) (driver.Conn, error) {
	d.mu.Lock()
	defer d.mu.Unlock()
	d.dsns = append(d.dsns, dsn)
	return nil, errors.New("recording only")
}

var recorder = &recordingDriver{}

func init() { sql.Register("opngw-recording", recorder) }

func TestPostgresOpen(t *testing.T) {
	f, env := postgresEnv(t, map[string]string{"OPNGW_BINDINGS": `{"db": {"kind": "postgres"}}`})
	f.postgres = func(name, role string) (int, any) { return 200, proxyAnswer(role) }
	p, _ := env.Postgres("db")
	db, err := p.Open(context.Background(), "opngw-recording", RoleOwner)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	_ = db.Ping()
	recorder.mu.Lock()
	defer recorder.mu.Unlock()
	if len(recorder.dsns) == 0 || recorder.dsns[0] != "postgres://shop_owner:owner-pw@db:5432/shop?sslmode=disable" {
		t.Fatalf("dsns %v", recorder.dsns)
	}
}
