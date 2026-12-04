package opngw

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"reflect"
	"sync/atomic"
	"testing"
	"time"
)

type identityVectors struct {
	Audience string `json:"audience"`
	JWKS     struct {
		Keys []JWK `json:"keys"`
	} `json:"jwks"`
	Cases []struct {
		Name     string         `json:"name"`
		Token    string         `json:"token"`
		Now      int64          `json:"now"`
		Expect   string         `json:"expect"`
		Identity map[string]any `json:"identity"`
	} `json:"cases"`
}

// The vectors are shared with the other SDKs: minted like opngw's gateway, checked against
// opngw-identity's reference verifier.
func loadIdentityVectors(t *testing.T) identityVectors {
	t.Helper()
	data, err := os.ReadFile("testdata/identity.json")
	if err != nil {
		t.Fatal(err)
	}
	var v identityVectors
	if err := json.Unmarshal(data, &v); err != nil {
		t.Fatal(err)
	}
	return v
}

func TestVerifyIdentityVectors(t *testing.T) {
	v := loadIdentityVectors(t)
	for _, c := range v.Cases {
		t.Run(c.Name, func(t *testing.T) {
			id, err := VerifyIdentity(context.Background(), c.Token, VerifyIdentityOptions{
				Keys: StaticIdentityKeys(v.JWKS.Keys), Audience: v.Audience, Now: time.Unix(c.Now, 0),
			})
			if c.Expect != "ok" {
				var ie *IdentityError
				if !errors.As(err, &ie) || ie.Reason != c.Expect {
					t.Fatalf("got %v, want %s", err, c.Expect)
				}
				return
			}
			if err != nil {
				t.Fatal(err)
			}
			got := map[string]any{"subject": id.Subject, "auth_method": id.AuthMethod, "tenant": id.Tenant, "key_id": id.KeyID,
				"organization": id.Organization, "issuer": id.Issuer, "token_id": id.TokenID, "request_id": id.RequestID}
			for k, want := range c.Identity {
				switch k {
				case "scopes", "permissions":
					list := id.Scopes
					if k == "permissions" {
						list = id.Permissions
					}
					wantList := []string{}
					for _, s := range want.([]any) {
						wantList = append(wantList, s.(string))
					}
					if !reflect.DeepEqual(list, wantList) {
						t.Errorf("%s = %v, want %v", k, list, wantList)
					}
				default:
					if got[k] != want {
						t.Errorf("%s = %v, want %v", k, got[k], want)
					}
				}
			}
		})
	}
}

func TestRemoteIdentityKeysRefetchesRateLimited(t *testing.T) {
	v := loadIdentityVectors(t)
	var fetches atomic.Int32
	var serve atomic.Bool
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fetches.Add(1)
		keys := []JWK{}
		if serve.Load() {
			keys = v.JWKS.Keys
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"keys": keys})
	}))
	defer srv.Close()
	ok := v.Cases[0]
	keys := &RemoteIdentityKeys{URL: srv.URL, RefreshGap: time.Hour}
	opts := VerifyIdentityOptions{Keys: keys, Audience: v.Audience, Now: time.Unix(ok.Now, 0)}
	var ie *IdentityError
	if _, err := VerifyIdentity(context.Background(), ok.Token, opts); !errors.As(err, &ie) || ie.Reason != "unknown_key" {
		t.Fatalf("first: %v", err)
	}
	serve.Store(true)
	if _, err := VerifyIdentity(context.Background(), ok.Token, opts); !errors.As(err, &ie) {
		t.Fatalf("within the gap: %v", err)
	}
	if fetches.Load() != 1 {
		t.Fatalf("fetches %d, want 1 (an unknown kid refetches at most every RefreshGap)", fetches.Load())
	}
	keys.RefreshGap = time.Nanosecond
	time.Sleep(time.Millisecond)
	if _, err := VerifyIdentity(context.Background(), ok.Token, opts); err != nil {
		t.Fatalf("after the gap: %v", err)
	}
	if fetches.Load() != 2 {
		t.Fatalf("fetches %d, want 2", fetches.Load())
	}
	req := httptest.NewRequest("GET", "/", nil)
	if _, err := IdentityOf(req, opts); !errors.As(err, &ie) || ie.Reason != "missing" {
		t.Fatalf("missing header: %v", err)
	}
}
