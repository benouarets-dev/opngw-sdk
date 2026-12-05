package opngw

// Vector indexes like Cloudflare Vectorize (opngw ADR-0126 §5–§8): insert, upsert, query by
// vector or by id with namespaces and metadata filters, get and delete by ids, describe. The
// bindings proxy keeps the vectors in pgvector in the environment's own PostgreSQL instance; the
// SDK checks Vectorize's limits before it sends a call.

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"math"
	"net/http"
	"net/url"
	"strconv"
)

// Limits of a vector index (Vectorize's, ADR-0126 §7).
const (
	// VectorMaxBatch is the most vectors per Insert or Upsert.
	VectorMaxBatch = 1000
	// VectorMaxIDs is the most ids per GetByIDs or DeleteByIDs.
	VectorMaxIDs = 1000
	// VectorMaxID is the longest id and namespace, in bytes.
	VectorMaxID = 64
	// VectorMaxDimensions is the most values of a vector.
	VectorMaxDimensions = 1536
	// VectorMaxMetadata is the largest metadata of a vector, as compact JSON.
	VectorMaxMetadata = 10 << 10
	// VectorMaxTopK is the most matches of a query, VectorMaxTopKWithData with ReturnValues or
	// ReturnMetadata "all"; VectorDefaultTopK is what TopK 0 asks for.
	VectorMaxTopK         = 100
	VectorMaxTopKWithData = 50
	VectorDefaultTopK     = 5
)

// Distance metrics of a vector index (VectorIndexInfo.Metric).
const (
	VectorCosine     = "cosine"
	VectorEuclidean  = "euclidean"
	VectorDotProduct = "dot-product"
)

// VectorizeIndex is a vector index binding (kind vectorize), like a Cloudflare Vectorize binding.
// Its dimensions, metric and metadata indexes are the manifest's; mutations are visible to the
// next query. It is safe for concurrent use.
//
//	index, err := env.Vectorize("docs")
//	_, err = index.Upsert(ctx, []opngw.Vector{{ID: "a", Values: embedding, Metadata: map[string]any{"genre": "doc"}}})
//	found, err := index.Query(ctx, embedding, opngw.VectorQuery{TopK: 3, Filter: map[string]any{"genre": "doc"}})
type VectorizeIndex struct {
	env      *Env
	name     string
	override string
}

// Vector is a vector of an index: Insert and Upsert take it, GetByIDs returns it.
type Vector struct {
	// ID is 1–64 bytes.
	ID string
	// Values are 1–1536 finite numbers, as many as the index's dimensions.
	Values []float32
	// Namespace (at most 64 bytes) partitions the index; empty is none.
	Namespace string
	// Metadata is a JSON object of at most 10 KiB; queries filter on it.
	Metadata map[string]any
}

// VectorQuery are the options of Query and QueryByID; the zero value asks for the 5 best matches
// with ids and scores.
type VectorQuery struct {
	// TopK is 1–100 (at most 50 with ReturnValues or ReturnMetadata "all"); 0 means 5.
	TopK int
	// Namespace searches only that namespace; empty searches all.
	Namespace string
	// ReturnValues returns each match's values.
	ReturnValues bool
	// ReturnMetadata is "none" (or empty), "indexed" (the properties with a metadata index) or
	// "all".
	ReturnMetadata string
	// Filter is a Vectorize metadata filter: {"genre": "doc"}, {"year": {"$gte": 2000}},
	// {"tag": {"$in": ["a", "b"]}}; keys are dot paths, keys combine with AND.
	Filter map[string]any
}

// VectorMatch is one match of a query.
type VectorMatch struct {
	ID string
	// Score is Vectorize's: cosine similarity (higher is closer), Euclidean distance or the
	// negative dot product (lower is closer).
	Score float64
	// Values with ReturnValues.
	Values []float32
	// Namespace is the vector's namespace, empty for none.
	Namespace string
	// Metadata with ReturnMetadata "indexed" or "all"; nil when the vector has none.
	Metadata map[string]any
}

// VectorMatches is what a query found, best first.
type VectorMatches struct {
	Count   int
	Matches []VectorMatch
}

