package opngw

// Image transformations (opngw ADR-0131 §2), like Cloudflare's images binding: Info and the chain
// Input(r).Transform(…).Draw(…).Output(ctx, …). opngw's control plane runs the image engine; the
// runner's bindings proxy forwards the calls.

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
	"strings"
)

// imagesMaxAnswer bounds an answer of the image engine (Cloudflare's 100 MB input limit).
const imagesMaxAnswer = 100 << 20

// ImagesError is an error of the image engine, like Cloudflare's ImagesError: Code is
// Cloudflare's number (9401 bad options, 9412 not an image, 9413 too large, 9432 not
// supported, 9520 input format, …); Error() reads "IMAGES_TRANSFORM_ERROR <code>: <message>".
type ImagesError struct {
	Code    int
	Message string
	// Status is the HTTP status of the answer, 0 for errors raised before a call.
	Status int
}

func (e *ImagesError) Error() string {
	return fmt.Sprintf("IMAGES_TRANSFORM_ERROR %d: %s", e.Code, e.Message)
}

// ImagesBinding is an images binding (kind images), Cloudflare's env.IMAGES.
type ImagesBinding struct {
	env      *Env
	name     string
	override string
}

// Images returns the images binding of that name (opngw ADR-0131); ErrBindingNotFound or
// ErrWrongKind otherwise.
func (e *Env) Images(name string) (*ImagesBinding, error) {
	b, err := e.binding(name, KindImages, func(c BindingConfig) (any, error) {
		return &ImagesBinding{env: e, name: name, override: c.URL}, nil
	})
	if err != nil {
		return nil, err
	}
	return b.(*ImagesBinding), nil
}

// Name returns the binding's name.
func (b *ImagesBinding) Name() string { return b.name }

// ImageInfo is Info's answer; an SVG image has its Format only.
type ImageInfo struct {
	Format   string `json:"format"`
	FileSize int64  `json:"fileSize,omitempty"`
	Width    int    `json:"width,omitempty"`
	Height   int    `json:"height,omitempty"`
}

// ImageTransform is one transformation with Cloudflare's options (width, height, fit, gravity,
// rotate, blur, …; opngw ADR-0131 §1), sent as given.
type ImageTransform map[string]any

// ImageDrawOptions place an overlay; opngw draws Composite "over" (or empty) only. Repeat is a
// bool or "x"/"y".
type ImageDrawOptions struct {
	Opacity   *float64 `json:"opacity,omitempty"`
	Repeat    any      `json:"repeat,omitempty"`
	Top       *int     `json:"top,omitempty"`
	Left      *int     `json:"left,omitempty"`
	Bottom    *int     `json:"bottom,omitempty"`
	Right     *int     `json:"right,omitempty"`
	Composite string   `json:"-"`
}

// ImageOutput is the output: Format is a MIME type (image/avif, image/webp, image/jpeg,
// image/png, image/gif) or its short name (avif, webp, jpeg, png, gif); Quality 1–100.
type ImageOutput struct {
	Format     string `json:"format"`
	Quality    int    `json:"quality,omitempty"`
	Background string `json:"background,omitempty"`
	Anim       *bool  `json:"anim,omitempty"`
}

// ImageResult is the image Output returns.
type ImageResult struct {
	contentType string
	data        []byte
}

// ContentType is the image's MIME type.
func (r *ImageResult) ContentType() string { return r.contentType }

// Bytes returns the image.
func (r *ImageResult) Bytes() []byte { return r.data }

// Image returns the image as a reader.
func (r *ImageResult) Image() io.ReadCloser { return io.NopCloser(bytes.NewReader(r.data)) }

type imageDraw struct {
	source  any
	options ImageDrawOptions
}

// ImageTransformer is a chain of transformations on one input (Cloudflare's ImageTransformer).
type ImageTransformer struct {
	binding    *ImagesBinding
	input      io.Reader
	data       []byte
	read       bool
	transforms []ImageTransform
	draws      []imageDraw
	err        error
}

var imageFormats = map[string]string{
	"avif": "image/avif", "webp": "image/webp", "jpeg": "image/jpeg", "jpg": "image/jpeg",
	"png": "image/png", "gif": "image/gif",
}

// imageMimeType is the MIME type of an output format; rgb, rgba and unknown formats are refused.
func imageMimeType(format string) (string, error) {
	f := strings.ToLower(format)
	if f == "" {
		return "", &ImagesError{Code: 9401, Message: "output format is missing"}
	}
	if m, ok := imageFormats[f]; ok {
		return m, nil
	}
	for _, m := range imageFormats {
		if m == f {
			return m, nil
		}
	}
	if f == "rgb" || f == "rgba" {
		return "", &ImagesError{Code: 9432, Message: "output format " + format + " is not supported"}
	}
	return "", &ImagesError{Code: 9401, Message: "unknown output format " + format}
}

// Info returns the format, size and dimensions of an image (SVG: the format only).
func (b *ImagesBinding) Info(ctx context.Context, image io.Reader) (ImageInfo, error) {
	data, err := io.ReadAll(image)
	if err != nil {
		return ImageInfo{}, invalid(b.name, "cannot read the image: %v", err)
	}
	var info ImageInfo
	res, err := b.post(ctx, "info", "application/octet-stream", data)
	if err != nil {
		return info, err
	}
	defer res.Body.Close()
	body, err := io.ReadAll(io.LimitReader(res.Body, 1<<20))
	if err == nil {
		err = json.Unmarshal(body, &info)
	}
	if err != nil {
		e := newError(b.name, "unavailable", "the answer is not the expected JSON: "+err.Error(), ErrUnavailable)
		e.Err, e.Status = err, res.StatusCode
		return ImageInfo{}, e
	}
	return info, nil
}

