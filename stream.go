package opngw

// Video streaming (opngw ADR-0131 §7), like Cloudflare's Workers stream binding: Upload from a
// URL, CreateDirectUpload, Clip, Videos().List, Video(id) with Details, Update, Delete,
// GenerateToken, Downloads() and Captions(), and Watermarks(). opngw's control plane hosts the
// videos; the runner's bindings proxy forwards the calls below /v1/stream/{name}/ with the
// environment's stream token.

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"mime/multipart"
	"net/http"
	"net/textproto"
	"net/url"
	"strconv"
	"time"
)

// streamMaxAnswer bounds an answer of a stream call (the proxy passes up to 16 MiB).
const streamMaxAnswer = 16 << 20

// streamBadRequest is Cloudflare's number of a request refused before a call.
const streamBadRequest = 10006

// Cloudflare's names of the stream errors ([StreamError.Name]).
const (
	StreamInternalError          = "InternalError"
	StreamBadRequestError        = "BadRequestError"
	StreamNotFoundError          = "NotFoundError"
	StreamForbiddenError         = "ForbiddenError"
	StreamRateLimitedError       = "RateLimitedError"
	StreamQuotaReachedError      = "QuotaReachedError"
	StreamMaxFileSizeError       = "MaxFileSizeError"
	StreamInvalidURLError        = "InvalidURLError"
	StreamAlreadyUploadedError   = "AlreadyUploadedError"
	StreamTooManyWatermarksError = "TooManyWatermarksError"
)

// StreamError is Cloudflare's StreamError: Name is the class (BadRequestError, NotFoundError,
// …, the Stream*Error constants), Code Cloudflare's number and StatusCode the HTTP status.
type StreamError struct {
	Name       string
	Code       int
	StatusCode int
	Message    string
}

func (e *StreamError) Error() string { return e.Name + ": " + e.Message }

// streamError maps the RPC's code to Cloudflare's class; number 0 takes the HTTP status.
func streamError(statusCode int, code, message string, number int) *StreamError {
	if number == 0 {
		number = statusCode
	}
	name := StreamInternalError
	switch code {
	case "stream_bad_request":
		name = StreamBadRequestError
	case "stream_not_found", "binding_not_found", "unknown_call":
		name = StreamNotFoundError
	case "stream_forbidden", "denied":
		name = StreamForbiddenError
	case "stream_rate_limited":
		name = StreamRateLimitedError
	case "stream_max_file_size":
		name = StreamMaxFileSizeError
	}
	return &StreamError{Name: name, Code: number, StatusCode: statusCode, Message: message}
}

func streamRefused(message string) *StreamError {
	return &StreamError{Name: StreamBadRequestError, Code: streamBadRequest, StatusCode: 400, Message: message}
}

// StreamVideoStatus is a video's processing state.
type StreamVideoStatus struct {
	State           string `json:"state"`
	Step            string `json:"step,omitempty"`
	PctComplete     string `json:"pctComplete,omitempty"`
	ErrorReasonCode string `json:"errorReasonCode"`
	ErrorReasonText string `json:"errorReasonText"`
}

// StreamVideoInput is a video's size.
type StreamVideoInput struct {
	Width  int `json:"width"`
	Height int `json:"height"`
}

// StreamWatermarkRef names a watermark profile by its id.
type StreamWatermarkRef struct {
	ID string `json:"id"`
}

