package opngw

// Media transformations (opngw ADR-0131 §7), like Cloudflare's Workers media binding:
// Input(r).Transform(MediaTransform{…}).Output(ctx, MediaOutput{…}) with the output's bytes and
// content type. opngw's control plane runs the job in its transcoder; the runner's bindings
// proxy forwards POST /v1/media/{name}/transform.

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"mime/multipart"
	"net/http"
	"net/textproto"
	"net/url"
	"regexp"
	"strconv"
)

// mediaMaxInput is Cloudflare's limit of an input, 100 MB.
const mediaMaxInput = 100_000_000

// mediaMaxAnswer bounds an output (the proxy passes up to 200 MiB).
const mediaMaxAnswer = 200 << 20

// MediaError is Cloudflare's MediaError: Code is Cloudflare's number (9401 bad options, 9402
// an input over 100 MB, 9523 a failed or unavailable transformation, …).
type MediaError struct {
	Code    int
	Message string
	// Status is the HTTP status of the answer, 0 for errors raised before a call.
	Status int
}

func (e *MediaError) Error() string { return fmt.Sprintf("MEDIA_ERROR %d: %s", e.Code, e.Message) }

// MediaTransform is Transform's options: width and height 10–2000 (0 leaves them out), fit
// contain, cover or scale-down.
type MediaTransform struct {
	Width  int    `json:"width,omitempty"`
	Height int    `json:"height,omitempty"`
	Fit    string `json:"fit,omitempty"`
}

// MediaOutput is Output's options: mode video (the default), frame, spritesheet or audio; Time
// and Duration like "5s" or "2m"; ImageCount 1–100; Format jpg or png (frame) or m4a (audio).
type MediaOutput struct {
	Mode       string `json:"mode,omitempty"`
	Audio      *bool  `json:"audio,omitempty"`
	Time       string `json:"time,omitempty"`
	Duration   string `json:"duration,omitempty"`
	ImageCount int    `json:"imageCount,omitempty"`
	Format     string `json:"format,omitempty"`
}

// MediaResult is Output's answer.
type MediaResult struct {
	contentType string
	data        []byte
}

// ContentType returns the output's MIME type.
func (r *MediaResult) ContentType() string { return r.contentType }

// Bytes returns the output.
func (r *MediaResult) Bytes() []byte { return r.data }

// Media returns the output as a stream.
func (r *MediaResult) Media() io.ReadCloser { return io.NopCloser(bytes.NewReader(r.data)) }

// MediaBinding is a media binding (kind media), Cloudflare's env.MEDIA.
type MediaBinding struct {
	env      *Env
	name     string
	override string
}

// Media returns the media binding of that name (opngw ADR-0131 §7); ErrBindingNotFound or
// ErrWrongKind otherwise.
func (e *Env) Media(name string) (*MediaBinding, error) {
	b, err := e.binding(name, KindMedia, func(c BindingConfig) (any, error) {
		return &MediaBinding{env: e, name: name, override: c.URL}, nil
	})
	if err != nil {
		return nil, err
	}
	return b.(*MediaBinding), nil
}

// Name returns the binding's name.
func (b *MediaBinding) Name() string { return b.name }

// Input starts a transformation of a video (or audio) input; like Cloudflare's, it is used once.
func (b *MediaBinding) Input(media io.Reader) *MediaTransformer {
	return &MediaTransformer{binding: b, input: media}
}

// MediaTransformer is one input (Cloudflare's MediaTransformer).
type MediaTransformer struct {
	binding   *MediaBinding
	input     io.Reader
	transform MediaTransform
	used      bool
}

// Transform sets the output's size.
func (t *MediaTransformer) Transform(transform MediaTransform) *MediaTransformer {
	t.transform = transform
	return t
}

