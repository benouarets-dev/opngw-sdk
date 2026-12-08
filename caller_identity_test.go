package opngw

import (
	"crypto/ecdsa"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// callerVectors is testdata/identity/vectors.json, shared by every SDK.
type callerVectors struct {
	Now         int64        `json:"now"`
	Application string       `json:"application"`
	Environment string       `json:"environment"`
	Callers     string       `json:"callers"`
	Receiver    string       `json:"receiver"`
	Cases       []callerCase `json:"cases"`
}

type callerCase struct {
	Name    string  `json:"name"`
	Token   string  `json:"token"`
	Expect  string  `json:"expect"`
	Caller  string  `json:"caller,omitempty"`
	Callers *string `json:"callers,omitempty"`
	Unset   bool    `json:"unset_callers,omitempty"`
	Now     int64   `json:"now,omitempty"`
	Repeat  bool    `json:"repeat,omitempty"`
}

const callerVectorsPath = "testdata/identity/vectors.json"

func readCallerVectors(t *testing.T) callerVectors {
	t.Helper()
	data, err := os.ReadFile(callerVectorsPath)
	if err != nil {
		t.Fatal(err)
	}
	var v callerVectors
	if err := json.Unmarshal(data, &v); err != nil {
		t.Fatal(err)
	}
	return v
}

func envOf(vars map[string]string) func(string) (string, bool) {
	return func(name string) (string, bool) {
		v, ok := vars[name]
		return v, ok
	}
}

func fixedClock(unix int64) func() time.Time { return func() time.Time { return time.Unix(unix, 0) } }

func receiverFor(v callerVectors, c callerCase) *CallerIdentity {
	vars := map[string]string{callersVariable: v.Callers}
	if c.Callers != nil {
		vars[callersVariable] = *c.Callers
	}
	if c.Unset {
		delete(vars, callersVariable)
	}
	now := v.Now
	if c.Now != 0 {
		now = c.Now
	}
	return NewCallerIdentity(CallerIdentityOptions{
		Dir: filepath.Join("testdata", "identity", v.Receiver), Now: fixedClock(now), LookupEnv: envOf(vars),
	})
}

func expectOutcome(t *testing.T, name string, got Caller, err error, expect, caller string) {
	t.Helper()
	if expect == "ok" {
		if err != nil {
			t.Fatalf("%s: %v", name, err)
		}
		if caller != "" && got.ID != caller {
			t.Fatalf("%s: caller %s, want %s", name, got.ID, caller)
		}
		return
	}
	var e *Error
	if !errors.As(err, &e) || e.Code != expect {
		t.Fatalf("%s: want %s, got %v", name, expect, err)
	}
	if expect == "unauthorized" && !errors.Is(err, ErrRejected) {
		t.Fatalf("%s: unauthorized must be ErrRejected", name)
	}
}

func TestCallerVectors(t *testing.T) {
	v := readCallerVectors(t)
	for _, c := range v.Cases {
		r := receiverFor(v, c)
		got, err := r.Verify(c.Token)
		expectOutcome(t, c.Name, got, err, c.Expect, c.Caller)
		if c.Repeat {
			_, err = r.Verify(c.Token)
			expectOutcome(t, c.Name+" (again)", Caller{}, err, "unauthorized", "")
		}
	}
}

func TestCallerSignVerify(t *testing.T) {
	v := readCallerVectors(t)
	signer := NewCallerIdentity(CallerIdentityOptions{
		Dir: "testdata/identity/api", Now: fixedClock(v.Now), LookupEnv: envOf(map[string]string{}),
	})
	token, err := signer.Token("pay")
	if err != nil {
		t.Fatal(err)
	}
	receiver := receiverFor(v, callerCase{})
	got, err := receiver.Verify(token)
	if err != nil {
		t.Fatal(err)
	}
	want := Caller{ID: componentIDPrefix + v.Application + "/production/api", Application: v.Application, Environment: "production", Component: "api"}
	if got != want {
		t.Fatalf("caller %+v", got)
	}
	if _, err := receiver.Verify(token); err == nil {
		t.Fatal("replay accepted")
	}
	// A full SPIFFE ID as audience; the header helpers.
	token, err = signer.Token(componentIDPrefix + v.Application + "/production/pay")
	if err != nil {
		t.Fatal(err)
	}
	parsed, ok := ParseCallerAuthorization(CallerAuthorization(token))
	if !ok || parsed != token {
		t.Fatal("authorization round trip")
	}
	if _, err := receiver.Verify(parsed); err != nil {
		t.Fatal(err)
	}
	// Not past the certificate's notAfter.
	late := NewCallerIdentity(CallerIdentityOptions{Dir: "testdata/identity/api", Now: fixedClock(v.Now + 200*365*86400), LookupEnv: envOf(nil)})
	if _, err := late.Token("pay"); !errors.Is(err, ErrConfiguration) {
		t.Fatalf("expired certificate: %v", err)
	}
	for _, bad := range []string{"", "a/b", "spiffe://opngw/component/x/y"} {
		if _, err := signer.Token(bad); !errors.Is(err, ErrConfiguration) {
			t.Fatalf("audience %q: %v", bad, err)
		}
	}
	// OPNGW_APPLICATION and OPNGW_ENVIRONMENT name the sibling.
	other := NewCallerIdentity(CallerIdentityOptions{Dir: "testdata/identity/api", Now: fixedClock(v.Now),
		LookupEnv: envOf(map[string]string{"OPNGW_APPLICATION": "app", "OPNGW_ENVIRONMENT": "staging"})})
	token, _ = other.Token("pay")
	if _, err := receiver.Verify(token); err == nil || !strings.Contains(err.Error(), "another component") {
		t.Fatalf("audience from the environment: %v", err)
	}
}

func TestCallerHelpers(t *testing.T) {
	for in, want := range map[string]string{
		"Opngw-Identity abc": "abc", "opngw-identity   abc": "abc", " OPNGW-IDENTITY abc ": "abc",
		"Bearer abc": "", "Opngw-Identity": "", "Opngw-Identity a b": "",
	} {
		got, ok := ParseCallerAuthorization(in)
		if got != want || ok != (want != "") {
			t.Fatalf("%q: %q %v", in, got, ok)
		}
	}
	if p, err := ParseCallers(""); err != nil || p != nil {
		t.Fatal("empty callers")
	}
	if p, err := ParseCallers(`{"version":1,"callers":["a/","b"]}`); err != nil || len(p) != 2 {
		t.Fatal(p, err)
	}
	for _, bad := range []string{`{"version":2,"callers":[]}`, `[`, `{"callers":[1]}`} {
		var e *Error
		if _, err := ParseCallers(bad); !errors.As(err, &e) || e.Code != "invalid" {
			t.Fatalf("%s: %v", bad, err)
		}
	}
	if !callerAllowed([]string{"spiffe://opngw/component/a/p/"}, "spiffe://opngw/component/a/p/x") ||
		callerAllowed([]string{"spiffe://opngw/component/a/p"}, "spiffe://opngw/component/a/p/x") {
		t.Fatal("patterns")
	}
}

func TestCallerRotation(t *testing.T) {
	v := readCallerVectors(t)
	dir := t.TempDir()
	copyDir := func(from string) {
		for _, n := range []string{"tls.crt", "tls.key", "ca.pem"} {
			data, err := os.ReadFile(filepath.Join("testdata/identity", from, n))
			if err != nil {
				t.Fatal(err)
			}
			if err := os.WriteFile(filepath.Join(dir, n), data, 0o600); err != nil {
				t.Fatal(err)
			}
		}
	}
	copyDir("api")
	signer := NewCallerIdentity(CallerIdentityOptions{Dir: dir, Now: fixedClock(v.Now), LookupEnv: envOf(nil)})
	if id, _ := signer.ID(); !strings.HasSuffix(id, "/api") {
		t.Fatal(id)
	}
	copyDir("pay")
	later := time.Now().Add(time.Minute)
	for _, n := range []string{"tls.crt", "tls.key", "ca.pem"} {
		_ = os.Chtimes(filepath.Join(dir, n), later, later)
	}
	if id, _ := signer.ID(); !strings.HasSuffix(id, "/pay") {
		t.Fatalf("not re-read: %s", id)
	}
}

// TestWriteCallerVectors writes testdata/identity/vectors.json (OPNGW_WRITE_CALLER_VECTORS=1),
// keeping the signed-by-<language> cases; see scripts/identity-vectors.sh.
func TestWriteCallerVectors(t *testing.T) {
	if os.Getenv("OPNGW_WRITE_CALLER_VECTORS") != "1" {
		t.Skip("OPNGW_WRITE_CALLER_VECTORS=1 writes the vectors")
	}
	const app = "00000000-0000-0000-0000-000000000001"
	const now int64 = 1798761600 // 2027-01-01T00:00:00Z
	id := func(c string) string { return componentIDPrefix + app + "/production/" + c }
	load := func(dir string) (*ecdsa.PrivateKey, [][]byte) {
		crt, _ := os.ReadFile(filepath.Join("testdata/identity", dir, "tls.crt"))
		keyText, _ := os.ReadFile(filepath.Join("testdata/identity", dir, "tls.key"))
		b, _ := pem.Decode(keyText)
		k, err := x509.ParsePKCS8PrivateKey(b.Bytes)
		if err != nil {
			t.Fatal(err)
		}
		return k.(*ecdsa.PrivateKey), pemBlocks(crt, "CERTIFICATE")[:2]
	}
	apiKey, apiChain := load("api")
	foreignKey, foreignChain := load("foreign")
	jtiN := 0
	claims := func(mod func(map[string]any)) map[string]any {
		jtiN++
		c := map[string]any{"iss": id("api"), "sub": id("api"), "aud": id("pay"), "iat": now, "exp": now + 300,
			"jti": base64.RawURLEncoding.EncodeToString([]byte("vector-jti-" + string(rune('a'+jtiN))))}
		if mod != nil {
			mod(c)
		}
		return c
	}
	sign := func(key *ecdsa.PrivateKey, chain [][]byte, c map[string]any) string {
		s, err := signCallerToken(key, chain, c)
		if err != nil {
			t.Fatal(err)
		}
		return s
	}
	str := func(s string) *string { return &s }
	valid := sign(apiKey, apiChain, claims(nil))
	flip := map[byte]string{'A': "B"}[valid[len(valid)-20]]
	if flip == "" {
		flip = "A"
	}
	tampered := valid[:len(valid)-20] + flip + valid[len(valid)-19:]
	cases := []callerCase{
		{Name: "valid", Token: valid, Expect: "ok", Caller: id("api")},
		{Name: "replay", Token: sign(apiKey, apiChain, claims(nil)), Expect: "ok", Caller: id("api"), Repeat: true},
		{Name: "valid-at-skew-edge", Token: sign(apiKey, apiChain, claims(func(c map[string]any) { c["iat"] = now + 60; c["exp"] = now + 360 })), Expect: "ok", Caller: id("api")},
		{Name: "valid-exact-caller", Token: sign(apiKey, apiChain, claims(nil)), Expect: "ok", Caller: id("api"),
			Callers: str((`{"version":1,"callers":["` + id("api") + `"]}`))},
		{Name: "wrong-aud", Token: sign(apiKey, apiChain, claims(func(c map[string]any) { c["aud"] = id("api") })), Expect: "unauthorized"},
		{Name: "aud-array", Token: sign(apiKey, apiChain, claims(func(c map[string]any) { c["aud"] = []string{id("pay")} })), Expect: "unauthorized"},
		{Name: "expired", Token: sign(apiKey, apiChain, claims(func(c map[string]any) { c["iat"] = now - 400; c["exp"] = now - 100 })), Expect: "unauthorized"},
		{Name: "iat-in-future", Token: sign(apiKey, apiChain, claims(func(c map[string]any) { c["iat"] = now + 120; c["exp"] = now + 300 })), Expect: "unauthorized"},
		{Name: "lifetime-over-300", Token: sign(apiKey, apiChain, claims(func(c map[string]any) { c["exp"] = now + 301 })), Expect: "unauthorized"},
		{Name: "iat-not-integer", Token: sign(apiKey, apiChain, claims(func(c map[string]any) { c["iat"] = "1798761600" })), Expect: "unauthorized"},
		{Name: "sub-not-certificate", Token: sign(apiKey, apiChain, claims(func(c map[string]any) { c["sub"] = id("pay"); c["iss"] = id("pay") })), Expect: "unauthorized"},
		{Name: "iss-differs", Token: sign(apiKey, apiChain, claims(func(c map[string]any) { c["iss"] = "opngw" })), Expect: "unauthorized"},
		{Name: "no-jti", Token: sign(apiKey, apiChain, claims(func(c map[string]any) { delete(c, "jti") })), Expect: "unauthorized"},
		{Name: "foreign-chain", Token: sign(foreignKey, foreignChain, claims(nil)), Expect: "unauthorized"},
		{Name: "foreign-intermediate", Token: sign(apiKey, [][]byte{apiChain[0], foreignChain[1]}, claims(nil)), Expect: "unauthorized"},
		{Name: "leaf-only", Token: sign(apiKey, apiChain[:1], claims(nil)), Expect: "unauthorized"},
		{Name: "tampered-signature", Token: tampered, Expect: "unauthorized"},
		{Name: "tampered-claims", Token: strings.Split(valid, ".")[0] + "." + base64.RawURLEncoding.EncodeToString(mustJSON(claims(func(c map[string]any) { c["exp"] = now + 299 }))) + "." + strings.Split(valid, ".")[2], Expect: "unauthorized"},
		{Name: "caller-not-listed", Token: sign(apiKey, apiChain, claims(nil)), Expect: "unauthorized",
			Callers: str((`{"version":1,"callers":["` + id("web") + `","spiffe://opngw/component/` + app + `/staging/"]}`))},
		{Name: "callers-unset", Token: sign(apiKey, apiChain, claims(nil)), Expect: "unauthorized", Unset: true},
		{Name: "callers-newer-version", Token: sign(apiKey, apiChain, claims(nil)), Expect: "invalid", Callers: str((`{"version":2,"callers":[]}`))},
		{Name: "leaf-expired-at-clock", Token: valid, Expect: "unauthorized", Now: now + 200*365*86400},
		{Name: "alg-none", Token: base64.RawURLEncoding.EncodeToString([]byte(`{"alg":"none"}`)) + "." + strings.Split(valid, ".")[1] + ".", Expect: "unauthorized"},
		{Name: "garbage", Token: "not-a-token", Expect: "unauthorized"},
	}
	if old, err := os.ReadFile(callerVectorsPath); err == nil {
		var prev callerVectors
		if json.Unmarshal(old, &prev) == nil {
			for _, c := range prev.Cases {
				if strings.HasPrefix(c.Name, "signed-by-") {
					cases = append(cases, c)
				}
			}
		}
	}
	out := callerVectors{Now: now, Application: app, Environment: "production", Receiver: "pay",
		Callers: `{"version":1,"callers":["spiffe://opngw/component/` + app + `/production/"]}`, Cases: cases}
	data, _ := json.MarshalIndent(out, "", "  ")
	if err := os.WriteFile(callerVectorsPath, append(data, '\n'), 0o644); err != nil {
		t.Fatal(err)
	}
}

func mustJSON(v any) []byte {
	b, _ := json.Marshal(v)
	return b
}