// StreamVideo is a video as the binding returns it.
type StreamVideo struct {
	ID                    string              `json:"id"`
	Creator               *string             `json:"creator"`
	Thumbnail             string              `json:"thumbnail"`
	ThumbnailTimestampPct float64             `json:"thumbnailTimestampPct"`
	ReadyToStream         bool                `json:"readyToStream"`
	ReadyToStreamAt       *string             `json:"readyToStreamAt"`
	Status                StreamVideoStatus   `json:"status"`
	Meta                  map[string]any      `json:"meta"`
	Created               string              `json:"created"`
	Modified              string              `json:"modified"`
	ScheduledDeletion     *string             `json:"scheduledDeletion"`
	Size                  int64               `json:"size"`
	Preview               string              `json:"preview,omitempty"`
	AllowedOrigins        []string            `json:"allowedOrigins"`
	RequireSignedURLs     *bool               `json:"requireSignedURLs"`
	Uploaded              *string             `json:"uploaded"`
	UploadExpiry          *string             `json:"uploadExpiry"`
	MaxSizeBytes          *int64              `json:"maxSizeBytes"`
	MaxDurationSeconds    *float64            `json:"maxDurationSeconds"`
	Duration              float64             `json:"duration"`
	Input                 StreamVideoInput    `json:"input"`
	HLSPlaybackURL        string              `json:"hlsPlaybackUrl"`
	DASHPlaybackURL       string              `json:"dashPlaybackUrl"`
	Watermark             *StreamWatermarkRef `json:"watermark"`
	ClippedFromID         *string             `json:"clippedFromId"`
}

// StreamUploadParams are the settings of Upload (and of Clip's new video).
type StreamUploadParams struct {
	AllowedOrigins        []string          `json:"allowedOrigins,omitempty"`
	Creator               string            `json:"creator,omitempty"`
	Meta                  map[string]string `json:"meta,omitempty"`
	RequireSignedURLs     *bool             `json:"requireSignedURLs,omitempty"`
	ScheduledDeletion     string            `json:"scheduledDeletion,omitempty"`
	ThumbnailTimestampPct *float64          `json:"thumbnailTimestampPct,omitempty"`
	MaxDurationSeconds    *int              `json:"maxDurationSeconds,omitempty"`
	WatermarkID           string            `json:"watermarkId,omitempty"`
}

// StreamDirectUploadParams are the settings of CreateDirectUpload; MaxDurationSeconds is
// required.
type StreamDirectUploadParams struct {
	MaxDurationSeconds    int                 `json:"maxDurationSeconds"`
	Expiry                string              `json:"expiry,omitempty"`
	Creator               string              `json:"creator,omitempty"`
	Meta                  map[string]string   `json:"meta,omitempty"`
	AllowedOrigins        []string            `json:"allowedOrigins,omitempty"`
	RequireSignedURLs     *bool               `json:"requireSignedURLs,omitempty"`
	ThumbnailTimestampPct *float64            `json:"thumbnailTimestampPct,omitempty"`
	ScheduledDeletion     string              `json:"scheduledDeletion,omitempty"`
	Watermark             *StreamWatermarkRef `json:"watermark,omitempty"`
}

// StreamDirectUpload is CreateDirectUpload's answer: the one-time URL for a client.
type StreamDirectUpload struct {
	UploadURL         string           `json:"uploadURL"`
	ID                string           `json:"id"`
	Watermark         *StreamWatermark `json:"watermark"`
	ScheduledDeletion *string          `json:"scheduledDeletion"`
}

// StreamUpdateParams are the settings Update changes.
type StreamUpdateParams struct {
	AllowedOrigins        []string          `json:"allowedOrigins,omitempty"`
	Creator               string            `json:"creator,omitempty"`
	MaxDurationSeconds    *int              `json:"maxDurationSeconds,omitempty"`
	Meta                  map[string]string `json:"meta,omitempty"`
	RequireSignedURLs     *bool             `json:"requireSignedURLs,omitempty"`
	ScheduledDeletion     string            `json:"scheduledDeletion,omitempty"`
	ThumbnailTimestampPct *float64          `json:"thumbnailTimestampPct,omitempty"`
}

// StreamClipParams are Clip's part of the video and the new video's settings.
type StreamClipParams struct {
	StartTimeSeconds float64 `json:"startTimeSeconds"`
	EndTimeSeconds   float64 `json:"endTimeSeconds"`
	StreamUploadParams
}

// StreamListParams filter Videos().List; Before and After are RFC 3339, the comparisons eq,
// gt, gte, lt or lte.
type StreamListParams struct {
	Limit      int
	Before     string
	BeforeComp string
	After      string
	AfterComp  string
}

// StreamSigningKey is a signing key of the account (its id and PEM).
type StreamSigningKey struct {
	ID  string `json:"id"`
	PEM string `json:"pem"`
}