func checkMediaOptions(transform MediaTransform, output MediaOutput) error {
	bad := func(m string) error { return &MediaError{Code: 9401, Message: m} }
	for side, v := range map[string]int{"width": transform.Width, "height": transform.Height} {
		if v != 0 && (v < 10 || v > 2000) {
			return bad(side + " must be 10–2000")
		}
	}
	switch transform.Fit {
	case "", "contain", "cover", "scale-down":
	default:
		return bad("fit must be contain, cover or scale-down")
	}
	mode := output.Mode
	if mode == "" {
		mode = "video"
	}
	switch mode {
	case "video", "frame", "spritesheet", "audio":
	default:
		return bad("mode must be video, frame, spritesheet or audio")
	}
	if output.Format != "" {
		ok := (mode == "frame" && (output.Format == "jpg" || output.Format == "png")) ||
			(mode == "audio" && output.Format == "m4a")
		if !ok {
			return bad("format is jpg or png for frames and m4a for audio")
		}
	}
	if output.Audio != nil && !*output.Audio && mode == "audio" {
		return bad("audio cannot be false in audio mode")
	}
	if output.ImageCount < 0 || output.ImageCount > 100 {
		return bad("imageCount must be 1–100")
	}
	return nil
}

var mediaCode = regexp.MustCompile(`^media_(\d+)$`)

// Output checks the options, sends the input and returns the output. media_<n> answers are
// *MediaError, any other failure the RPC's *Error.
func (t *MediaTransformer) Output(ctx context.Context, output MediaOutput) (*MediaResult, error) {
	if t.used {
		return nil, &MediaError{Code: 9401, Message: "the input was already used; call Input again"}
	}
	t.used = true
	if err := checkMediaOptions(t.transform, output); err != nil {
		return nil, err
	}
	data, err := io.ReadAll(io.LimitReader(t.input, mediaMaxInput+1))
	if err != nil {
		return nil, invalid(t.binding.name, "cannot read the input: %v", err)
	}
	if len(data) > mediaMaxInput {
		return nil, &MediaError{Code: 9402, Message: "the input is larger than 100 MB"}
	}
	options, err := json.Marshal(map[string]any{"transform": t.transform, "output": output})
	if err != nil {
		return nil, invalid(t.binding.name, "cannot encode the options: %v", err)
	}
	var body bytes.Buffer
	mw := multipart.NewWriter(&body)
	add := func(name, filename, contentType string, data []byte) {
		h := textproto.MIMEHeader{}
		disposition := fmt.Sprintf(`form-data; name=%q`, name)
		if filename != "" {
			disposition += fmt.Sprintf(`; filename=%q`, filename)
		}
		h.Set("Content-Disposition", disposition)
		h.Set("Content-Type", contentType)
		p, _ := mw.CreatePart(h)
		_, _ = p.Write(data)
	}
	add("options", "", "application/json", options)
	add("input", "input", "application/octet-stream", data)
	_ = mw.Close()

	b := t.binding
	r, err := b.env.rpc(b.name, b.override)
	if err != nil {
		return nil, err
	}
	req := call{
		binding: b.name, method: http.MethodPost,
		url:    r.base + "/v1/media/" + url.PathEscape(b.name) + "/transform",
		header: http.Header{"Content-Type": {mw.FormDataContentType()}},
		body:   bytes.NewReader(body.Bytes()), length: int64(body.Len()),
	}
	res, err := r.do(ctx, req)
	if err != nil {
		return nil, err
	}
	if res.StatusCode >= 300 {
		e := responseError(res, req)
		if m := mediaCode.FindStringSubmatch(e.Code); m != nil {
			code, _ := strconv.Atoi(m[1])
			return nil, &MediaError{Code: code, Message: e.Message, Status: e.Status}
		}
		return nil, e
	}
	defer res.Body.Close()
	out, err := io.ReadAll(io.LimitReader(res.Body, mediaMaxAnswer))
	if err != nil {
		return nil, networkError(ctx, b.name, err)
	}
	contentType := res.Header.Get("Content-Type")
	if contentType == "" {
		contentType = "application/octet-stream"
	}
	return &MediaResult{contentType: contentType, data: out}, nil
}
