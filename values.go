package opngw

import (
	"database/sql"
	"database/sql/driver"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"math"
	"math/big"
	"reflect"
	"strconv"
	"strings"
	"time"
)

// encodeParam turns a bound value into its JSON form on the wire (ADR-0064, ADR-0083):
//
//   - nil, a nil pointer, a nil []byte, an invalid sql.Null… → null
//   - bool → 1 or 0
//   - signed and unsigned integers → exact JSON numbers (64 bits; a uint64 above
//     math.MaxInt64 is refused, SQLite has no such integer)
//   - float32, float64 → JSON numbers that keep their fraction (3.0, so SQLite stores a REAL);
//     NaN and infinities are refused
//   - string → string; []byte → {"blob": "<base64>"}
//   - time.Time → RFC 3339 text in UTC with nanoseconds (what SQLite's date functions read)
//   - json.Number, *big.Int → exact JSON numbers (64 bits)
//   - driver.Valuer (sql.NullString, …) and named types of the above → their value
func encodeParam(v any) (json.RawMessage, error) {
	switch x := v.(type) {
	case json.Number:
		if _, err := strconv.ParseInt(string(x), 10, 64); err == nil {
			return json.RawMessage(x), nil
		}
		f, err := strconv.ParseFloat(string(x), 64)
		if err != nil {
			return nil, fmt.Errorf("json.Number %q is not a number", string(x))
		}
		return encodeFloat(f)
	case *big.Int:
		if x == nil {
			return json.RawMessage("null"), nil
		}
		if !x.IsInt64() {
			return nil, fmt.Errorf("integer %s does not fit in 64 bits", x)
		}
		return json.RawMessage(x.String()), nil
	}
	converted, err := driver.DefaultParameterConverter.ConvertValue(v)
	if err != nil {
		return nil, err
	}
	switch x := converted.(type) {
	case nil:
		return json.RawMessage("null"), nil
	case bool:
		if x {
			return json.RawMessage("1"), nil
		}
		return json.RawMessage("0"), nil
	case int64:
		return json.RawMessage(strconv.FormatInt(x, 10)), nil
	case float64:
		return encodeFloat(x)
	case string:
		return json.Marshal(x)
	case []byte:
		if x == nil {
			return json.RawMessage("null"), nil
		}
		return json.Marshal(map[string]string{"blob": base64.StdEncoding.EncodeToString(x)})
	case time.Time:
		return json.Marshal(x.UTC().Format(time.RFC3339Nano))
	}
	return nil, fmt.Errorf("cannot bind a value of type %T", v)
}

func encodeFloat(f float64) (json.RawMessage, error) {
	if math.IsNaN(f) || math.IsInf(f, 0) {
		return nil, fmt.Errorf("cannot bind %v", f)
	}
	s := strconv.FormatFloat(f, 'g', -1, 64)
	if !strings.ContainsAny(s, ".eE") {
		s += ".0"
	}
	return json.RawMessage(s), nil
}

// decodeValue turns a value of a result (decoded with json.Number) into a Go value: nil,
// int64, float64, string or []byte. JSON booleans become 1 or 0, like SQLite stores them.
// Integers outside ±(2^53 − 1) arrive as decimal strings (ADR-0083) and stay strings; Scan
// into an integer reads them exactly.
func decodeValue(v any) (any, error) {
	switch x := v.(type) {
	case nil, string:
		return x, nil
	case bool:
		if x {
			return int64(1), nil
		}
		return int64(0), nil
	case json.Number:
		return decodeNumber(x)
	case map[string]any:
		if b, ok := x["blob"].(string); ok && len(x) == 1 {
			data, err := base64.StdEncoding.DecodeString(b)
			if err != nil {
				return nil, fmt.Errorf("blob is not base64: %w", err)
			}
			return data, nil
		}
	}
	return nil, fmt.Errorf("unexpected value in a SQLite result: %v", v)
}

func decodeNumber(n json.Number) (any, error) {
	s := string(n)
	if !strings.ContainsAny(s, ".eE") {
		if i, err := strconv.ParseInt(s, 10, 64); err == nil {
			return i, nil
		}
	}
	f, err := strconv.ParseFloat(s, 64)
	if err != nil {
		return nil, fmt.Errorf("not a number: %s", s)
	}
	return f, nil
}

// int64Of reads a number or a decimal string (last_row_id beyond 2^53 − 1) as an int64.
func int64Of(v any) int64 {
	switch x := v.(type) {
	case json.Number:
		if i, err := strconv.ParseInt(string(x), 10, 64); err == nil {
			return i
		}
		if f, err := x.Float64(); err == nil {
			return int64(f)
		}
	case string:
		if i, err := strconv.ParseInt(x, 10, 64); err == nil {
			return i
		}
	}
	return 0
}

var timeFormats = []string{
	time.RFC3339Nano,
	"2006-01-02 15:04:05.999999999Z07:00",
	"2006-01-02 15:04:05.999999999",
	"2006-01-02T15:04:05.999999999",
	"2006-01-02 15:04",
	"2006-01-02",
}