// VectorMutation is what Insert, Upsert and DeleteByIDs did.
type VectorMutation struct {
	// MutationID is the index's mutation counter after the call, as a decimal string.
	MutationID string
	// Count and IDs are the vectors written or deleted (Insert leaves existing ids out).
	Count int
	IDs   []string
}

// VectorIndexInfo is what Describe returns.
type VectorIndexInfo struct {
	// Dimensions is 0 while neither the manifest nor a first write fixed them.
	Dimensions int
	// Metric is one of the Vector… metric constants.
	Metric      string
	VectorCount int64
	// ProcessedUpToDatetime is the time of the last mutation in Unix milliseconds (0 before
	// any), ProcessedUpToMutation the mutation counter.
	ProcessedUpToDatetime int64
	ProcessedUpToMutation int64
}

// Vectorize returns the vector index binding of that name (opngw ADR-0126). It fails with
// ErrBindingNotFound or ErrWrongKind.
func (e *Env) Vectorize(name string) (*VectorizeIndex, error) {
	b, err := e.binding(name, KindVectorize, func(c BindingConfig) (any, error) {
		return &VectorizeIndex{env: e, name: name, override: c.URL}, nil
	})
	if err != nil {
		return nil, err
	}
	return b.(*VectorizeIndex), nil
}

// Name returns the binding's name.
func (v *VectorizeIndex) Name() string { return v.name }

// vectorJSON is compact JSON without HTML escapes (the proxy measures metadata and filters so).
func vectorJSON(v any) ([]byte, error) {
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	if err := enc.Encode(v); err != nil {
		return nil, err
	}
	return bytes.TrimSuffix(buf.Bytes(), []byte("\n")), nil
}

func (v *VectorizeIndex) checkID(id, what string) error {
	if id == "" || len(id) > VectorMaxID {
		return invalid(v.name, "%s is 1–64 bytes of text", what)
	}
	return nil
}

func (v *VectorizeIndex) checkValues(values []float32, what string) error {
	if len(values) == 0 || len(values) > VectorMaxDimensions {
		return invalid(v.name, "%s: 1–%d values", what, VectorMaxDimensions)
	}
	for _, f := range values {
		if math.IsNaN(float64(f)) || math.IsInf(float64(f), 0) {
			return invalid(v.name, "%s: values are finite numbers", what)
		}
	}
	return nil
}

func (v *VectorizeIndex) checkNamespace(namespace string) error {
	if len(namespace) > VectorMaxID {
		return invalid(v.name, "namespace is text of at most 64 bytes")
	}
	return nil
}

func (v *VectorizeIndex) checkIDs(ids []string) error {
	if len(ids) > VectorMaxIDs {
		return newError(v.name, "too_large", "at most 1000 ids per call", ErrTooLarge)
	}
	for _, id := range ids {
		if err := v.checkID(id, "an id"); err != nil {
			return err
		}
	}
	return nil
}

type wireVector struct {
	ID        string          `json:"id"`
	Values    []float32       `json:"values"`
	Namespace string          `json:"namespace,omitempty"`
	Metadata  json.RawMessage `json:"metadata,omitempty"`
}

type wireVectorOut struct {
	ID        string         `json:"id"`
	Score     *float64       `json:"score"`
	Values    []float32      `json:"values"`
	Namespace *string        `json:"namespace"`
	Metadata  map[string]any `json:"metadata"`
}

type wireMutation struct {
	MutationID string   `json:"mutationId"`
	Count      int      `json:"count"`
	IDs        []string `json:"ids"`
}

func (m wireMutation) mutation() VectorMutation {
	ids := m.IDs
	if ids == nil {
		ids = []string{}
	}
	return VectorMutation{MutationID: m.MutationID, Count: m.Count, IDs: ids}
}

