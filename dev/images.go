package dev

// The dev runtime's images binding (opngw ADR-0131 §2), low fidelity like `wrangler dev`: info
// reads format and dimensions from the PNG, JPEG, GIF and WebP headers (SVG: the format only),
// and transform returns the input unchanged when the output format is the input's (SVG always
// passes through); transformations and draws are not applied, and a format conversion is
// refused with 9432, as it needs opngw's image engine.

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"io"
	"mime"
	"mime/multipart"
	"net/http"
	"strconv"
	"strings"
)

// imagesMaxRequest is Cloudflare's input limit plus room for the overlays.
const imagesMaxRequest = 200 << 20

// sniffedImage is what the headers tell; width and height are 0 for SVG.
type sniffedImage struct {
	format        string
	width, height int
}

// sniffImage reads an image's format and dimensions from its header; ok is false when it is no
// known image.
func sniffImage(b []byte) (img sniffedImage, ok bool) {
	be16 := func(i int) int { return int(binary.BigEndian.Uint16(b[i:])) }
	le16 := func(i int) int { return int(binary.LittleEndian.Uint16(b[i:])) }
	le24 := func(i int) int { return int(b[i]) | int(b[i+1])<<8 | int(b[i+2])<<16 }
	switch {
	case len(b) >= 24 && bytes.HasPrefix(b, []byte("\x89PNG")):
		return sniffedImage{"image/png", int(binary.BigEndian.Uint32(b[16:])), int(binary.BigEndian.Uint32(b[20:]))}, true
	case len(b) >= 10 && (bytes.HasPrefix(b, []byte("GIF87a")) || bytes.HasPrefix(b, []byte("GIF89a"))):
		return sniffedImage{"image/gif", le16(6), le16(8)}, true
	case len(b) >= 30 && string(b[:4]) == "RIFF" && string(b[8:12]) == "WEBP":
		switch string(b[12:16]) {
		case "VP8 ":
			return sniffedImage{"image/webp", le16(26) & 0x3fff, le16(28) & 0x3fff}, true
		case "VP8L":
			w := 1 + (int(b[22]&0x3f)<<8 | int(b[21]))
			h := 1 + (int(b[24]&0x0f)<<10 | int(b[23])<<2 | int(b[22]&0xc0)>>6)
			return sniffedImage{"image/webp", w, h}, true
		case "VP8X":
			return sniffedImage{"image/webp", 1 + le24(24), 1 + le24(27)}, true
		}
		return sniffedImage{}, false
	case len(b) >= 4 && b[0] == 0xff && b[1] == 0xd8:
		for i := 2; i+9 <= len(b); {
			if b[i] != 0xff {
				return sniffedImage{}, false
			}
			marker := b[i+1]
			switch {
			case marker == 0xff:
				i++
			case marker == 0x01 || (marker >= 0xd0 && marker <= 0xd9):
				i += 2
			case marker >= 0xc0 && marker <= 0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc:
				return sniffedImage{"image/jpeg", be16(i + 7), be16(i + 5)}, true
			default:
				i += 2 + be16(i+2)
			}
		}
		return sniffedImage{}, false
	}
	head := b
	if len(head) > 1024 {
		head = head[:1024]
	}
	text := strings.TrimLeft(strings.TrimPrefix(string(head), "\uFEFF"), " \t\r\n")
	if (strings.HasPrefix(text, "<?xml") || strings.HasPrefix(text, "<svg") || strings.HasPrefix(text, "<!--")) &&
		strings.Contains(text, "<svg") {
		return sniffedImage{format: "image/svg+xml"}, true
	}
	return sniffedImage{}, false
}

func imagesFail(status, code int, message string) *rpcError {
	return fail(status, "images_"+strconv.Itoa(code), message)
}

func sniffOrFail(b []byte) (sniffedImage, error) {
	img, ok := sniffImage(b)
	if !ok {
		return img, imagesFail(415, 9412, "the input is not a supported image")
	}
	return img, nil
}

var imagesMIME = map[string]string{
	"avif": "image/avif", "webp": "image/webp", "jpeg": "image/jpeg", "jpg": "image/jpeg",
	"png": "image/png", "gif": "image/gif",
}

func (r *Runtime) serveImages(w http.ResponseWriter, req *http.Request, tail string) error {
	if tail != "info" && tail != "transform" {
		return unknownCall()
	}
	if req.Method != http.MethodPost {
		return methodNotAllowed("POST")
	}
	body, err := io.ReadAll(io.LimitReader(req.Body, imagesMaxRequest+1))
	if err != nil {
		return invalid(err.Error())
	}
	if len(body) > imagesMaxRequest {
		return imagesFail(413, 9413, "the request is too large")
	}
	if tail == "info" {
		img, err := sniffOrFail(body)
		if err != nil {
			return err
		}
		if img.format == "image/svg+xml" {
			writeJSON(w, 200, map[string]any{"format": img.format})
		} else {
			writeJSON(w, 200, map[string]any{"format": img.format, "fileSize": len(body), "width": img.width, "height": img.height})
		}
		return nil
	}
	_, params, err := mime.ParseMediaType(req.Header.Get("content-type"))
	if err != nil || params["boundary"] == "" {
		return imagesFail(400, 9401, "the request is not multipart/form-data")
	}
	parts := map[string][]byte{}
	mr := multipart.NewReader(bytes.NewReader(body), params["boundary"])
	for {
		p, err := mr.NextPart()
		if err == io.EOF {
			break
		}
		if err != nil {
			return imagesFail(400, 9401, "the multipart body is not valid: "+err.Error())
		}
		data, err := io.ReadAll(p)
		if err != nil {
			return imagesFail(400, 9401, "the multipart body is not valid: "+err.Error())
		}
		parts[p.FormName()] = data
	}
	var options struct {
		Output struct {
			Format string `json:"format"`
		} `json:"output"`
	}
	if err := json.Unmarshal(parts["options"], &options); err != nil {
		return imagesFail(400, 9401, "the options part is not valid JSON")
	}
	image, ok := parts["image"]
	if !ok {
		return imagesFail(400, 9401, "the image part is missing")
	}
	img, err := sniffOrFail(image)
	if err != nil {
		return err
	}
	wanted := strings.ToLower(options.Output.Format)
	if m, ok := imagesMIME[wanted]; ok {
		wanted = m
	}
	if img.format != "image/svg+xml" && wanted != img.format {
		if wanted == "" {
			wanted = "none"
		}
		return imagesFail(415, 9432, "format conversion ("+img.format+" to "+wanted+") needs opngw (the dev runtime is low fidelity)")
	}
	w.Header().Set("content-type", img.format)
	if img.format != "image/svg+xml" {
		w.Header().Set("x-opngw-images-width", strconv.Itoa(img.width))
		w.Header().Set("x-opngw-images-height", strconv.Itoa(img.height))
	}
	w.Header().Set("content-length", strconv.Itoa(len(image)))
	w.WriteHeader(200)
	_, _ = w.Write(image)
	return nil
}
