package dev

// The dev runtime's vector indexes (opngw ADR-0126 §5–§8), like Cloudflare Vectorize: the calls,
// limits, scores and metadata filters of opngw's bindings proxy, with an exhaustive search over
// the vectors kept in the state database (tables vector_indexes and vectors, the same in every
// SDK's dev runtime).

import (
	"bytes"
	"database/sql"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"math"
	"math/big"
	"net/http"
	"sort"
	"strconv"
	"strings"
	"unicode/utf8"
)

// Limits of a vector index (Vectorize's, ADR-0126 §7), as the proxy applies them.
const (
	vectorMaxDimensions   = 1536
	vectorMaxBatch        = 1000
	vectorMaxIDs          = 1000
	vectorMaxID           = 64
	vectorMaxMetadata     = 10 << 10
	vectorMaxTopK         = 100
	vectorMaxTopKWithData = 50
	vectorDefaultTopK     = 5
	vectorMaxFilter       = 2048
	vectorMaxKey          = 512
	vectorIndexedString   = 64
	vectorMaxIndexes      = 10
	vectorMaxRequest      = 24 << 20
)

// vectorIndex is a vector index binding's settings.
type vectorIndex struct {
	dimensions int
	metric     string
	indexes    map[string]string
}

// newVectorIndex checks a vectorize binding's settings when the runtime starts.
func newVectorIndex(name string, b Binding) (*vectorIndex, error) {
	metric := b.Metric
	if metric == "" {
		metric = "cosine"
	}
	switch metric {
	case "cosine", "euclidean", "dot-product":
	default:
		return nil, fmt.Errorf("dev: binding %s: metric is cosine, euclidean or dot-product, not %q", name, b.Metric)
	}
	if b.Dimensions < 0 || b.Dimensions > vectorMaxDimensions {
		return nil, fmt.Errorf("dev: binding %s: dimensions are 1–%d", name, vectorMaxDimensions)
	}
	if len(b.MetadataIndexes) > vectorMaxIndexes {
		return nil, fmt.Errorf("dev: binding %s: at most %d metadata indexes", name, vectorMaxIndexes)
	}
	for property, kind := range b.MetadataIndexes {
		if !validFilterKey(property) {
			return nil, fmt.Errorf("dev: binding %s: metadata index %q is no valid property", name, property)
		}
		switch kind {
		case "string", "number", "boolean":
		default:
			return nil, fmt.Errorf("dev: binding %s: metadata index %s is string, number or boolean, not %q", name, property, kind)
		}
	}
	return &vectorIndex{dimensions: b.Dimensions, metric: metric, indexes: b.MetadataIndexes}, nil
}

// vectorEntry is a vector as the dev runtime keeps it.
type vectorEntry struct {
	id        string
	namespace *string
	values    []float32
	metadata  any // decoded JSON (numbers as json.Number), nil for none
	raw       []byte
}

func encodeVector(values []float32) []byte {
	out := make([]byte, 4*len(values))
	for i, v := range values {
		binary.LittleEndian.PutUint32(out[4*i:], math.Float32bits(v))
	}
	return out
}

func decodeVector(data []byte) []float32 {
	out := make([]float32, len(data)/4)
	for i := range out {
		out[i] = math.Float32frombits(binary.LittleEndian.Uint32(data[4*i:]))
	}
	return out
}

// wideValues are a vector's values as the proxy answers them (32-bit floats as JSON numbers).
func wideValues(values []float32) []float64 {
	out := make([]float64, len(values))
	for i, v := range values {
		out[i] = float64(v)
	}
	return out
}

func decodeJSONNumbers(data []byte) (any, error) {
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.UseNumber()
	var v any
	err := dec.Decode(&v)
	return v, err
}

// compactJSON is JSON as the proxy measures it: compact, without HTML escapes.
func compactJSON(v any) []byte {
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	_ = enc.Encode(v)
	return bytes.TrimSuffix(buf.Bytes(), []byte("\n"))
}

func validVectorID(v any) (string, bool) {
	id, ok := v.(string)
	return id, ok && id != "" && len(id) <= vectorMaxID
}

