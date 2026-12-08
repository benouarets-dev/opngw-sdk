package opngw

import (
	"bytes"
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"math/big"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// Caller tokens between the components of an application (opngw ADR-0162, addendum 2026-12-08):
// a component signs a short-lived token for one target with the key of its identity, and the
// target verifies it against the installation root and its OPNGW_CALLERS.

const (
	// CallerAuthorizationScheme is the Authorization scheme of a caller token on HTTP:
	// "Authorization: Opngw-Identity <token>".
	CallerAuthorizationScheme = "Opngw-Identity"
	// CallerMetadataKey is the gRPC metadata key of a caller token.
	CallerMetadataKey = "opngw-identity"

	identityDirVariable  = "OPNGW_IDENTITY_DIR"
	defaultIdentityDir   = "/etc/opngw-identity"
	callersVariable      = "OPNGW_CALLERS"
	componentIDPrefix    = "spiffe://opngw/component/"
	workloadCAName       = "opngw workload CA"
	callerTokenLifetime  = 300
	callerSkew           = 60
	callerReplayCapacity = 100000
)

// Caller is a component that called with a verified token, named by its SPIFFE ID.
type Caller struct {
	// ID is spiffe://opngw/component/<application>/<environment>/<component>.
	ID string
	// Application is the application's id.
	Application string
	// Environment is the environment's name.
	Environment string
	// Component is the component's name.
	Component string
}

// CallerIdentityOptions configure a [CallerIdentity]; the zero value reads the environment.
type CallerIdentityOptions struct {
	// Dir holds tls.crt, tls.key and ca.pem; default OPNGW_IDENTITY_DIR, else
	// /etc/opngw-identity.
	Dir string
	// Now is the clock; default time.Now.
	Now func() time.Time
	// LookupEnv reads OPNGW_CALLERS, OPNGW_APPLICATION, OPNGW_ENVIRONMENT (and
	// OPNGW_IDENTITY_DIR); default os.LookupEnv.
	LookupEnv func(string) (string, bool)
}

// CallerIdentity signs and verifies caller tokens with the component's identity. It re-reads
// the identity's files when they change, and remembers the tokens it accepted until they
// expire, so a token is accepted once. Safe for concurrent use.
type CallerIdentity struct {
	dir       string
	now       func() time.Time
	lookupEnv func(string) (string, bool)

	mu     sync.Mutex
	stamp  [3]fileStamp
	loaded *loadedIdentity
	seen   map[string]int64
}

type fileStamp struct {
	mod  time.Time
	size int64
	ok   bool
}

type loadedIdentity struct {
	leaf   *x509.Certificate
	chain  [][]byte
	key    *ecdsa.PrivateKey
	keyErr error
	roots  []*x509.Certificate
	caller Caller
}

// NewCallerIdentity returns a CallerIdentity with these options.
func NewCallerIdentity(opts CallerIdentityOptions) *CallerIdentity {
	c := &CallerIdentity{dir: opts.Dir, now: opts.Now, lookupEnv: opts.LookupEnv, seen: map[string]int64{}}
	if c.lookupEnv == nil {
		c.lookupEnv = os.LookupEnv
	}
	if c.now == nil {
		c.now = time.Now
	}
	if c.dir == "" {
		if d, ok := c.lookupEnv(identityDirVariable); ok && d != "" {
			c.dir = d
		} else {
			c.dir = defaultIdentityDir
		}
	}
	return c
}

var (
	defaultCallerIdentityOnce sync.Once
	defaultCallerIdentity     *CallerIdentity
)

func callerIdentity() *CallerIdentity {
	defaultCallerIdentityOnce.Do(func() { defaultCallerIdentity = NewCallerIdentity(CallerIdentityOptions{}) })
	return defaultCallerIdentity
}

// CallerToken signs a token for audience, a sibling component's name or a full SPIFFE ID, with
// the identity in OPNGW_IDENTITY_DIR. Send it as [CallerAuthorization] or under
// [CallerMetadataKey].
func CallerToken(audience string) (string, error) { return callerIdentity().Token(audience) }

// VerifyCaller verifies a caller token for this component and returns the caller; a refused
// token is an [Error] of the category [ErrRejected] with the code unauthorized.
func VerifyCaller(token string) (Caller, error) { return callerIdentity().Verify(token) }

// CallerAuthorization is the Authorization header value for a caller token.
func CallerAuthorization(token string) string { return CallerAuthorizationScheme + " " + token }

// ParseCallerAuthorization returns the token of an "Opngw-Identity <token>" Authorization
// header value (the scheme in any case); false for any other value.
func ParseCallerAuthorization(value string) (string, bool) {
	scheme, rest, ok := strings.Cut(strings.TrimSpace(value), " ")
	if !ok || !strings.EqualFold(scheme, CallerAuthorizationScheme) {
		return "", false
	}
	token := strings.TrimLeft(rest, " \t")
	if token == "" || strings.ContainsAny(token, " \t") {
		return "", false
	}
	return token, true
}

// ParseCallers parses OPNGW_CALLERS: {"version": 1, "callers": ["spiffe://…/", …]}. A pattern
// ending in / matches every ID it prefixes, any other pattern one ID. Empty text is nil (no
// callers); malformed JSON and a version newer than 1 are an [Error] of the category
// [ErrConfiguration] with the code invalid.
func ParseCallers(text string) ([]string, error) {
	if strings.TrimSpace(text) == "" {
		return nil, nil
	}
	var doc struct {
		Version *json.Number    `json:"version"`
		Callers json.RawMessage `json:"callers"`
	}
	dec := json.NewDecoder(strings.NewReader(text))
	dec.UseNumber()
	if err := dec.Decode(&doc); err != nil || dec.More() {
		return nil, callersError("not a valid JSON object")
	}
	if doc.Version != nil {
		v, err := doc.Version.Int64()
		if err != nil {
			return nil, callersError("version must be an integer")
		}
		if v > 1 {
			return nil, callersError("version %d is newer than this SDK understands (1)", v)
		}
	}
	out := []string{}
	if len(doc.Callers) == 0 || string(doc.Callers) == "null" {
		return out, nil
	}
	if err := json.Unmarshal(doc.Callers, &out); err != nil {
		return nil, callersError("callers must be an array of strings")
	}
	return out, nil
}

func callersError(format string, args ...any) *Error {
	return newError("", "invalid", callersVariable+": "+fmt.Sprintf(format, args...), ErrConfiguration)
}

func unavailable(format string, args ...any) *Error {
	return newError("", "identity_unavailable", "identity: "+fmt.Sprintf(format, args...), ErrConfiguration)
}

func refused(reason string) *Error {
	return newError("", "unauthorized", "caller token: "+reason, ErrRejected)
}

// parseComponentID splits spiffe://opngw/component/<application>/<environment>/<component>.
func parseComponentID(id string) (Caller, bool) {
	rest, ok := strings.CutPrefix(id, componentIDPrefix)
	if !ok {
		return Caller{}, false
	}
	parts := strings.Split(rest, "/")
	if len(parts) != 3 || parts[0] == "" || parts[1] == "" || parts[2] == "" {
		return Caller{}, false
	}
	return Caller{ID: id, Application: parts[0], Environment: parts[1], Component: parts[2]}, true
}

// ID returns this component's own SPIFFE ID, from tls.crt.
func (c *CallerIdentity) ID() (string, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	id, err := c.load()
	if err != nil {
		return "", err
	}
	return id.caller.ID, nil
}

// Token signs a token for audience, a sibling component's name (in OPNGW_APPLICATION and
// OPNGW_ENVIRONMENT, else this component's own) or a full SPIFFE ID. It is valid for 300
// seconds.
func (c *CallerIdentity) Token(audience string) (string, error) {
	c.mu.Lock()
	id, err := c.load()
	c.mu.Unlock()
	if err != nil {
		return "", err
	}
	if id.keyErr != nil {
		return "", id.keyErr
	}
	now := c.now()
	if now.After(id.leaf.NotAfter) {
		return "", unavailable("the certificate in %s expired at %s", filepath.Join(c.dir, "tls.crt"), id.leaf.NotAfter.UTC().Format(time.RFC3339))
	}
	target, err := c.audience(audience, id.caller)
	if err != nil {
		return "", err
	}
	jti := make([]byte, 16)
	if _, err := rand.Read(jti); err != nil {
		return "", unavailable("no random bytes: %v", err)
	}
	iat := now.Unix()
	claims := map[string]any{
		"iss": id.caller.ID, "sub": id.caller.ID, "aud": target,
		"iat": iat, "exp": iat + callerTokenLifetime,
		"jti": base64.RawURLEncoding.EncodeToString(jti),
	}
	return signCallerToken(id.key, id.chain, claims)
}

func (c *CallerIdentity) audience(audience string, own Caller) (string, error) {
	if strings.HasPrefix(audience, "spiffe://") {
		if _, ok := parseComponentID(audience); !ok {
			return "", newError("", "invalid", "caller token: audience "+audience+" is not a component's SPIFFE ID", ErrConfiguration)
		}
		return audience, nil
	}
	if audience == "" || strings.Contains(audience, "/") {
		return "", newError("", "invalid", "caller token: audience must be a component name or a SPIFFE ID", ErrConfiguration)
	}
	app, env := own.Application, own.Environment
	if v, ok := c.lookupEnv("OPNGW_APPLICATION"); ok && v != "" {
		app = v
	}
	if v, ok := c.lookupEnv("OPNGW_ENVIRONMENT"); ok && v != "" {
		env = v
	}
	return componentIDPrefix + app + "/" + env + "/" + audience, nil
}

// signCallerToken signs claims as a compact JWS (ES256, x5c = chain).
func signCallerToken(key *ecdsa.PrivateKey, chain [][]byte, claims map[string]any) (string, error) {
	x5c := make([]string, len(chain))
	for i, der := range chain {
		x5c[i] = base64.StdEncoding.EncodeToString(der)
	}
	header, err := json.Marshal(struct {
		Alg string   `json:"alg"`
		Typ string   `json:"typ"`
		X5c []string `json:"x5c"`
	}{"ES256", "JWT", x5c})
	if err != nil {
		return "", err
	}
	payload, err := json.Marshal(claims)
	if err != nil {
		return "", err
	}
	input := base64.RawURLEncoding.EncodeToString(header) + "." + base64.RawURLEncoding.EncodeToString(payload)
	digest := sha256.Sum256([]byte(input))
	r, s, err := ecdsa.Sign(rand.Reader, key, digest[:])
	if err != nil {
		return "", unavailable("signing failed: %v", err)
	}
	sig := make([]byte, 64)
	r.FillBytes(sig[:32])
	s.FillBytes(sig[32:])
	return input + "." + base64.RawURLEncoding.EncodeToString(sig), nil
}

// Verify verifies a caller token for this component: the chain to the installation root
// through the workload CA, the signature, sub = iss = the certificate's SPIFFE ID, aud = this
// component's ID, the lifetime (±60 s), a jti not seen before and OPNGW_CALLERS. A refused
// token is an [Error] of the category [ErrRejected] with the code unauthorized.
func (c *CallerIdentity) Verify(token string) (Caller, error) {
	parts := strings.Split(token, ".")
	if len(parts) != 3 {
		return Caller{}, refused("not a compact JWS")
	}
	var header struct {
		Alg string          `json:"alg"`
		X5c json.RawMessage `json:"x5c"`
	}
	if err := decodeCallerSegment(parts[0], &header); err != nil {
		return Caller{}, refused("malformed header")
	}
	if header.Alg != "ES256" {
		return Caller{}, refused("alg must be ES256")
	}
	var x5c []string
	if err := json.Unmarshal(header.X5c, &x5c); err != nil || len(x5c) != 2 {
		return Caller{}, refused("x5c must hold the certificate and the workload CA")
	}
	certs := make([]*x509.Certificate, 2)
	for i, b := range x5c {
		der, err := base64.StdEncoding.DecodeString(b)
		if err != nil {
			return Caller{}, refused("x5c is not base64")
		}
		if certs[i], err = x509.ParseCertificate(der); err != nil {
			return Caller{}, refused("x5c holds no valid certificate")
		}
	}
	leaf, inter := certs[0], certs[1]

	c.mu.Lock()
	defer c.mu.Unlock()
	id, err := c.load()
	if err != nil {
		return Caller{}, err
	}
	now := c.now()

	if inter.Subject.CommonName != workloadCAName || !inter.BasicConstraintsValid || !inter.IsCA {
		return Caller{}, refused("the intermediate is not the workload CA")
	}
	trusted := false
	for _, root := range id.roots {
		if bytes.Equal(inter.RawIssuer, root.RawSubject) && checkCertSignature(inter, root) == nil {
			trusted = true
			break
		}
	}
	if !trusted {
		return Caller{}, refused("the chain does not lead to the installation root")
	}
	if !bytes.Equal(leaf.RawIssuer, inter.RawSubject) || checkCertSignature(leaf, inter) != nil {
		return Caller{}, refused("the certificate is not signed by the workload CA")
	}
	skew := callerSkew * time.Second
	for _, cert := range certs {
		if now.Add(skew).Before(cert.NotBefore) || now.Add(-skew).After(cert.NotAfter) {
			return Caller{}, refused("a certificate is not valid now")
		}
	}
	pub, ok := leaf.PublicKey.(*ecdsa.PublicKey)
	if !ok || pub.Curve != elliptic.P256() {
		return Caller{}, refused("the certificate's key is not P-256")
	}
	sig, err := base64.RawURLEncoding.DecodeString(parts[2])
	if err != nil || len(sig) != 64 {
		return Caller{}, refused("malformed signature")
	}
	digest := sha256.Sum256([]byte(parts[0] + "." + parts[1]))
	if !ecdsa.Verify(pub, digest[:], new(big.Int).SetBytes(sig[:32]), new(big.Int).SetBytes(sig[32:])) {
		return Caller{}, refused("invalid signature")
	}
	caller, ok := certComponentID(leaf)
	if !ok {
		return Caller{}, refused("the certificate names no component")
	}
	var claims map[string]json.RawMessage
	if err := decodeCallerSegment(parts[1], &claims); err != nil {
		return Caller{}, refused("malformed claims")
	}
	if claimString(claims, "sub") != caller.ID || claimString(claims, "iss") != caller.ID {
		return Caller{}, refused("sub and iss must be the certificate's SPIFFE ID")
	}
	if claimString(claims, "aud") != id.caller.ID {
		return Caller{}, refused("the token is for another component")
	}
	iat, okIat := claimInt(claims, "iat")
	exp, okExp := claimInt(claims, "exp")
	if !okIat || !okExp {
		return Caller{}, refused("iat and exp must be integers")
	}
	t := now.Unix()
	switch {
	case exp < iat || exp-iat > callerTokenLifetime:
		return Caller{}, refused("the token lives longer than 300 seconds")
	case iat > t+callerSkew:
		return Caller{}, refused("the token is issued in the future")
	case exp < t-callerSkew:
		return Caller{}, refused("the token expired")
	}
	jti := claimString(claims, "jti")
	if jti == "" {
		return Caller{}, refused("no jti")
	}
	text, _ := c.lookupEnv(callersVariable)
	patterns, err := ParseCallers(text)
	if err != nil {
		return Caller{}, err
	}
	if patterns == nil {
		return Caller{}, refused(callersVariable + " is not set")
	}
	if !callerAllowed(patterns, caller.ID) {
		return Caller{}, refused(caller.ID + " is not among the callers")
	}
	if forget, ok := c.seen[jti]; ok && forget >= t {
		return Caller{}, refused("the token was used before")
	}
	if len(c.seen) >= callerReplayCapacity {
		for k, forget := range c.seen {
			if forget < t {
				delete(c.seen, k)
			}
		}
		if len(c.seen) >= callerReplayCapacity {
			return Caller{}, refused("too many tokens to remember")
		}
	}
	c.seen[jti] = exp + callerSkew
	return caller, nil
}

func callerAllowed(patterns []string, id string) bool {
	for _, p := range patterns {
		if p == id || (strings.HasSuffix(p, "/") && strings.HasPrefix(id, p)) {
			return true
		}
	}
	return false
}

func decodeCallerSegment(seg string, v any) error {
	raw, err := base64.RawURLEncoding.DecodeString(seg)
	if err != nil {
		return err
	}
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	return dec.Decode(v)
}

func claimString(claims map[string]json.RawMessage, name string) string {
	var s string
	if raw, ok := claims[name]; !ok || json.Unmarshal(raw, &s) != nil {
		return ""
	}
	return s
}

func claimInt(claims map[string]json.RawMessage, name string) (int64, bool) {
	raw, ok := claims[name]
	if !ok || len(raw) == 0 || (raw[0] != '-' && (raw[0] < '0' || raw[0] > '9')) {
		return 0, false
	}
	var n json.Number
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	if dec.Decode(&n) != nil {
		return 0, false
	}
	v, err := n.Int64()
	return v, err == nil
}

func certComponentID(cert *x509.Certificate) (Caller, bool) {
	var found []Caller
	for _, u := range cert.URIs {
		if c, ok := parseComponentID(u.String()); ok {
			found = append(found, c)
		} else if strings.HasPrefix(u.String(), componentIDPrefix) {
			return Caller{}, false
		}
	}
	if len(found) != 1 {
		return Caller{}, false
	}
	return found[0], true
}

// checkCertSignature verifies cert's ECDSA signature (SHA-256 or SHA-384) with parent's key.
func checkCertSignature(cert, parent *x509.Certificate) error {
	pub, ok := parent.PublicKey.(*ecdsa.PublicKey)
	if !ok {
		return errors.New("issuer key is not ECDSA")
	}
	var h crypto.Hash
	switch cert.SignatureAlgorithm {
	case x509.ECDSAWithSHA256:
		h = crypto.SHA256
	case x509.ECDSAWithSHA384:
		h = crypto.SHA384
	default:
		return errors.New("unsupported signature algorithm")
	}
	d := h.New()
	d.Write(cert.RawTBSCertificate)
	if !ecdsa.VerifyASN1(pub, d.Sum(nil), cert.Signature) {
		return errors.New("bad signature")
	}
	return nil
}

func stampOf(path string) fileStamp {
	info, err := os.Stat(path)
	if err != nil {
		return fileStamp{}
	}
	return fileStamp{mod: info.ModTime(), size: info.Size(), ok: true}
}

// load returns the identity, re-reading the files when one of them changed. c.mu is held.
func (c *CallerIdentity) load() (*loadedIdentity, error) {
	names := [3]string{"tls.crt", "tls.key", "ca.pem"}
	var stamp [3]fileStamp
	for i, n := range names {
		stamp[i] = stampOf(filepath.Join(c.dir, n))
	}
	if c.loaded != nil && stamp == c.stamp {
		return c.loaded, nil
	}
	id, err := c.read()
	if err != nil {
		c.loaded = nil
		return nil, err
	}
	c.loaded, c.stamp = id, stamp
	return id, nil
}

func (c *CallerIdentity) read() (*loadedIdentity, error) {
	crtPath := filepath.Join(c.dir, "tls.crt")
	crt, err := os.ReadFile(crtPath)
	if err != nil {
		return nil, unavailable("cannot read %s (OPNGW_IDENTITY_DIR): %v", crtPath, err)
	}
	chain := pemBlocks(crt, "CERTIFICATE")
	if len(chain) < 2 {
		return nil, unavailable("%s must hold the certificate and the workload CA", crtPath)
	}
	chain = chain[:2]
	leaf, err := x509.ParseCertificate(chain[0])
	if err != nil {
		return nil, unavailable("%s: %v", crtPath, err)
	}
	own, ok := certComponentID(leaf)
	if !ok {
		return nil, unavailable("%s names no component (spiffe://opngw/component/…)", crtPath)
	}
	caPath := filepath.Join(c.dir, "ca.pem")
	caText, err := os.ReadFile(caPath)
	if err != nil {
		return nil, unavailable("cannot read %s: %v", caPath, err)
	}
	var roots []*x509.Certificate
	for _, der := range pemBlocks(caText, "CERTIFICATE") {
		if root, err := x509.ParseCertificate(der); err == nil {
			roots = append(roots, root)
		}
	}
	if len(roots) == 0 {
		return nil, unavailable("%s holds no certificate", caPath)
	}
	id := &loadedIdentity{leaf: leaf, chain: chain, roots: roots, caller: own}
	// The key is needed only to sign; a receiver may verify without it.
	keyPath := filepath.Join(c.dir, "tls.key")
	if keyText, err := os.ReadFile(keyPath); err != nil {
		id.keyErr = unavailable("cannot read %s: %v", keyPath, err)
	} else if blocks := pemBlocks(keyText, "PRIVATE KEY"); len(blocks) == 0 {
		id.keyErr = unavailable("%s holds no PKCS#8 private key", keyPath)
	} else if k, err := x509.ParsePKCS8PrivateKey(blocks[0]); err != nil {
		id.keyErr = unavailable("%s: %v", keyPath, err)
	} else if ek, ok := k.(*ecdsa.PrivateKey); !ok || ek.Curve != elliptic.P256() {
		id.keyErr = unavailable("%s is not a P-256 key", keyPath)
	} else {
		id.key = ek
	}
	return id, nil
}

func pemBlocks(data []byte, kind string) [][]byte {
	var out [][]byte
	for {
		var b *pem.Block
		b, data = pem.Decode(data)
		if b == nil {
			return out
		}
		if b.Type == kind {
			out = append(out, b.Bytes)
		}
	}
}
