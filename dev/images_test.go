package dev_test

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"strings"
	"testing"

	opngw "github.com/benouarets-dev/opngw-sdk"
	"github.com/benouarets-dev/opngw-sdk/dev"
)

func devPNG(width, height uint32) []byte {
	b := make([]byte, 33)
	copy(b, "\x89PNG\r\n\x1a\n\x00\x00\x00\x0dIHDR")
	binary.BigEndian.PutUint32(b[16:], width)
	binary.BigEndian.PutUint32(b[20:], height)
	return b
}

func devJPEG(width, height int) []byte {
	return []byte{0xff, 0xd8, 0xff, 0xe0, 0, 16, 'J', 'F', 'I', 'F', 0, 1, 1, 0, 0, 1, 0, 1, 0, 0,
		0xff, 0xc0, 0, 17, 8, byte(height >> 8), byte(height), byte(width >> 8), byte(width), 3, 0, 0, 0}
}

func TestImagesInfoReadsHeaders(t *testing.T) {
	ctx := context.Background()
	_, env := start(t, dev.Options{Bindings: map[string]dev.Binding{"media": {Kind: opngw.KindImages}}})
	images, err := env.Images("media")
	if err != nil {
		t.Fatal(err)
	}
	webp := make([]byte, 30)
	copy(webp, "RIFF\x00\x00\x00\x00WEBPVP8X")
	copy(webp[24:], []byte{99, 0, 0, 49, 0, 0})
	for _, c := range []struct {
		image []byte
		want  opngw.ImageInfo
	}{
		{devPNG(640, 480), opngw.ImageInfo{Format: "image/png", FileSize: 33, Width: 640, Height: 480}},
		{devJPEG(300, 200), opngw.ImageInfo{Format: "image/jpeg", FileSize: 33, Width: 300, Height: 200}},
		{[]byte("GIF89a\x0a\x00\x05\x00\x00\x00\x00"), opngw.ImageInfo{Format: "image/gif", FileSize: 13, Width: 10, Height: 5}},
		{webp, opngw.ImageInfo{Format: "image/webp", FileSize: 30, Width: 100, Height: 50}},
		{[]byte(`<?xml version="1.0"?><svg xmlns="http://www.w3.org/2000/svg"/>`), opngw.ImageInfo{Format: "image/svg+xml"}},
	} {
		got, err := images.Info(ctx, bytes.NewReader(c.image))
		if err != nil || got != c.want {
			t.Fatalf("info = %+v, %v; want %+v", got, err, c.want)
		}
	}
	var ie *opngw.ImagesError
	if _, err := images.Info(ctx, strings.NewReader("nope")); !errors.As(err, &ie) || ie.Code != 9412 {
		t.Fatalf("not an image: %v", err)
	}
}

func TestImagesTransformPassesThrough(t *testing.T) {
	ctx := context.Background()
	_, env := start(t, dev.Options{Bindings: map[string]dev.Binding{"media": {Kind: opngw.KindImages}}})
	images, _ := env.Images("media")
	result, err := images.Input(bytes.NewReader(devPNG(8, 4))).Transform(opngw.ImageTransform{"width": 2}).
		Output(ctx, opngw.ImageOutput{Format: "image/png"})
	if err != nil {
		t.Fatal(err)
	}
	if result.ContentType() != "image/png" || !bytes.Equal(result.Bytes(), devPNG(8, 4)) {
		t.Fatalf("result = %s %v", result.ContentType(), result.Bytes())
	}
	_, err = images.Input(bytes.NewReader(devPNG(8, 4))).Output(ctx, opngw.ImageOutput{Format: "avif"})
	var ie *opngw.ImagesError
	if !errors.As(err, &ie) || ie.Code != 9432 || !strings.Contains(ie.Message, "needs opngw") {
		t.Fatalf("conversion: %v", err)
	}
}
