package opngw

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"reflect"
	"sync"
	"testing"
)

func TestRealtimeCallsBelowTheBinding(t *testing.T) {
	var mu sync.Mutex
	var seen []string
	var bodies []map[string]any
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		data, _ := io.ReadAll(r.Body)
		body := map[string]any{}
		_ = json.Unmarshal(data, &body)
		mu.Lock()
		seen = append(seen, r.Method+" "+r.URL.EscapedPath())
		bodies = append(bodies, body)
		mu.Unlock()
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"ok":true,"token":"tok"}`))
	}))
	t.Cleanup(srv.Close)
	env, err := New(Options{LookupEnv: func(name string) (string, bool) {
		switch name {
		case "OPNGW_BINDINGS_URL":
			return srv.URL, true
		case "OPNGW_BINDINGS":
			return `{"rtc":{"kind":"realtime"},"db":{"kind":"sqlite"}}`, true
		}
		return "", false
	}})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := env.Realtime("db"); !errors.Is(err, ErrWrongKind) {
		t.Fatalf("wrong kind: %v", err)
	}
	rtc, err := env.Realtime("rtc")
	if err != nil {
		t.Fatal(err)
	}
	ctx := context.Background()
	steps := []func() (map[string]any, error){
		func() (map[string]any, error) { return rtc.GenerateIceServers(ctx, 60) },
		func() (map[string]any, error) { return rtc.NewSession(ctx, nil) },
		func() (map[string]any, error) { return rtc.NewTracks(ctx, "s1", map[string]any{"tracks": []any{}}) },
		func() (map[string]any, error) { return rtc.Renegotiate(ctx, "s1", "answer", "v=0") },
		func() (map[string]any, error) { return rtc.CloseTracks(ctx, "s1", map[string]any{}) },
		func() (map[string]any, error) { return rtc.NewDataChannels(ctx, "s1", map[string]any{}) },
		func() (map[string]any, error) { return rtc.UpdateTracks(ctx, "s1", map[string]any{}) },
		func() (map[string]any, error) { return rtc.GetSession(ctx, "s1") },
		func() (map[string]any, error) { return rtc.CreateMeeting(ctx, "Standup") },
		func() (map[string]any, error) { return rtc.GetMeeting(ctx, "m1") },
		func() (map[string]any, error) {
			return rtc.AddParticipant(ctx, "m1", ParticipantInput{Name: "Ada", CustomParticipantID: "u1"})
		},
		func() (map[string]any, error) { return rtc.RefreshParticipantToken(ctx, "m1", "p1") },
	}
	for i, step := range steps {
		if out, err := step(); err != nil || out["ok"] != true {
			t.Fatalf("step %d: %v %v", i, out, err)
		}
	}
	want := []string{
		"POST /v1/realtime/rtc/turn/ice-servers",
		"POST /v1/realtime/rtc/sfu/sessions/new",
		"POST /v1/realtime/rtc/sfu/sessions/s1/tracks/new",
		"PUT /v1/realtime/rtc/sfu/sessions/s1/renegotiate",
		"PUT /v1/realtime/rtc/sfu/sessions/s1/tracks/close",
		"POST /v1/realtime/rtc/sfu/sessions/s1/datachannels/new",
		"PUT /v1/realtime/rtc/sfu/sessions/s1/tracks/update",
		"GET /v1/realtime/rtc/sfu/sessions/s1",
		"POST /v1/realtime/rtc/meetings",
		"GET /v1/realtime/rtc/meetings/m1",
		"POST /v1/realtime/rtc/meetings/m1/participants",
		"POST /v1/realtime/rtc/meetings/m1/participants/p1/token",
	}
	if !reflect.DeepEqual(seen, want) {
		t.Fatalf("calls: %v", seen)
	}
	if bodies[0]["ttl"] != float64(60) || bodies[10]["preset_name"] != "group_call_participant" {
		t.Fatalf("bodies: %v %v", bodies[0], bodies[10])
	}
}
