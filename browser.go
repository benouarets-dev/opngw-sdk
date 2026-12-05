package opngw

// Headless browsers like Cloudflare Browser Rendering (opngw ADR-0130 "Browser Run"): sessions
// of a Chromium on the environment's runners, reached over the Chrome DevTools Protocol
// (puppeteer.connect, Playwright's connectOverCDP, chromedp), and the quick actions (content,
// screenshot, pdf, markdown, snapshot, scrape, json, links, accessibilityTree) with Cloudflare's
// bodies and answers.

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
)

// Limits of a browser binding (ADR-0130).
const (
	// BrowserMinKeepAlive and BrowserMaxKeepAlive bound Acquire's keep-alive.
	BrowserMinKeepAlive = 10 * time.Second
	BrowserMaxKeepAlive = 20 * time.Minute
)

// maxQuickAnswer bounds a quick action's answer (screenshots and PDFs included).
const maxQuickAnswer = 64 << 20

// Browser is a browser binding (kind browser), like Cloudflare's browser binding. It is safe
// for concurrent use.
//
//	b, err := env.Browser("browser")
//	id, err := b.Acquire(ctx, 0)
//	ws, err := b.WebSocketURL(id) // chromedp.NewRemoteAllocator(ctx, ws)
//	html, err := b.Content(ctx, map[string]any{"url": "https://example.com"})
type Browser struct {
	env      *Env
	name     string
	override string
}

// BrowserSession is an open browser session (Sessions, GetSession). Times are milliseconds
// since the epoch; ConnectionID is empty while no client is connected.
type BrowserSession struct {
	SessionID           string `json:"sessionId"`
	StartTime           int64  `json:"startTime"`
	ConnectionID        string `json:"connectionId,omitempty"`
	ConnectionStartTime int64  `json:"connectionStartTime,omitempty"`
}

// BrowserHistoryEntry is a recent session that has ended (History).
type BrowserHistoryEntry struct {
	SessionID       string `json:"sessionId"`
	StartTime       int64  `json:"startTime"`
	EndTime         int64  `json:"endTime"`
	CloseReason     int    `json:"closeReason"`
	CloseReasonText string `json:"closeReasonText"`
}

// BrowserLimits are the binding's limits now (Limits).
type BrowserLimits struct {
	// ActiveSessions are the ids of the open sessions.
	ActiveSessions             []string
	MaxConcurrentSessions      int
	AllowedBrowserAcquisitions int
	// TimeUntilNextAllowedBrowserAcquisition is 0 when a session can be acquired now.
	TimeUntilNextAllowedBrowserAcquisition time.Duration
}

// QuickActionResponse is a quick action's raw answer: Cloudflare's JSON envelope, or the bytes
// of a screenshot or PDF.
type QuickActionResponse struct {
	Status int
	Header http.Header
	Body   []byte
}

// ScrapedAttribute is an attribute of a scraped element.
type ScrapedAttribute struct {
	Name  string `json:"name"`
	Value string `json:"value"`
}

// ScrapedElement is one element a selector of Scrape matched.
type ScrapedElement struct {
	Text       string             `json:"text"`
	HTML       string             `json:"html"`
	Attributes []ScrapedAttribute `json:"attributes"`
	Height     float64            `json:"height"`
	Width      float64            `json:"width"`
	Top        float64            `json:"top"`
	Left       float64            `json:"left"`
}

// ScrapeResult is what one of Scrape's selectors matched.
type ScrapeResult struct {
	Selector string           `json:"selector"`
	Results  []ScrapedElement `json:"results"`
}

// Browser returns the browser binding of that name (opngw ADR-0130). It fails with
// ErrBindingNotFound or ErrWrongKind.
func (e *Env) Browser(name string) (*Browser, error) {
	b, err := e.binding(name, KindBrowser, func(c BindingConfig) (any, error) {
		return &Browser{env: e, name: name, override: c.URL}, nil
	})
	if err != nil {
		return nil, err
	}
	return b.(*Browser), nil
}

// Name returns the binding's name.
func (b *Browser) Name() string { return b.name }

func (b *Browser) base() (*rpc, string, error) {
	r, err := b.env.rpc(b.name, b.override)
	if err != nil {
		return nil, "", err
	}
	return r, r.base + "/v1/browser/" + url.PathEscape(b.name), nil
}