// convertAssign stores a result value (nil, int64, float64, string, []byte) in dest.
func convertAssign(dest, src any) error {
	switch d := dest.(type) {
	case *any:
		if b, ok := src.([]byte); ok {
			src = append([]byte(nil), b...)
		}
		*d = src
		return nil
	case sql.Scanner:
		if b, ok := src.([]byte); ok {
			src = append([]byte(nil), b...)
		}
		return d.Scan(src)
	case *string:
		switch s := src.(type) {
		case string:
			*d = s
		case []byte:
			*d = string(s)
		case int64:
			*d = strconv.FormatInt(s, 10)
		case float64:
			*d = strconv.FormatFloat(s, 'g', -1, 64)
		default:
			return cannot(src, dest)
		}
		return nil
	case *[]byte:
		switch s := src.(type) {
		case nil:
			*d = nil
		case []byte:
			*d = append([]byte(nil), s...)
		case string:
			*d = []byte(s)
		default:
			return fmt.Errorf("cannot scan %T into *[]byte", src)
		}
		return nil
	case *bool:
		switch s := src.(type) {
		case int64:
			*d = s != 0
		case float64:
			*d = s != 0
		case string:
			b, err := strconv.ParseBool(s)
			if err != nil {
				return fmt.Errorf("cannot scan %q into *bool", s)
			}
			*d = b
		default:
			return cannot(src, dest)
		}
		return nil
	case *time.Time:
		switch s := src.(type) {
		case string:
			for _, layout := range timeFormats {
				if t, err := time.Parse(layout, s); err == nil {
					*d = t
					return nil
				}
			}
			return fmt.Errorf("cannot scan %q into *time.Time", s)
		case int64:
			*d = time.Unix(s, 0).UTC()
			return nil
		default:
			return cannot(src, dest)
		}
	}

	dv := reflect.ValueOf(dest)
	if dv.Kind() != reflect.Pointer || dv.IsNil() {
		return fmt.Errorf("destination is not a non-nil pointer: %T", dest)
	}
	target := dv.Elem()
	// A pointer to a pointer: nil for NULL, otherwise a new value.
	if target.Kind() == reflect.Pointer {
		if src == nil {
			target.SetZero()
			return nil
		}
		fresh := reflect.New(target.Type().Elem())
		if err := convertAssign(fresh.Interface(), src); err != nil {
			return err
		}
		target.Set(fresh)
		return nil
	}
	if src == nil {
		return nullInto(dest)
	}
	switch target.Kind() {
	case reflect.Int, reflect.Int8, reflect.Int16, reflect.Int32, reflect.Int64:
		i, err := asInt(src)
		if err != nil {
			return err
		}
		if target.OverflowInt(i) {
			return fmt.Errorf("%d overflows %s", i, target.Type())
		}
		target.SetInt(i)
		return nil
	case reflect.Uint, reflect.Uint8, reflect.Uint16, reflect.Uint32, reflect.Uint64:
		i, err := asInt(src)
		if err != nil {
			return err
		}
		if i < 0 || target.OverflowUint(uint64(i)) {
			return fmt.Errorf("%d overflows %s", i, target.Type())
		}
		target.SetUint(uint64(i))
		return nil
	case reflect.Float32, reflect.Float64:
		var f float64
		switch s := src.(type) {
		case float64:
			f = s
		case int64:
			f = float64(s)
		case string:
			parsed, err := strconv.ParseFloat(s, 64)
			if err != nil {
				return fmt.Errorf("cannot scan %q into %s", s, target.Type())
			}
			f = parsed
		default:
			return fmt.Errorf("cannot scan %T into %s", src, target.Type())
		}
		target.SetFloat(f)
		return nil
	case reflect.String:
		var s string
		if err := convertAssign(&s, src); err != nil {
			return err
		}
		target.SetString(s)
		return nil
	case reflect.Bool:
		var b bool
		if err := convertAssign(&b, src); err != nil {
			return err
		}
		target.SetBool(b)
		return nil
	}
	return fmt.Errorf("cannot scan %T into %T", src, dest)
}

// asInt reads an integer result: an int64, an integral float64, or a decimal string (how
// integers outside ±(2^53 − 1) arrive).
func asInt(src any) (int64, error) {
	switch s := src.(type) {
	case int64:
		return s, nil
	case float64:
		if s != math.Trunc(s) || s < math.MinInt64 || s >= math.MaxInt64 {
			return 0, fmt.Errorf("%v is not an integer", s)
		}
		return int64(s), nil
	case string:
		i, err := strconv.ParseInt(strings.TrimSpace(s), 10, 64)
		if err != nil {
			return 0, fmt.Errorf("%q is not an integer", s)
		}
		return i, nil
	}
	return 0, fmt.Errorf("cannot scan %T into an integer", src)
}

func cannot(src, dest any) error {
	if src == nil {
		return nullInto(dest)
	}
	return fmt.Errorf("cannot scan %T into %T", src, dest)
}

func nullInto(dest any) error {
	return fmt.Errorf("cannot scan NULL into %T (use a pointer to a pointer or a sql.Null… type)", dest)
}
