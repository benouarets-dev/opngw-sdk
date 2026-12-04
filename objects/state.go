package objects

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	opngw "github.com/benouarets-dev/opngw-sdk"
)

// State is an object's context (workerd's DurableObjectState): its id, its storage,
// blockConcurrencyWhile, waitUntil and the hibernation WebSocket calls (opngw ADR-0121 §7).
type State struct {
	inst    *instance
	id      opngw.DurableObjectID
	storage *Storage
	binding *opngw.DurableObjectNamespace

	mu     sync.Mutex
	failed error
}

// ID returns the object's id; Name() is set for ids made by name.
func (s *State) ID() opngw.DurableObjectID { return s.id }

// Storage returns the object's storage.
func (s *State) Storage() *Storage { return s.storage }

func (s *State) failure() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.failed
}

// BlockConcurrencyWhile runs fn and delivers no other event to the object until it returns,
// re-entrant calls included (opngw ADR-0121 §9). When fn fails, or runs longer than 30 s, the
// object is reset: its instance is dropped, the event it ran in fails (in the constructor: the
// object's first event), and the error is returned.
func (s *State) BlockConcurrencyWhile(ctx context.Context, fn func(context.Context) error) error {
	inst := s.inst
	inst.mu.Lock()
	if inst.gate != nil {
		// Already blocked by this event: run in place.
		inst.mu.Unlock()
		return fn(ctx)
	}
	gate := make(chan struct{})
	inst.gate = gate
	inst.mu.Unlock()
	done := make(chan error, 1)
	go func() { done <- safely(func() error { return fn(ctx) }) }()
	var err error
	timer := time.NewTimer(blockTimeout)
	select {
	case err = <-done:
		timer.Stop()
	case <-timer.C:
		err = &opngw.ObjectError{Name: "Error", Message: "blockConcurrencyWhile() did not finish within 30 s; the object was reset"}
	}
	if err != nil {
		s.mu.Lock()
		s.failed = err
		s.mu.Unlock()
		inst.reset()
	}
	inst.mu.Lock()
	inst.gate = nil
	inst.mu.Unlock()
	close(gate)
	return err
}

// WaitUntil runs fn in the background; the object is not evicted before it returns.
func (s *State) WaitUntil(fn func()) {
	inst := s.inst
	inst.mu.Lock()
	inst.busy++
	inst.mu.Unlock()
	go func() {
		defer func() {
			_ = recover()
			inst.mu.Lock()
			inst.busy--
			idle := inst.busy == 0 && inst.active == 0 && !inst.dead
			if idle && inst.timer == nil {
				inst.timer = time.AfterFunc(evictAfter, inst.evict)
			}
			inst.mu.Unlock()
		}()
		fn()
	}()
}

// --- WebSockets (hibernation) -------------------------------------------------------------------

// Limits of WebSockets, as Cloudflare's.
const (
	maxTags       = 10
	maxTagLength  = 256
	maxAttachment = 2048
)

// WebSocket is a handle of a WebSocket the object accepted. The socket lives in the bindings
// proxy (the object may be evicted while it is open); the handle's calls go to the proxy.
type WebSocket struct {
	state *State
	id    string

	mu         sync.Mutex
	tags       []string
	attachment json.RawMessage
	pending    bool // accepted in the current fetch event, not answered yet
}

// ID returns the socket's id, assigned by the proxy.
func (ws *WebSocket) ID() string { return ws.id }

// Tags returns the tags the socket was accepted with.
func (ws *WebSocket) Tags() []string { return append([]string(nil), ws.tags...) }

func (s *State) socket(id string, tags []string, attachment json.RawMessage) *WebSocket {
	if len(attachment) == 0 || string(attachment) == "null" {
		attachment = nil
	}
	return &WebSocket{state: s, id: id, tags: tags, attachment: attachment}
}

