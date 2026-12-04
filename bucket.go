package opngw

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"iter"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"
)

// metaPrefix is the header prefix of custom object metadata (x-opngw-meta-<name>).
const metaPrefix = "X-Opngw-Meta-"

// maxKey is the longest object key, in bytes.
const maxKey = 1024

// Bucket is a bucket binding (kind bucket), shaped like Cloudflare R2.
type Bucket struct {
	name     string
	env      *Env
	override string
}

// HTTPMetadata are the HTTP headers stored with an object (R2's httpMetadata).
type HTTPMetadata struct {
	ContentType        string
	ContentLanguage    string
	ContentDisposition string
	ContentEncoding    string
	CacheControl       string
}

// Object is an object's metadata and, from Get, its body (R2's R2Object and R2ObjectBody).
type Object struct {
	Key  string
	Size int64
	// ETag is the entity tag without quotes; HTTPETag is the quoted form of the ETag header.
	ETag     string
	HTTPETag string
	Uploaded time.Time
	// HTTPMetadata are the object's stored headers (not filled in by List).
	HTTPMetadata HTTPMetadata
	// CustomMetadata are the object's x-opngw-meta-<name> values, names in lower case (not
	// filled in by List).
	CustomMetadata map[string]string
	// Range is the part of the object a ranged Get returned, nil for the whole object.
	Range *ObjectRange
	// VersionID is the object's version (opngw ADR-0107), from Get, Head and Put once the
	// bucket has had versioning; "" otherwise.
	VersionID string
	// Body streams the object's content (Get only; nil otherwise). Close it when done.
	Body io.ReadCloser
}

// ObjectRange is the byte range a ranged Get returned.
type ObjectRange struct {
	Offset int64
	Length int64
}

// Range asks for part of an object: Length bytes from Offset (Length 0: to the end), or with
// Suffix > 0 the last Suffix bytes.
type Range struct {
	Offset int64
	Length int64
	Suffix int64
}

// GetOptions are the options of Get.
type GetOptions struct {
	Range *Range
	// VersionID reads that version of the object instead of the current one (opngw ADR-0107).
	VersionID string
	// IfMatch makes Get fail with ErrPreconditionFailed unless the object's entity tag is this
	// one (with or without quotes, or "*").
	IfMatch string
	// IfNoneMatch makes Get fail with ErrNotModified when the object's entity tag is this one.
	IfNoneMatch string
	// UploadedBefore makes Get fail with ErrPreconditionFailed unless the object was uploaded at
	// or before this time, to the second (R2's uploadedBefore, sent as If-Unmodified-Since).
	// IfMatch takes precedence (RFC 9110).
	UploadedBefore time.Time
	// UploadedAfter makes Get fail with ErrNotModified unless the object was uploaded after this
	// time, to the second (R2's uploadedAfter, sent as If-Modified-Since). IfNoneMatch takes
	// precedence (RFC 9110).
	UploadedAfter time.Time
}

// PutOptions are the options of Put.
type PutOptions struct {
	HTTPMetadata HTTPMetadata
	// CustomMetadata is stored with the object (at most 2 KiB together). Names are HTTP token
	// characters and are stored in lower case; values should be ASCII.
	CustomMetadata map[string]string
	// Size is the body's length when known. With 0 the SDK infers it for *bytes.Reader,
	// *bytes.Buffer and *strings.Reader and streams any other reader chunked: the proxy then
	// stores a long body in parts of 8 MiB (a multipart upload). At most 5 GiB.
	Size int64
	// Conditions on the object the upload replaces (R2's onlyIf); when one does not hold, Put
	// stores nothing and fails with ErrPreconditionFailed, also when the object changes while
	// the upload runs. IfMatch: the current entity tag is this one ("*": an object exists).
	// IfNoneMatch: it is not ("*": no object exists). UploadedBefore / UploadedAfter: the current
	// object was uploaded at or before / after this time, to the second (no object: fails).
	// IfMatch takes precedence over UploadedBefore, IfNoneMatch over UploadedAfter (RFC 9110).
	IfMatch        string
	IfNoneMatch    string
	UploadedBefore time.Time
	UploadedAfter  time.Time
}

