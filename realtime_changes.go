package opngw

// Realtime database changes (opngw ADR-0170): a client of the control plane's realtime listener.
// It speaks Phoenix channels as @supabase/realtime-js does (vsn 1.0.0 JSON objects or 2.0.0 JSON
// arrays), subscribes to postgres_changes of tables, receives each change as ADR-0128's
// [DatabaseChange] after the server checked it against the subscriber's row-level security, and
// resumes from the last cursor after a reconnect. The shared vectors in testdata/realtime-changes
// (see its README) pin its behaviour in every SDK.

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
)

// RealtimeSocket is the WebSocket a [RealtimeClient] talks over; [RealtimeClientOptions].Dial
// returns one once it is open. Read returns the next text frame; when the socket closes, its
// error should have a method CloseStatus() (int, string) with the close code and reason (others
// count as 1006). Close must not block for long.
type RealtimeSocket interface {
	Read(ctx context.Context) (string, error)
	Write(ctx context.Context, text string) error
	Close(code int, reason string) error
}

// RealtimeClientOptions configures a [RealtimeClient].
type RealtimeClientOptions struct {
	// AccessToken is a directory access token or a changes token
	// ([RealtimeBinding.CreateChangesToken]).
	AccessToken string
	// GetAccessToken is asked for a token before every connect, 60 s before the token's exp and
	// on a token_expired notice. An error keeps the current token.
	GetAccessToken func(ctx context.Context) (string, error)
	// Vsn is the Phoenix serializer: "1.0.0" (JSON objects) or "2.0.0" (JSON arrays, the
	// default).
	Vsn string
	// HeartbeatInterval defaults to 25 s.
	HeartbeatInterval time.Duration
	// Dial opens a WebSocket; the default is a small RFC 6455 client of the standard library
	// (ws:// and wss://, text frames).
	Dial func(ctx context.Context, url string) (RealtimeSocket, error)
	// OnError gets the errors of the connection: a close of the socket, a missed heartbeat.
	// Fatal ones (kicked, key_rotated) end every channel and nothing reconnects.
	OnError func(*RealtimeChangesError)
}

// RealtimeChannelOptions configures a [RealtimeChannel].
type RealtimeChannelOptions struct {
	// Database names the database resource; needed only when the environment has more than one
	// realtime database.
	Database string
	// After is a cursor to resume after (a [DatabaseChange].Cursor of an earlier session).
	After string
}

// PostgresChangesFilter is a postgres_changes binding with Supabase's names: Event INSERT,
// UPDATE, DELETE or * (default), Schema (default public), Table (every realtime table when
// empty) and Filter (column=op.value with eq, neq, lt, lte, gt, gte, in.(a,b)).
type PostgresChangesFilter struct {
	Event  string
	Schema string
	Table  string
	Filter string
}

// RealtimeSystemNotice is a system notice of the server: Code subscribed, refetch (Reason),
// token_expired, rate_limited (Dropped), checks_behind, …; Payload holds every field as sent.
type RealtimeSystemNotice struct {
	Status  string
	Code    string
	Message string
	Reason  string
	Dropped int
	Payload map[string]any
}

// RealtimeChannelStatus is the state of a subscription, as realtime-js names it.
type RealtimeChannelStatus string

// The statuses a [RealtimeChannel]'s subscribe callback gets.
const (
	RealtimeSubscribed   RealtimeChannelStatus = "SUBSCRIBED"
	RealtimeChannelError RealtimeChannelStatus = "CHANNEL_ERROR"
	RealtimeClosed       RealtimeChannelStatus = "CLOSED"
)

// RealtimeChangesError is an error of a realtime connection or channel. Kind is
// heartbeat_timeout, kicked, key_rotated, slow_consumer, join_timeout, connection_lost (socket
// closes), a join error's reason prefix (unknown_table, rate_limited, …) or the code of the
// notice before a channel was closed.
type RealtimeChangesError struct {
	Kind    string
	Message string
	// Code is the WebSocket close code, 0 when no close caused it.
	Code int
	// Fatal: the client does not reconnect (kicked, key_rotated).
	Fatal bool
}