// Input starts a chain of transformations on an image.
func (b *ImagesBinding) Input(image io.Reader) *ImageTransformer {
	return &ImageTransformer{binding: b, input: image}
}

// Text overlays are not supported on opngw: Text returns ImagesError 9432.
func (b *ImagesBinding) Text(content string) (*ImageTransformer, error) {
	return nil, &ImagesError{Code: 9432, Message: "text overlays are not supported"}
}

// Transform adds a transformation.
func (t *ImageTransformer) Transform(transform ImageTransform) *ImageTransformer {
	c := make(ImageTransform, len(transform))
	for k, v := range transform {
		c[k] = v
	}
	t.transforms = append(t.transforms, c)
	return t
}

// Draw draws an overlay over the image: an io.Reader, or another chain (its transformations
// applied to the overlay; it must have no draws of its own).
func (t *ImageTransformer) Draw(image any, options ImageDrawOptions) *ImageTransformer {
	switch image.(type) {
	case io.Reader, *ImageTransformer:
	default:
		if t.err == nil {
			t.err = invalid(t.binding.name, "draw takes an io.Reader or an *ImageTransformer, not %T", image)
		}
	}
	t.draws = append(t.draws, imageDraw{source: image, options: options})
	return t
}

func (t *ImageTransformer) bytes() ([]byte, error) {
	if !t.read {
		data, err := io.ReadAll(t.input)
		if err != nil {
			return nil, invalid(t.binding.name, "cannot read the image: %v", err)
		}
		t.data, t.read = data, true
	}
	return t.data, nil
}

// Output runs the chain and returns the image in output.Format.
func (t *ImageTransformer) Output(ctx context.Context, output ImageOutput) (*ImageResult, error) {
	if t.err != nil {
		return nil, t.err
	}
	mime, err := imageMimeType(output.Format)
	if err != nil {
		return nil, err
	}
	output.Format = mime
	type wireDraw struct {
		Image      string           `json:"image"`
		Transforms []ImageTransform `json:"transforms"`
		ImageDrawOptions
	}
	wire := struct {
		Transforms []ImageTransform `json:"transforms"`
		Draws      []wireDraw       `json:"draws"`
		Output     ImageOutput      `json:"output"`
	}{Transforms: append([]ImageTransform{}, t.transforms...), Draws: []wireDraw{}, Output: output}
	var parts [][]byte
	for i, d := range t.draws {
		if d.options.Composite != "" && d.options.Composite != "over" {
			return nil, &ImagesError{Code: 9432, Message: "composite " + d.options.Composite + " is not supported"}
		}
		w := wireDraw{Image: "draw-" + strconv.Itoa(i), Transforms: []ImageTransform{}, ImageDrawOptions: d.options}
		var data []byte
		switch src := d.source.(type) {
		case *ImageTransformer:
			if len(src.draws) > 0 {
				return nil, &ImagesError{Code: 9432, Message: "nested draws are not supported"}
			}
			w.Transforms = append(w.Transforms, src.transforms...)
			data, err = src.bytes()
		case io.Reader:
			data, err = io.ReadAll(src)
			if err != nil {
				err = invalid(t.binding.name, "cannot read the overlay: %v", err)
			}
		}
		if err != nil {
			return nil, err
		}
		parts = append(parts, data)
		wire.Draws = append(wire.Draws, w)
	}
	image, err := t.bytes()
	if err != nil {
		return nil, err
	}
	options, err := json.Marshal(wire)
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
	add("image", "image", "application/octet-stream", image)
	for i, p := range parts {
		name := "draw-" + strconv.Itoa(i)
		add(name, name, "application/octet-stream", p)
	}
	_ = mw.Close()
	res, err := t.binding.post(ctx, "transform", mw.FormDataContentType(), body.Bytes())
	if err != nil {
		return nil, err
	}
	defer res.Body.Close()
	data, err := io.ReadAll(io.LimitReader(res.Body, imagesMaxAnswer))
	if err != nil {
		return nil, networkError(ctx, t.binding.name, err)
	}
	contentType := res.Header.Get("Content-Type")
	if contentType == "" {
		contentType = mime
	}
	return &ImageResult{contentType: contentType, data: data}, nil
}

var imagesCode = regexp.MustCompile(`^images_(\d+)$`)

// post sends one call; an images_<code> refusal is an *ImagesError, any other the RPC's *Error.
func (b *ImagesBinding) post(ctx context.Context, op, contentType string, data []byte) (*http.Response, error) {
	r, err := b.env.rpc(b.name, b.override)
	if err != nil {
		return nil, err
	}
	req := call{
		binding: b.name, method: http.MethodPost,
		url:    r.base + "/v1/images/" + url.PathEscape(b.name) + "/" + op,
		header: http.Header{"Content-Type": {contentType}},
		body:   bytes.NewReader(data), length: int64(len(data)),
	}
	res, err := r.do(ctx, req)
	if err != nil {
		return nil, err
	}
	if res.StatusCode < 300 {
		return res, nil
	}
	e := responseError(res, req)
	if m := imagesCode.FindStringSubmatch(e.Code); m != nil {
		code, _ := strconv.Atoi(m[1])
		return nil, &ImagesError{Code: code, Message: e.Message, Status: e.Status}
	}
	return nil, e
}