// ListOptions are the options of List.
type ListOptions struct {
	Prefix    string
	Delimiter string
	Cursor    string
	// Limit is the page size, 1 to 1000; 0 means 1000.
	Limit int
}

// Listing is one page of a bucket's objects.
type Listing struct {
	Objects []Object
	// DelimitedPrefixes are the common prefixes up to Delimiter ("folders").
	DelimitedPrefixes []string
	Truncated         bool
	// Cursor continues the listing while Truncated.
	Cursor string
}

// Bucket returns the bucket binding of that name (R2-like). It fails with ErrBindingNotFound or
// ErrWrongKind.
func (e *Env) Bucket(name string) (*Bucket, error) {
	b, err := e.binding(name, KindBucket, func(c BindingConfig) (any, error) {
		return &Bucket{name: name, env: e, override: c.URL}, nil
	})
	if err != nil {
		return nil, err
	}
	return b.(*Bucket), nil
}

// Name returns the binding's name.
func (b *Bucket) Name() string { return b.name }

// Get returns the object with a streamed body; close Object.Body when done. A missing object is
// ErrObjectNotFound; an unsatisfiable range ErrRangeNotSatisfiable ([Error.Size] has the
// object's size); failed conditions ErrPreconditionFailed (IfMatch, UploadedBefore) or
// ErrNotModified (IfNoneMatch, UploadedAfter).
func (b *Bucket) Get(ctx context.Context, key string, opts *GetOptions) (*Object, error) {
	// Asked for explicitly, so no client decompresses an object stored with content-encoding.
	header := http.Header{"Accept-Encoding": {"identity"}}
	if opts != nil {
		if opts.Range != nil {
			r, err := rangeHeader(*opts.Range)
			if err != nil {
				return nil, invalid(b.name, "%v", err)
			}
			header.Set("Range", r)
		}
		setConditions(header, opts.IfMatch, opts.IfNoneMatch, opts.UploadedBefore, opts.UploadedAfter)
	}
	version := ""
	if opts != nil {
		version = opts.VersionID
	}
	res, err := b.objectAt(ctx, http.MethodGet, key, version, header, nil, 0)
	if err != nil {
		return nil, err
	}
	obj := objectFromHeaders(key, res.Header, res.ContentLength)
	obj.Body = res.Body
	return obj, nil
}

// Head returns the object's metadata; a missing object is ErrObjectNotFound.
func (b *Bucket) Head(ctx context.Context, key string) (*Object, error) {
	return b.HeadVersion(ctx, key, "")
}

// HeadVersion returns the metadata of one version of the object (opngw ADR-0107); "" is the
// current one. A missing version, or one that is a delete marker, is ErrObjectNotFound.
func (b *Bucket) HeadVersion(ctx context.Context, key, versionID string) (*Object, error) {
	res, err := b.objectAt(ctx, http.MethodHead, key, versionID, nil, nil, 0)
	if err != nil {
		return nil, err
	}
	res.Body.Close()
	return objectFromHeaders(key, res.Header, res.ContentLength), nil
}