func (e *RealtimeChangesError) Error() string {
	if e.Message == "" {
		return "realtime changes: " + e.Kind
	}
	return "realtime changes: " + e.Kind + ": " + e.Message
}

var (
	realtimeDelays          = []time.Duration{time.Second, 2 * time.Second, 5 * time.Second, 10 * time.Second}
	realtimeCloseKinds      = map[int]string{4000: "heartbeat_timeout", 4001: "kicked", 4003: "key_rotated", 4008: "slow_consumer", 4009: "join_timeout"}
	realtimeTransientJoin   = map[string]bool{"rate_limited": true, "unavailable": true}
	realtimeRejoinAfterKind = map[string]bool{"identity_changed": true, "checks_behind": true, "unavailable": true}
)

const realtimeRefreshMargin = 60 * time.Second

func realtimeBackoff(tries int) time.Duration {
	return realtimeDelays[min(tries, len(realtimeDelays)-1)]
}

type realtimeTimer struct {
	cancel func()
	live   bool
}

type realtimeBinding struct {
	filter   PostgresChangesFilter
	callback func(DatabaseChange)
	id       int
	hasID    bool
}

type realtimeChannelState int

const (
	channelIdle realtimeChannelState = iota
	channelJoining
	channelJoined
	channelErrored
	channelLeaving
	channelClosed
)

// RealtimeChannel is a channel realtime:<name> of a [RealtimeClient]: add bindings with
// OnPostgresChanges and OnSystem, then Subscribe. Its methods are safe for concurrent use;
// callbacks run one at a time on the client's goroutine.
type RealtimeChannel struct {
	client *RealtimeClient
	name   string
	topic  string
	opts   RealtimeChannelOptions

	// mu guards cursor, bindings and systems.
	mu       sync.Mutex
	cursor   string
	bindings []*realtimeBinding
	systems  []func(RealtimeSystemNotice)

	// Loop goroutine only.
	state    realtimeChannelState
	joinRef  string
	leaveRef string
	tries    int
	lastCode string
	rejoin   *realtimeTimer
	status   func(RealtimeChannelStatus, *RealtimeChangesError)
}

// RealtimeClient is a connection to the realtime listener of an environment
// (wss://<api host>/realtime/v1) with its public key (rtpk_…). One socket carries every channel;
// it reconnects with backoff (1, 2, 5, 10 s) and rejoins each channel after its last cursor.
// Safe for concurrent use; callbacks run one at a time on the client's own goroutine, so they
// may call the client's methods.
//
//	client := opngw.NewRealtimeClient("wss://api.example.com/realtime/v1", tok.PublicKey,
//		opngw.RealtimeClientOptions{AccessToken: tok.Token})
//	client.Channel("todos", opngw.RealtimeChannelOptions{Database: "app"}).
//		OnPostgresChanges(opngw.PostgresChangesFilter{Table: "todos"}, func(c opngw.DatabaseChange) {
//			log.Println(c.Type, c.Record)
//		}).
//		Subscribe(nil)
type RealtimeClient struct {
	endpoint string
	opts     RealtimeClientOptions

	// Test hooks.
	schedule func(kind string, d time.Duration, f func()) (cancel func())
	now      func() time.Time

	mu      sync.Mutex
	queue   []func()
	running bool

	// Loop goroutine only.
	token      string
	channels   []*RealtimeChannel
	socket     RealtimeSocket
	stop       context.CancelFunc
	connected  bool
	connecting bool
	generation int
	ref        int
	tries      int
	beatRef    string
	heartbeat  *realtimeTimer
	reconnect  *realtimeTimer
	refresh    *realtimeTimer
	refreshing bool
}

