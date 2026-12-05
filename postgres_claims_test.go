package opngw

import (
	"errors"
	"reflect"
	"testing"
)

func TestIdentityClaims(t *testing.T) {
	got := IdentityClaims(Identity{
		Subject:      "u-1",
		AuthMethod:   "oauth",
		Issuer:       "https://login.example",
		Tenant:       "acme",
		Organization: "org-1",
		ClientID:     "web",
		Scopes:       []string{"orders:read"},
		Permissions:  []string{"admin"},
		TokenID:      "jti-1",
	})
	want := map[string]any{
		"sub":          "u-1",
		"role":         "authenticated",
		"iss":          "https://login.example",
		"auth_method":  "oauth",
		"tenant":       "acme",
		"organization": "org-1",
		"scopes":       []string{"orders:read"},
		"permissions":  []string{"admin"},
		"client_id":    "web",
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("got %v", got)
	}
	got = IdentityClaims(Identity{Subject: "key:k1", AuthMethod: "api_key", KeyID: "k1"})
	want = map[string]any{
		"sub":         "key:k1",
		"role":        "authenticated",
		"auth_method": "api_key",
		"scopes":      []string{},
		"permissions": []string{},
		"key_id":      "k1",
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("got %v", got)
	}
}

func TestClaimsStatement(t *testing.T) {
	if ClaimsSetting != "request.jwt.claims" {
		t.Fatal(ClaimsSetting)
	}
	sql, args, err := ClaimsStatement(map[string]any{"sub": "u-1", "role": "authenticated"})
	if err != nil {
		t.Fatal(err)
	}
	if sql != "SELECT set_config('request.jwt.claims', $1, true)" {
		t.Fatal(sql)
	}
	if !reflect.DeepEqual(args, []any{`{"role":"authenticated","sub":"u-1"}`}) {
		t.Fatalf("args %v", args)
	}
	for _, bad := range []any{nil, []string{"a"}, "text", func() {}} {
		if _, _, err := ClaimsStatement(bad); !errors.Is(err, ErrInvalid) {
			t.Fatalf("%T: %v", bad, err)
		}
	}
}