// StreamTokenOptions are GenerateToken's options; zero times are left out.
type StreamTokenOptions struct {
	SigningKey   *StreamSigningKey
	ExpiresAt    time.Time
	NotBefore    time.Time
	Downloadable *bool
	AccessRules  []any
	Flags        any
}

// StreamDownload is one download of a video.
type StreamDownload struct {
	PercentComplete float64 `json:"percentComplete"`
	Status          string  `json:"status"`
	URL             string  `json:"url,omitempty"`
}

// StreamDownloads is the downloads' answer: Default is the MP4 (Audio never exists on opngw).
type StreamDownloads struct {
	Default *StreamDownload `json:"default,omitempty"`
	Audio   *StreamDownload `json:"audio,omitempty"`
}

// StreamCaption is a caption track of a video.
type StreamCaption struct {
	Generated bool   `json:"generated"`
	Label     string `json:"label"`
	Language  string `json:"language"`
	Status    string `json:"status,omitempty"`
}

// StreamWatermark is a watermark profile.
type StreamWatermark struct {
	ID             string  `json:"id"`
	Size           int64   `json:"size"`
	Height         int     `json:"height"`
	Width          int     `json:"width"`
	Created        string  `json:"created"`
	DownloadedFrom *string `json:"downloadedFrom"`
	Name           string  `json:"name"`
	Opacity        float64 `json:"opacity"`
	Padding        float64 `json:"padding"`
	Scale          float64 `json:"scale"`
	Position       string  `json:"position"`
}

// StreamWatermarkParams are Generate's settings; zero values are left out (position upperRight,
// upperLeft, lowerLeft, lowerRight or center).
type StreamWatermarkParams struct {
	Name     string
	Opacity  *float64
	Padding  *float64
	Scale    *float64
	Position string
}

// StreamBinding is a stream binding (kind stream), Cloudflare's env.STREAM.
type StreamBinding struct {
	env      *Env
	name     string
	override string
}

// Stream returns the stream binding of that name (opngw ADR-0131 §7); ErrBindingNotFound or
// ErrWrongKind otherwise.
func (e *Env) Stream(name string) (*StreamBinding, error) {
	b, err := e.binding(name, KindStream, func(c BindingConfig) (any, error) {
		return &StreamBinding{env: e, name: name, override: c.URL}, nil
	})
	if err != nil {
		return nil, err
	}
	return b.(*StreamBinding), nil
}

// Name returns the binding's name.
func (b *StreamBinding) Name() string { return b.name }

// call sends method on /v1/stream/{name}/{path}; a failure is a *StreamError. With out the JSON
// answer is decoded into it; the answer's bytes are returned.
func (b *StreamBinding) call(ctx context.Context, method, path, contentType string, body []byte, out any) ([]byte, error) {
	r, err := b.env.rpc(b.name, b.override)
	if err != nil {
		return nil, err
	}
	req := call{binding: b.name, method: method, url: r.base + "/v1/stream/" + url.PathEscape(b.name) + "/" + path}
	if body != nil {
		req.header = http.Header{"Content-Type": {contentType}}
		req.body, req.length = bytes.NewReader(body), int64(len(body))
	}
	res, err := r.do(ctx, req)
	if err != nil {
		return nil, err
	}
	defer res.Body.Close()
	data, err := io.ReadAll(io.LimitReader(res.Body, streamMaxAnswer))
	if err != nil {
		return nil, networkError(ctx, b.name, err)
	}
	if res.StatusCode >= 300 {
		var envelope struct {
			Error struct {
				Code    string `json:"code"`
				Message string `json:"message"`
				Status  int    `json:"status"`
			} `json:"error"`
		}
		_ = json.Unmarshal(data, &envelope)
		code, message := envelope.Error.Code, envelope.Error.Message
		if code == "" {
			code = res.Header.Get(errorHeader)
		}
		if message == "" {
			message = http.StatusText(res.StatusCode)
			if message == "" {
				message = "HTTP " + strconv.Itoa(res.StatusCode)
			}
		}
		return nil, streamError(res.StatusCode, code, message, envelope.Error.Status)
	}
	if out != nil {
		if err := json.Unmarshal(data, out); err != nil {
			return nil, newError(b.name, "unavailable", "the answer is not the expected JSON: "+err.Error(), ErrUnavailable)
		}
	}
	return data, nil
}