// do sends one call of the binding; a non-success answer becomes an *Error.
func (b *Browser) do(ctx context.Context, method, rest string, body []byte, out any) (int, error) {
	r, base, err := b.base()
	if err != nil {
		return 0, err
	}
	req := call{binding: b.name, method: method, url: base + rest}
	if body != nil {
		req.header = http.Header{"Content-Type": {"application/json"}}
		req.body = bytes.NewReader(body)
		req.length = int64(len(body))
	}
	res, err := r.do(ctx, req)
	if err != nil {
		return 0, err
	}
	if res.StatusCode >= 300 {
		return res.StatusCode, responseError(res, req)
	}
	return res.StatusCode, decodeJSON(res, b.name, out)
}

func sessionPath(id string) string { return "/v1/devtools/browser/" + url.PathEscape(id) }

// Acquire opens a session and returns its id; keepAlive (10 s to 20 min, 0 for the default of
// one minute) is how long it stays open without a connected client.
func (b *Browser) Acquire(ctx context.Context, keepAlive time.Duration) (string, error) {
	rest := "/v1/devtools/browser"
	if keepAlive != 0 {
		if keepAlive < BrowserMinKeepAlive || keepAlive > BrowserMaxKeepAlive {
			return "", invalid(b.name, "keep_alive must be between 10 s and 20 min")
		}
		rest += "?keep_alive=" + strconv.FormatInt(keepAlive.Milliseconds(), 10)
	}
	var out struct {
		SessionID string `json:"sessionId"`
	}
	if _, err := b.do(ctx, http.MethodPost, rest, nil, &out); err != nil {
		return "", err
	}
	return out.SessionID, nil
}

// Sessions returns the open sessions.
func (b *Browser) Sessions(ctx context.Context) ([]BrowserSession, error) {
	var out struct {
		Sessions []BrowserSession `json:"sessions"`
	}
	if _, err := b.do(ctx, http.MethodGet, "/v1/sessions", nil, &out); err != nil {
		return nil, err
	}
	return out.Sessions, nil
}

// History returns the recent sessions that have ended.
func (b *Browser) History(ctx context.Context) ([]BrowserHistoryEntry, error) {
	var out struct {
		History []BrowserHistoryEntry `json:"history"`
	}
	if _, err := b.do(ctx, http.MethodGet, "/v1/history", nil, &out); err != nil {
		return nil, err
	}
	return out.History, nil
}

// Limits returns the binding's limits now.
func (b *Browser) Limits(ctx context.Context) (BrowserLimits, error) {
	var out struct {
		ActiveSessions []struct {
			ID string `json:"id"`
		} `json:"activeSessions"`
		MaxConcurrentSessions                  int   `json:"maxConcurrentSessions"`
		AllowedBrowserAcquisitions             int   `json:"allowedBrowserAcquisitions"`
		TimeUntilNextAllowedBrowserAcquisition int64 `json:"timeUntilNextAllowedBrowserAcquisition"`
	}
	if _, err := b.do(ctx, http.MethodGet, "/v1/limits", nil, &out); err != nil {
		return BrowserLimits{}, err
	}
	l := BrowserLimits{
		ActiveSessions:                         []string{},
		MaxConcurrentSessions:                  out.MaxConcurrentSessions,
		AllowedBrowserAcquisitions:             out.AllowedBrowserAcquisitions,
		TimeUntilNextAllowedBrowserAcquisition: time.Duration(out.TimeUntilNextAllowedBrowserAcquisition) * time.Millisecond,
	}
	for _, s := range out.ActiveSessions {
		l.ActiveSessions = append(l.ActiveSessions, s.ID)
	}
	return l, nil
}

// GetSession returns the session of that id, or nil when there is none.
func (b *Browser) GetSession(ctx context.Context, id string) (*BrowserSession, error) {
	var out BrowserSession
	status, err := b.do(ctx, http.MethodGet, sessionPath(id), nil, &out)
	if err != nil {
		if e, ok := err.(*Error); ok && status == http.StatusNotFound && e.Code != "binding_not_found" {
			return nil, nil
		}
		return nil, err
	}
	return &out, nil
}