// Put stores an object, streaming body as it is read (nil stores an empty object). A condition
// of opts that does not hold is ErrPreconditionFailed, and nothing is stored.
func (b *Bucket) Put(ctx context.Context, key string, body io.Reader, opts *PutOptions) (*Object, error) {
	if opts == nil {
		opts = &PutOptions{}
	}
	if opts.Size < 0 {
		return nil, invalid(b.name, "size must not be negative")
	}
	header := http.Header{}
	for name, value := range map[string]string{
		"Content-Type":        opts.HTTPMetadata.ContentType,
		"Content-Language":    opts.HTTPMetadata.ContentLanguage,
		"Content-Disposition": opts.HTTPMetadata.ContentDisposition,
		"Content-Encoding":    opts.HTTPMetadata.ContentEncoding,
		"Cache-Control":       opts.HTTPMetadata.CacheControl,
	} {
		if value != "" {
			header.Set(name, value)
		}
	}
	custom := make(map[string]string, len(opts.CustomMetadata))
	for name, value := range opts.CustomMetadata {
		if !validToken(name) {
			return nil, invalid(b.name, "metadata name %q is not an HTTP token", name)
		}
		header.Set(metaPrefix+name, value)
		custom[strings.ToLower(name)] = value
	}
	setConditions(header, opts.IfMatch, opts.IfNoneMatch, opts.UploadedBefore, opts.UploadedAfter)
	if body == nil {
		body = http.NoBody
	}
	if body != http.NoBody && len(header.Values("If-Match"))+len(header.Values("If-None-Match"))+
		len(header.Values("If-Unmodified-Since"))+len(header.Values("If-Modified-Since")) > 0 {
		// A failed condition is answered before the body is read, and the proxy closes the
		// connection. Without Expect, net/http may still be writing the body and report the
		// broken pipe instead of the answer; with it, the transport waits for "100 Continue" (or
		// the final answer) before it sends the body (ExpectContinueTimeout of the client). The
		// connection is not reused afterwards: after an early answer the proxy closes it, and a
		// PUT on a pooled connection that was closed is not retried.
		header.Set("Expect", "100-continue")
		header.Set("Connection", "close")
	}
	res, err := b.object(ctx, http.MethodPut, key, header, body, opts.Size)
	if err != nil {
		return nil, err
	}
	var stored struct {
		Key       string      `json:"key"`
		Size      json.Number `json:"size"`
		ETag      string      `json:"etag"`
		VersionID *string     `json:"version_id"`
	}
	if err := decodeJSON(res, b.name, &stored); err != nil {
		return nil, err
	}
	etag := strings.Trim(stored.ETag, `"`)
	if stored.Key == "" {
		stored.Key = key
	}
	return &Object{
		Key:            stored.Key,
		Size:           int64Of(stored.Size),
		ETag:           etag,
		HTTPETag:       `"` + etag + `"`,
		Uploaded:       time.Now().UTC(),
		HTTPMetadata:   opts.HTTPMetadata,
		CustomMetadata: custom,
		VersionID:      versionOf(stored.VersionID, res.Header),
	}, nil
}

func versionOf(id *string, h http.Header) string {
	if id != nil {
		return *id
	}
	return h.Get("X-Opngw-Version-Id")
}

// DeleteVersion removes one version of an object for good (opngw ADR-0107); the newest
// remaining version becomes current. A missing version is not an error.
func (b *Bucket) DeleteVersion(ctx context.Context, key, versionID string) error {
	if versionID == "" {
		return invalid(b.name, "a version id is needed; Delete removes the current object")
	}
	res, err := b.objectAt(ctx, http.MethodDelete, key, versionID, nil, nil, 0)
	if err != nil {
		return err
	}
	_, _ = io.Copy(io.Discard, io.LimitReader(res.Body, maxErrorBody))
	res.Body.Close()
	return nil
}

// ListVersionsOptions configure [Bucket.ListVersions].
type ListVersionsOptions struct {
	Prefix string
	Cursor string
	// Limit counts keys (1–1000; 0 means 1000): a page ends after a key's last version.
	Limit int
}

// ObjectVersion is one version of an object in a listing, or a delete marker.
type ObjectVersion struct {
	Key       string
	VersionID string
	// Latest marks the current version of its key.
	Latest bool
	// DeleteMarker marks a delete of a versioned bucket (no size, no entity tag).
	DeleteMarker bool
	Size         int64
	ETag         string
	Uploaded     time.Time
}

// VersionListing is one page of [Bucket.ListVersions].
type VersionListing struct {
	// Versions by key, newest first within a key.
	Versions  []ObjectVersion
	Truncated bool
	// Cursor continues the listing while Truncated.
	Cursor string
}