// NewRealtimeClient returns a client of the realtime listener at url (wss://<api
// host>/realtime/v1; /websocket is added) for the environment's public key. It connects when
// the first channel subscribes.
func NewRealtimeClient(rawURL, apiKey string, opts RealtimeClientOptions) *RealtimeClient {
	if opts.Vsn == "" {
		opts.Vsn = "2.0.0"
	}
	if opts.HeartbeatInterval <= 0 {
		opts.HeartbeatInterval = 25 * time.Second
	}
	if opts.Dial == nil {
		opts.Dial = dialRealtime
	}
	base := strings.TrimRight(rawURL, "/")
	if !strings.HasSuffix(base, "/websocket") {
		base += "/websocket"
	}
	sep := "?"
	if strings.Contains(base, "?") {
		sep = "&"
	}
	return &RealtimeClient{
		endpoint: base + sep + "apikey=" + url.QueryEscape(apiKey) + "&vsn=" + opts.Vsn,
		opts:     opts,
		token:    opts.AccessToken,
		schedule: func(_ string, d time.Duration, f func()) func() {
			t := time.AfterFunc(d, f)
			return func() { t.Stop() }
		},
		now: time.Now,
	}
}

// Endpoint is the socket URL with apikey and vsn.
func (c *RealtimeClient) Endpoint() string { return c.endpoint }

// Channel returns a channel realtime:<name>; add bindings, then Subscribe.
func (c *RealtimeClient) Channel(name string, opts RealtimeChannelOptions) *RealtimeChannel {
	return &RealtimeChannel{client: c, name: name, topic: "realtime:" + name, opts: opts, cursor: opts.After}
}

// SetAuth replaces the token: it goes to every joined channel (access_token) and to later joins.
func (c *RealtimeClient) SetAuth(token string) {
	c.post(func() { c.setAuth(token) })
}

// Disconnect closes the socket; every channel ends (CLOSED) and nothing reconnects.
func (c *RealtimeClient) Disconnect() {
	c.post(c.disconnect)
}

// post runs f on the client's goroutine, after everything posted before.
func (c *RealtimeClient) post(f func()) {
	c.mu.Lock()
	c.queue = append(c.queue, f)
	if !c.running {
		c.running = true
		go c.drain()
	}
	c.mu.Unlock()
}

func (c *RealtimeClient) drain() {
	for {
		c.mu.Lock()
		if len(c.queue) == 0 {
			c.running = false
			c.mu.Unlock()
			return
		}
		f := c.queue[0]
		c.queue = c.queue[1:]
		c.mu.Unlock()
		f()
	}
}

// sync waits until everything posted so far ran (tests).
func (c *RealtimeClient) sync() {
	done := make(chan struct{})
	c.post(func() { close(done) })
	<-done
}

func (c *RealtimeClient) setTimer(kind string, d time.Duration, f func()) *realtimeTimer {
	t := &realtimeTimer{live: true}
	t.cancel = c.schedule(kind, d, func() {
		c.post(func() {
			if t.live {
				t.live = false
				f()
			}
		})
	})
	return t
}

func stopTimer(t **realtimeTimer) {
	if *t != nil {
		(*t).live = false
		(*t).cancel()
		*t = nil
	}
}

// OnPostgresChanges calls callback with every change of the binding's tables the subscriber may
// read.
func (ch *RealtimeChannel) OnPostgresChanges(filter PostgresChangesFilter, callback func(DatabaseChange)) *RealtimeChannel {
	ch.mu.Lock()
	ch.bindings = append(ch.bindings, &realtimeBinding{filter: filter, callback: callback})
	ch.mu.Unlock()
	return ch
}

// OnSystem calls callback with every system notice of the channel (refetch: reload the data).
func (ch *RealtimeChannel) OnSystem(callback func(RealtimeSystemNotice)) *RealtimeChannel {
	ch.mu.Lock()
	ch.systems = append(ch.systems, callback)
	ch.mu.Unlock()
	return ch
}