// call sends one call (a POST with in, or a GET without) and decodes the answer into out.
func (v *VectorizeIndex) call(ctx context.Context, rest string, in, out any) error {
	r, err := v.env.rpc(v.name, v.override)
	if err != nil {
		return err
	}
	req := call{binding: v.name, method: http.MethodGet, url: r.base + "/v1/vectorize/" + url.PathEscape(v.name) + rest}
	if in != nil {
		data, err := vectorJSON(in)
		if err != nil {
			return invalid(v.name, "cannot encode the request: %v", err)
		}
		req.method = http.MethodPost
		req.header = http.Header{"Content-Type": {"application/json"}}
		req.body = bytes.NewReader(data)
		req.length = int64(len(data))
	}
	res, err := r.do(ctx, req)
	if err != nil {
		return err
	}
	if res.StatusCode >= 300 {
		return responseError(res, req)
	}
	data, err := io.ReadAll(io.LimitReader(res.Body, 64<<20))
	_ = res.Body.Close()
	if err == nil {
		err = json.Unmarshal(data, out)
	}
	if err != nil {
		e := newError(v.name, "unavailable", "the answer is not the expected JSON: "+err.Error(), ErrUnavailable)
		e.Err, e.Status = err, res.StatusCode
		return e
	}
	return nil
}

func (v *VectorizeIndex) write(ctx context.Context, call string, vectors []Vector) (VectorMutation, error) {
	if len(vectors) > VectorMaxBatch {
		return VectorMutation{}, newError(v.name, "too_large", "at most 1000 vectors per call", ErrTooLarge)
	}
	wire := make([]wireVector, len(vectors))
	for i, vec := range vectors {
		what := "vectors[" + strconv.Itoa(i) + "]"
		if err := v.checkID(vec.ID, what+": id"); err != nil {
			return VectorMutation{}, err
		}
		if err := v.checkValues(vec.Values, what); err != nil {
			return VectorMutation{}, err
		}
		if len(vec.Namespace) > VectorMaxID {
			return VectorMutation{}, invalid(v.name, "%s: namespace is text of at most 64 bytes", what)
		}
		wire[i] = wireVector{ID: vec.ID, Values: vec.Values, Namespace: vec.Namespace}
		if vec.Metadata != nil {
			data, err := vectorJSON(vec.Metadata)
			if err != nil {
				return VectorMutation{}, invalid(v.name, "%s: metadata is not JSON: %v", what, err)
			}
			if len(data) > VectorMaxMetadata {
				return VectorMutation{}, invalid(v.name, "%s: metadata is at most 10 KiB", what)
			}
			wire[i].Metadata = data
		}
	}
	var out wireMutation
	if err := v.call(ctx, "/"+call, map[string]any{"vectors": wire}, &out); err != nil {
		return VectorMutation{}, err
	}
	return out.mutation(), nil
}

// Insert adds vectors; an id the index has already stays unchanged and is not in the answer's
// IDs. It fails with ErrInvalid (limits, dimensions other than the index's) or ErrTooLarge (more
// than 1000 vectors).
func (v *VectorizeIndex) Insert(ctx context.Context, vectors []Vector) (VectorMutation, error) {
	return v.write(ctx, "insert", vectors)
}

// Upsert adds vectors and replaces those with the same id in full (values, namespace and
// metadata).
func (v *VectorizeIndex) Upsert(ctx context.Context, vectors []Vector) (VectorMutation, error) {
	return v.write(ctx, "upsert", vectors)
}

func (v *VectorizeIndex) queryBody(q VectorQuery) (map[string]any, error) {
	body := map[string]any{}
	switch q.ReturnMetadata {
	case "", "none", "indexed", "all":
	default:
		return nil, invalid(v.name, "returnMetadata is none, indexed or all")
	}
	if q.TopK != 0 {
		most := VectorMaxTopK
		if q.ReturnValues || q.ReturnMetadata == "all" {
			most = VectorMaxTopKWithData
		}
		if q.TopK < 1 || q.TopK > most {
			if most == VectorMaxTopKWithData {
				return nil, invalid(v.name, "topK is 1–50 with returnValues or returnMetadata: all")
			}
			return nil, invalid(v.name, "topK is 1–100")
		}
		body["topK"] = q.TopK
	}
	if q.Namespace != "" {
		if err := v.checkNamespace(q.Namespace); err != nil {
			return nil, err
		}
		body["namespace"] = q.Namespace
	}
	if q.ReturnValues {
		body["returnValues"] = true
	}
	if q.ReturnMetadata != "" {
		body["returnMetadata"] = q.ReturnMetadata
	}
	if q.Filter != nil {
		body["filter"] = q.Filter
	}
	return body, nil
}