// vectorValues are 1–1536 finite numbers (as 32-bit floats).
func vectorValues(v any) ([]float32, error) {
	list, ok := v.([]any)
	if !ok {
		return nil, fmt.Errorf("values are a list of numbers")
	}
	if len(list) == 0 || len(list) > vectorMaxDimensions {
		return nil, fmt.Errorf("1–%d values", vectorMaxDimensions)
	}
	out := make([]float32, len(list))
	for i, x := range list {
		n, ok := x.(json.Number)
		f, err := n.Float64()
		if !ok || err != nil {
			return nil, fmt.Errorf("values are finite numbers")
		}
		out[i] = float32(f)
		if math.IsInf(float64(out[i]), 0) || math.IsNaN(float64(out[i])) {
			return nil, fmt.Errorf("values are finite numbers")
		}
	}
	return out, nil
}

func parseVector(v any) (*vectorEntry, error) {
	object, ok := v.(map[string]any)
	if !ok {
		return nil, fmt.Errorf("a vector is an object")
	}
	keys := sortedKeys(object)
	for _, key := range keys {
		switch key {
		case "id", "values", "namespace", "metadata":
		default:
			return nil, fmt.Errorf("unknown field %s", key)
		}
	}
	id, ok := validVectorID(object["id"])
	if !ok {
		return nil, fmt.Errorf("id is 1–64 bytes of text")
	}
	raw, ok := object["values"]
	if !ok {
		return nil, fmt.Errorf("values are missing")
	}
	values, err := vectorValues(raw)
	if err != nil {
		return nil, err
	}
	e := &vectorEntry{id: id, values: values}
	switch n := object["namespace"].(type) {
	case nil:
	case string:
		if len(n) > vectorMaxID {
			return nil, fmt.Errorf("namespace is text of at most 64 bytes")
		}
		e.namespace = &n
	default:
		return nil, fmt.Errorf("namespace is text of at most 64 bytes")
	}
	switch m := object["metadata"].(type) {
	case nil:
	case map[string]any:
		e.raw = compactJSON(m)
		if len(e.raw) > vectorMaxMetadata {
			return nil, fmt.Errorf("metadata is at most 10 KiB")
		}
		e.metadata = m
	default:
		return nil, fmt.Errorf("metadata is an object")
	}
	return e, nil
}

