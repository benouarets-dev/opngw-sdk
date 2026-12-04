package dev

import (
	"database/sql"
	"encoding/json"
	"net/http"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"
)

// rpcError is an answer of the bindings RPC that is not a success.
type rpcError struct {
	status  int
	code    string
	message string
	headers map[string]string
}

func (e *rpcError) Error() string { return e.code + ": " + e.message }

func fail(status int, code, message string) *rpcError {
	return &rpcError{status: status, code: code, message: message}
}

func invalid(message string) *rpcError { return fail(400, "invalid", message) }

// httpMetadataHeaders are the object headers stored with an object and returned as they were.
var httpMetadataHeaders = []string{"content-type", "content-language", "content-disposition", "content-encoding", "cache-control"}

// object is one version of an object (or a delete marker).
type object struct {
	seq      int64
	key      string
	version  sql.NullString
	latest   bool
	marker   bool
	body     []byte
	size     int64
	etag     string
	uploaded int64
	http     map[string]string
	custom   map[string]string
}

func (o *object) versionID() string {
	if o.version.Valid {
		return o.version.String
	}
	return "null"
}

type conditions struct {
	ifMatch, ifNoneMatch, ifUnmodifiedSince, ifModifiedSince string
}

func conditionsOf(h http.Header) conditions {
	return conditions{
		ifMatch:           h.Get("if-match"),
		ifNoneMatch:       h.Get("if-none-match"),
		ifUnmodifiedSince: h.Get("if-unmodified-since"),
		ifModifiedSince:   h.Get("if-modified-since"),
	}
}

func (c conditions) empty() bool {
	return c == conditions{}
}

func etagListed(list, etag string) bool {
	for _, t := range strings.Split(list, ",") {
		t = strings.TrimSpace(t)
		if t == "*" || strings.Trim(strings.TrimPrefix(t, "W/"), `"`) == etag {
			return true
		}
	}
	return false
}

func httpSeconds(value, name string) (int64, error) {
	t, err := http.ParseTime(value)
	if err != nil || !strings.HasSuffix(strings.TrimSpace(value), "GMT") {
		return 0, invalid(name + " is an HTTP date (Sun, 06 Nov 1994 08:49:37 GMT)")
	}
	return t.Unix(), nil
}

// evaluate checks conditions like the bindings proxy (RFC 9110's order; dates to the second, a
// date condition needs an object): 0 when they hold, else 412, or 304 on a read.
func (c conditions) evaluate(current *object, write bool) (int, error) {
	var unmodified, modified int64 = -1, -1
	var err error
	if c.ifUnmodifiedSince != "" {
		if unmodified, err = httpSeconds(c.ifUnmodifiedSince, "if-unmodified-since"); err != nil {
			return 0, err
		}
	}
	if c.ifModifiedSince != "" {
		if modified, err = httpSeconds(c.ifModifiedSince, "if-modified-since"); err != nil {
			return 0, err
		}
	}
	var uploaded int64
	if current != nil {
		uploaded = current.uploaded / 1000
	}
	if c.ifMatch != "" {
		if current == nil || !etagListed(c.ifMatch, current.etag) {
			return 412, nil
		}
	} else if unmodified >= 0 && (current == nil || uploaded > unmodified) {
		return 412, nil
	}
	notModified := 304
	if write {
		notModified = 412
	}
	if c.ifNoneMatch != "" {
		if current != nil && etagListed(c.ifNoneMatch, current.etag) {
			return notModified, nil
		}
	} else if modified >= 0 && (current == nil || uploaded <= modified) {
		return notModified, nil
	}
	return 0, nil
}

var rangeRe = regexp.MustCompile(`^bytes=(\d*)-(\d*)$`)

