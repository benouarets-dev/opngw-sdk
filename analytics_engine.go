package opngw

// Analytics Engine bindings (opngw ADR-0140): data points written into a dataset of the tenant,
// like Cloudflare Workers Analytics Engine's analytics_engine_datasets. Points are checked with
// Cloudflare's limits when they are written and sent in the background; the runner's bindings
// proxy stores them below /v1/analytics_engine/{name}/write. Data is read with the control plane's
// SQL API, never through the binding.

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"log/slog"
	"math"
	"net/http"
	"net/url"
	"sync"
	"time"
)

// Cloudflare's limits of a data point and of one request.
const (
	analyticsMaxBlobs      = 20
	analyticsMaxDoubles    = 20
	analyticsMaxIndexes    = 1
	analyticsMaxIndexBytes = 96
	analyticsMaxBlobBytes  = 16000
	analyticsMaxPoints     = 250
	analyticsSendTimeout   = time.Minute
)

// DataPoint is one data point like Cloudflare's AnalyticsEngineDataPoint. Blobs and Indexes hold
// strings, []byte or nil (stored as ""); Doubles are finite numbers. At most 20 blobs of 16,000
// bytes together, 20 doubles and 1 index of at most 96 bytes.
type DataPoint struct {
	Blobs   []any
	Doubles []float64
	Indexes []any
}

// AnalyticsEngineDataset is an Analytics Engine binding (kind analytics_engine). It is safe for
// concurrent use.
//
//	ds, err := env.AnalyticsEngine("events")
//	err = ds.WriteDataPoint(opngw.DataPoint{Blobs: []any{"GET", "/"}, Doubles: []float64{1}, Indexes: []any{"tenant-1"}})
//	err = ds.Flush(ctx) // before the process exits
type AnalyticsEngineDataset struct {
	env      *Env
	name     string
	override string

	mu      sync.Mutex
	pending []map[string]any
	running bool
	idle    chan struct{}
}

// AnalyticsEngine returns the Analytics Engine dataset binding of that name. It fails with
// ErrBindingNotFound or ErrWrongKind.
func (e *Env) AnalyticsEngine(name string) (*AnalyticsEngineDataset, error) {
	b, err := e.binding(name, KindAnalyticsEngine, func(c BindingConfig) (any, error) {
		return &AnalyticsEngineDataset{env: e, name: name, override: c.URL}, nil
	})
	if err != nil {
		return nil, err
	}
	return b.(*AnalyticsEngineDataset), nil
}

// Name is the binding's name.
func (b *AnalyticsEngineDataset) Name() string { return b.name }

// analyticsValue is the wire form of a blob or index and its size in bytes.
func analyticsValue(v any) (any, int, bool) {
	switch t := v.(type) {
	case nil:
		return nil, 0, true
	case string:
		return t, len(t), true
	case []byte:
		if t == nil {
			return nil, 0, true
		}
		return map[string]string{"base64": base64.StdEncoding.EncodeToString(t)}, len(t), true
	}
	return nil, 0, false
}