func (b *StreamBinding) json(ctx context.Context, method, path string, in, out any) error {
	var body []byte
	if in != nil {
		var err error
		if body, err = json.Marshal(in); err != nil {
			return invalid(b.name, "cannot encode the request: %v", err)
		}
	}
	_, err := b.call(ctx, method, path, "application/json", body, out)
	return err
}

// streamParams is the JSON object of params with extra fields set.
func streamParams(params any, extra map[string]any) (map[string]any, error) {
	data, err := json.Marshal(params)
	if err != nil {
		return nil, err
	}
	out := map[string]any{}
	if err := json.Unmarshal(data, &out); err != nil {
		return nil, err
	}
	for k, v := range extra {
		out[k] = v
	}
	return out, nil
}

// Upload copies a video from a URL.
func (b *StreamBinding) Upload(ctx context.Context, videoURL string, params StreamUploadParams) (*StreamVideo, error) {
	body, err := streamParams(params, map[string]any{"url": videoURL})
	if err != nil {
		return nil, invalid(b.name, "cannot encode the request: %v", err)
	}
	var v StreamVideo
	if err := b.json(ctx, http.MethodPost, "upload", body, &v); err != nil {
		return nil, err
	}
	return &v, nil
}

// CreateDirectUpload returns a one-time upload URL for a client; MaxDurationSeconds is
// required (a BadRequestError before any call otherwise).
func (b *StreamBinding) CreateDirectUpload(ctx context.Context, params StreamDirectUploadParams) (*StreamDirectUpload, error) {
	if params.MaxDurationSeconds <= 0 {
		return nil, streamRefused("maxDurationSeconds is required")
	}
	var d StreamDirectUpload
	if err := b.json(ctx, http.MethodPost, "direct_upload", params, &d); err != nil {
		return nil, err
	}
	return &d, nil
}

// Clip makes a new video from part of the video id.
func (b *StreamBinding) Clip(ctx context.Context, id string, params StreamClipParams) (*StreamVideo, error) {
	body, err := streamParams(params, map[string]any{"id": id})
	if err != nil {
		return nil, invalid(b.name, "cannot encode the request: %v", err)
	}
	var v StreamVideo
	if err := b.json(ctx, http.MethodPost, "clip", body, &v); err != nil {
		return nil, err
	}
	return &v, nil
}

// Videos returns the binding's video listing.
func (b *StreamBinding) Videos() *StreamVideos { return &StreamVideos{binding: b} }

// Video returns the handle of one video.
func (b *StreamBinding) Video(id string) *StreamVideoHandle {
	return &StreamVideoHandle{binding: b, id: id}
}

// Watermarks returns the binding's watermark profiles.
func (b *StreamBinding) Watermarks() *StreamWatermarks { return &StreamWatermarks{binding: b} }

// StreamVideos lists videos.
type StreamVideos struct{ binding *StreamBinding }

// List returns the videos, newest first, filtered by params.
func (v *StreamVideos) List(ctx context.Context, params StreamListParams) ([]StreamVideo, error) {
	q := url.Values{}
	if params.Limit > 0 {
		q.Set("limit", strconv.Itoa(params.Limit))
	}
	for k, val := range map[string]string{"before": params.Before, "beforeComp": params.BeforeComp, "after": params.After, "afterComp": params.AfterComp} {
		if val != "" {
			q.Set(k, val)
		}
	}
	path := "videos"
	if len(q) > 0 {
		path += "?" + q.Encode()
	}
	var out []StreamVideo
	if err := v.binding.json(ctx, http.MethodGet, path, nil, &out); err != nil {
		return nil, err
	}
	return out, nil
}

// StreamVideoHandle is one video (Cloudflare's video(id)).
type StreamVideoHandle struct {
	binding *StreamBinding
	id      string
}

// ID returns the video's id.
func (h *StreamVideoHandle) ID() string { return h.id }

func (h *StreamVideoHandle) path() string { return "videos/" + url.PathEscape(h.id) }