// CloseSession closes the session of that id and returns "closing" or "closed".
func (b *Browser) CloseSession(ctx context.Context, id string) (string, error) {
	var out struct {
		Status string `json:"status"`
	}
	if _, err := b.do(ctx, http.MethodDelete, sessionPath(id), nil, &out); err != nil {
		return "", err
	}
	return out.Status, nil
}

// WebSocketURL returns the session's Chrome DevTools Protocol WebSocket (ws:// or wss://), for
// puppeteer.connect({browserWSEndpoint}), Playwright's connectOverCDP or chromedp.
func (b *Browser) WebSocketURL(id string) (string, error) {
	_, base, err := b.base()
	if err != nil {
		return "", err
	}
	switch {
	case strings.HasPrefix(base, "https://"):
		base = "wss://" + strings.TrimPrefix(base, "https://")
	case strings.HasPrefix(base, "http://"):
		base = "ws://" + strings.TrimPrefix(base, "http://")
	}
	return base + sessionPath(id), nil
}

// LiveView is a signed Live View URL of a session (opngw ADR-0130 L2, Cloudflare's getLiveView
// shape): the console's page that shows it; treat it as a credential.
type LiveView struct {
	LiveViewURL         string `json:"liveViewUrl"`
	DevtoolsFrontendURL string `json:"devtoolsFrontendUrl"`
	// ExpiresAt is in Unix milliseconds: until then the URL may be used to connect.
	ExpiresAt int64 `json:"expiresAt"`
}

// LiveViewOptions choose the target, the mode ("view", the default, or "interactive") and how
// long the URL may be used to connect (0: 5 minutes; at most an hour).
type LiveViewOptions struct {
	TargetID  string
	Mode      string
	ExpiresIn time.Duration
}

