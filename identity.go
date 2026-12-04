package opngw

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync"
	"time"
)

// IdentityHeader is the signed identity header (opngw ADR-0011): on routes that are not public
// the gateway replaces the caller's credential with a compact JWS (alg EdDSA, typ
// opngw-identity+jwt) that names the caller, is meant for one target pool (aud) and is valid for
// 60 seconds. Every gateway publishes its public keys at /.well-known/opngw/jwks.json.
const IdentityHeader = "X-Opngw-Identity"

// IdentityLeeway is the default clock skew tolerated for exp, nbf and iat.
const IdentityLeeway = 5 * time.Second

const (
	identityIssuer = "opngw"
	identityType   = "opngw-identity+jwt"
)

// Identity is the caller as the gateway authenticated it.
type Identity struct {
	// Subject is key:<id> for API keys, the subject in the directory otherwise.
	Subject string
	// AuthMethod is api_key, oauth or zero_trust.
	AuthMethod   string
	Tenant       string
	Issuer       string
	Organization string
	KeyID        string
	ClientID     string
	// Scopes are the granted scopes; on Zero Trust routes the person's groups.
	Scopes []string
	// Permissions; on Zero Trust routes the person's roles.
	Permissions []string
	// TokenID is jti, for replay detection.
	TokenID   string
	RequestID string
}

// IdentityError is why a header was rejected; every reason is a 401 for the caller. Reason is
// missing, malformed, unknown_key, invalid or expired.
type IdentityError struct{ Reason string }

func (e *IdentityError) Error() string { return "opngw: identity header: " + e.Reason }

// JWK is a public key of the gateways' key set (Ed25519: kty OKP, crv Ed25519).
type JWK struct {
	Kty string `json:"kty"`
	Crv string `json:"crv,omitempty"`
	X   string `json:"x,omitempty"`
	Kid string `json:"kid,omitempty"`
	Alg string `json:"alg,omitempty"`
	Use string `json:"use,omitempty"`
}

// IdentityKeys hands out the gateways' keys; refresh asks for a fresh set (a token named an
// unknown key). [RemoteIdentityKeys] fetches and caches them; [StaticIdentityKeys] is a fixed set.
type IdentityKeys interface {
	IdentityKeys(ctx context.Context, refresh bool) ([]JWK, error)
}

// StaticIdentityKeys is a fixed key set.
type StaticIdentityKeys []JWK

// IdentityKeys returns the set.
func (k StaticIdentityKeys) IdentityKeys(context.Context, bool) ([]JWK, error) { return k, nil }

// VerifyIdentityOptions configure [VerifyIdentity].
type VerifyIdentityOptions struct {
	Keys IdentityKeys
	// Audience is the target pool's id (${OPNGW_IDENTITY_AUDIENCE} in opngw.yaml).
	Audience string
	// Now is the time to check against; default the current time.
	Now time.Time
	// Leeway is the clock skew tolerated for exp, nbf and iat; zero means IdentityLeeway.
	Leeway time.Duration
}

func identityFail(reason string) error { return &IdentityError{Reason: reason} }

func decodeSegment(part string) ([]byte, error) {
	b, err := base64.RawURLEncoding.Strict().DecodeString(part)
	if err != nil {
		return nil, identityFail("malformed")
	}
	return b, nil
}

func decodeObject(part string) (map[string]any, error) {
	b, err := decodeSegment(part)
	if err != nil {
		return nil, err
	}
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.UseNumber()
	var out map[string]any
	if dec.Decode(&out) != nil || out == nil {
		return nil, identityFail("malformed")
	}
	return out, nil
}

func claimText(c map[string]any, name string) string {
	s, _ := c[name].(string)
	return s
}

func claimStrings(c map[string]any, name string) []string {
	out := []string{}
	list, _ := c[name].([]any)
	for _, v := range list {
		if s, ok := v.(string); ok {
			out = append(out, s)
		}
	}
	return out
}

func claimSeconds(c map[string]any, name string) (int64, bool) {
	n, ok := c[name].(json.Number)
	if !ok {
		return 0, false
	}
	v, err := n.Int64()
	return v, err == nil
}

func findKey(keys []JWK, kid string) (ed25519.PublicKey, bool) {
	for _, k := range keys {
		if k.Kid != kid || k.Kty != "OKP" || k.Crv != "Ed25519" {
			continue
		}
		raw, err := base64.RawURLEncoding.DecodeString(strings.TrimRight(k.X, "="))
		if err == nil && len(raw) == ed25519.PublicKeySize {
			return ed25519.PublicKey(raw), true
		}
	}
	return nil, false
}