// ListVersions lists every version and delete marker of the bucket's objects (opngw
// ADR-0107), one page; pass VersionListing.Cursor as ListVersionsOptions.Cursor to continue
// while Truncated. A bucket without versioning lists its objects with the version "null".
func (b *Bucket) ListVersions(ctx context.Context, opts *ListVersionsOptions) (*VersionListing, error) {
	if opts == nil {
		opts = &ListVersionsOptions{}
	}
	if opts.Limit < 0 || opts.Limit > 1000 {
		return nil, invalid(b.name, "limit must be between 1 and 1000")
	}
	r, err := b.env.rpc(b.name, b.override)
	if err != nil {
		return nil, err
	}
	query := url.Values{}
	if opts.Prefix != "" {
		query.Set("prefix", opts.Prefix)
	}
	if opts.Cursor != "" {
		query.Set("cursor", opts.Cursor)
	}
	if opts.Limit > 0 {
		query.Set("limit", strconv.Itoa(opts.Limit))
	}
	target := r.base + "/v1/buckets/" + url.PathEscape(b.name) + "/versions"
	if len(query) > 0 {
		target += "?" + query.Encode()
	}
	req := call{binding: b.name, method: http.MethodGet, url: target}
	res, err := r.do(ctx, req)
	if err != nil {
		return nil, err
	}
	if res.StatusCode != http.StatusOK {
		return nil, responseError(res, req)
	}
	var page struct {
		Versions []struct {
			Key          string      `json:"key"`
			VersionID    string      `json:"version_id"`
			Latest       bool        `json:"latest"`
			DeleteMarker bool        `json:"delete_marker"`
			Size         json.Number `json:"size"`
			ETag         *string     `json:"etag"`
			Uploaded     string      `json:"uploaded"`
		} `json:"versions"`
		Truncated bool    `json:"truncated"`
		Cursor    *string `json:"cursor"`
	}
	if err := decodeJSON(res, b.name, &page); err != nil {
		return nil, err
	}
	out := &VersionListing{Versions: make([]ObjectVersion, len(page.Versions)), Truncated: page.Truncated}
	if page.Cursor != nil {
		out.Cursor = *page.Cursor
	}
	for i, v := range page.Versions {
		uploaded, _ := time.Parse(time.RFC3339Nano, v.Uploaded)
		etag := ""
		if v.ETag != nil {
			etag = strings.Trim(*v.ETag, `"`)
		}
		out.Versions[i] = ObjectVersion{Key: v.Key, VersionID: v.VersionID, Latest: v.Latest, DeleteMarker: v.DeleteMarker,
			Size: int64Of(v.Size), ETag: etag, Uploaded: uploaded}
	}
	return out, nil
}

// Delete deletes objects; missing objects are not an error.
func (b *Bucket) Delete(ctx context.Context, keys ...string) error {
	for _, key := range keys {
		if err := checkKey(b.name, key); err != nil {
			return err
		}
	}
	for _, key := range keys {
		res, err := b.object(ctx, http.MethodDelete, key, nil, nil, 0)
		if err != nil {
			return err
		}
		_, _ = io.Copy(io.Discard, io.LimitReader(res.Body, maxErrorBody))
		res.Body.Close()
	}
	return nil
}

