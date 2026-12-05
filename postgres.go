package opngw

import (
	"context"
	"database/sql"
	"encoding/json"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
)

// Role is the PostgreSQL role a connection uses.
type Role string

// The roles of a PostgreSQL binding.
const (
	// RoleApp is the application role (row-level security applies); the default.
	RoleApp Role = "app"
	// RoleOwner owns the schema: for migrations.
	RoleOwner Role = "owner"
)

// ConnInfo is everything a native PostgreSQL driver needs.
type ConnInfo struct {
	// ConnectionString is a postgres:// URL (pgx, lib/pq and most drivers take it as is).
	ConnectionString string
	Host             string
	Port             int
	Database         string
	User             string
	Password         string
}

// Postgres is a PostgreSQL binding (kind postgres), like Hyperdrive: it hands a native driver
// the connection through the pooling bindings proxy. No driver is bundled; pass the connection
// string to the one you use, or Open a database/sql handle with a registered driver.
//
// The proxy pools by transaction (opngw ADR-0083): session state (SET without LOCAL, LISTEN,
// advisory locks across transactions, temporary tables) does not survive between transactions,
// and a client that prepares named statements keeps its server connection for the rest of its
// session. With pgx, add default_query_exec_mode=exec (or cache_describe) to the connection
// string to stay pooled.
type Postgres struct {
	name     string
	env      *Env
	config   BindingConfig
	password string

	mu    sync.Mutex
	cache map[Role]ConnInfo
}

// Postgres returns the PostgreSQL binding of that name. It fails with ErrBindingNotFound or
// ErrWrongKind.
func (e *Env) Postgres(name string) (*Postgres, error) {
	b, err := e.binding(name, KindPostgres, func(c BindingConfig) (any, error) {
		p := &Postgres{name: name, env: e, config: c, password: c.Password, cache: map[Role]ConnInfo{}}
		if p.password == "" {
			p.password, _ = e.lookup(PasswordVariable(name))
		}
		if c.ConnectionString != "" {
			info, err := ParseConnectionString(c.ConnectionString)
			if err != nil {
				return nil, &Error{Code: "invalid", Message: err.Error(), Binding: name, Size: -1, kind: ErrConfiguration}
			}
			p.cache[RoleApp] = info
			p.cache[RoleOwner] = info
		}
		return p, nil
	})
	if err != nil {
		return nil, err
	}
	return b.(*Postgres), nil
}

// Name returns the binding's name.
func (p *Postgres) Name() string { return p.name }

// ConnectionString returns the application role's connection string.
func (p *Postgres) ConnectionString(ctx context.Context) (string, error) {
	info, err := p.Info(ctx, RoleApp)
	return info.ConnectionString, err
}

// Info returns the connection values for a role ("" is RoleApp). For the application role they
// come from the environment without a call when OPNGW_BINDINGS describes the entry and
// OPNGW_BINDING_<NAME>_PASSWORD is set (always so for an application's own instance); otherwise,
// and for the owner role, from the proxy (GET /v1/postgres/{name}?role=). Answers are kept.
func (p *Postgres) Info(ctx context.Context, role Role) (ConnInfo, error) {
	if role == "" {
		role = RoleApp
	}
	if role != RoleApp && role != RoleOwner {
		return ConnInfo{}, invalid(p.name, "role is app or owner, not %q", role)
	}
	p.mu.Lock()
	info, ok := p.cache[role]
	p.mu.Unlock()
	if ok {
		return info, nil
	}
	c := p.config
	if role == RoleApp && c.Host != "" && c.Database != "" && c.User != "" && p.password != "" {
		info = newConnInfo(c.Host, c.Port, c.Database, c.User, p.password, "")
	} else {
		var err error
		if info, err = p.fetch(ctx, role); err != nil {
			return ConnInfo{}, err
		}
	}
	p.mu.Lock()
	p.cache[role] = info
	p.mu.Unlock()
	return info, nil
}

// Open returns a database/sql handle for the role ("" is RoleApp) with a driver registered
// under driverName, e.g. "pgx" (github.com/jackc/pgx/v5/stdlib) or "postgres" (lib/pq). Like
// sql.Open it does not connect yet.
func (p *Postgres) Open(ctx context.Context, driverName string, role Role) (*sql.DB, error) {
	info, err := p.Info(ctx, role)
	if err != nil {
		return nil, err
	}
	return sql.Open(driverName, info.ConnectionString)
}