func sortedKeys[T any](m map[string]T) []string {
	keys := make([]string, 0, len(m))
	for k := range m {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	return keys
}

func vectorIDs(input any) ([]string, error) {
	object, _ := input.(map[string]any)
	list, ok := object["ids"].([]any)
	if !ok {
		return nil, invalid("ids is a list of ids")
	}
	if len(list) > vectorMaxIDs {
		return nil, fail(413, "too_large", fmt.Sprintf("at most %d ids per call", vectorMaxIDs))
	}
	ids := make([]string, len(list))
	for i, x := range list {
		id, ok := validVectorID(x)
		if !ok {
			return nil, invalid("an id is 1–64 bytes of text")
		}
		ids[i] = id
	}
	return ids, nil
}

// unique leaves out repeated ids, keeping the first.
func unique(ids []string) []string {
	seen := map[string]bool{}
	out := ids[:0:0]
	for _, id := range ids {
		if !seen[id] {
			seen[id] = true
			out = append(out, id)
		}
	}
	return out
}

// --- metadata filters (ADR-0126 §6, the proxy's filter_sql) -------------------------------------

func validFilterKey(key string) bool {
	if key == "" || len(key) > vectorMaxKey || strings.HasPrefix(key, "$") || strings.ContainsAny(key, `"|`) {
		return false
	}
	for _, part := range strings.Split(key, ".") {
		if part == "" {
			return false
		}
	}
	return true
}

// lookupPath is metadata #> path: object keys, and array positions (negative from the end).
func lookupPath(metadata any, path []string) (any, bool) {
	v := metadata
	if v == nil {
		return nil, false
	}
	for _, part := range path {
		switch c := v.(type) {
		case map[string]any:
			next, ok := c[part]
			if !ok {
				return nil, false
			}
			v = next
		case []any:
			i, err := strconv.Atoi(part)
			if err != nil {
				return nil, false
			}
			if i < 0 {
				i += len(c)
			}
			if i < 0 || i >= len(c) {
				return nil, false
			}
			v = c[i]
		default:
			return nil, false
		}
	}
	return v, true
}

func isScalar(v any) bool {
	switch v.(type) {
	case nil, string, bool, json.Number:
		return true
	}
	return false
}

func numberOf(n json.Number) *big.Rat {
	r, ok := new(big.Rat).SetString(n.String())
	if !ok {
		return new(big.Rat)
	}
	return r
}

// jsonEqual is jsonb equality of a stored value and a filter's scalar (numbers by value).
func jsonEqual(stored, want any) bool {
	switch w := want.(type) {
	case json.Number:
		s, ok := stored.(json.Number)
		return ok && numberOf(s).Cmp(numberOf(w)) == 0
	case string:
		s, ok := stored.(string)
		return ok && s == w
	case bool:
		s, ok := stored.(bool)
		return ok && s == w
	}
	return false
}

type vectorCondition func(metadata any) bool

// compileFilter turns a filter into conditions that all must hold, or 400 invalid as the proxy
// answers it.
func compileFilter(filter map[string]any) ([]vectorCondition, error) {
	var out []vectorCondition
	for _, key := range sortedKeys(filter) {
		if !validFilterKey(key) {
			return nil, invalid(fmt.Sprintf("filter key %q: 1–512 characters, without \" or |, not starting with $", key))
		}
		path := strings.Split(key, ".")
		ops := map[string]any{}
		if object, ok := filter[key].(map[string]any); ok {
			ops = object
		} else {
			ops["$eq"] = filter[key]
		}
		if len(ops) == 0 {
			return nil, invalid(fmt.Sprintf("filter key %s: no operator", key))
		}
		equality, lower, upper := 0, 0, 0
		for op := range ops {
			switch op {
			case "$eq", "$ne", "$in", "$nin":
				equality++
			case "$gt", "$gte":
				lower++
			case "$lt", "$lte":
				upper++
			}
		}
		if equality+lower+upper != len(ops) {
			return nil, invalid(fmt.Sprintf("filter key %s: operators are $eq, $ne, $in, $nin, $lt, $lte, $gt and $gte", key))
		}
		if (equality > 0 && len(ops) > 1) || lower > 1 || upper > 1 {
			return nil, invalid(fmt.Sprintf("filter key %s: one of $eq, $ne, $in, $nin, or a lower and/or an upper bound", key))
		}
		for _, op := range sortedKeys(ops) {
			value := ops[op]
			switch op {
			case "$eq", "$ne":
				if !isScalar(value) {
					return nil, invalid(fmt.Sprintf("filter key %s: %s takes a string, number, boolean or null", key, op))
				}
				var match vectorCondition
				if value == nil {
					match = func(m any) bool { v, found := lookupPath(m, path); return !found || v == nil }
				} else {
					match = func(m any) bool { v, found := lookupPath(m, path); return found && jsonEqual(v, value) }
				}
				if op == "$ne" {
					eq := match
					match = func(m any) bool { return !eq(m) }
				}
				out = append(out, match)
			case "$in", "$nin":
				list, ok := value.([]any)
				for _, x := range list {
					ok = ok && isScalar(x)
				}
				if !ok {
					return nil, invalid(fmt.Sprintf("filter key %s: %s takes a list of strings, numbers, booleans or null", key, op))
				}
				nulls := false
				for _, x := range list {
					nulls = nulls || x == nil
				}
				match := func(m any) bool {
					v, found := lookupPath(m, path)
					if nulls && (!found || v == nil) {
						return true
					}
					for _, x := range list {
						if x != nil && found && jsonEqual(v, x) {
							return true
						}
					}
					return false
				}
				if op == "$nin" {
					out = append(out, func(m any) bool { return !match(m) })
				} else {
					out = append(out, match)
				}
			default:
				holds := map[string]func(int) bool{
					"$lt": func(c int) bool { return c < 0 }, "$lte": func(c int) bool { return c <= 0 },
					"$gt": func(c int) bool { return c > 0 }, "$gte": func(c int) bool { return c >= 0 },
				}[op]
				switch bound := value.(type) {
				case json.Number:
					want := numberOf(bound)
					out = append(out, func(m any) bool {
						v, found := lookupPath(m, path)
						n, ok := v.(json.Number)
						return found && ok && holds(numberOf(n).Cmp(want))
					})
				case string:
					out = append(out, func(m any) bool {
						v, found := lookupPath(m, path)
						s, ok := v.(string)
						return found && ok && holds(strings.Compare(s, bound))
					})
				default:
					return nil, invalid(fmt.Sprintf("filter key %s: %s takes a string or a number", key, op))
				}
			}
		}
	}
	return out, nil
}

// indexedMetadata is the indexed properties of metadata, strings cut to their first 64 bytes on
// a character boundary (returnMetadata "indexed").
func indexedMetadata(metadata map[string]any, indexes map[string]string) map[string]any {
	out := map[string]any{}
	for _, property := range sortedKeys(indexes) {
		path := strings.Split(property, ".")
		var v any = metadata
		found := true
		for _, part := range path {
			object, ok := v.(map[string]any)
			if !ok {
				found = false
				break
			}
			if v, ok = object[part]; !ok {
				found = false
				break
			}
		}
		if !found {
			continue
		}
		if s, ok := v.(string); ok && len(s) > vectorIndexedString {
			end := vectorIndexedString
			for !utf8.RuneStart(s[end]) {
				end--
			}
			v = s[:end]
		}
		target := out
		for i, part := range path {
			if i+1 == len(path) {
				target[part] = v
				break
			}
			next, ok := target[part].(map[string]any)
			if !ok {
				if _, taken := target[part]; taken {
					break
				}
				next = map[string]any{}
				target[part] = next
			}
			target = next
		}
	}
	return out
}

// --- scores -----------------------------------------------------------------------------------

// vectorDistance is pgvector's operator for the metric: cosine distance, L2 distance, negative
// inner product (lower is closer); NaN for a cosine with a zero vector.
func vectorDistance(metric string, a, b []float32) float64 {
	var dot, na, nb, l2 float64
	for i := range a {
		x, y := float64(a[i]), float64(b[i])
		dot += x * y
		na += x * x
		nb += y * y
		l2 += (x - y) * (x - y)
	}
	switch metric {
	case "euclidean":
		return math.Sqrt(l2)
	case "dot-product":
		return -dot
	}
	similarity := dot / math.Sqrt(na*nb)
	if similarity > 1 {
		similarity = 1
	} else if similarity < -1 {
		similarity = -1
	}
	return 1 - similarity
}

// vectorScore is Vectorize's score of a distance; nil (JSON null) when it is no number.
func vectorScore(metric string, distance float64) any {
	if metric == "cosine" {
		distance = 1 - distance
	}
	if math.IsNaN(distance) || math.IsInf(distance, 0) {
		return nil
	}
	return distance
}

// --- the calls ----------------------------------------------------------------------------------

func (r *Runtime) serveVectorize(w http.ResponseWriter, req *http.Request, b *binding, tail string) error {
	switch tail {
	case "":
		if req.Method != http.MethodGet {
			return methodNotAllowed("GET")
		}
	case "insert", "upsert", "query", "get_by_ids", "delete_by_ids":
		if req.Method != http.MethodPost {
			return methodNotAllowed("POST")
		}
	default:
		return unknownCall()
	}
	var input any
	if tail != "" {
		body, err := io.ReadAll(io.LimitReader(req.Body, vectorMaxRequest+1))
		if err != nil {
			return invalid(err.Error())
		}
		if len(body) > vectorMaxRequest {
			return fail(413, "too_large", "the request is too large")
		}
		if input, err = decodeJSONNumbers(body); err != nil {
			return invalid("the body is no JSON: " + err.Error())
		}
	}
	var answer any
	var err error
	switch tail {
	case "":
		answer, err = r.state.vectorDescribe(b.name, b.vectors)
	case "insert", "upsert":
		answer, err = r.state.vectorWrite(b.name, b.vectors, input, tail == "upsert")
	case "query":
		answer, err = r.state.vectorQuery(b.name, b.vectors, input)
	case "get_by_ids":
		answer, err = r.state.vectorGet(b.name, b.vectors, input)
	default:
		answer, err = r.state.vectorDelete(b.name, b.vectors, input)
	}
	if err != nil {
		return err
	}
	writeJSON(w, 200, answer)
	return nil
}

// vectorEnsure is the index's dimensions (0 while none are fixed), fixing them to first when
// neither the state nor the binding has any. The caller holds s.mu.
func (s *state) vectorEnsure(name string, ix *vectorIndex, first int) (int, error) {
	var stored sql.NullInt64
	err := s.db.QueryRow("SELECT dimensions FROM vector_indexes WHERE name = ?", name).Scan(&stored)
	if err != nil && err != sql.ErrNoRows {
		return 0, err
	}
	dimensions := first
	switch {
	case stored.Valid && ix.dimensions != 0 && int(stored.Int64) != ix.dimensions:
		return 0, invalid(fmt.Sprintf("the index %s stores %d dimensions, its manifest asks for %d; an index's dimensions do not change", name, stored.Int64, ix.dimensions))
	case stored.Valid:
		dimensions = int(stored.Int64)
	case ix.dimensions != 0:
		dimensions = ix.dimensions
	}
	var value any
	if dimensions != 0 {
		value = dimensions
	}
	_, err = s.db.Exec(`INSERT INTO vector_indexes (name, dimensions) VALUES (?, ?)
		ON CONFLICT (name) DO UPDATE SET dimensions = coalesce(vector_indexes.dimensions, excluded.dimensions)`, name, value)
	return dimensions, err
}

// vectorMutation counts a mutation in tx: the new counter.
func (s *state) vectorMutation(tx *sql.Tx, name string) (int64, error) {
	if _, err := tx.Exec("UPDATE vector_indexes SET mutation = mutation + 1, processed_at = ? WHERE name = ?", s.ms(), name); err != nil {
		return 0, err
	}
	var mutation int64
	err := tx.QueryRow("SELECT mutation FROM vector_indexes WHERE name = ?", name).Scan(&mutation)
	return mutation, err
}

func (s *state) vectorWrite(name string, ix *vectorIndex, input any, upsert bool) (any, error) {
	object, _ := input.(map[string]any)
	list, ok := object["vectors"].([]any)
	if !ok {
		return nil, invalid("vectors is a list of vectors")
	}
	if len(list) > vectorMaxBatch {
		return nil, fail(413, "too_large", fmt.Sprintf("at most %d vectors per call", vectorMaxBatch))
	}
	parsed := make([]*vectorEntry, 0, len(list))
	for i, v := range list {
		e, err := parseVector(v)
		if err != nil {
			return nil, invalid(fmt.Sprintf("vectors[%d]: %v", i, err))
		}
		parsed = append(parsed, e)
	}
	// One per id: an insert keeps the first, an upsert the last (at the place of the last).
	seen := map[string]bool{}
	var kept []*vectorEntry
	if upsert {
		for i := len(parsed) - 1; i >= 0; i-- {
			if !seen[parsed[i].id] {
				seen[parsed[i].id] = true
				kept = append([]*vectorEntry{parsed[i]}, kept...)
			}
		}
	} else {
		for _, e := range parsed {
			if !seen[e.id] {
				seen[e.id] = true
				kept = append(kept, e)
			}
		}
	}
	first := 0
	if len(kept) > 0 {
		first = len(kept[0].values)
		for _, e := range kept {
			if len(e.values) != first {
				return nil, invalid(fmt.Sprintf("vector %s has %d dimensions, the others %d", e.id, len(e.values), first))
			}
		}
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	dimensions, err := s.vectorEnsure(name, ix, first)
	if err != nil {
		return nil, err
	}
	if dimensions != 0 && first != 0 && dimensions != first {
		return nil, invalid(fmt.Sprintf("the index has %d dimensions, the vectors %d", dimensions, first))
	}
	tx, err := s.db.Begin()
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	statement := "INSERT INTO vectors (vector_index, id, namespace, vector, metadata) VALUES (?, ?, ?, ?, ?) ON CONFLICT (vector_index, id) DO NOTHING"
	if upsert {
		statement = `INSERT INTO vectors (vector_index, id, namespace, vector, metadata) VALUES (?, ?, ?, ?, ?)
			ON CONFLICT (vector_index, id) DO UPDATE SET namespace = excluded.namespace, vector = excluded.vector, metadata = excluded.metadata`
	}
	ids := []string{}
	for _, e := range kept {
		var metadata any
		if e.raw != nil {
			metadata = string(e.raw)
		}
		res, err := tx.Exec(statement, name, e.id, e.namespace, encodeVector(e.values), metadata)
		if err != nil {
			return nil, err
		}
		if n, _ := res.RowsAffected(); n > 0 {
			ids = append(ids, e.id)
		}
	}
	mutation, err := s.vectorMutation(tx, name)
	if err != nil {
		return nil, err
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	return map[string]any{"mutationId": strconv.FormatInt(mutation, 10), "count": len(ids), "ids": ids}, nil
}

type vectorQueryOptions struct {
	topK      int
	namespace *string
	values    bool
	metadata  string // none, indexed, all
	filter    map[string]any
}

func parseVectorQuery(object map[string]any) (*vectorQueryOptions, error) {
	for _, key := range sortedKeys(object) {
		switch key {
		case "vector", "id", "topK", "namespace", "returnValues", "returnMetadata", "filter":
		default:
			return nil, invalid("unknown field " + key)
		}
	}
	o := &vectorQueryOptions{topK: vectorDefaultTopK, metadata: "none"}
	switch v := object["returnValues"].(type) {
	case nil:
	case bool:
		o.values = v
	default:
		return nil, invalid("returnValues is true or false")
	}
	switch v := object["returnMetadata"].(type) {
	case nil:
	case bool:
		if v {
			o.metadata = "all"
		}
	case string:
		if v != "none" && v != "indexed" && v != "all" {
			return nil, invalid("returnMetadata is none, indexed or all")
		}
		o.metadata = v
	default:
		return nil, invalid("returnMetadata is none, indexed or all")
	}
	most, suffix := vectorMaxTopK, ""
	if o.values || o.metadata == "all" {
		most, suffix = vectorMaxTopKWithData, " with returnValues or returnMetadata: all"
	}
	if v, ok := object["topK"]; ok && v != nil {
		n, isNumber := v.(json.Number)
		k, err := strconv.ParseUint(string(n), 10, 64)
		if !isNumber || err != nil || k < 1 || k > uint64(most) {
			return nil, invalid(fmt.Sprintf("topK is 1–%d%s", most, suffix))
		}
		o.topK = int(k)
	}
	switch v := object["namespace"].(type) {
	case nil:
	case string:
		if len(v) > vectorMaxID {
			return nil, invalid("namespace is text of at most 64 bytes")
		}
		o.namespace = &v
	default:
		return nil, invalid("namespace is text of at most 64 bytes")
	}
	switch v := object["filter"].(type) {
	case nil:
	case map[string]any:
		if len(v) == 0 || len(compactJSON(v)) >= vectorMaxFilter {
			return nil, invalid("a filter is non-empty and under 2048 bytes")
		}
		o.filter = v
	default:
		return nil, invalid("filter is an object")
	}
	return o, nil
}

func (s *state) vectorQuery(name string, ix *vectorIndex, input any) (any, error) {
	object, ok := input.(map[string]any)
	if !ok {
		return nil, invalid("the query is an object")
	}
	o, err := parseVectorQuery(object)
	if err != nil {
		return nil, err
	}
	rawVector, hasVector := object["vector"]
	rawID, hasID := object["id"]
	var vector []float32
	var id string
	switch {
	case hasVector && !hasID:
		if vector, err = vectorValues(rawVector); err != nil {
			return nil, invalid("vector: " + err.Error())
		}
	case hasID && !hasVector:
		if id, ok = validVectorID(rawID); !ok {
			return nil, invalid("id is 1–64 bytes of text")
		}
	default:
		return nil, invalid("give vector or id")
	}
	empty := map[string]any{"count": 0, "matches": []any{}}
	s.mu.Lock()
	defer s.mu.Unlock()
	dimensions, err := s.vectorEnsure(name, ix, 0)
	if err != nil || dimensions == 0 {
		return empty, err
	}
	if vector != nil {
		if len(vector) != dimensions {
			return nil, invalid(fmt.Sprintf("the index has %d dimensions, the query vector %d", dimensions, len(vector)))
		}
	} else {
		var data []byte
		err := s.db.QueryRow("SELECT vector FROM vectors WHERE vector_index = ? AND id = ?", name, id).Scan(&data)
		if err == sql.ErrNoRows {
			return empty, nil
		}
		if err != nil {
			return nil, err
		}
		vector = decodeVector(data)
	}
	var conditions []vectorCondition
	if o.filter != nil {
		if conditions, err = compileFilter(o.filter); err != nil {
			return nil, err
		}
	}
	sqlText, args := "SELECT id, namespace, vector, metadata FROM vectors WHERE vector_index = ?", []any{name}
	if o.namespace != nil {
		sqlText += " AND namespace = ?"
		args = append(args, *o.namespace)
	}
	rows, err := s.db.Query(sqlText, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	type scored struct {
		entry    *vectorEntry
		distance float64
	}
	var found []scored
	for rows.Next() {
		var e vectorEntry
		var namespace, metadata sql.NullString
		var data []byte
		if err := rows.Scan(&e.id, &namespace, &data, &metadata); err != nil {
			return nil, err
		}
		if namespace.Valid {
			e.namespace = &namespace.String
		}
		if metadata.Valid {
			e.raw = []byte(metadata.String)
			if e.metadata, err = decodeJSONNumbers(e.raw); err != nil {
				return nil, err
			}
		}
		matches := true
		for _, c := range conditions {
			if matches = c(e.metadata); !matches {
				break
			}
		}
		if !matches {
			continue
		}
		e.values = decodeVector(data)
		if len(e.values) != len(vector) {
			continue
		}
		found = append(found, scored{&e, vectorDistance(ix.metric, e.values, vector)})
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	sort.SliceStable(found, func(i, j int) bool {
		a, b := found[i].distance, found[j].distance
		switch {
		case math.IsNaN(a) || math.IsNaN(b):
			if math.IsNaN(a) != math.IsNaN(b) {
				return !math.IsNaN(a)
			}
		case a != b:
			return a < b
		}
		return found[i].entry.id < found[j].entry.id
	})
	if len(found) > o.topK {
		found = found[:o.topK]
	}
	matches := make([]map[string]any, 0, len(found))
	for _, f := range found {
		m := map[string]any{"id": f.entry.id, "score": vectorScore(ix.metric, f.distance)}
		if o.values {
			m["values"] = wideValues(f.entry.values)
		}
		if f.entry.namespace != nil {
			m["namespace"] = *f.entry.namespace
		}
		if o.metadata != "none" && f.entry.metadata != nil {
			if o.metadata == "indexed" {
				object, _ := f.entry.metadata.(map[string]any)
				m["metadata"] = indexedMetadata(object, ix.indexes)
			} else {
				m["metadata"] = f.entry.metadata
			}
		}
		matches = append(matches, m)
	}
	return map[string]any{"count": len(matches), "matches": matches}, nil
}

func (s *state) vectorGet(name string, ix *vectorIndex, input any) (any, error) {
	ids, err := vectorIDs(input)
	if err != nil {
		return nil, err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	dimensions, err := s.vectorEnsure(name, ix, 0)
	if err != nil {
		return nil, err
	}
	vectors := []map[string]any{}
	if dimensions == 0 {
		return map[string]any{"vectors": vectors}, nil
	}
	for _, id := range unique(ids) {
		var namespace, metadata sql.NullString
		var data []byte
		err := s.db.QueryRow("SELECT namespace, vector, metadata FROM vectors WHERE vector_index = ? AND id = ?", name, id).Scan(&namespace, &data, &metadata)
		if err == sql.ErrNoRows {
			continue
		}
		if err != nil {
			return nil, err
		}
		v := map[string]any{"id": id, "values": wideValues(decodeVector(data))}
		if namespace.Valid {
			v["namespace"] = namespace.String
		}
		if metadata.Valid {
			if v["metadata"], err = decodeJSONNumbers([]byte(metadata.String)); err != nil {
				return nil, err
			}
		}
		vectors = append(vectors, v)
	}
	return map[string]any{"vectors": vectors}, nil
}

func (s *state) vectorDelete(name string, ix *vectorIndex, input any) (any, error) {
	ids, err := vectorIDs(input)
	if err != nil {
		return nil, err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, err := s.vectorEnsure(name, ix, 0); err != nil {
		return nil, err
	}
	tx, err := s.db.Begin()
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	deleted := []string{}
	for _, id := range unique(ids) {
		res, err := tx.Exec("DELETE FROM vectors WHERE vector_index = ? AND id = ?", name, id)
		if err != nil {
			return nil, err
		}
		if n, _ := res.RowsAffected(); n > 0 {
			deleted = append(deleted, id)
		}
	}
	mutation, err := s.vectorMutation(tx, name)
	if err != nil {
		return nil, err
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	return map[string]any{"mutationId": strconv.FormatInt(mutation, 10), "count": len(deleted), "ids": deleted}, nil
}

func (s *state) vectorDescribe(name string, ix *vectorIndex) (any, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	dimensions, err := s.vectorEnsure(name, ix, 0)
	if err != nil {
		return nil, err
	}
	var mutation, count int64
	var at sql.NullInt64
	if err := s.db.QueryRow("SELECT mutation, processed_at FROM vector_indexes WHERE name = ?", name).Scan(&mutation, &at); err != nil {
		return nil, err
	}
	if err := s.db.QueryRow("SELECT count(*) FROM vectors WHERE vector_index = ?", name).Scan(&count); err != nil {
		return nil, err
	}
	return map[string]any{
		"dimensions": dimensions, "metric": ix.metric, "vectorCount": count,
		"processedUpToDatetime": at.Int64, "processedUpToMutation": mutation,
	}, nil
}