// List returns one page of objects; pass Listing.Cursor as ListOptions.Cursor to continue
// while Listing.Truncated, or use All.
func (b *Bucket) List(ctx context.Context, opts *ListOptions) (*Listing, error) {
	if opts == nil {
		opts = &ListOptions{}
	}
	if opts.Limit < 0 || opts.Limit > 1000 {
		return nil, invalid(b.name, "limit must be between 1 and 1000")
	}
	r, err := b.env.rpc(b.name, b.override)
	if err != nil {
		return nil, err
	}
	query := url.Values{}
	if opts.Prefix != "" {
		query.Set("prefix", opts.Prefix)
	}
	if opts.Delimiter != "" {
		query.Set("delimiter", opts.Delimiter)
	}
	if opts.Cursor != "" {
		query.Set("cursor", opts.Cursor)
	}
	if opts.Limit > 0 {
		query.Set("limit", strconv.Itoa(opts.Limit))
	}
	target := r.base + "/v1/buckets/" + url.PathEscape(b.name) + "/objects"
	if len(query) > 0 {
		target += "?" + query.Encode()
	}
	req := call{binding: b.name, method: http.MethodGet, url: target}
	res, err := r.do(ctx, req)
	if err != nil {
		return nil, err
	}
	if res.StatusCode != http.StatusOK {
		return nil, responseError(res, req)
	}
	var page struct {
		Objects []struct {
			Key      string      `json:"key"`
			Size     json.Number `json:"size"`
			ETag     string      `json:"etag"`
			Uploaded string      `json:"uploaded"`
		} `json:"objects"`
		Prefixes  []string `json:"prefixes"`
		Truncated bool     `json:"truncated"`
		Cursor    *string  `json:"cursor"`
	}
	if err := decodeJSON(res, b.name, &page); err != nil {
		return nil, err
	}
	out := &Listing{
		Objects:           make([]Object, len(page.Objects)),
		DelimitedPrefixes: page.Prefixes,
		Truncated:         page.Truncated,
	}
	if out.DelimitedPrefixes == nil {
		out.DelimitedPrefixes = []string{}
	}
	if page.Cursor != nil {
		out.Cursor = *page.Cursor
	}
	for i, o := range page.Objects {
		uploaded, _ := time.Parse(time.RFC3339Nano, o.Uploaded)
		etag := strings.Trim(o.ETag, `"`)
		out.Objects[i] = Object{
			Key:            o.Key,
			Size:           int64Of(o.Size),
			ETag:           etag,
			HTTPETag:       `"` + etag + `"`,
			Uploaded:       uploaded,
			CustomMetadata: map[string]string{},
		}
	}
	return out, nil
}

// All lists every object page by page, starting at opts.Cursor; it stops at the first error.
func (b *Bucket) All(ctx context.Context, opts *ListOptions) iter.Seq2[Object, error] {
	return func(yield func(Object, error) bool) {
		next := ListOptions{}
		if opts != nil {
			next = *opts
		}
		for {
			page, err := b.List(ctx, &next)
			if err != nil {
				yield(Object{}, err)
				return
			}
			for _, o := range page.Objects {
				if !yield(o, nil) {
					return
				}
			}
			if !page.Truncated || page.Cursor == "" {
				return
			}
			next.Cursor = page.Cursor
		}
	}
}

// object sends a call on one object and returns a successful answer.
func (b *Bucket) object(ctx context.Context, method, key string, header http.Header, body io.Reader, size int64) (*http.Response, error) {
	return b.objectAt(ctx, method, key, "", header, body, size)
}

// objectAt is object on one version ("" is the current one).
func (b *Bucket) objectAt(ctx context.Context, method, key, version string, header http.Header, body io.Reader, size int64) (*http.Response, error) {
	if err := checkKey(b.name, key); err != nil {
		return nil, err
	}
	r, err := b.env.rpc(b.name, b.override)
	if err != nil {
		return nil, err
	}
	req := call{
		binding: b.name,
		method:  method,
		url:     r.base + "/v1/buckets/" + url.PathEscape(b.name) + "/objects/" + encodeKey(key) + versionQuery(version),
		header:  header,
		body:    body,
		length:  size,
		// Only GET and HEAD look for an existing object: a 404 on PUT or DELETE is the binding.
		object: method == http.MethodGet || method == http.MethodHead,
	}
	res, err := r.do(ctx, req)
	if err != nil {
		return nil, err
	}
	switch res.StatusCode {
	case http.StatusOK, http.StatusPartialContent, http.StatusNoContent:
		return res, nil
	}
	return nil, responseError(res, req)
}

func versionQuery(version string) string {
	if version == "" {
		return ""
	}
	return "?version_id=" + url.QueryEscape(version)
}

func checkKey(binding, key string) error {
	if key == "" || len(key) > maxKey {
		return invalid(binding, "an object key has 1 to %d bytes", maxKey)
	}
	return nil
}

// encodeKey percent-encodes an object key segment by segment; / stays a separator. Everything
// but unreserved characters (RFC 3986) is encoded, so the proxy's decoding gives the key back.
func encodeKey(key string) string {
	const hex = "0123456789ABCDEF"
	var sb strings.Builder
	for i := 0; i < len(key); i++ {
		c := key[i]
		if c == '/' || c == '-' || c == '_' || c == '.' || c == '~' ||
			(c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') {
			sb.WriteByte(c)
			continue
		}
		sb.WriteByte('%')
		sb.WriteByte(hex[c>>4])
		sb.WriteByte(hex[c&15])
	}
	return sb.String()
}