// Details returns the video.
func (h *StreamVideoHandle) Details(ctx context.Context) (*StreamVideo, error) {
	var v StreamVideo
	if err := h.binding.json(ctx, http.MethodGet, h.path(), nil, &v); err != nil {
		return nil, err
	}
	return &v, nil
}

// Update changes the video's settings.
func (h *StreamVideoHandle) Update(ctx context.Context, params StreamUpdateParams) (*StreamVideo, error) {
	var v StreamVideo
	if err := h.binding.json(ctx, http.MethodPost, h.path(), params, &v); err != nil {
		return nil, err
	}
	return &v, nil
}

// Delete removes the video.
func (h *StreamVideoHandle) Delete(ctx context.Context) error {
	return h.binding.json(ctx, http.MethodDelete, h.path(), nil, nil)
}

// GenerateToken returns a signed playback token for the video (times sent as RFC 3339).
func (h *StreamVideoHandle) GenerateToken(ctx context.Context, options StreamTokenOptions) (string, error) {
	body := map[string]any{}
	if options.SigningKey != nil {
		body["signingKey"] = options.SigningKey
	}
	if !options.ExpiresAt.IsZero() {
		body["expiresAt"] = options.ExpiresAt.UTC().Format(time.RFC3339)
	}
	if !options.NotBefore.IsZero() {
		body["notBefore"] = options.NotBefore.UTC().Format(time.RFC3339)
	}
	if options.Downloadable != nil {
		body["downloadable"] = *options.Downloadable
	}
	if options.AccessRules != nil {
		body["accessRules"] = options.AccessRules
	}
	if options.Flags != nil {
		body["flags"] = options.Flags
	}
	var out struct {
		Token string `json:"token"`
	}
	if err := h.binding.json(ctx, http.MethodPost, h.path()+"/token", body, &out); err != nil {
		return "", err
	}
	return out.Token, nil
}

// Downloads returns the video's downloads.
func (h *StreamVideoHandle) Downloads() *StreamVideoDownloads {
	return &StreamVideoDownloads{video: h}
}

// Captions returns the video's captions.
func (h *StreamVideoHandle) Captions() *StreamCaptions { return &StreamCaptions{video: h} }

// StreamVideoDownloads are a video's downloads; only "default" (the MP4) exists on opngw.
type StreamVideoDownloads struct{ video *StreamVideoHandle }

func checkDownloadType(downloadType string) error {
	if downloadType != "" && downloadType != "default" {
		return streamRefused("only the default (MP4) download exists")
	}
	return nil
}

// Generate starts the download of type downloadType ("" or "default").
func (d *StreamVideoDownloads) Generate(ctx context.Context, downloadType string) (StreamDownloads, error) {
	var out StreamDownloads
	if err := checkDownloadType(downloadType); err != nil {
		return out, err
	}
	err := d.video.binding.json(ctx, http.MethodPost, d.video.path()+"/downloads", map[string]string{"type": "default"}, &out)
	return out, err
}

// Get returns the video's downloads.
func (d *StreamVideoDownloads) Get(ctx context.Context) (StreamDownloads, error) {
	var out StreamDownloads
	err := d.video.binding.json(ctx, http.MethodGet, d.video.path()+"/downloads", nil, &out)
	return out, err
}

// Delete removes the download of type downloadType ("" or "default").
func (d *StreamVideoDownloads) Delete(ctx context.Context, downloadType string) error {
	if err := checkDownloadType(downloadType); err != nil {
		return err
	}
	return d.video.binding.json(ctx, http.MethodDelete, d.video.path()+"/downloads", nil, nil)
}

// StreamCaptions are a video's caption tracks.
type StreamCaptions struct{ video *StreamVideoHandle }

func (c *StreamCaptions) path(language string) string {
	return c.video.path() + "/captions/" + url.PathEscape(language)
}

// Upload stores a WebVTT caption for a language.
func (c *StreamCaptions) Upload(ctx context.Context, language string, vtt io.Reader) (StreamCaption, error) {
	var out StreamCaption
	data, err := io.ReadAll(vtt)
	if err != nil {
		return out, invalid(c.video.binding.name, "cannot read the caption: %v", err)
	}
	_, err = c.video.binding.call(ctx, http.MethodPut, c.path(language), "text/vtt", data, &out)
	return out, err
}