// encodeDataPoint checks a point with Cloudflare's limits and messages and returns its wire form.
func encodeDataPoint(name string, p DataPoint) (map[string]any, error) {
	if len(p.Doubles) > analyticsMaxDoubles {
		return nil, invalid(name, "writeDataPoint(): Maximum of %d doubles supported.", analyticsMaxDoubles)
	}
	if len(p.Blobs) > analyticsMaxBlobs {
		return nil, invalid(name, "writeDataPoint(): Maximum of %d blobs supported.", analyticsMaxBlobs)
	}
	if len(p.Indexes) > analyticsMaxIndexes {
		return nil, invalid(name, "writeDataPoint(): Maximum of %d indexes supported.", analyticsMaxIndexes)
	}
	out := map[string]any{}
	if p.Blobs != nil {
		blobs := make([]any, len(p.Blobs))
		size := 0
		for i, v := range p.Blobs {
			w, n, ok := analyticsValue(v)
			if !ok {
				return nil, invalid(name, "writeDataPoint(): a blob is a string, bytes or null")
			}
			blobs[i] = w
			size += n
		}
		if size > analyticsMaxBlobBytes {
			return nil, invalid(name, "writeDataPoint(): Cumulative size of blobs exceeds %d bytes).", analyticsMaxBlobBytes)
		}
		out["blobs"] = blobs
	}
	if p.Indexes != nil {
		indexes := make([]any, len(p.Indexes))
		for i, v := range p.Indexes {
			w, n, ok := analyticsValue(v)
			if !ok {
				return nil, invalid(name, "writeDataPoint(): an index is a string, bytes or null")
			}
			if n > analyticsMaxIndexBytes {
				return nil, invalid(name, "writeDataPoint(): Size of indexes[0] exceeds %d bytes).", analyticsMaxIndexBytes)
			}
			indexes[i] = w
		}
		out["indexes"] = indexes
	}
	if p.Doubles != nil {
		for _, d := range p.Doubles {
			if math.IsNaN(d) || math.IsInf(d, 0) {
				return nil, invalid(name, "writeDataPoint(): doubles are finite numbers")
			}
		}
		out["doubles"] = p.Doubles
	}
	return out, nil
}

// WriteDataPoint checks the point and sends it in the background, like Cloudflare's
// writeDataPoint: it fails only with ErrInvalid (Cloudflare's message) for a point that breaks a
// limit. Points written while a send is pending go together (at most 250 per request); failed
// sends are logged with log/slog, never returned. [AnalyticsEngineDataset.Flush] waits for them.
func (b *AnalyticsEngineDataset) WriteDataPoint(p DataPoint) error {
	point, err := encodeDataPoint(b.name, p)
	if err != nil {
		return err
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	b.pending = append(b.pending, point)
	if !b.running {
		b.running = true
		b.idle = make(chan struct{})
		go b.drain()
	}
	return nil
}

// drain sends the pending points until there are none left.
func (b *AnalyticsEngineDataset) drain() {
	for {
		b.mu.Lock()
		if len(b.pending) == 0 {
			b.running = false
			close(b.idle)
			b.mu.Unlock()
			return
		}
		n := min(len(b.pending), analyticsMaxPoints)
		batch := b.pending[:n:n]
		b.pending = b.pending[n:]
		b.mu.Unlock()
		if err := b.send(batch); err != nil {
			slog.Warn("opngw: analytics engine write failed", "binding", b.name, "points", len(batch), "error", err)
		}
	}
}

func (b *AnalyticsEngineDataset) send(points []map[string]any) error {
	r, err := b.env.rpc(b.name, b.override)
	if err != nil {
		return err
	}
	data, err := json.Marshal(map[string]any{"data_points": points})
	if err != nil {
		return invalid(b.name, "cannot encode the request: %v", err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), analyticsSendTimeout)
	defer cancel()
	req := call{
		binding: b.name,
		method:  http.MethodPost,
		url:     r.base + "/v1/analytics_engine/" + url.PathEscape(b.name) + "/write",
		header:  http.Header{"Content-Type": {"application/json"}},
		body:    bytes.NewReader(data),
		length:  int64(len(data)),
	}
	res, err := r.do(ctx, req)
	if err != nil {
		return err
	}
	if res.StatusCode >= 300 {
		return responseError(res, req)
	}
	_ = res.Body.Close()
	return nil
}

// Flush waits until every point written so far is sent (or its failure logged); it returns
// ctx.Err() when ctx ends first. Cloudflare has none; opngw's processes call it before they exit.
func (b *AnalyticsEngineDataset) Flush(ctx context.Context) error {
	for {
		b.mu.Lock()
		if !b.running {
			b.mu.Unlock()
			return nil
		}
		idle := b.idle
		b.mu.Unlock()
		select {
		case <-idle:
		case <-ctx.Done():
			return ctx.Err()
		}
	}
}