func rangeHeader(r Range) (string, error) {
	switch {
	case r.Offset < 0 || r.Length < 0 || r.Suffix < 0:
		return "", fmt.Errorf("a range has no negative numbers")
	case r.Suffix > 0 && (r.Offset != 0 || r.Length != 0):
		return "", fmt.Errorf("a suffix range has no offset or length")
	case r.Suffix > 0:
		return "bytes=-" + strconv.FormatInt(r.Suffix, 10), nil
	case r.Length == 0:
		return "bytes=" + strconv.FormatInt(r.Offset, 10) + "-", nil
	}
	return fmt.Sprintf("bytes=%d-%d", r.Offset, r.Offset+r.Length-1), nil
}

// setConditions sets the condition headers of RPC v1 (opngw ADR-0083's addendum): entity tags
// in quotes, dates as IMF-fixdate.
func setConditions(h http.Header, ifMatch, ifNoneMatch string, before, after time.Time) {
	if ifMatch != "" {
		h.Set("If-Match", quoteETag(ifMatch))
	}
	if ifNoneMatch != "" {
		h.Set("If-None-Match", quoteETag(ifNoneMatch))
	}
	if !before.IsZero() {
		h.Set("If-Unmodified-Since", before.UTC().Format(http.TimeFormat))
	}
	if !after.IsZero() {
		h.Set("If-Modified-Since", after.UTC().Format(http.TimeFormat))
	}
}

func quoteETag(etag string) string {
	if etag == "*" || strings.HasPrefix(etag, `"`) || strings.HasPrefix(etag, `W/"`) {
		return etag
	}
	return `"` + etag + `"`
}

var contentRange = regexp.MustCompile(`^bytes (\d+)-(\d+)/(\d+|\*)$`)

func objectFromHeaders(key string, h http.Header, length int64) *Object {
	etag := strings.Trim(strings.TrimPrefix(h.Get("ETag"), "W/"), `"`)
	obj := &Object{
		Key:      key,
		Size:     max(length, 0),
		ETag:     etag,
		HTTPETag: `"` + etag + `"`,
		HTTPMetadata: HTTPMetadata{
			ContentType:        h.Get("Content-Type"),
			ContentLanguage:    h.Get("Content-Language"),
			ContentDisposition: h.Get("Content-Disposition"),
			ContentEncoding:    h.Get("Content-Encoding"),
			CacheControl:       h.Get("Cache-Control"),
		},
		CustomMetadata: map[string]string{},
		VersionID:      h.Get("X-Opngw-Version-Id"),
	}
	if length < 0 {
		if n, err := strconv.ParseInt(h.Get("Content-Length"), 10, 64); err == nil {
			obj.Size = n
		}
	}
	if t, err := http.ParseTime(h.Get("Last-Modified")); err == nil {
		obj.Uploaded = t.UTC()
	}
	for name, values := range h {
		if rest, ok := strings.CutPrefix(name, metaPrefix); ok && len(values) > 0 {
			obj.CustomMetadata[strings.ToLower(rest)] = values[0]
		}
	}
	if m := contentRange.FindStringSubmatch(h.Get("Content-Range")); m != nil {
		first, _ := strconv.ParseInt(m[1], 10, 64)
		last, _ := strconv.ParseInt(m[2], 10, 64)
		obj.Range = &ObjectRange{Offset: first, Length: last - first + 1}
		if total, err := strconv.ParseInt(m[3], 10, 64); err == nil {
			obj.Size = total
		}
	}
	return obj
}

// validToken reports whether s is an HTTP token (RFC 9110), as a header name must be.
func validToken(s string) bool {
	if s == "" {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		if (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
			strings.IndexByte("!#$%&'*+-.^_`|~", c) >= 0 {
			continue
		}
		return false
	}
	return true
}