// LiveViewURL returns a signed Live View URL of the session; "interactive" lets its holder drive
// the page (audited).
func (b *Browser) LiveViewURL(ctx context.Context, id string, opts LiveViewOptions) (*LiveView, error) {
	mode := opts.Mode
	if mode == "" {
		mode = "view"
	}
	if mode != "view" && mode != "interactive" {
		return nil, invalid(b.name, "mode is view or interactive")
	}
	if opts.ExpiresIn < 0 || opts.ExpiresIn > time.Hour {
		return nil, invalid(b.name, "the URL lives at most an hour")
	}
	query := url.Values{"mode": {mode}}
	if opts.TargetID != "" {
		query.Set("target_id", opts.TargetID)
	}
	if opts.ExpiresIn > 0 {
		query.Set("expires_in_ms", strconv.FormatInt(opts.ExpiresIn.Milliseconds(), 10))
	}
	var out LiveView
	if _, err := b.do(ctx, http.MethodGet, sessionPath(id)+"/live_view?"+query.Encode(), nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// QuickAction runs a quick action (content, screenshot, pdf, markdown, snapshot, scrape, json,
// links, accessibilityTree) with Cloudflare's body (a map or a struct) and returns the raw answer;
// an answer that is not a success becomes an *Error with the first error's code (2000, 2001, …)
// and the HTTP status.
func (b *Browser) QuickAction(ctx context.Context, action string, body any) (*QuickActionResponse, error) {
	data, err := json.Marshal(body)
	if err != nil {
		return nil, invalid(b.name, "cannot encode the request: %v", err)
	}
	r, base, err := b.base()
	if err != nil {
		return nil, err
	}
	req := call{binding: b.name, method: http.MethodPost, url: base + "/quick/" + url.PathEscape(action),
		header: http.Header{"Content-Type": {"application/json"}}, body: bytes.NewReader(data), length: int64(len(data))}
	res, err := r.do(ctx, req)
	if err != nil {
		return nil, err
	}
	answer, err := io.ReadAll(io.LimitReader(res.Body, maxQuickAnswer))
	_ = res.Body.Close()
	if err != nil {
		return nil, networkError(ctx, b.name, err)
	}
	if res.StatusCode >= 300 {
		if e := quickError(b.name, res, answer); e != nil {
			return nil, e
		}
		res.Body = io.NopCloser(bytes.NewReader(answer))
		return nil, responseError(res, req)
	}
	return &QuickActionResponse{Status: res.StatusCode, Header: res.Header, Body: answer}, nil
}

type quickEnvelope struct {
	Success *bool           `json:"success"`
	Result  json.RawMessage `json:"result"`
	Errors  []struct {
		Code    json.Number `json:"code"`
		Message string      `json:"message"`
	} `json:"errors"`
}

// quickError is the error of a failure envelope, or nil when the answer is none.
func quickError(binding string, res *http.Response, answer []byte) *Error {
	var env quickEnvelope
	if json.Unmarshal(answer, &env) != nil || env.Success == nil || *env.Success {
		return nil
	}
	code, message := "http_"+strconv.Itoa(res.StatusCode), http.StatusText(res.StatusCode)
	if len(env.Errors) > 0 {
		code, message = env.Errors[0].Code.String(), env.Errors[0].Message
	}
	e := newError(binding, code, message, kindOf(codeOfStatus(res.StatusCode, call{}), false))
	e.Status = res.StatusCode
	if seconds, err := strconv.ParseFloat(strings.TrimSpace(res.Header.Get("retry-after")), 64); err == nil && seconds >= 0 {
		e.RetryAfter = time.Duration(seconds * float64(time.Second))
	}
	return e
}

// quickResult runs a JSON quick action and decodes its envelope's result into out.
func (b *Browser) quickResult(ctx context.Context, action string, body any, out any) error {
	res, err := b.QuickAction(ctx, action, body)
	if err != nil {
		return err
	}
	var env quickEnvelope
	if err := json.Unmarshal(res.Body, &env); err != nil {
		e := newError(b.name, "unavailable", "the answer is not the expected JSON: "+err.Error(), ErrUnavailable)
		e.Err, e.Status = err, res.Status
		return e
	}
	if env.Success != nil && !*env.Success {
		return quickError(b.name, &http.Response{StatusCode: res.Status, Header: res.Header}, res.Body)
	}
	if err := json.Unmarshal(env.Result, out); err != nil {
		e := newError(b.name, "unavailable", "the result is not the expected JSON: "+err.Error(), ErrUnavailable)
		e.Err, e.Status = err, res.Status
		return e
	}
	return nil
}

// Content returns the page's HTML after it loaded.
func (b *Browser) Content(ctx context.Context, body any) (string, error) {
	var out string
	return out, b.quickResult(ctx, "content", body, &out)
}

// Markdown returns the page as Markdown.
func (b *Browser) Markdown(ctx context.Context, body any) (string, error) {
	var out string
	return out, b.quickResult(ctx, "markdown", body, &out)
}

// Links returns the page's links.
func (b *Browser) Links(ctx context.Context, body any) ([]string, error) {
	var out []string
	return out, b.quickResult(ctx, "links", body, &out)
}

// Scrape returns the elements each of the body's elements[].selector matched.
func (b *Browser) Scrape(ctx context.Context, body any) ([]ScrapeResult, error) {
	var out []ScrapeResult
	return out, b.quickResult(ctx, "scrape", body, &out)
}

// Snapshot returns the page's snapshot (content and a base64 screenshot, or the body's formats).
func (b *Browser) Snapshot(ctx context.Context, body any) (map[string]any, error) {
	var out map[string]any
	return out, b.quickResult(ctx, "snapshot", body, &out)
}

// JSON returns the structured data a model extracted from the page.
func (b *Browser) JSON(ctx context.Context, body any) (map[string]any, error) {
	var out map[string]any
	return out, b.quickResult(ctx, "json", body, &out)
}

// AccessibilityTree returns the page's accessibility tree.
func (b *Browser) AccessibilityTree(ctx context.Context, body any) (map[string]any, error) {
	var out map[string]any
	return out, b.quickResult(ctx, "accessibilityTree", body, &out)
}

// Screenshot returns the screenshot's bytes (image/png or image/jpeg).
func (b *Browser) Screenshot(ctx context.Context, body any) ([]byte, error) {
	res, err := b.QuickAction(ctx, "screenshot", body)
	if err != nil {
		return nil, err
	}
	return res.Body, nil
}

// PDF returns the page as a PDF.
func (b *Browser) PDF(ctx context.Context, body any) ([]byte, error) {
	res, err := b.QuickAction(ctx, "pdf", body)
	if err != nil {
		return nil, err
	}
	return res.Body, nil
}