func (v *VectorizeIndex) query(ctx context.Context, body map[string]any) (VectorMatches, error) {
	var out struct {
		Count   int             `json:"count"`
		Matches []wireVectorOut `json:"matches"`
	}
	if err := v.call(ctx, "/query", body, &out); err != nil {
		return VectorMatches{}, err
	}
	found := VectorMatches{Count: out.Count, Matches: make([]VectorMatch, len(out.Matches))}
	for i, m := range out.Matches {
		found.Matches[i] = VectorMatch{ID: m.ID, Values: m.Values, Metadata: m.Metadata}
		if m.Score != nil {
			found.Matches[i].Score = *m.Score
		} else {
			found.Matches[i].Score = math.NaN()
		}
		if m.Namespace != nil {
			found.Matches[i].Namespace = *m.Namespace
		}
	}
	return found, nil
}

// Query returns the vectors closest to vector, best first: in q.Namespace if set, among those
// whose metadata matches q.Filter. It fails with ErrInvalid for a vector of other dimensions
// than the index's or an invalid filter.
func (v *VectorizeIndex) Query(ctx context.Context, vector []float32, q VectorQuery) (VectorMatches, error) {
	if err := v.checkValues(vector, "vector"); err != nil {
		return VectorMatches{}, err
	}
	body, err := v.queryBody(q)
	if err != nil {
		return VectorMatches{}, err
	}
	body["vector"] = vector
	return v.query(ctx, body)
}

// QueryByID queries with the values of the vector with that id (Vectorize's queryById); an
// unknown id finds nothing.
func (v *VectorizeIndex) QueryByID(ctx context.Context, id string, q VectorQuery) (VectorMatches, error) {
	if err := v.checkID(id, "id"); err != nil {
		return VectorMatches{}, err
	}
	body, err := v.queryBody(q)
	if err != nil {
		return VectorMatches{}, err
	}
	body["id"] = id
	return v.query(ctx, body)
}

// GetByIDs returns the vectors with those ids (values, namespace and all metadata) in the order
// asked for; unknown ids are left out.
func (v *VectorizeIndex) GetByIDs(ctx context.Context, ids []string) ([]Vector, error) {
	if err := v.checkIDs(ids); err != nil {
		return nil, err
	}
	var out struct {
		Vectors []wireVectorOut `json:"vectors"`
	}
	if err := v.call(ctx, "/get_by_ids", map[string]any{"ids": nonNil(ids)}, &out); err != nil {
		return nil, err
	}
	vectors := make([]Vector, len(out.Vectors))
	for i, w := range out.Vectors {
		vectors[i] = Vector{ID: w.ID, Values: w.Values, Metadata: w.Metadata}
		if w.Namespace != nil {
			vectors[i].Namespace = *w.Namespace
		}
	}
	return vectors, nil
}

// DeleteByIDs deletes the vectors with those ids; the answer names those that were there.
func (v *VectorizeIndex) DeleteByIDs(ctx context.Context, ids []string) (VectorMutation, error) {
	if err := v.checkIDs(ids); err != nil {
		return VectorMutation{}, err
	}
	var out wireMutation
	if err := v.call(ctx, "/delete_by_ids", map[string]any{"ids": nonNil(ids)}, &out); err != nil {
		return VectorMutation{}, err
	}
	return out.mutation(), nil
}

// Describe returns the index's dimensions, metric, vector count and last mutation.
func (v *VectorizeIndex) Describe(ctx context.Context) (VectorIndexInfo, error) {
	var out struct {
		Dimensions            *int   `json:"dimensions"`
		Metric                string `json:"metric"`
		VectorCount           int64  `json:"vectorCount"`
		ProcessedUpToDatetime *int64 `json:"processedUpToDatetime"`
		ProcessedUpToMutation int64  `json:"processedUpToMutation"`
	}
	if err := v.call(ctx, "", nil, &out); err != nil {
		return VectorIndexInfo{}, err
	}
	info := VectorIndexInfo{Metric: out.Metric, VectorCount: out.VectorCount, ProcessedUpToMutation: out.ProcessedUpToMutation}
	if out.Dimensions != nil {
		info.Dimensions = *out.Dimensions
	}
	if out.ProcessedUpToDatetime != nil {
		info.ProcessedUpToDatetime = *out.ProcessedUpToDatetime
	}
	return info, nil
}

func nonNil(ids []string) []string {
	if ids == nil {
		return []string{}
	}
	return ids
}