// Subscribe joins the channel, connecting the client when needed; callback (may be nil) gets
// every status change.
func (ch *RealtimeChannel) Subscribe(callback func(RealtimeChannelStatus, *RealtimeChangesError)) *RealtimeChannel {
	ch.client.post(func() {
		if callback != nil {
			ch.status = callback
		}
		ch.client.join(ch)
	})
	return ch
}

// Unsubscribe leaves the channel: phx_leave, then CLOSED.
func (ch *RealtimeChannel) Unsubscribe() {
	ch.client.post(func() { ch.client.leave(ch) })
}

// Cursor is the last cursor received (or the After option); a rejoin resumes after it. Empty:
// none.
func (ch *RealtimeChannel) Cursor() string {
	ch.mu.Lock()
	defer ch.mu.Unlock()
	return ch.cursor
}

// Name is the channel's name (its topic without realtime:).
func (ch *RealtimeChannel) Name() string { return ch.name }

func (ch *RealtimeChannel) setCursor(cursor string) {
	ch.mu.Lock()
	ch.cursor = cursor
	ch.mu.Unlock()
}

func (ch *RealtimeChannel) emit(status RealtimeChannelStatus, err *RealtimeChangesError) {
	if ch.status != nil {
		ch.status(status, err)
	}
}

func (ch *RealtimeChannel) joinPayload(token string) map[string]any {
	ch.mu.Lock()
	defer ch.mu.Unlock()
	bindings := make([]any, 0, len(ch.bindings))
	for _, b := range ch.bindings {
		event, schema := b.filter.Event, b.filter.Schema
		if event == "" {
			event = "*"
		}
		if schema == "" {
			schema = "public"
		}
		m := map[string]any{"event": event, "schema": schema}
		if b.filter.Table != "" {
			m["table"] = b.filter.Table
		}
		if b.filter.Filter != "" {
			m["filter"] = b.filter.Filter
		}
		bindings = append(bindings, m)
	}
	config := map[string]any{"postgres_changes": bindings}
	opngw := map[string]any{}
	if ch.opts.Database != "" {
		opngw["database"] = ch.opts.Database
	}
	if ch.cursor != "" {
		opngw["after"] = ch.cursor
	}
	if len(opngw) > 0 {
		config["opngw"] = opngw
	}
	payload := map[string]any{"config": config}
	if token != "" {
		payload["access_token"] = token
	}
	return payload
}

// --- the client's goroutine ---------------------------------------------------------------------

func (c *RealtimeClient) nextRef() string {
	c.ref++
	return strconv.Itoa(c.ref)
}