// VerifyIdentity verifies an X-Opngw-Identity value: EdDSA and the token type, the signature with
// the key named by kid (the key source fetches its set once more for an unknown kid), issuer
// opngw, the audience, and exp, nbf and iat with a small leeway. It fails with *IdentityError,
// or with the key source's error when it cannot load keys.
func VerifyIdentity(ctx context.Context, token string, opts VerifyIdentityOptions) (*Identity, error) {
	token = strings.TrimSpace(token)
	if token == "" {
		return nil, identityFail("missing")
	}
	parts := strings.Split(token, ".")
	if len(parts) != 3 {
		return nil, identityFail("malformed")
	}
	header, err := decodeObject(parts[0])
	if err != nil {
		return nil, err
	}
	kid, _ := header["kid"].(string)
	if header["alg"] != "EdDSA" || header["typ"] != identityType || kid == "" {
		return nil, identityFail("malformed")
	}
	claims, err := decodeObject(parts[1])
	if err != nil {
		return nil, err
	}
	signature, err := decodeSegment(parts[2])
	if err != nil {
		return nil, err
	}
	if opts.Keys == nil {
		return nil, errors.New("opngw: VerifyIdentity needs Keys")
	}
	keys, err := opts.Keys.IdentityKeys(ctx, false)
	if err != nil {
		return nil, err
	}
	key, ok := findKey(keys, kid)
	if !ok {
		if keys, err = opts.Keys.IdentityKeys(ctx, true); err != nil {
			return nil, err
		}
		if key, ok = findKey(keys, kid); !ok {
			return nil, identityFail("unknown_key")
		}
	}
	if !ed25519.Verify(key, []byte(parts[0]+"."+parts[1]), signature) {
		return nil, identityFail("invalid")
	}
	if claims["iss"] != identityIssuer || claimText(claims, "aud") == "" || claims["aud"] != opts.Audience {
		return nil, identityFail("invalid")
	}
	iat, okIat := claimSeconds(claims, "iat")
	exp, okExp := claimSeconds(claims, "exp")
	subject, method := claimText(claims, "sub"), claimText(claims, "auth_method")
	if !okIat || !okExp || subject == "" || method == "" {
		return nil, identityFail("malformed")
	}
	now := opts.Now
	if now.IsZero() {
		now = time.Now()
	}
	leeway := opts.Leeway
	if leeway == 0 {
		leeway = IdentityLeeway
	}
	t, skew := now.Unix(), int64(leeway/time.Second)
	nbf, hasNbf := claimSeconds(claims, "nbf")
	if t > exp+skew || iat > t+skew || (hasNbf && nbf > t+skew) {
		return nil, identityFail("expired")
	}
	return &Identity{
		Subject:      subject,
		AuthMethod:   method,
		Tenant:       claimText(claims, "tenant"),
		Issuer:       claimText(claims, "issuer"),
		Organization: claimText(claims, "organization"),
		KeyID:        claimText(claims, "key_id"),
		ClientID:     claimText(claims, "client_id"),
		Scopes:       claimStrings(claims, "scopes"),
		Permissions:  claimStrings(claims, "permissions"),
		TokenID:      claimText(claims, "jti"),
		RequestID:    claimText(claims, "request_id"),
	}, nil
}

// IdentityOf verifies the X-Opngw-Identity header of a request.
func IdentityOf(r *http.Request, opts VerifyIdentityOptions) (*Identity, error) {
	return VerifyIdentity(r.Context(), r.Header.Get(IdentityHeader), opts)
}

// RemoteIdentityKeys is the key set behind a URL (any gateway's
// https://<host>/.well-known/opngw/jwks.json), kept for TTL and fetched again for an unknown kid
// at most every RefreshGap, so made-up ids cannot flood the gateway. Concurrent callers share
// one fetch. Safe for concurrent use.
type RemoteIdentityKeys struct {
	URL string
	// Client fetches the set; default http.DefaultClient.
	Client *http.Client
	// TTL defaults to 5 minutes, RefreshGap to 30 seconds.
	TTL, RefreshGap time.Duration

	mu      sync.Mutex
	keys    []JWK
	at      time.Time
	loading chan struct{}
	err     error
}

// IdentityKeys returns the cached set, or fetches it.
func (k *RemoteIdentityKeys) IdentityKeys(ctx context.Context, refresh bool) ([]JWK, error) {
	ttl, gap := k.TTL, k.RefreshGap
	if ttl == 0 {
		ttl = 5 * time.Minute
	}
	if gap == 0 {
		gap = 30 * time.Second
	}
	k.mu.Lock()
	limit := ttl
	if refresh {
		limit = gap
	}
	if !k.at.IsZero() && time.Since(k.at) < limit {
		keys := k.keys
		k.mu.Unlock()
		return keys, nil
	}
	if k.loading == nil {
		done := make(chan struct{})
		k.loading = done
		go k.load(done)
	}
	done := k.loading
	k.mu.Unlock()
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case <-done:
	}
	k.mu.Lock()
	defer k.mu.Unlock()
	if k.err != nil {
		return nil, k.err
	}
	return k.keys, nil
}

func (k *RemoteIdentityKeys) load(done chan struct{}) {
	keys, err := k.fetch()
	k.mu.Lock()
	k.err = err
	if err == nil {
		k.keys, k.at = keys, time.Now()
	}
	k.loading = nil
	k.mu.Unlock()
	close(done)
}

func (k *RemoteIdentityKeys) fetch() ([]JWK, error) {
	client := k.Client
	if client == nil {
		client = http.DefaultClient
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, k.URL, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/json")
	res, err := client.Do(req)
	if err != nil {
		return nil, fmt.Errorf("opngw: JWKS %s: %w", k.URL, err)
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("opngw: JWKS %s: status %d", k.URL, res.StatusCode)
	}
	var set struct {
		Keys []JWK `json:"keys"`
	}
	if err := json.NewDecoder(io.LimitReader(res.Body, 1<<20)).Decode(&set); err != nil {
		return nil, fmt.Errorf("opngw: JWKS %s: %w", k.URL, err)
	}
	return set.Keys, nil
}