// Generate asks for generated captions, which need AI models opngw does not run: it always
// answers a BadRequestError.
func (c *StreamCaptions) Generate(ctx context.Context, language string) (StreamCaption, error) {
	var out StreamCaption
	err := c.video.binding.json(ctx, http.MethodPost, c.path(language)+"/generate", map[string]any{}, &out)
	return out, err
}

// List returns the video's captions; a non-empty language keeps that one only.
func (c *StreamCaptions) List(ctx context.Context, language string) ([]StreamCaption, error) {
	path := c.video.path() + "/captions"
	if language != "" {
		path += "?language=" + url.QueryEscape(language)
	}
	var out []StreamCaption
	if err := c.video.binding.json(ctx, http.MethodGet, path, nil, &out); err != nil {
		return nil, err
	}
	return out, nil
}

// Get returns the caption's WebVTT text.
func (c *StreamCaptions) Get(ctx context.Context, language string) ([]byte, error) {
	return c.video.binding.call(ctx, http.MethodGet, c.path(language)+"/vtt", "", nil, nil)
}

// Delete removes the caption of a language.
func (c *StreamCaptions) Delete(ctx context.Context, language string) error {
	return c.video.binding.json(ctx, http.MethodDelete, c.path(language), nil, nil)
}

// StreamWatermarks are the watermark profiles.
type StreamWatermarks struct{ binding *StreamBinding }

// Generate makes a watermark profile from an image (an io.Reader or []byte); a URL (a string)
// is refused with a BadRequestError: upload the image.
func (w *StreamWatermarks) Generate(ctx context.Context, image any, params StreamWatermarkParams) (*StreamWatermark, error) {
	var data []byte
	switch src := image.(type) {
	case string:
		return nil, streamRefused("watermarks from a URL are not supported on opngw; upload the image")
	case []byte:
		data = src
	case io.Reader:
		var err error
		if data, err = io.ReadAll(src); err != nil {
			return nil, invalid(w.binding.name, "cannot read the image: %v", err)
		}
	default:
		return nil, invalid(w.binding.name, "generate takes an io.Reader or []byte, not %T", image)
	}
	var body bytes.Buffer
	mw := multipart.NewWriter(&body)
	h := textproto.MIMEHeader{}
	h.Set("Content-Disposition", `form-data; name="file"; filename="watermark"`)
	h.Set("Content-Type", "application/octet-stream")
	p, _ := mw.CreatePart(h)
	_, _ = p.Write(data)
	field := func(name, value string) { _ = mw.WriteField(name, value) }
	num := func(v float64) string { return strconv.FormatFloat(v, 'f', -1, 64) }
	if params.Name != "" {
		field("name", params.Name)
	}
	if params.Opacity != nil {
		field("opacity", num(*params.Opacity))
	}
	if params.Padding != nil {
		field("padding", num(*params.Padding))
	}
	if params.Scale != nil {
		field("scale", num(*params.Scale))
	}
	if params.Position != "" {
		field("position", params.Position)
	}
	_ = mw.Close()
	var out StreamWatermark
	if _, err := w.binding.call(ctx, http.MethodPost, "watermarks", mw.FormDataContentType(), body.Bytes(), &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// List returns the watermark profiles.
func (w *StreamWatermarks) List(ctx context.Context) ([]StreamWatermark, error) {
	var out []StreamWatermark
	if err := w.binding.json(ctx, http.MethodGet, "watermarks", nil, &out); err != nil {
		return nil, err
	}
	return out, nil
}

// Get returns one watermark profile.
func (w *StreamWatermarks) Get(ctx context.Context, id string) (*StreamWatermark, error) {
	var out StreamWatermark
	if err := w.binding.json(ctx, http.MethodGet, "watermarks/"+url.PathEscape(id), nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// Delete removes a watermark profile.
func (w *StreamWatermarks) Delete(ctx context.Context, id string) error {
	return w.binding.json(ctx, http.MethodDelete, "watermarks/"+url.PathEscape(id), nil, nil)
}