func (c *RealtimeClient) push(joinRef any, ref, topic, event string, payload any) {
	if c.socket == nil {
		return
	}
	var frame any
	if c.opts.Vsn == "1.0.0" {
		frame = map[string]any{"join_ref": joinRef, "ref": ref, "topic": topic, "event": event, "payload": payload}
	} else {
		frame = []any{joinRef, ref, topic, event, payload}
	}
	data, err := json.Marshal(frame)
	if err != nil {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	// A failed write shows as a close of the socket.
	_ = c.socket.Write(ctx, string(data))
}

func (c *RealtimeClient) sendJoin(ch *RealtimeChannel) {
	ch.state = channelJoining
	ch.joinRef = c.nextRef()
	c.push(ch.joinRef, ch.joinRef, ch.topic, "phx_join", ch.joinPayload(c.token))
}

func (c *RealtimeClient) setAuth(token string) {
	if token == c.token {
		return
	}
	c.token = token
	if token == "" || !c.connected {
		return
	}
	for _, ch := range c.channels {
		if ch.state == channelJoined {
			c.push(ch.joinRef, c.nextRef(), ch.topic, "access_token", map[string]any{"access_token": token})
		}
	}
}

func (c *RealtimeClient) join(ch *RealtimeChannel) {
	found := false
	for _, x := range c.channels {
		found = found || x == ch
	}
	if !found {
		c.channels = append(c.channels, ch)
	}
	stopTimer(&ch.rejoin)
	ch.state = channelJoining
	if c.connected {
		c.sendJoin(ch)
	} else {
		c.connect()
	}
}

func (c *RealtimeClient) leave(ch *RealtimeChannel) {
	stopTimer(&ch.rejoin)
	if ch.state == channelJoined && c.connected {
		ch.state = channelLeaving
		ch.leaveRef = c.nextRef()
		c.push(ch.joinRef, ch.leaveRef, ch.topic, "phx_leave", map[string]any{})
		return
	}
	c.end(ch, nil)
}

func (c *RealtimeClient) remove(ch *RealtimeChannel) {
	for i, x := range c.channels {
		if x == ch {
			c.channels = append(c.channels[:i:i], c.channels[i+1:]...)
			return
		}
	}
}

func (c *RealtimeClient) end(ch *RealtimeChannel, err *RealtimeChangesError) {
	c.remove(ch)
	ch.state = channelClosed
	ch.emit(RealtimeClosed, err)
}

func (c *RealtimeClient) cancelTimers() {
	stopTimer(&c.heartbeat)
	stopTimer(&c.reconnect)
	stopTimer(&c.refresh)
}

// dropSocket forgets the socket: whatever it still reports is ignored.
func (c *RealtimeClient) dropSocket() RealtimeSocket {
	c.generation++
	socket := c.socket
	if c.stop != nil {
		c.stop()
		c.stop = nil
	}
	c.socket = nil
	c.connected = false
	c.connecting = false
	c.beatRef = ""
	stopTimer(&c.heartbeat)
	return socket
}

func closeSocket(socket RealtimeSocket, code int, reason string) {
	if socket != nil {
		go func() { _ = socket.Close(code, reason) }()
	}
}

func (c *RealtimeClient) disconnect() {
	c.cancelTimers()
	closeSocket(c.dropSocket(), 1000, "client disconnect")
	channels := c.channels
	c.channels = nil
	for _, ch := range channels {
		stopTimer(&ch.rejoin)
		ch.state = channelClosed
		ch.emit(RealtimeClosed, nil)
	}
}

// fetchToken asks GetAccessToken off the client's goroutine, then runs then with the result on
// it (ok false: no token came).
func (c *RealtimeClient) fetchToken(then func(token string, ok bool)) {
	get := c.opts.GetAccessToken
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
		defer cancel()
		token, err := get(ctx)
		c.post(func() { then(token, err == nil) })
	}()
}

func (c *RealtimeClient) scheduleRefresh() {
	stopTimer(&c.refresh)
	if c.opts.GetAccessToken == nil || c.token == "" {
		return
	}
	exp, ok := jwtExpiry(c.token)
	if !ok {
		return
	}
	delay := max(time.Unix(exp, 0).Add(-realtimeRefreshMargin).Sub(c.now()), 0)
	c.refresh = c.setTimer("refresh", delay, c.refreshToken)
}

func (c *RealtimeClient) refreshToken() {
	if c.refreshing || c.opts.GetAccessToken == nil {
		return
	}
	c.refreshing = true
	c.fetchToken(func(token string, ok bool) {
		c.refreshing = false
		if ok {
			c.setAuth(token)
		}
		c.scheduleRefresh()
	})
}

func (c *RealtimeClient) connect() {
	if c.connecting || c.connected {
		return
	}
	c.connecting = true
	stopTimer(&c.reconnect)
	c.generation++
	generation := c.generation
	dial := func() {
		ctx, stop := context.WithCancel(context.Background())
		go func() {
			dialCtx, cancel := context.WithTimeout(ctx, 30*time.Second)
			socket, err := c.opts.Dial(dialCtx, c.endpoint)
			cancel()
			c.post(func() {
				if generation != c.generation {
					stop()
					if err == nil {
						closeSocket(socket, 1000, "client disconnect")
					}
					return
				}
				if err != nil {
					stop()
					c.closed(generation, 1006, err.Error())
					return
				}
				c.socket, c.stop = socket, stop
				c.opened()
				go c.read(ctx, socket, generation)
			})
		}()
	}
	if c.opts.GetAccessToken == nil {
		dial()
		return
	}
	c.fetchToken(func(token string, ok bool) {
		if generation != c.generation {
			return
		}
		if ok {
			c.token = token
		}
		c.scheduleRefresh()
		dial()
	})
}