// AcceptWebSocket accepts the WebSocket of a fetch event's upgrade request with tags (at most 10
// of 256 characters). The fetch event then answers 101 to the caller: whatever the handler writes
// after this call is ignored.
func (s *State) AcceptWebSocket(w http.ResponseWriter, r *http.Request, tags ...string) (*WebSocket, error) {
	fw, _ := r.Context().Value(keyFetchWriter).(*fetchWriter)
	id, _ := r.Context().Value(keyWebSocketID).(string)
	if fw == nil || fw != w || id == "" || !strings.EqualFold(r.Header.Get("upgrade"), "websocket") {
		return nil, &opngw.ObjectError{Name: "TypeError", Message: "AcceptWebSocket needs the fetch event's WebSocket upgrade request and its writer"}
	}
	if len(tags) > maxTags {
		return nil, &opngw.ObjectError{Name: "Error", Message: "a WebSocket has at most 10 tags"}
	}
	for _, t := range tags {
		if len(t) > maxTagLength {
			return nil, &opngw.ObjectError{Name: "Error", Message: "a WebSocket tag has at most 256 characters"}
		}
	}
	if fw.accepted != nil {
		return nil, &opngw.ObjectError{Name: "Error", Message: "the WebSocket was accepted already"}
	}
	ws := &WebSocket{state: s, id: id, tags: append([]string{}, tags...), pending: true}
	fw.accepted = ws
	return ws, nil
}

// GetTags returns the tags of a socket.
func (s *State) GetTags(ws *WebSocket) []string { return ws.Tags() }