// parseRange reads bytes=a-b, bytes=a- or bytes=-n against a size; ok is false when it cannot
// be satisfied.
func parseRange(header string, size int64) (start, end int64, ok bool) {
	m := rangeRe.FindStringSubmatch(strings.TrimSpace(header))
	if m == nil || (m[1] == "" && m[2] == "") {
		return 0, 0, false
	}
	if m[1] == "" {
		suffix, _ := strconv.ParseInt(m[2], 10, 64)
		start = max(0, size-suffix)
		end = size - 1
	} else {
		start, _ = strconv.ParseInt(m[1], 10, 64)
		end = size - 1
		if m[2] != "" {
			e, _ := strconv.ParseInt(m[2], 10, 64)
			end = min(e, size-1)
		}
	}
	if start >= size || end < start {
		return 0, 0, false
	}
	return start, end, true
}

const objectColumns = "seq, key, version_id, latest, delete_marker, body, size, etag, uploaded, http_metadata, custom_metadata"

func scanObject(row interface{ Scan(...any) error }) (*object, error) {
	o := &object{}
	var httpText, customText string
	var latest, marker int64
	if err := row.Scan(&o.seq, &o.key, &o.version, &latest, &marker, &o.body, &o.size, &o.etag, &o.uploaded, &httpText, &customText); err != nil {
		return nil, err
	}
	o.latest, o.marker = latest == 1, marker == 1
	_ = json.Unmarshal([]byte(httpText), &o.http)
	_ = json.Unmarshal([]byte(customText), &o.custom)
	return o, nil
}

// current is the object's latest version; nil when there is none or it is a delete marker.
func (s *state) current(bucket, key string) (*object, error) {
	o, err := scanObject(s.db.QueryRow("SELECT "+objectColumns+" FROM objects WHERE bucket = ? AND key = ? AND latest = 1", bucket, key))
	if err == sql.ErrNoRows {
		return nil, nil
	}
	if err != nil || o.marker {
		return nil, err
	}
	return o, nil
}

// version finds one version by its id ("null" is the version of an unversioned write).
func (s *state) version(bucket, key, id string) (*object, error) {
	query := "SELECT " + objectColumns + " FROM objects WHERE bucket = ? AND key = ? AND version_id = ?"
	args := []any{bucket, key, id}
	if id == "null" {
		query = "SELECT " + objectColumns + " FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL"
		args = args[:2]
	}
	o, err := scanObject(s.db.QueryRow(query, args...))
	if err == sql.ErrNoRows {
		return nil, nil
	}
	return o, err
}

// getResult is what a GET or HEAD answers.
type getResult struct {
	object     *object
	body       []byte
	start, end int64
	ranged     bool
	versioned  bool
}

func (s *state) bucketGet(bucket, key, versionID, rangeHeader string, c conditions, versioned bool) (*getResult, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var o *object
	var err error
	if versionID != "" {
		o, err = s.version(bucket, key, versionID)
		if err == nil && o != nil && o.marker {
			e := fail(404, "object_not_found", "version "+versionID+" of "+key+" is a delete marker")
			e.headers = map[string]string{"x-opngw-delete-marker": "true", "x-opngw-version-id": versionID}
			return nil, e
		}
	} else {
		o, err = s.current(bucket, key)
	}
	if err != nil {
		return nil, err
	}
	if o == nil {
		return nil, fail(404, "object_not_found", "no object "+key)
	}
	verdict, err := c.evaluate(o, false)
	if err != nil {
		return nil, err
	}
	switch verdict {
	case 412:
		return nil, fail(412, "precondition_failed", key+": a condition does not hold")
	case 304:
		e := &rpcError{status: 304, code: "not_modified", headers: map[string]string{
			"etag": `"` + o.etag + `"`, "last-modified": httpDate(o.uploaded),
		}}
		return nil, e
	}
	r := &getResult{object: o, body: o.body, versioned: versioned || o.version.Valid}
	if rangeHeader != "" {
		start, end, ok := parseRange(rangeHeader, o.size)
		if !ok {
			e := fail(416, "range_not_satisfiable", key+": range "+rangeHeader+" is not satisfiable")
			e.headers = map[string]string{"content-range": "bytes */" + strconv.FormatInt(o.size, 10)}
			return nil, e
		}
		r.body, r.start, r.end, r.ranged = o.body[start:end+1], start, end, true
	}
	return r, nil
}