func (c *RealtimeClient) read(ctx context.Context, socket RealtimeSocket, generation int) {
	for {
		text, err := socket.Read(ctx)
		if err != nil {
			code, reason := 1006, err.Error()
			var status interface{ CloseStatus() (int, string) }
			if errors.As(err, &status) {
				code, reason = status.CloseStatus()
			}
			c.post(func() { c.closed(generation, code, reason) })
			return
		}
		c.post(func() {
			if generation == c.generation {
				c.message(text)
			}
		})
	}
}

func (c *RealtimeClient) opened() {
	c.connecting = false
	c.connected = true
	c.tries = 0
	c.armHeartbeat()
	for _, ch := range c.channels {
		if ch.state == channelJoining {
			c.sendJoin(ch)
		}
	}
}

func (c *RealtimeClient) armHeartbeat() {
	stopTimer(&c.heartbeat)
	c.heartbeat = c.setTimer("heartbeat", c.opts.HeartbeatInterval, func() {
		c.heartbeat = nil
		c.beat()
	})
}

func (c *RealtimeClient) beat() {
	if !c.connected {
		return
	}
	if c.beatRef != "" {
		c.onError(&RealtimeChangesError{Kind: "heartbeat_timeout", Message: "no reply to the last heartbeat"})
		closeSocket(c.dropSocket(), 1000, "heartbeat_timeout")
		c.lost()
		return
	}
	c.beatRef = c.nextRef()
	c.push(nil, c.beatRef, "phoenix", "heartbeat", map[string]any{})
	c.armHeartbeat()
}

func (c *RealtimeClient) onError(err *RealtimeChangesError) {
	if c.opts.OnError != nil {
		c.opts.OnError(err)
	}
}

func (c *RealtimeClient) closed(generation, code int, reason string) {
	if generation != c.generation {
		return
	}
	c.dropSocket()
	kind, ok := realtimeCloseKinds[code]
	if !ok {
		kind = "connection_lost"
	}
	if reason == "" {
		reason = fmt.Sprintf("the realtime socket closed (%d)", code)
	}
	err := &RealtimeChangesError{Kind: kind, Message: reason, Code: code, Fatal: kind == "kicked" || kind == "key_rotated"}
	c.onError(err)
	if err.Fatal {
		c.cancelTimers()
		channels := c.channels
		c.channels = nil
		for _, ch := range channels {
			stopTimer(&ch.rejoin)
			ch.state = channelClosed
			ch.emit(RealtimeClosed, err)
		}
		return
	}
	c.lost()
}

// lost: the socket is gone without a fatal reason; everything rejoins on the next one.
func (c *RealtimeClient) lost() {
	for _, ch := range append([]*RealtimeChannel(nil), c.channels...) {
		if ch.state == channelLeaving {
			c.end(ch, nil)
			continue
		}
		stopTimer(&ch.rejoin)
		ch.state = channelJoining
	}
	if len(c.channels) == 0 {
		return
	}
	delay := realtimeBackoff(c.tries)
	c.tries++
	stopTimer(&c.reconnect)
	c.reconnect = c.setTimer("reconnect", delay, func() {
		c.reconnect = nil
		c.connect()
	})
}

type realtimeFrame struct {
	joinRef, ref, topic, event string
	hasJoinRef                 bool
	payload                    map[string]any
}

func realtimeRef(v any) (string, bool) {
	switch r := v.(type) {
	case string:
		return r, true
	case float64:
		return strconv.FormatFloat(r, 'f', -1, 64), true
	}
	return "", false
}

