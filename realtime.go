package opngw

// Realtime bindings (opngw ADR-0154–0156): TURN credentials like Cloudflare's TURN service, calls
// of Cloudflare's Realtime SFU API and meetings like RealtimeKit, for the environment's own TURN
// key and SFU app, which opngw creates on first use. The runner's bindings proxy forwards the calls
// below /v1/realtime/{name}/ with the environment's realtime token.

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
)

// RealtimeBinding is a realtime binding (kind realtime). It is safe for concurrent use.
//
//	rtc, err := env.Realtime("rtc")
//	ice, err := rtc.GenerateIceServers(ctx, 3600)
//	m, err := rtc.CreateMeeting(ctx, "Standup")
//	p, err := rtc.AddParticipant(ctx, m["id"].(string), opngw.ParticipantInput{Name: "Ada", CustomParticipantID: "u1"})
type RealtimeBinding struct {
	env      *Env
	name     string
	override string
}

// ParticipantInput is a new meeting participant. PresetName defaults to group_call_participant.
type ParticipantInput struct {
	Name                string `json:"name"`
	PresetName          string `json:"preset_name"`
	CustomParticipantID string `json:"custom_participant_id"`
	Picture             string `json:"picture,omitempty"`
}

// Realtime returns the realtime binding of that name. It fails with ErrBindingNotFound or
// ErrWrongKind.
func (e *Env) Realtime(name string) (*RealtimeBinding, error) {
	b, err := e.binding(name, KindRealtime, func(c BindingConfig) (any, error) {
		return &RealtimeBinding{env: e, name: name, override: c.URL}, nil
	})
	if err != nil {
		return nil, err
	}
	return b.(*RealtimeBinding), nil
}

// Name is the binding's name.
func (b *RealtimeBinding) Name() string { return b.name }

// Call sends one call below the binding and decodes the answer's JSON object.
func (b *RealtimeBinding) Call(ctx context.Context, method, path string, in any) (map[string]any, error) {
	r, err := b.env.rpc(b.name, b.override)
	if err != nil {
		return nil, err
	}
	req := call{binding: b.name, method: method, url: r.base + "/v1/realtime/" + url.PathEscape(b.name) + "/" + path}
	if in != nil {
		data, err := json.Marshal(in)
		if err != nil {
			return nil, invalid(b.name, "cannot encode the request: %v", err)
		}
		req.header = http.Header{"Content-Type": {"application/json"}}
		req.body = bytes.NewReader(data)
		req.length = int64(len(data))
	}
	res, err := r.do(ctx, req)
	if err != nil {
		return nil, err
	}
	if res.StatusCode >= 300 {
		return nil, responseError(res, req)
	}
	data, err := io.ReadAll(io.LimitReader(res.Body, 4<<20))
	_ = res.Body.Close()
	out := map[string]any{}
	if err == nil {
		err = json.Unmarshal(data, &out)
	}
	if err != nil {
		e := newError(b.name, "unavailable", "the answer is not the expected JSON: "+err.Error(), ErrUnavailable)
		e.Err, e.Status = err, res.StatusCode
		return nil, e
	}
	return out, nil
}

func seg(s string) string { return url.PathEscape(s) }

// GenerateIceServers answers short-lived TURN credentials as {"iceServers": [...]}; ttl in
// seconds (1–172800), 0 for the default of 86400.
func (b *RealtimeBinding) GenerateIceServers(ctx context.Context, ttl int) (map[string]any, error) {
	body := map[string]any{}
	if ttl > 0 {
		body["ttl"] = ttl
	}
	return b.Call(ctx, http.MethodPost, "turn/ice-servers", body)
}

// NewSession is Cloudflare's sessions/new; body may carry a sessionDescription.
func (b *RealtimeBinding) NewSession(ctx context.Context, body map[string]any) (map[string]any, error) {
	if body == nil {
		body = map[string]any{}
	}
	return b.Call(ctx, http.MethodPost, "sfu/sessions/new", body)
}

// NewTracks is Cloudflare's tracks/new.
func (b *RealtimeBinding) NewTracks(ctx context.Context, sessionID string, body map[string]any) (map[string]any, error) {
	return b.Call(ctx, http.MethodPost, "sfu/sessions/"+seg(sessionID)+"/tracks/new", body)
}

