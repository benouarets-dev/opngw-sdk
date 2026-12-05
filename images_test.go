package opngw

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"mime"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"sync"
	"testing"
)

// testPNG is a PNG's signature and IHDR (enough for the dev runtime's header reader).
func testPNG(width, height uint32) []byte {
	b := make([]byte, 33)
	copy(b, "\x89PNG\r\n\x1a\n\x00\x00\x00\x0dIHDR")
	binary.BigEndian.PutUint32(b[16:], width)
	binary.BigEndian.PutUint32(b[20:], height)
	return b
}

// fakeImages records the images calls and answers them.
type fakeImages struct {
	mu    sync.Mutex
	paths []string
	info  []byte
	parts map[string][]byte
}

func (f *fakeImages) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	body, _ := io.ReadAll(r.Body)
	f.mu.Lock()
	defer f.mu.Unlock()
	f.paths = append(f.paths, r.URL.Path)
	switch r.URL.Path {
	case "/v1/images/media/info":
		f.info = body
		writeJSON(w, 200, map[string]any{"format": "image/png", "fileSize": len(body), "width": 4, "height": 2})
	case "/v1/images/media/transform":
		_, params, _ := mime.ParseMediaType(r.Header.Get("content-type"))
		mr := multipart.NewReader(bytes.NewReader(body), params["boundary"])
		f.parts = map[string][]byte{}
		for {
			p, err := mr.NextPart()
			if err != nil {
				break
			}
			data, _ := io.ReadAll(p)
			f.parts[p.FormName()] = data
		}
		w.Header().Set("content-type", "image/webp")
		w.Header().Set("x-opngw-images-width", "2")
		_, _ = w.Write([]byte("webp!"))
	case "/v1/images/broken/info":
		fail(w, r, 413, "images_9413", "the image is too large")
	default:
		fail(w, r, 409, "wrong_kind", "not images")
	}
}

func imagesEnv(t *testing.T) (*Env, *fakeImages) {
	t.Helper()
	f := &fakeImages{}
	srv := httptest.NewServer(f)
	t.Cleanup(srv.Close)
	env, err := New(Options{
		LookupEnv: func(name string) (string, bool) {
			switch name {
			case "OPNGW_BINDINGS_URL":
				return srv.URL, true
			case "OPNGW_BINDINGS":
				return `{"media":{"kind":"images"},"broken":{"kind":"images"},"other":{"kind":"images"},"cache":{"kind":"sqlite"}}`, true
			}
			return "", false
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	return env, f
}

func TestImagesInfoAndTransform(t *testing.T) {
	ctx := context.Background()
	env, f := imagesEnv(t)
	if _, err := env.Images("cache"); !errors.Is(err, ErrWrongKind) {
		t.Fatalf("wrong kind: %v", err)
	}
	images, err := env.Images("media")
	if err != nil {
		t.Fatal(err)
	}
	info, err := images.Info(ctx, bytes.NewReader(testPNG(4, 2)))
	if err != nil {
		t.Fatal(err)
	}
	if info != (ImageInfo{Format: "image/png", FileSize: 33, Width: 4, Height: 2}) || !bytes.Equal(f.info, testPNG(4, 2)) {
		t.Fatalf("info = %+v", info)
	}

	opacity, bottom := 0.5, 1
	overlay := images.Input(bytes.NewReader(testPNG(1, 1))).Transform(ImageTransform{"width": 1, "rotate": 90})
	result, err := images.Input(bytes.NewReader(testPNG(4, 2))).
		Transform(ImageTransform{"width": 2, "fit": "cover"}).
		Draw(overlay, ImageDrawOptions{Opacity: &opacity, Bottom: &bottom}).
		Draw(strings.NewReader("jpeg"), ImageDrawOptions{}).
		Output(ctx, ImageOutput{Format: "webp", Quality: 80})
	if err != nil {
		t.Fatal(err)
	}
	if result.ContentType() != "image/webp" || string(result.Bytes()) != "webp!" {
		t.Fatalf("result = %s %q", result.ContentType(), result.Bytes())
	}
	if data, _ := io.ReadAll(result.Image()); string(data) != "webp!" {
		t.Fatalf("image = %q", data)
	}
	var options any
	if err := json.Unmarshal(f.parts["options"], &options); err != nil {
		t.Fatal(err)
	}
	want := map[string]any{
		"transforms": []any{map[string]any{"width": 2.0, "fit": "cover"}},
		"draws": []any{
			map[string]any{"image": "draw-0", "transforms": []any{map[string]any{"width": 1.0, "rotate": 90.0}}, "opacity": 0.5, "bottom": 1.0},
			map[string]any{"image": "draw-1", "transforms": []any{}},
		},
		"output": map[string]any{"format": "image/webp", "quality": 80.0},
	}
	if !reflect.DeepEqual(options, want) {
		t.Fatalf("options = %s", f.parts["options"])
	}
	if !bytes.Equal(f.parts["image"], testPNG(4, 2)) || !bytes.Equal(f.parts["draw-0"], testPNG(1, 1)) || string(f.parts["draw-1"]) != "jpeg" {
		t.Fatalf("parts = %v", f.parts)
	}
}

func TestImagesErrors(t *testing.T) {
	ctx := context.Background()
	env, f := imagesEnv(t)
	broken, _ := env.Images("broken")
	_, err := broken.Info(ctx, bytes.NewReader(testPNG(1, 1)))
	var ie *ImagesError
	if !errors.As(err, &ie) || ie.Code != 9413 || ie.Status != 413 || err.Error() != "IMAGES_TRANSFORM_ERROR 9413: the image is too large" {
		t.Fatalf("err = %v", err)
	}
	other, _ := env.Images("other")
	if _, err := other.Info(ctx, bytes.NewReader(testPNG(1, 1))); !errors.Is(err, ErrWrongKind) {
		t.Fatalf("other: %v", err)
	}

	images, _ := env.Images("media")
	code := func(err error) int {
		var ie *ImagesError
		if !errors.As(err, &ie) {
			t.Fatalf("not an ImagesError: %v", err)
		}
		return ie.Code
	}
	if _, err := images.Text("hi"); code(err) != 9432 || err.Error() != "IMAGES_TRANSFORM_ERROR 9432: text overlays are not supported" {
		t.Fatalf("text: %v", err)
	}
	png := func() io.Reader { return bytes.NewReader(testPNG(1, 1)) }
	if _, err := images.Input(png()).Output(ctx, ImageOutput{Format: "rgba"}); code(err) != 9432 {
		t.Fatal(err)
	}
	if _, err := images.Input(png()).Output(ctx, ImageOutput{Format: "tiff"}); code(err) != 9401 {
		t.Fatal(err)
	}
	if _, err := images.Input(png()).Draw(png(), ImageDrawOptions{Composite: "xor"}).Output(ctx, ImageOutput{Format: "png"}); code(err) != 9432 {
		t.Fatal(err)
	}
	nested := images.Input(png()).Draw(png(), ImageDrawOptions{})
	if _, err := images.Input(png()).Draw(nested, ImageDrawOptions{}).Output(ctx, ImageOutput{Format: "png"}); code(err) != 9432 {
		t.Fatal(err)
	}
	if _, err := images.Input(png()).Draw(42, ImageDrawOptions{}).Output(ctx, ImageOutput{Format: "png"}); !errors.Is(err, ErrInvalid) {
		t.Fatalf("draw 42: %v", err)
	}
	for _, p := range f.paths {
		if p == "/v1/images/media/transform" {
			t.Fatal("a refused chain reached the proxy")
		}
	}
}
