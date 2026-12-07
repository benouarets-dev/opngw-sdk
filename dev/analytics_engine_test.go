package dev_test

import (
	"context"
	"database/sql"
	"encoding/json"
	"io"
	"net/http"
	"path/filepath"
	"strings"
	"testing"

	opngw "github.com/benouarets-dev/opngw-sdk"
	"github.com/benouarets-dev/opngw-sdk/dev"
	_ "modernc.org/sqlite"
)

func TestAnalyticsEngineStoresDataPoints(t *testing.T) {
	dir := t.TempDir()
	r, env := start(t, dev.Options{Dir: dir, Bindings: map[string]dev.Binding{
		"events": {Kind: opngw.KindAnalyticsEngine},
		"other":  {Kind: opngw.KindAnalyticsEngine, Dataset: "named"},
	}})
	var bindings map[string]map[string]any
	if err := json.Unmarshal([]byte(r.BindingsJSON()), &bindings); err != nil {
		t.Fatal(err)
	}
	if bindings["events"]["dataset"] != "events" || bindings["other"]["dataset"] != "named" {
		t.Fatalf("discovery %v", bindings)
	}
	ds, err := env.AnalyticsEngine("events")
	if err != nil {
		t.Fatal(err)
	}
	if err := ds.WriteDataPoint(opngw.DataPoint{Blobs: []any{"GET", nil, []byte("hi")}, Doubles: []float64{1.5, 2}, Indexes: []any{"k"}}); err != nil {
		t.Fatal(err)
	}
	if err := ds.WriteDataPoint(opngw.DataPoint{}); err != nil {
		t.Fatal(err)
	}
	if err := ds.Flush(context.Background()); err != nil {
		t.Fatal(err)
	}

	post := func(body string) (int, string) {
		res, err := http.Post(r.URL()+"/v1/analytics_engine/events/write", "application/json", strings.NewReader(body))
		if err != nil {
			t.Fatal(err)
		}
		defer res.Body.Close()
		data, _ := io.ReadAll(res.Body)
		var out struct {
			Error struct{ Message string } `json:"error"`
		}
		_ = json.Unmarshal(data, &out)
		return res.StatusCode, out.Error.Message
	}
	for _, c := range []struct {
		body, message string
	}{
		{`{"data_points":[{"blobs":["a"]},{"indexes":["a","b"]}]}`, "writeDataPoint(): Maximum of 1 indexes supported."},
		{`{"data_points":[{"doubles":["1"]}]}`, "writeDataPoint(): doubles are finite numbers"},
		{`{"data_points":[]}`, "1 to 250 data points per request"},
		{`{"data_points":[{"blobs":[{"base64":"%%"}]}]}`, `writeDataPoint(): a blob is a string, {"base64": …} or null`},
	} {
		if status, message := post(c.body); status != 400 || message != c.message {
			t.Fatalf("%s: %d %q", c.body, status, message)
		}
	}
	if status, _ := post(`{"data_points":[{"blobs":[{"base64":"/w=="}]}]}`); status != 204 {
		t.Fatalf("base64 point: %d", status)
	}
	res, err := http.Get(r.URL() + "/v1/analytics_engine/events/write")
	if err != nil {
		t.Fatal(err)
	}
	res.Body.Close()
	if res.StatusCode != 405 {
		t.Fatalf("GET: %d", res.StatusCode)
	}

	db, err := sql.Open("sqlite", "file:"+filepath.Join(dir, "state.sqlite"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	rows, err := db.Query("SELECT dataset, timestamp, index1, blob1, blob2, blob3, blob4, double1, double2, double3 FROM data_points ORDER BY rowid")
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	var got []string
	for rows.Next() {
		var dataset, index, b1, b2, b3, b4 string
		var ts int64
		var d1, d2, d3 float64
		if err := rows.Scan(&dataset, &ts, &index, &b1, &b2, &b3, &b4, &d1, &d2, &d3); err != nil {
			t.Fatal(err)
		}
		if ts != 1796378400000 {
			t.Fatalf("timestamp %d", ts)
		}
		got = append(got, strings.Join([]string{dataset, index, b1, b2, b3, b4}, "|"))
		if len(got) == 1 && (d1 != 1.5 || d2 != 2 || d3 != 0) {
			t.Fatalf("doubles %v %v %v", d1, d2, d3)
		}
	}
	want := []string{"events|k|GET||hi|", "events|||||", "events||�|||"}
	if strings.Join(got, "\n") != strings.Join(want, "\n") {
		t.Fatalf("rows\n%s", strings.Join(got, "\n"))
	}
}