// callback calls the proxy for the object's sockets (ADR-0121 §7).
func (s *State) callback(ctx context.Context, method, path string, contentType string, body []byte) (*http.Response, error) {
	if s.binding == nil {
		return nil, &opngw.ObjectError{Name: "Error", Message: "no binding of OPNGW_BINDINGS names this object's namespace; its WebSockets cannot be reached"}
	}
	req, err := http.NewRequestWithContext(ctx, method, s.binding.Endpoint(s.id)+path, bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	if contentType != "" {
		req.Header.Set("content-type", contentType)
	}
	res, err := s.binding.HTTPClient().Do(req)
	if err != nil {
		return nil, &opngw.ObjectError{Name: "Error", Message: "the bindings proxy was not reached: " + err.Error()}
	}
	if res.StatusCode >= 300 {
		defer res.Body.Close()
		text, _ := io.ReadAll(io.LimitReader(res.Body, 4096))
		var e struct {
			Error struct{ Code, Message string } `json:"error"`
		}
		_ = json.Unmarshal(text, &e)
		msg := e.Error.Message
		if msg == "" {
			msg = fmt.Sprintf("HTTP %d", res.StatusCode)
		}
		return nil, &opngw.ObjectError{Name: "Error", Message: msg}
	}
	return res, nil
}

func (s *State) callbackNoContent(ctx context.Context, method, path, contentType string, body []byte) error {
	res, err := s.callback(ctx, method, path, contentType, body)
	if err != nil {
		return err
	}
	_, _ = io.Copy(io.Discard, res.Body)
	return res.Body.Close()
}

// GetWebSockets returns the object's open sockets, those with the tag when tag is not empty.
func (s *State) GetWebSockets(ctx context.Context, tag string) ([]*WebSocket, error) {
	path := "/websockets"
	if tag != "" {
		path += "?tag=" + url.QueryEscape(tag)
	}
	res, err := s.callback(ctx, http.MethodGet, path, "", nil)
	if err != nil {
		return nil, err
	}
	defer res.Body.Close()
	var body struct {
		WebSockets []struct {
			ID         string          `json:"id"`
			Tags       []string        `json:"tags"`
			Attachment json.RawMessage `json:"attachment"`
		} `json:"websockets"`
	}
	if err := json.NewDecoder(res.Body).Decode(&body); err != nil {
		return nil, err
	}
	out := make([]*WebSocket, 0, len(body.WebSockets))
	for _, w := range body.WebSockets {
		out = append(out, s.socket(w.ID, w.Tags, w.Attachment))
	}
	return out, nil
}

// WebSocketRequestResponsePair is an automatic answer: a message equal to Request is answered
// with Response by the proxy, without waking the object.
type WebSocketRequestResponsePair struct {
	Request  string
	Response string
}

// SetWebSocketAutoResponse sets the object's automatic answer, or removes it with nil.
func (s *State) SetWebSocketAutoResponse(ctx context.Context, pair *WebSocketRequestResponsePair) error {
	if pair == nil {
		return s.callbackNoContent(ctx, http.MethodDelete, "/auto-response", "", nil)
	}
	body, _ := json.Marshal(map[string]string{"request": pair.Request, "response": pair.Response})
	return s.callbackNoContent(ctx, http.MethodPut, "/auto-response", "application/json", body)
}

// GetWebSocketAutoResponseTimestamp returns when the proxy last answered the socket
// automatically, or nil.
func (s *State) GetWebSocketAutoResponseTimestamp(ctx context.Context, ws *WebSocket) (*time.Time, error) {
	res, err := s.callback(ctx, http.MethodGet, "/websockets/"+url.PathEscape(ws.id)+"/auto-response-timestamp", "", nil)
	if err != nil {
		return nil, err
	}
	defer res.Body.Close()
	var body struct {
		Time *int64 `json:"time"`
	}
	if err := json.NewDecoder(res.Body).Decode(&body); err != nil {
		return nil, err
	}
	if body.Time == nil {
		return nil, nil
	}
	t := time.UnixMilli(*body.Time).UTC()
	return &t, nil
}

// Send sends a message: a string as text, a []byte as binary.
func (ws *WebSocket) Send(ctx context.Context, message any) error {
	switch m := message.(type) {
	case string:
		return ws.state.callbackNoContent(ctx, http.MethodPost, "/websockets/"+url.PathEscape(ws.id)+"/send", "text/plain; charset=utf-8", []byte(m))
	case []byte:
		return ws.state.callbackNoContent(ctx, http.MethodPost, "/websockets/"+url.PathEscape(ws.id)+"/send", "application/octet-stream", m)
	}
	return &opngw.ObjectError{Name: "TypeError", Message: "a WebSocket message is a string or a []byte"}
}

// Close closes the socket with a code and reason.
func (ws *WebSocket) Close(ctx context.Context, code int, reason string) error {
	body, _ := json.Marshal(map[string]any{"code": code, "reason": reason})
	return ws.state.callbackNoContent(ctx, http.MethodPost, "/websockets/"+url.PathEscape(ws.id)+"/close", "application/json", body)
}

// SerializeAttachment keeps a value (at most 2 KiB of opngw ADR-0121 §4's JSON) with the socket;
// it survives the object's eviction.
func (ws *WebSocket) SerializeAttachment(ctx context.Context, v any) error {
	data, err := opngw.EncodeValue(v)
	if err != nil {
		return err
	}
	if len(data) > maxAttachment {
		return &opngw.ObjectError{Name: "Error", Message: "a WebSocket attachment has at most 2 KiB"}
	}
	ws.mu.Lock()
	pending := ws.pending
	ws.attachment = data
	ws.mu.Unlock()
	if pending {
		return nil // sent with the accept
	}
	return ws.state.callbackNoContent(ctx, http.MethodPut, "/websockets/"+url.PathEscape(ws.id)+"/attachment", "application/json", data)
}

// DeserializeAttachment reads the socket's attachment into v (as [opngw.DecodeValue]); with no
// attachment, v receives null.
func (ws *WebSocket) DeserializeAttachment(v any) error {
	ws.mu.Lock()
	data := ws.attachment
	ws.mu.Unlock()
	if data == nil {
		data = json.RawMessage("null")
	}
	return opngw.DecodeValue(data, v)
}