// Renegotiate is Cloudflare's renegotiate with the client's answer (or offer).
func (b *RealtimeBinding) Renegotiate(ctx context.Context, sessionID, kind, sdp string) (map[string]any, error) {
	return b.Call(ctx, http.MethodPut, "sfu/sessions/"+seg(sessionID)+"/renegotiate",
		map[string]any{"sessionDescription": map[string]string{"type": kind, "sdp": sdp}})
}

// CloseTracks is Cloudflare's tracks/close.
func (b *RealtimeBinding) CloseTracks(ctx context.Context, sessionID string, body map[string]any) (map[string]any, error) {
	return b.Call(ctx, http.MethodPut, "sfu/sessions/"+seg(sessionID)+"/tracks/close", body)
}

// NewDataChannels is Cloudflare's datachannels/new: publish a channel ({location: "local",
// dataChannelName}) or subscribe to another session's ({location: "remote", sessionId,
// dataChannelName}); clients open each with negotiated: true and the answer's id.
func (b *RealtimeBinding) NewDataChannels(ctx context.Context, sessionID string, body map[string]any) (map[string]any, error) {
	return b.Call(ctx, http.MethodPost, "sfu/sessions/"+seg(sessionID)+"/datachannels/new", body)
}

// UpdateTracks sets the preferred simulcast layer of pulled tracks.
func (b *RealtimeBinding) UpdateTracks(ctx context.Context, sessionID string, body map[string]any) (map[string]any, error) {
	return b.Call(ctx, http.MethodPut, "sfu/sessions/"+seg(sessionID)+"/tracks/update", body)
}

// GetSession is Cloudflare's GET sessions/{id}.
func (b *RealtimeBinding) GetSession(ctx context.Context, sessionID string) (map[string]any, error) {
	return b.Call(ctx, http.MethodGet, "sfu/sessions/"+seg(sessionID), nil)
}

// CreateMeeting creates a meeting with a title.
func (b *RealtimeBinding) CreateMeeting(ctx context.Context, title string) (map[string]any, error) {
	return b.Call(ctx, http.MethodPost, "meetings", map[string]any{"title": title})
}

// GetMeeting reads a meeting.
func (b *RealtimeBinding) GetMeeting(ctx context.Context, id string) (map[string]any, error) {
	return b.Call(ctx, http.MethodGet, "meetings/"+seg(id), nil)
}

// AddParticipant adds a participant; the answer's "token" joins the meeting from a client kit.
func (b *RealtimeBinding) AddParticipant(ctx context.Context, meetingID string, p ParticipantInput) (map[string]any, error) {
	if p.PresetName == "" {
		p.PresetName = "group_call_participant"
	}
	return b.Call(ctx, http.MethodPost, "meetings/"+seg(meetingID)+"/participants", p)
}

// RefreshParticipantToken issues a new token; older ones stop working.
func (b *RealtimeBinding) RefreshParticipantToken(ctx context.Context, meetingID, participantID string) (map[string]any, error) {
	return b.Call(ctx, http.MethodPost, "meetings/"+seg(meetingID)+"/participants/"+seg(participantID)+"/token", nil)
}

// ChangesToken is a changes token for a browser subscriber of realtime database changes (opngw
// ADR-0170): an HS256 JWT (aud realtime-changes) the subscriber passes as its access token, its
// expiry and the environment's realtime public key (rtpk_…), the apiKey of [NewRealtimeClient].
type ChangesToken struct {
	Token string `json:"token"`
	// ExpiresAt is the RFC 3339 time the token expires.
	ExpiresAt string `json:"expires_at"`
	PublicKey string `json:"public_key"`
}

// CreateChangesToken mints a changes token (opngw ADR-0170 §1) for claims (what the subscriber's
// row-level security checks run with: sub, role, scopes, …), valid ttl seconds (10–3600; 0 for
// the default of 600). Every holder's token stops working with POST
// …/realtime/changes/tokens/revoke.
func (b *RealtimeBinding) CreateChangesToken(ctx context.Context, claims map[string]any, ttl int) (ChangesToken, error) {
	if claims == nil {
		claims = map[string]any{}
	}
	body := map[string]any{"claims": claims}
	if ttl != 0 {
		body["ttl"] = ttl
	}
	out, err := b.Call(ctx, http.MethodPost, "changes/tokens", body)
	if err != nil {
		return ChangesToken{}, err
	}
	text := func(k string) string { s, _ := out[k].(string); return s }
	return ChangesToken{Token: text("token"), ExpiresAt: text("expires_at"), PublicKey: text("public_key")}, nil
}