func httpDate(ms int64) string { return time.UnixMilli(ms).UTC().Format(http.TimeFormat) }

func isoDate(ms int64) string {
	return time.UnixMilli(ms).UTC().Format("2006-01-02T15:04:05.000Z")
}

type putResult struct {
	Key       string  `json:"key"`
	Size      int64   `json:"size"`
	ETag      string  `json:"etag"`
	VersionID *string `json:"version_id"`
}

func (s *state) bucketPut(bucket, key string, body []byte, httpMeta, custom map[string]string, c conditions, versioned bool) (*putResult, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	current, err := s.current(bucket, key)
	if err != nil {
		return nil, err
	}
	if !c.empty() {
		verdict, err := c.evaluate(current, true)
		if err != nil {
			return nil, err
		}
		if verdict != 0 {
			return nil, fail(412, "precondition_failed", key+": a condition of the upload does not hold")
		}
	}
	httpText, _ := json.Marshal(httpMeta)
	customText, _ := json.Marshal(custom)
	etag := etagOf(body)
	tx, err := s.db.Begin()
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	var version *string
	if versioned {
		id := randomID()
		version = &id
	} else if _, err := tx.Exec("DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL", bucket, key); err != nil {
		return nil, err
	}
	if _, err := tx.Exec("UPDATE objects SET latest = 0 WHERE bucket = ? AND key = ?", bucket, key); err != nil {
		return nil, err
	}
	if _, err := tx.Exec("INSERT INTO objects (bucket, key, version_id, latest, delete_marker, body, size, etag, uploaded, http_metadata, custom_metadata) VALUES (?, ?, ?, 1, 0, ?, ?, ?, ?, ?, ?)",
		bucket, key, version, body, len(body), etag, s.ms(), string(httpText), string(customText)); err != nil {
		return nil, err
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	return &putResult{Key: key, Size: int64(len(body)), ETag: etag, VersionID: version}, nil
}

// bucketDelete removes an object: for good with a version id; with versioning, a plain delete
// adds a delete marker. It returns the version id it removed or added and whether that is a
// marker.
func (s *state) bucketDelete(bucket, key, versionID string, versioned bool) (string, bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return "", false, err
	}
	defer tx.Rollback()
	var id string
	var marker bool
	switch {
	case versionID != "":
		var res sql.Result
		if versionID == "null" {
			res, err = tx.Exec("DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL", bucket, key)
		} else {
			var wasMarker int64
			_ = tx.QueryRow("SELECT delete_marker FROM objects WHERE bucket = ? AND key = ? AND version_id = ?", bucket, key, versionID).Scan(&wasMarker)
			marker = wasMarker == 1
			res, err = tx.Exec("DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id = ?", bucket, key, versionID)
		}
		if err != nil {
			return "", false, err
		}
		if n, _ := res.RowsAffected(); n == 0 {
			marker = false
		}
		id = versionID
		// The newest remaining version becomes current.
		if _, err := tx.Exec(`UPDATE objects SET latest = (seq = (SELECT max(seq) FROM objects WHERE bucket = ?1 AND key = ?2))
			WHERE bucket = ?1 AND key = ?2`, bucket, key); err != nil {
			return "", false, err
		}
	case versioned:
		id, marker = randomID(), true
		if _, err := tx.Exec("UPDATE objects SET latest = 0 WHERE bucket = ? AND key = ?", bucket, key); err != nil {
			return "", false, err
		}
		if _, err := tx.Exec("INSERT INTO objects (bucket, key, version_id, latest, delete_marker, body, size, etag, uploaded, http_metadata, custom_metadata) VALUES (?, ?, ?, 1, 1, NULL, 0, '', ?, '{}', '{}')",
			bucket, key, id, s.ms()); err != nil {
			return "", false, err
		}
	default:
		if _, err := tx.Exec("DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL", bucket, key); err != nil {
			return "", false, err
		}
		if _, err := tx.Exec(`UPDATE objects SET latest = (seq = (SELECT max(seq) FROM objects WHERE bucket = ?1 AND key = ?2))
			WHERE bucket = ?1 AND key = ?2`, bucket, key); err != nil {
			return "", false, err
		}
	}
	return id, marker, tx.Commit()
}

