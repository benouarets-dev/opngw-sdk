package opngw

// KV namespaces (opngw ADR-0090), like Workers KV: values by key with metadata and an
// expiration, listed in the order of their bytes. Reads are strongly consistent on opngw (one
// database per namespace); GetOptions.CacheTTL lets the runner's proxy keep a value that long.

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"time"
)

// Limits of KV namespaces.
const (
	KVMaxKey      = 512
	KVMaxValue    = 2 << 20
	KVMaxMetadata = 1024
)

const (
	kvMetadataHeader   = "x-opngw-kv-metadata"
	kvExpirationHeader = "x-opngw-kv-expiration"
)

// KV is a KV namespace binding. It is safe for concurrent use.
//
//	config, err := env.KV("config")
//	err = config.Put(ctx, "flags", []byte(`{"beta":true}`), &opngw.KVPutOptions{ExpirationTTL: time.Hour})
//	v, err := config.Get(ctx, "flags", nil) // errors.Is(err, opngw.ErrKeyNotFound) when missing
type KV struct {
	env      *Env
	name     string
	override string
}

// KVValue is a stored value with its metadata.
type KVValue struct {
	Value []byte
	// Metadata is the JSON stored with the value, nil without.
	Metadata json.RawMessage
	// Expiration is when the key expires; zero without.
	Expiration time.Time
}

// KVGetOptions tune a read.
type KVGetOptions struct {
	// CacheTTL (at least 30 s) lets the runner's proxy serve the value from its cache that long.
	CacheTTL time.Duration
}

// KVPutOptions tune a write.
type KVPutOptions struct {
	// Expiration is when the key expires (at least 60 s ahead); ExpirationTTL is the same
	// relative to now. Set one of them.
	Expiration    time.Time
	ExpirationTTL time.Duration
	// Metadata is stored with the value (JSON, at most 1024 bytes): a json.RawMessage or any
	// value json.Marshal takes.
	Metadata any
}

// KVListOptions select a page of keys.
type KVListOptions struct {
	Prefix string
	// Cursor continues a list (KVList.Cursor of the previous page).
	Cursor string
	// Limit is 1–1000; 0 means 1000.
	Limit int
}

// KVKey is one key of a list.
type KVKey struct {
	Name       string
	Expiration time.Time
	Metadata   json.RawMessage
}

// KVList is a page of keys; Cursor is empty when Complete.
type KVList struct {
	Keys     []KVKey
	Complete bool
	Cursor   string
}

// KV returns the KV namespace of that name. It fails with ErrBindingNotFound or ErrWrongKind.
func (e *Env) KV(name string) (*KV, error) {
	b, err := e.binding(name, KindKV, func(c BindingConfig) (any, error) {
		return &KV{env: e, name: name, override: c.URL}, nil
	})
	if err != nil {
		return nil, err
	}
	return b.(*KV), nil
}

// Name returns the binding's name.
func (k *KV) Name() string { return k.name }

func (k *KV) checkKey(key string) error {
	if key == "" {
		return invalid(k.name, "a key is not empty")
	}
	if len(key) > KVMaxKey {
		return newError(k.name, "too_large", "a key has at most 512 bytes", ErrTooLarge)
	}
	return nil
}

func (k *KV) url(rest string) (string, error) {
	r, err := k.env.rpc(k.name, k.override)
	if err != nil {
		return "", err
	}
	return r.base + "/v1/kv/" + url.PathEscape(k.name) + "/" + rest, nil
}

func (k *KV) do(ctx context.Context, req call) (*http.Response, error) {
	r, err := k.env.rpc(k.name, k.override)
	if err != nil {
		return nil, err
	}
	req.binding = k.name
	res, err := r.do(ctx, req)
	if err != nil {
		return nil, err
	}
	if res.StatusCode >= 300 {
		return nil, responseError(res, req)
	}
	return res, nil
}

// Get reads a value; a missing or expired key fails with ErrKeyNotFound.
func (k *KV) Get(ctx context.Context, key string, opts *KVGetOptions) (*KVValue, error) {
	if err := k.checkKey(key); err != nil {
		return nil, err
	}
	rest := "values/" + url.PathEscape(key)
	if opts != nil && opts.CacheTTL > 0 {
		seconds := int64(opts.CacheTTL / time.Second)
		if seconds < 30 {
			return nil, invalid(k.name, "CacheTTL is at least 30 seconds")
		}
		rest += "?cache_ttl=" + strconv.FormatInt(seconds, 10)
	}
	u, err := k.url(rest)
	if err != nil {
		return nil, err
	}
	res, err := k.do(ctx, call{method: http.MethodGet, url: u, key: true})
	if err != nil {
		return nil, err
	}
	defer res.Body.Close()
	value, err := io.ReadAll(io.LimitReader(res.Body, KVMaxValue+1))
	if err != nil {
		return nil, networkError(ctx, k.name, err)
	}
	out := &KVValue{Value: value}
	if m := res.Header.Get(kvMetadataHeader); m != "" {
		if text, err := url.PathUnescape(m); err == nil && json.Valid([]byte(text)) {
			out.Metadata = json.RawMessage(text)
		}
	}
	if x := res.Header.Get(kvExpirationHeader); x != "" {
		if seconds, err := strconv.ParseInt(x, 10, 64); err == nil {
			out.Expiration = time.Unix(seconds, 0).UTC()
		}
	}
	return out, nil
}

