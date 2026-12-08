package integration

// The Go SDK's own WebSocket client (the default socket of RealtimeClient, standard library
// only) against an independent server implementation, github.com/coder/websocket: the upgrade,
// both serializers, text frames large enough for the 16- and 64-bit lengths, a fragmented
// message, pings, and the close codes of the realtime listener.

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"

	opngw "github.com/benouarets-dev/opngw-sdk"
)

func TestRealtimeClientAgainstCoderWebSocket(t *testing.T) {
	for _, vsn := range []string{"1.0.0", "2.0.0"} {
		t.Run(vsn, func(t *testing.T) {
			big := strings.Repeat("x", 70_000)
			pingErr := make(chan error, 1)
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path != "/realtime/v1/websocket" || r.URL.Query().Get("apikey") != "rtpk_1" || r.URL.Query().Get("vsn") != vsn {
					http.Error(w, "bad url", http.StatusBadRequest)
					return
				}
				conn, err := websocket.Accept(w, r, nil)
				if err != nil {
					return
				}
				conn.SetReadLimit(1 << 20)
				ctx := r.Context()
				_, data, err := conn.Read(ctx)
				if err != nil {
					return
				}
				var join any
				if json.Unmarshal(data, &join) != nil {
					return
				}
				frame := func(joinRef, ref any, topic, event string, payload any) []byte {
					var v any = map[string]any{"join_ref": joinRef, "ref": ref, "topic": topic, "event": event, "payload": payload}
					if vsn == "2.0.0" {
						v = []any{joinRef, ref, topic, event, payload}
					}
					out, _ := json.Marshal(v)
					return out
				}
				reply := frame("1", "1", "realtime:todos", "phx_reply", map[string]any{"status": "ok", "response": map[string]any{
					"postgres_changes": []any{map[string]any{"event": "*", "schema": "public", "table": "todos", "id": 1}},
				}})
				_ = conn.Write(ctx, websocket.MessageText, reply)
				// Read (and drop) the client's frames from now on, so the ping gets its pong.
				ctx = conn.CloseRead(ctx)
				pingCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
				pingErr <- conn.Ping(pingCtx)
				cancel()
				data1 := map[string]any{"schema": "public", "table": "todos", "commit_timestamp": "2026-12-08T10:00:00Z", "type": "INSERT",
					"record": map[string]any{"id": 1, "body": big}, "old_record": nil, "columns": []any{}, "errors": nil, "cursor": "0000000001c19238-00000001"}
				_ = conn.Write(ctx, websocket.MessageText, frame("1", nil, "realtime:todos", "postgres_changes", map[string]any{"ids": []any{1}, "data": data1}))
				// The same change again, fragmented.
				data1["cursor"] = "0000000001c19238-00000002"
				msg := frame("1", nil, "realtime:todos", "postgres_changes", map[string]any{"ids": []any{1}, "data": data1})
				if wr, err := conn.Writer(ctx, websocket.MessageText); err == nil {
					for i := 0; i < len(msg); i += 1000 {
						_, _ = wr.Write(msg[i:min(i+1000, len(msg))])
					}
					_ = wr.Close()
				}
				_ = conn.Close(4008, "slow_consumer")
			}))
			defer srv.Close()
			changes := make(chan opngw.DatabaseChange, 2)
			errs := make(chan *opngw.RealtimeChangesError, 1)
			client := opngw.NewRealtimeClient("ws"+strings.TrimPrefix(srv.URL, "http")+"/realtime/v1", "rtpk_1", opngw.RealtimeClientOptions{
				Vsn:         vsn,
				AccessToken: "tok",
				OnError:     func(e *opngw.RealtimeChangesError) { errs <- e },
			})
			defer client.Disconnect()
			client.Channel("todos", opngw.RealtimeChannelOptions{Database: "app"}).
				OnPostgresChanges(opngw.PostgresChangesFilter{Table: "todos"}, func(c opngw.DatabaseChange) { changes <- c }).
				Subscribe(nil)
			for _, cursor := range []string{"0000000001c19238-00000001", "0000000001c19238-00000002"} {
				select {
				case c := <-changes:
					if c.ID != "app:"+cursor || c.Engine != "postgres" || c.Record["body"] != big {
						t.Fatalf("change %s %s", c.ID, c.Engine)
					}
				case <-time.After(5 * time.Second):
					t.Fatal("no change")
				}
			}
			if err := <-pingErr; err != nil {
				t.Fatalf("ping: %v", err)
			}
			select {
			case e := <-errs:
				if e.Kind != "slow_consumer" || e.Code != 4008 || e.Fatal {
					t.Fatalf("error %+v", e)
				}
			case <-time.After(5 * time.Second):
				t.Fatal("no close")
			}
		})
	}
}

func TestRealtimeClientRefusedUpgrade(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		http.Error(w, `{"error":"invalid_api_key"}`, http.StatusUnauthorized)
	}))
	defer srv.Close()
	errs := make(chan *opngw.RealtimeChangesError, 1)
	client := opngw.NewRealtimeClient("ws"+strings.TrimPrefix(srv.URL, "http")+"/realtime/v1", "rtpk_x", opngw.RealtimeClientOptions{
		OnError: func(e *opngw.RealtimeChangesError) {
			select {
			case errs <- e:
			default:
			}
		},
	})
	defer client.Disconnect()
	client.Channel("todos", opngw.RealtimeChannelOptions{}).Subscribe(nil)
	select {
	case e := <-errs:
		if e.Kind != "connection_lost" || e.Code != 1006 || !strings.Contains(e.Message, "401") {
			t.Fatalf("error %+v", e)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("no error")
	}
}