func (c *RealtimeClient) decode(text string) (realtimeFrame, bool) {
	var value any
	if json.Unmarshal([]byte(text), &value) != nil {
		return realtimeFrame{}, false
	}
	var parts []any
	if c.opts.Vsn == "1.0.0" {
		o, ok := value.(map[string]any)
		if !ok {
			return realtimeFrame{}, false
		}
		parts = []any{o["join_ref"], o["ref"], o["topic"], o["event"], o["payload"]}
	} else {
		a, ok := value.([]any)
		if !ok || len(a) != 5 {
			return realtimeFrame{}, false
		}
		parts = a
	}
	topic, ok1 := parts[2].(string)
	event, ok2 := parts[3].(string)
	if !ok1 || !ok2 {
		return realtimeFrame{}, false
	}
	f := realtimeFrame{topic: topic, event: event}
	f.joinRef, f.hasJoinRef = realtimeRef(parts[0])
	f.ref, _ = realtimeRef(parts[1])
	f.payload, _ = parts[4].(map[string]any)
	if f.payload == nil {
		f.payload = map[string]any{}
	}
	return f, true
}

func (c *RealtimeClient) message(text string) {
	f, ok := c.decode(text)
	if !ok {
		return
	}
	if f.topic == "phoenix" {
		if f.event == "phx_reply" && f.ref == c.beatRef {
			c.beatRef = ""
		}
		return
	}
	var ch *RealtimeChannel
	for _, x := range c.channels {
		if x.topic == f.topic {
			ch = x
			break
		}
	}
	if ch == nil || (f.hasJoinRef && f.joinRef != ch.joinRef) {
		return
	}
	switch f.event {
	case "phx_reply":
		c.reply(ch, f.ref, f.payload)
	case "postgres_changes":
		c.change(ch, f.payload)
	case "system":
		c.notice(ch, f.payload)
	case "phx_close":
		c.serverClose(ch)
	}
}

func (c *RealtimeClient) reply(ch *RealtimeChannel, ref string, payload map[string]any) {
	if ch.state == channelLeaving && ref == ch.leaveRef {
		c.end(ch, nil)
		return
	}
	if ch.state != channelJoining || ref != ch.joinRef {
		return
	}
	response, _ := payload["response"].(map[string]any)
	if payload["status"] == "ok" {
		echoed, _ := response["postgres_changes"].([]any)
		ch.mu.Lock()
		for i, b := range ch.bindings {
			b.hasID = false
			if i < len(echoed) {
				if e, ok := echoed[i].(map[string]any); ok {
					if id, ok := e["id"].(float64); ok {
						b.id, b.hasID = int(id), true
					}
				}
			}
		}
		ch.mu.Unlock()
		ch.state = channelJoined
		ch.tries = 0
		ch.lastCode = ""
		ch.emit(RealtimeSubscribed, nil)
		return
	}
	reason, _ := response["reason"].(string)
	if reason == "" {
		reason = "join refused"
	}
	kind, _, _ := strings.Cut(reason, ":")
	err := &RealtimeChangesError{Kind: strings.TrimSpace(kind), Message: reason}
	if realtimeTransientJoin[err.Kind] {
		ch.state = channelErrored
		ch.emit(RealtimeChannelError, err)
		c.scheduleRejoin(ch)
		return
	}
	c.remove(ch)
	ch.state = channelClosed
	ch.emit(RealtimeChannelError, err)
}

func (c *RealtimeClient) scheduleRejoin(ch *RealtimeChannel) {
	delay := realtimeBackoff(ch.tries)
	ch.tries++
	stopTimer(&ch.rejoin)
	ch.rejoin = c.setTimer("rejoin:"+ch.name, delay, func() {
		ch.rejoin = nil
		if ch.state != channelErrored {
			return
		}
		ch.state = channelJoining
		if c.connected {
			c.sendJoin(ch)
		} else {
			c.connect()
		}
	})
}