// GetMany reads up to 100 keys at once (Workers KV's get with an array of keys), concurrently.
// A missing or expired key maps to nil; any other error fails the call.
func (k *KV) GetMany(ctx context.Context, keys []string, opts *KVGetOptions) (map[string]*KVValue, error) {
	if len(keys) > 100 {
		return nil, invalid(k.name, "GetMany takes at most 100 keys")
	}
	type got struct {
		key   string
		value *KVValue
		err   error
	}
	results := make(chan got, len(keys))
	for _, key := range keys {
		go func() {
			v, err := k.Get(ctx, key, opts)
			if errors.Is(err, ErrKeyNotFound) {
				v, err = nil, nil
			}
			results <- got{key, v, err}
		}()
	}
	out := make(map[string]*KVValue, len(keys))
	var first error
	for range keys {
		r := <-results
		if r.err != nil && first == nil {
			first = r.err
		}
		out[r.key] = r.value
	}
	if first != nil {
		return nil, first
	}
	return out, nil
}

// Put stores value under key; the last write wins.
func (k *KV) Put(ctx context.Context, key string, value []byte, opts *KVPutOptions) error {
	if err := k.checkKey(key); err != nil {
		return err
	}
	if len(value) > KVMaxValue {
		return newError(k.name, "too_large", "a value has at most 2 MiB", ErrTooLarge)
	}
	query := url.Values{}
	header := http.Header{"Content-Type": {"application/octet-stream"}}
	if opts != nil {
		if !opts.Expiration.IsZero() {
			query.Set("expiration", strconv.FormatInt(opts.Expiration.Unix(), 10))
		}
		if opts.ExpirationTTL > 0 {
			query.Set("expiration_ttl", strconv.FormatInt(int64(opts.ExpirationTTL/time.Second), 10))
		}
		if opts.Metadata != nil {
			raw, ok := opts.Metadata.(json.RawMessage)
			if !ok {
				data, err := json.Marshal(opts.Metadata)
				if err != nil {
					return invalid(k.name, "the metadata is not JSON: %v", err)
				}
				raw = data
			}
			if len(raw) > KVMaxMetadata {
				return newError(k.name, "too_large", "metadata has at most 1024 bytes as JSON", ErrTooLarge)
			}
			header.Set(kvMetadataHeader, url.PathEscape(string(raw)))
		}
	}
	rest := "values/" + url.PathEscape(key)
	if len(query) > 0 {
		rest += "?" + query.Encode()
	}
	u, err := k.url(rest)
	if err != nil {
		return err
	}
	res, err := k.do(ctx, call{method: http.MethodPut, url: u, header: header, body: bytes.NewReader(value), length: int64(len(value))})
	if err != nil {
		return err
	}
	return res.Body.Close()
}

// Delete removes key; a missing key is no error.
func (k *KV) Delete(ctx context.Context, key string) error {
	if err := k.checkKey(key); err != nil {
		return err
	}
	u, err := k.url("values/" + url.PathEscape(key))
	if err != nil {
		return err
	}
	res, err := k.do(ctx, call{method: http.MethodDelete, url: u})
	if err != nil {
		return err
	}
	return res.Body.Close()
}

// List returns a page of keys in the order of their bytes.
func (k *KV) List(ctx context.Context, opts *KVListOptions) (*KVList, error) {
	query := url.Values{}
	if opts != nil {
		if opts.Prefix != "" {
			query.Set("prefix", opts.Prefix)
		}
		if opts.Cursor != "" {
			query.Set("cursor", opts.Cursor)
		}
		if opts.Limit != 0 {
			if opts.Limit < 1 || opts.Limit > 1000 {
				return nil, invalid(k.name, "Limit is 1 to 1000")
			}
			query.Set("limit", strconv.Itoa(opts.Limit))
		}
	}
	rest := "keys"
	if len(query) > 0 {
		rest += "?" + query.Encode()
	}
	u, err := k.url(rest)
	if err != nil {
		return nil, err
	}
	res, err := k.do(ctx, call{method: http.MethodGet, url: u})
	if err != nil {
		return nil, err
	}
	var body struct {
		Keys []struct {
			Name       string          `json:"name"`
			Expiration *int64          `json:"expiration"`
			Metadata   json.RawMessage `json:"metadata"`
		} `json:"keys"`
		Complete bool    `json:"list_complete"`
		Cursor   *string `json:"cursor"`
	}
	if err := decodeJSON(res, k.name, &body); err != nil {
		return nil, err
	}
	out := &KVList{Complete: body.Complete, Keys: make([]KVKey, 0, len(body.Keys))}
	if body.Cursor != nil {
		out.Cursor = *body.Cursor
	}
	for _, key := range body.Keys {
		entry := KVKey{Name: key.Name, Metadata: key.Metadata}
		if key.Expiration != nil {
			entry.Expiration = time.Unix(*key.Expiration, 0).UTC()
		}
		out.Keys = append(out.Keys, entry)
	}
	return out, nil
}

// String describes the binding.
func (k *KV) String() string { return fmt.Sprintf("kv %s", k.name) }