type listedObject struct {
	Key      string `json:"key"`
	Size     int64  `json:"size"`
	ETag     string `json:"etag"`
	Uploaded string `json:"uploaded"`
}

type listing struct {
	Objects   []listedObject `json:"objects"`
	Prefixes  []string       `json:"prefixes"`
	Truncated bool           `json:"truncated"`
	Cursor    *string        `json:"cursor"`
}

func (s *state) bucketList(bucket, prefix, delimiter, cursor string, limit int) (*listing, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rows, err := s.db.Query("SELECT "+objectColumns+" FROM objects WHERE bucket = ? AND latest = 1 AND delete_marker = 0 AND substr(key, 1, length(?)) = ? AND key > ? ORDER BY key",
		bucket, prefix, prefix, cursor)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := &listing{Objects: []listedObject{}, Prefixes: []string{}}
	seen := map[string]bool{}
	var last string
	for rows.Next() {
		o, err := scanObject(rows)
		if err != nil {
			return nil, err
		}
		entry, isPrefix := o.key, false
		if delimiter != "" {
			if at := strings.Index(o.key[len(prefix):], delimiter); at >= 0 {
				entry, isPrefix = o.key[:len(prefix)+at+len(delimiter)], true
			}
		}
		if isPrefix && seen[entry] {
			last = o.key
			continue
		}
		if len(out.Objects)+len(out.Prefixes) >= limit {
			out.Truncated = true
			break
		}
		if isPrefix {
			seen[entry] = true
			out.Prefixes = append(out.Prefixes, entry)
		} else {
			out.Objects = append(out.Objects, listedObject{Key: o.key, Size: o.size, ETag: o.etag, Uploaded: isoDate(o.uploaded)})
		}
		last = o.key
	}
	if out.Truncated {
		out.Cursor = &last
	}
	return out, rows.Err()
}

type listedVersion struct {
	Key          string  `json:"key"`
	VersionID    string  `json:"version_id"`
	Latest       bool    `json:"latest"`
	DeleteMarker bool    `json:"delete_marker"`
	Size         int64   `json:"size"`
	ETag         *string `json:"etag"`
	Uploaded     string  `json:"uploaded"`
}

type versionListing struct {
	Versions  []listedVersion `json:"versions"`
	Truncated bool            `json:"truncated"`
	Cursor    *string         `json:"cursor"`
}

// bucketVersions lists every version by key, newest first within a key; limit counts keys and a
// page ends at a key (the cursor is the last key), as the storage node's ListObjectVersions.
func (s *state) bucketVersions(bucket, prefix, cursor string, limit int) (*versionListing, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rows, err := s.db.Query("SELECT "+objectColumns+" FROM objects WHERE bucket = ? AND substr(key, 1, length(?)) = ? AND key > ? ORDER BY key, seq DESC",
		bucket, prefix, prefix, cursor)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := &versionListing{Versions: []listedVersion{}}
	keys := map[string]bool{}
	var last string
	for rows.Next() {
		o, err := scanObject(rows)
		if err != nil {
			return nil, err
		}
		if !keys[o.key] {
			if len(keys) >= limit {
				out.Truncated = true
				break
			}
			keys[o.key] = true
		}
		v := listedVersion{Key: o.key, VersionID: o.versionID(), Latest: o.latest, DeleteMarker: o.marker, Size: o.size, Uploaded: isoDate(o.uploaded)}
		if !o.marker {
			etag := o.etag
			v.ETag = &etag
		}
		out.Versions = append(out.Versions, v)
		last = o.key
	}
	if out.Truncated {
		out.Cursor = &last
	}
	sort.SliceStable(out.Versions, func(i, j int) bool { return out.Versions[i].Key < out.Versions[j].Key })
	return out, rows.Err()
}
