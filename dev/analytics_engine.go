package dev

import (
	"encoding/base64"
	"encoding/json"
	"fmt"
	"math"
	"net/http"
	"strings"
	"unicode/utf8"
)

// Analytics Engine datasets (opngw ADR-0140): the write call with the proxy's checks and
// Cloudflare's messages; rows go to the state database's data_points table, which a local
// query can read. The SQL API is not served.

const (
	aeMaxBlobs      = 20
	aeMaxDoubles    = 20
	aeMaxIndexes    = 1
	aeMaxIndexBytes = 96
	aeMaxBlobBytes  = 16000
	aeMaxPoints     = 250
)

type aePoint struct {
	index   string
	blobs   []string
	doubles []float64
}

// aeText is a blob or index as stored and its size in bytes as written.
func aeText(v any, what string) (string, int, error) {
	switch t := v.(type) {
	case nil:
		return "", 0, nil
	case string:
		return t, len(t), nil
	case map[string]any:
		if s, ok := t["base64"].(string); ok {
			if b, err := base64.StdEncoding.DecodeString(s); err == nil {
				return strings.ToValidUTF8(string(b), string(utf8.RuneError)), len(b), nil
			}
		}
	}
	return "", 0, invalid(fmt.Sprintf(`writeDataPoint(): %s is a string, {"base64": …} or null`, what))
}

func aeCheck(raw any) (*aePoint, error) {
	point, ok := raw.(map[string]any)
	if !ok {
		return nil, invalid("writeDataPoint(): a data point is an object")
	}
	list := func(key string) ([]any, error) {
		switch v := point[key].(type) {
		case nil:
			return nil, nil
		case []any:
			return v, nil
		}
		return nil, invalid("writeDataPoint(): " + key + " is an array")
	}
	blobs, err := list("blobs")
	if err != nil {
		return nil, err
	}
	doubles, err := list("doubles")
	if err != nil {
		return nil, err
	}
	indexes, err := list("indexes")
	if err != nil {
		return nil, err
	}
	if len(doubles) > aeMaxDoubles {
		return nil, invalid(fmt.Sprintf("writeDataPoint(): Maximum of %d doubles supported.", aeMaxDoubles))
	}
	if len(blobs) > aeMaxBlobs {
		return nil, invalid(fmt.Sprintf("writeDataPoint(): Maximum of %d blobs supported.", aeMaxBlobs))
	}
	if len(indexes) > aeMaxIndexes {
		return nil, invalid(fmt.Sprintf("writeDataPoint(): Maximum of %d indexes supported.", aeMaxIndexes))
	}
	p := &aePoint{}
	size := 0
	for _, b := range blobs {
		t, n, err := aeText(b, "a blob")
		if err != nil {
			return nil, err
		}
		size += n
		p.blobs = append(p.blobs, t)
	}
	if size > aeMaxBlobBytes {
		return nil, invalid(fmt.Sprintf("writeDataPoint(): Cumulative size of blobs exceeds %d bytes).", aeMaxBlobBytes))
	}
	if len(indexes) == 1 {
		t, n, err := aeText(indexes[0], "an index")
		if err != nil {
			return nil, err
		}
		if n > aeMaxIndexBytes {
			return nil, invalid(fmt.Sprintf("writeDataPoint(): Size of indexes[0] exceeds %d bytes).", aeMaxIndexBytes))
		}
		p.index = t
	}
	for _, d := range doubles {
		n, ok := d.(json.Number)
		f, err := n.Float64()
		if !ok || err != nil || math.IsNaN(f) || math.IsInf(f, 0) {
			return nil, invalid("writeDataPoint(): doubles are finite numbers")
		}
		p.doubles = append(p.doubles, f)
	}
	return p, nil
}

func (r *Runtime) serveAnalyticsEngine(w http.ResponseWriter, req *http.Request, b *binding, tail string) error {
	if tail != "write" {
		return unknownCall()
	}
	if req.Method != http.MethodPost {
		return methodNotAllowed("POST")
	}
	var body map[string]any
	if err := readJSON(req, &body); err != nil {
		return err
	}
	raw, ok := body["data_points"].([]any)
	if !ok {
		return invalid(`the body is {"data_points": [...]}`)
	}
	if len(raw) == 0 || len(raw) > aeMaxPoints {
		return invalid(fmt.Sprintf("1 to %d data points per request", aeMaxPoints))
	}
	points := make([]*aePoint, len(raw))
	for i, p := range raw {
		checked, err := aeCheck(p)
		if err != nil {
			return err
		}
		points[i] = checked
	}
	if err := r.state.dataPointsInsert(b.config.Dataset, points); err != nil {
		return err
	}
	w.WriteHeader(http.StatusNoContent)
	return nil
}

// dataPointsInsert stores the points of one request in one transaction; missing blobs are ""
// and missing doubles 0 (the columns' defaults).
func (s *state) dataPointsInsert(dataset string, points []*aePoint) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.ms()
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	for _, p := range points {
		columns := []string{"dataset", "timestamp", "index1"}
		args := []any{dataset, now, p.index}
		for i, b := range p.blobs {
			columns = append(columns, fmt.Sprintf("blob%d", i+1))
			args = append(args, b)
		}
		for i, d := range p.doubles {
			columns = append(columns, fmt.Sprintf("double%d", i+1))
			args = append(args, d)
		}
		marks := strings.TrimSuffix(strings.Repeat("?, ", len(columns)), ", ")
		if _, err := tx.Exec("INSERT INTO data_points ("+strings.Join(columns, ", ")+") VALUES ("+marks+")", args...); err != nil {
			return err
		}
	}
	return tx.Commit()
}