func (c *RealtimeClient) change(ch *RealtimeChannel, payload map[string]any) {
	if ch.state != channelJoined {
		return
	}
	data, _ := payload["data"].(map[string]any)
	ids, _ := payload["ids"].([]any)
	var matched []func(DatabaseChange)
	ch.mu.Lock()
	if cursor, ok := data["cursor"].(string); ok {
		ch.cursor = cursor
	}
	for _, b := range ch.bindings {
		if !b.hasID {
			continue
		}
		for _, id := range ids {
			if n, ok := id.(float64); ok && int(n) == b.id {
				matched = append(matched, b.callback)
				break
			}
		}
	}
	ch.mu.Unlock()
	if len(matched) == 0 {
		return
	}
	change := realtimeChangeOf(data, ch.opts.Database)
	for _, callback := range matched {
		callback(change)
	}
}

// realtimeChangeOf is the DatabaseChange of a postgres_changes frame's data (see
// testdata/realtime-changes/README.md).
func realtimeChangeOf(data map[string]any, database string) DatabaseChange {
	text := func(k string) string { s, _ := data[k].(string); return s }
	row := func(k string) map[string]any { m, _ := data[k].(map[string]any); return m }
	cursor := text("cursor")
	c := DatabaseChange{
		ID:              cursor,
		Cursor:          cursor,
		Database:        database,
		Engine:          "sqlite",
		Type:            text("type"),
		Schema:          text("schema"),
		Table:           text("table"),
		CommitTimestamp: text("commit_timestamp"),
		Record:          row("record"),
		OldRecord:       row("old_record"),
	}
	if database != "" {
		c.ID = database + ":" + cursor
	}
	if strings.Contains(cursor, "-") {
		c.Engine = "postgres"
	}
	if tooLarge, _ := data["too_large"].(bool); tooLarge {
		c.TooLarge = true
	}
	return c
}

func (c *RealtimeClient) notice(ch *RealtimeChannel, payload map[string]any) {
	text := func(k string) string { s, _ := payload[k].(string); return s }
	n := RealtimeSystemNotice{Status: text("status"), Code: text("code"), Message: text("message"), Reason: text("reason"), Payload: payload}
	if d, ok := payload["dropped"].(float64); ok {
		n.Dropped = int(d)
	}
	ch.lastCode = n.Code
	ch.mu.Lock()
	systems := slices.Clone(ch.systems)
	ch.mu.Unlock()
	for _, cb := range systems {
		cb(n)
	}
	if n.Code == "refetch" && n.Reason != "truncate" {
		ch.setCursor("")
	}
	if n.Code == "token_expired" {
		c.refreshToken()
	}
}

func (c *RealtimeClient) serverClose(ch *RealtimeChannel) {
	if ch.state == channelLeaving {
		c.end(ch, nil)
		return
	}
	kind := ch.lastCode
	if kind == "" {
		kind = "closed"
	}
	err := &RealtimeChangesError{Kind: kind, Message: "the server closed " + ch.topic + " (" + kind + ")"}
	if !realtimeRejoinAfterKind[kind] && (kind != "token_expired" || c.opts.GetAccessToken == nil) {
		c.end(ch, err)
		return
	}
	ch.state = channelErrored
	ch.emit(RealtimeClosed, err)
	c.scheduleRejoin(ch)
}

// jwtExpiry is the exp (Unix seconds) of a JWT, if it has one.
func jwtExpiry(token string) (int64, bool) {
	parts := strings.Split(token, ".")
	if len(parts) < 2 {
		return 0, false
	}
	data, err := base64.RawURLEncoding.DecodeString(strings.TrimRight(parts[1], "="))
	if err != nil {
		return 0, false
	}
	var body struct {
		Exp *float64 `json:"exp"`
	}
	if json.Unmarshal(data, &body) != nil || body.Exp == nil {
		return 0, false
	}
	return int64(*body.Exp), true
}