func (p *Postgres) fetch(ctx context.Context, role Role) (ConnInfo, error) {
	r, err := p.env.rpc(p.name, p.config.URL)
	if err != nil {
		return ConnInfo{}, err
	}
	req := call{
		binding: p.name,
		method:  http.MethodGet,
		url:     r.base + "/v1/postgres/" + url.PathEscape(p.name) + "?role=" + string(role),
	}
	res, err := r.do(ctx, req)
	if err != nil {
		return ConnInfo{}, err
	}
	if res.StatusCode != http.StatusOK {
		return ConnInfo{}, responseError(res, req)
	}
	var body struct {
		ConnectionString string      `json:"connection_string"`
		Host             string      `json:"host"`
		Port             json.Number `json:"port"`
		Database         string      `json:"database"`
		User             string      `json:"user"`
		Password         string      `json:"password"`
	}
	if err := decodeJSON(res, p.name, &body); err != nil {
		return ConnInfo{}, err
	}
	if body.Host == "" || body.Database == "" || body.User == "" {
		// Only a connection string: take its parts.
		info, err := ParseConnectionString(body.ConnectionString)
		if err != nil {
			return ConnInfo{}, newError(p.name, "unavailable", "the proxy's answer has no usable connection values", ErrUnavailable)
		}
		return info, nil
	}
	port, _ := strconv.Atoi(body.Port.String())
	return newConnInfo(body.Host, port, body.Database, body.User, body.Password, body.ConnectionString), nil
}

// newConnInfo builds the connection values, keeping the proxy's connection string when it
// reads back to the same user and password (it may carry parameters of its own), and building
// a correctly escaped one otherwise.
func newConnInfo(host string, port int, database, user, password, given string) ConnInfo {
	if port == 0 {
		port = 5432
	}
	info := ConnInfo{Host: host, Port: port, Database: database, User: user, Password: password}
	if parsed, err := ParseConnectionString(given); err == nil && parsed.User == user &&
		parsed.Password == password && parsed.Host == host && parsed.Database == database {
		info.ConnectionString = given
		return info
	}
	u := url.URL{
		Scheme:   "postgres",
		User:     url.UserPassword(user, password),
		Host:     net.JoinHostPort(host, strconv.Itoa(port)),
		Path:     "/" + database,
		RawQuery: "sslmode=disable", // the environment's network is private; the proxy answers SSLRequest with N
	}
	info.ConnectionString = u.String()
	return info
}

// ParseConnectionString reads a postgres:// (or postgresql://) URL into its parts.
func ParseConnectionString(connectionString string) (ConnInfo, error) {
	u, err := url.Parse(connectionString)
	if err != nil || (u.Scheme != "postgres" && u.Scheme != "postgresql") || u.Host == "" {
		return ConnInfo{}, invalid("", "not a PostgreSQL connection string (postgres://user:password@host:port/database)")
	}
	info := ConnInfo{
		ConnectionString: connectionString,
		Host:             u.Hostname(),
		Port:             5432,
		Database:         strings.TrimPrefix(u.Path, "/"),
	}
	if p := u.Port(); p != "" {
		port, err := strconv.Atoi(p)
		if err != nil {
			return ConnInfo{}, invalid("", "the port of the connection string is not a number")
		}
		info.Port = port
	}
	if u.User != nil {
		info.User = u.User.Username()
		info.Password, _ = u.User.Password()
	}
	return info, nil
}

// ClaimsSetting is the setting that carries the claims for row-level security (opngw
// ADR-0129): auth.uid(), auth.role() and auth.jwt() read it.
const ClaimsSetting = "request.jwt.claims"

// IdentityClaims are the claims of an identity [VerifyIdentity] returned: sub, role
// "authenticated", auth_method, scopes, permissions, and iss, tenant, organization, key_id and
// client_id when the identity has them. Never build claims from the unverified header.
func IdentityClaims(identity Identity) map[string]any {
	claims := map[string]any{
		"sub":         identity.Subject,
		"role":        "authenticated",
		"auth_method": identity.AuthMethod,
		"scopes":      append([]string{}, identity.Scopes...),
		"permissions": append([]string{}, identity.Permissions...),
	}
	for name, value := range map[string]string{
		"iss":          identity.Issuer,
		"tenant":       identity.Tenant,
		"organization": identity.Organization,
		"key_id":       identity.KeyID,
		"client_id":    identity.ClientID,
	} {
		if value != "" {
			claims[name] = value
		}
	}
	return claims
}

// ClaimsStatement is SELECT set_config('request.jwt.claims', $1, true) with the claims as JSON
// text: run it first in a transaction, then its queries see the claims (local to the
// transaction, safe with the proxy's pool). Claims are any value that encodes to a JSON object
// (the map of [IdentityClaims], a struct); anything else fails with ErrInvalid.
//
//	tx, err := pool.Begin(ctx) // pgx
//	sql, args, err := opngw.ClaimsStatement(opngw.IdentityClaims(identity))
//	_, err = tx.Exec(ctx, sql, args...)
func ClaimsStatement(claims any) (string, []any, error) {
	data, err := json.Marshal(claims)
	if err != nil {
		return "", nil, invalid("", "claims: %v", err)
	}
	if len(data) == 0 || data[0] != '{' {
		return "", nil, invalid("", "claims are a JSON object")
	}
	return "SELECT set_config('" + ClaimsSetting + "', $1, true)", []any{string(data)}, nil
}
