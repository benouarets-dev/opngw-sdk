package strata

import (
	"encoding/json"
	"fmt"
	"math"
	"reflect"
	"strconv"
	"strings"
	"time"
)

// sqliteTime is how Strata stores timestamps on SQLite: ISO 8601 in UTC with milliseconds, like
// JavaScript's Date.toISOString() and the strftime default of defaultNow(), so text order is
// time order.
const sqliteTime = "2006-01-02T15:04:05.000Z"

var timeType = reflect.TypeOf(time.Time{})

func isJSON(k Kind) bool { return k == KindJSON || k == KindJSONB }

func isBytes(t reflect.Type) bool {
	return t.Kind() == reflect.Slice && t.Elem().Kind() == reflect.Uint8
}

// encode turns a Go value into a parameter for column c: nil for NULL (a nil pointer or slice),
// otherwise int64, float64, bool, string, []byte or time.Time.
func encode(d Dialect, c *ColumnDef, v any) (any, error) {
	rv := reflect.ValueOf(v)
	for rv.IsValid() && rv.Kind() == reflect.Pointer {
		if rv.IsNil() {
			return nil, nil
		}
		rv = rv.Elem()
	}
	if !rv.IsValid() {
		return nil, nil
	}
	if rv.Kind() == reflect.Slice && rv.IsNil() && (!isJSON(c.Kind) || isBytes(rv.Type())) {
		// NULL; a nil slice of another type in a JSON column is JSON's null (encoding/json).
		return nil, nil
	}
	if c.Array {
		if d != Postgres {
			return nil, invalidf("arrays exist on PostgreSQL only")
		}
		return encodeArray(c.Kind, rv)
	}
	return encodeScalar(d, c.Kind, rv)
}

func encodeScalar(d Dialect, kind Kind, rv reflect.Value) (any, error) {
	switch kind {
	case KindText, KindVarchar, KindEnum, KindPgEnum, KindUUID:
		if rv.Kind() == reflect.String {
			return rv.String(), nil
		}
	case KindInteger, KindBigint:
		switch rv.Kind() {
		case reflect.Int, reflect.Int8, reflect.Int16, reflect.Int32, reflect.Int64:
			return rv.Int(), nil
		case reflect.Uint, reflect.Uint8, reflect.Uint16, reflect.Uint32, reflect.Uint64, reflect.Uintptr:
			u := rv.Uint()
			if u > math.MaxInt64 {
				return nil, invalidf("%d does not fit in 64 bits", u)
			}
			return int64(u), nil
		case reflect.String:
			// Tenant ids may come as text.
			i, err := strconv.ParseInt(rv.String(), 10, 64)
			if err != nil {
				return nil, invalidf("%q is not an integer", rv.String())
			}
			return i, nil
		}
	case KindReal:
		switch rv.Kind() {
		case reflect.Float32, reflect.Float64:
			return rv.Float(), nil
		case reflect.Int, reflect.Int8, reflect.Int16, reflect.Int32, reflect.Int64:
			return float64(rv.Int()), nil
		}
	case KindBoolean:
		if rv.Kind() == reflect.Bool {
			if d == SQLite {
				if rv.Bool() {
					return int64(1), nil
				}
				return int64(0), nil
			}
			return rv.Bool(), nil
		}
	case KindTimestamp:
		if rv.Type() == timeType {
			t := rv.Interface().(time.Time)
			if d == SQLite {
				return t.UTC().Format(sqliteTime), nil
			}
			return t, nil
		}
	case KindJSON, KindJSONB:
		if rv.Kind() == reflect.Slice && rv.Type().Elem().Kind() == reflect.Uint8 {
			b := rv.Bytes()
			if !json.Valid(b) {
				return nil, invalidf("not JSON: %.40q", b)
			}
			return string(b), nil
		}
		// Another Go type (goType in the schema): written with encoding/json, its MarshalJSON
		// included (also one with a pointer receiver).
		var value any
		if rv.CanAddr() {
			value = rv.Addr().Interface()
		} else {
			ptr := reflect.New(rv.Type())
			ptr.Elem().Set(rv)
			value = ptr.Interface()
		}
		b, err := json.Marshal(value)
		if err != nil {
			return nil, invalidf("%v", err)
		}
		return string(b), nil
	case KindBlob:
		if rv.Kind() == reflect.Slice && rv.Type().Elem().Kind() == reflect.Uint8 {
			return append([]byte{}, rv.Bytes()...), nil
		}
	case KindVector:
		if rv.Kind() == reflect.Slice {
			switch rv.Type().Elem().Kind() {
			case reflect.Float32, reflect.Float64:
				var sb strings.Builder
				sb.WriteByte('[')
				for i := 0; i < rv.Len(); i++ {
					if i > 0 {
						sb.WriteByte(',')
					}
					f := rv.Index(i).Float()
					if math.IsNaN(f) || math.IsInf(f, 0) {
						return nil, invalidf("a vector holds %v", f)
					}
					sb.WriteString(strconv.FormatFloat(f, 'g', -1, 32))
				}
				sb.WriteByte(']')
				return sb.String(), nil
			}
		}
	default:
		return nil, invalidf("unknown column type %q", kind)
	}
	return nil, invalidf("a %s column takes no %s", kind, rv.Type())
}

// encodeArray writes a PostgreSQL array literal ({a,"b c",NULL}) that the column's array type
// reads from text.
func encodeArray(kind Kind, rv reflect.Value) (any, error) {
	if rv.Kind() != reflect.Slice && rv.Kind() != reflect.Array {
		return nil, invalidf("a %s[] column takes no %s", kind, rv.Type())
	}
	var sb strings.Builder
	sb.WriteByte('{')
	for i := 0; i < rv.Len(); i++ {
		if i > 0 {
			sb.WriteByte(',')
		}
		el := rv.Index(i)
		for el.Kind() == reflect.Pointer || el.Kind() == reflect.Interface {
			if el.IsNil() {
				break
			}
			el = el.Elem()
		}
		if (el.Kind() == reflect.Pointer || el.Kind() == reflect.Interface) && el.IsNil() {
			sb.WriteString("NULL")
			continue
		}
		v, err := encodeScalar(Postgres, kind, el)
		if err != nil {
			return nil, err
		}
		var text string
		switch x := v.(type) {
		case string:
			text = x
		case int64:
			text = strconv.FormatInt(x, 10)
		case float64:
			text = strconv.FormatFloat(x, 'g', -1, 64)
		case bool:
			text = "f"
			if x {
				text = "t"
			}
		case time.Time:
			text = x.UTC().Format(time.RFC3339Nano)
		default:
			return nil, invalidf("%s[] arrays are not supported", kind)
		}
		sb.WriteByte('"')
		sb.WriteString(strings.NewReplacer(`\`, `\\`, `"`, `\"`).Replace(text))
		sb.WriteByte('"')
	}
	sb.WriteByte('}')
	return sb.String(), nil
}

// scanner scans a column into a field of a row (a sql.Scanner, for database/sql and the SQLite
// binding's Row.Scan alike).
type scanner struct {
	dialect Dialect
	column  *ColumnDef
	dest    any
}

func (s *scanner) Scan(src any) error {
	dv := reflect.ValueOf(s.dest)
	if dv.Kind() != reflect.Pointer || dv.IsNil() {
		return fmt.Errorf("column %s: destination %T is not a pointer", s.column.Name, s.dest)
	}
	field := dv.Elem()
	if src == nil {
		if field.Kind() == reflect.Pointer || field.Kind() == reflect.Slice {
			field.SetZero()
			return nil
		}
		return fmt.Errorf("column %s is NULL, its field %s is not a pointer", s.column.Name, field.Type())
	}
	target := field
	if field.Kind() == reflect.Pointer {
		target = reflect.New(field.Type().Elem()).Elem()
	}
	var err error
	if s.column.Array {
		err = decodeArray(s.column.Kind, src, target)
	} else {
		err = decodeScalar(s.column.Kind, src, target)
	}
	if err != nil {
		return fmt.Errorf("column %s: %w", s.column.Name, err)
	}
	if field.Kind() == reflect.Pointer {
		field.Set(target.Addr())
	}
	return nil
}

func asText(src any) (string, bool) {
	switch s := src.(type) {
	case string:
		return s, true
	case []byte:
		return string(s), true
	}
	return "", false
}

// decodeScalar stores a driver value (nil excluded) in target, a value of the field's type.
func decodeScalar(kind Kind, src any, target reflect.Value) error {
	switch kind {
	case KindText, KindVarchar, KindEnum, KindPgEnum, KindUUID:
		s, ok := asText(src)
		if !ok || target.Kind() != reflect.String {
			break
		}
		target.SetString(s)
		return nil
	case KindInteger, KindBigint:
		i, err := asInt64(src)
		if err != nil {
			return err
		}
		switch target.Kind() {
		case reflect.Int, reflect.Int8, reflect.Int16, reflect.Int32, reflect.Int64:
			if target.OverflowInt(i) {
				return fmt.Errorf("%d overflows %s", i, target.Type())
			}
			target.SetInt(i)
			return nil
		}
	case KindReal:
		var f float64
		switch x := src.(type) {
		case float64:
			f = x
		case float32:
			f = float64(x)
		case int64:
			f = float64(x)
		default:
			s, ok := asText(src)
			if !ok {
				return fmt.Errorf("cannot read %T as a number", src)
			}
			var err error
			if f, err = strconv.ParseFloat(strings.TrimSpace(s), 64); err != nil {
				return fmt.Errorf("%q is not a number", s)
			}
		}
		if target.Kind() == reflect.Float32 || target.Kind() == reflect.Float64 {
			target.SetFloat(f)
			return nil
		}
	case KindBoolean:
		var b bool
		switch x := src.(type) {
		case bool:
			b = x
		case int64:
			b = x != 0
		case float64:
			b = x != 0
		default:
			s, ok := asText(src)
			if !ok {
				return fmt.Errorf("cannot read %T as a boolean", src)
			}
			switch strings.ToLower(strings.TrimSpace(s)) {
			case "1", "t", "true":
				b = true
			case "0", "f", "false":
			default:
				return fmt.Errorf("%q is not a boolean", s)
			}
		}
		if target.Kind() == reflect.Bool {
			target.SetBool(b)
			return nil
		}
	case KindTimestamp:
		t, err := asTime(src)
		if err != nil {
			return err
		}
		if target.Type() == timeType {
			target.Set(reflect.ValueOf(t))
			return nil
		}
	case KindJSON, KindJSONB, KindBlob:
		var b []byte
		switch x := src.(type) {
		case []byte:
			b = append([]byte{}, x...)
		case string:
			b = []byte(x)
		default:
			if kind == KindBlob {
				return fmt.Errorf("cannot read %T as bytes", src)
			}
			// A driver that parsed the JSON itself.
			var err error
			if b, err = json.Marshal(x); err != nil {
				return err
			}
		}
		if isBytes(target.Type()) {
			target.SetBytes(b)
			return nil
		}
		if kind != KindBlob {
			// Another Go type (goType in the schema): read with encoding/json.
			if err := json.Unmarshal(b, target.Addr().Interface()); err != nil {
				return fmt.Errorf("JSON into %s: %w", target.Type(), err)
			}
			return nil
		}
	case KindVector:
		s, ok := asText(src)
		if !ok {
			return fmt.Errorf("cannot read %T as a vector", src)
		}
		fs, err := parseVector(s)
		if err != nil {
			return err
		}
		if target.Kind() == reflect.Slice && (target.Type().Elem().Kind() == reflect.Float32 || target.Type().Elem().Kind() == reflect.Float64) {
			out := reflect.MakeSlice(target.Type(), len(fs), len(fs))
			for i, f := range fs {
				out.Index(i).SetFloat(f)
			}
			target.Set(out)
			return nil
		}
	default:
		return fmt.Errorf("unknown column type %q", kind)
	}
	return fmt.Errorf("cannot read %T of a %s column into %s", src, kind, target.Type())
}

func asInt64(src any) (int64, error) {
	switch x := src.(type) {
	case int64:
		return x, nil
	case int32:
		return int64(x), nil
	case float64:
		if x != math.Trunc(x) || x < math.MinInt64 || x >= math.MaxInt64 {
			return 0, fmt.Errorf("%v is not an integer", x)
		}
		return int64(x), nil
	}
	// Integers beyond ±(2^53 − 1) come over the bindings RPC as decimal strings (ADR-0083).
	s, ok := asText(src)
	if !ok {
		return 0, fmt.Errorf("cannot read %T as an integer", src)
	}
	i, err := strconv.ParseInt(strings.TrimSpace(s), 10, 64)
	if err != nil {
		return 0, fmt.Errorf("%q is not an integer", s)
	}
	return i, nil
}

var timeLayouts = []string{
	time.RFC3339Nano,
	"2006-01-02 15:04:05.999999999Z07:00",
	"2006-01-02 15:04:05.999999999Z07",
	"2006-01-02T15:04:05.999999999Z07",
	"2006-01-02 15:04:05.999999999",
	"2006-01-02T15:04:05.999999999",
	"2006-01-02",
}

// asTime reads a timestamp: a time.Time of the driver, or text as SQLite and PostgreSQL write
// it. Times are returned in UTC.
func asTime(src any) (time.Time, error) {
	if t, ok := src.(time.Time); ok {
		return t.UTC(), nil
	}
	s, ok := asText(src)
	if !ok {
		return time.Time{}, fmt.Errorf("cannot read %T as a timestamp", src)
	}
	s = strings.TrimSpace(s)
	for _, layout := range timeLayouts {
		if t, err := time.Parse(layout, s); err == nil {
			return t.UTC(), nil
		}
	}
	return time.Time{}, fmt.Errorf("%q is not a timestamp", s)
}

func parseVector(s string) ([]float64, error) {
	s = strings.TrimSpace(s)
	if len(s) < 2 || s[0] != '[' || s[len(s)-1] != ']' {
		return nil, fmt.Errorf("%.40q is not a vector", s)
	}
	inner := strings.TrimSpace(s[1 : len(s)-1])
	if inner == "" {
		return []float64{}, nil
	}
	parts := strings.Split(inner, ",")
	out := make([]float64, len(parts))
	for i, p := range parts {
		f, err := strconv.ParseFloat(strings.TrimSpace(p), 64)
		if err != nil {
			return nil, fmt.Errorf("%.40q is not a vector", s)
		}
		out[i] = f
	}
	return out, nil
}

// decodeArray reads a one-dimensional PostgreSQL array in text form into a slice.
func decodeArray(kind Kind, src any, target reflect.Value) error {
	s, ok := asText(src)
	if !ok {
		return fmt.Errorf("cannot read %T as an array", src)
	}
	if target.Kind() != reflect.Slice {
		return fmt.Errorf("cannot read an array into %s", target.Type())
	}
	elems, err := parseArray(s)
	if err != nil {
		return err
	}
	out := reflect.MakeSlice(target.Type(), len(elems), len(elems))
	for i, e := range elems {
		if e == nil {
			return fmt.Errorf("element %d is NULL; arrays with NULL elements are not supported", i+1)
		}
		if err := decodeScalar(kind, *e, out.Index(i)); err != nil {
			return fmt.Errorf("element %d: %w", i+1, err)
		}
	}
	target.Set(out)
	return nil
}

// parseArray splits the text form of a one-dimensional array into its elements (nil for NULL).
func parseArray(s string) ([]*string, error) {
	s = strings.TrimSpace(s)
	if strings.HasPrefix(s, "[") {
		// Explicit bounds: [0:2]={…}.
		eq := strings.IndexByte(s, '=')
		if eq < 0 {
			return nil, fmt.Errorf("%.40q is not an array", s)
		}
		s = s[eq+1:]
	}
	if len(s) < 2 || s[0] != '{' || s[len(s)-1] != '}' {
		return nil, fmt.Errorf("%.40q is not an array", s)
	}
	body := s[1 : len(s)-1]
	out := []*string{}
	if strings.TrimSpace(body) == "" {
		return out, nil
	}
	i := 0
	for {
		for i < len(body) && body[i] == ' ' {
			i++
		}
		if i < len(body) && body[i] == '{' {
			return nil, fmt.Errorf("multi-dimensional arrays are not supported")
		}
		var el *string
		if i < len(body) && body[i] == '"' {
			var sb strings.Builder
			i++
			for {
				if i >= len(body) {
					return nil, fmt.Errorf("unterminated quote in %.40q", s)
				}
				c := body[i]
				if c == '\\' && i+1 < len(body) {
					sb.WriteByte(body[i+1])
					i += 2
					continue
				}
				if c == '"' {
					i++
					break
				}
				sb.WriteByte(c)
				i++
			}
			text := sb.String()
			el = &text
		} else {
			start := i
			for i < len(body) && body[i] != ',' {
				i++
			}
			text := strings.TrimSpace(body[start:i])
			if !strings.EqualFold(text, "NULL") {
				el = &text
			}
		}
		out = append(out, el)
		for i < len(body) && body[i] == ' ' {
			i++
		}
		if i >= len(body) {
			return out, nil
		}
		if body[i] != ',' {
			return nil, fmt.Errorf("unexpected %q in %.40q", body[i], s)
		}
		i++
	}
}

// cursorValue is a field value as a cursor stores it: integers as decimal text (exact beyond
// 2^53), timestamps as RFC 3339 text.
func cursorValue(c *ColumnDef, v any) (any, error) {
	rv := reflect.ValueOf(v)
	for rv.IsValid() && rv.Kind() == reflect.Pointer && !rv.IsNil() {
		rv = rv.Elem()
	}
	if !rv.IsValid() || (rv.Kind() == reflect.Pointer && rv.IsNil()) {
		return nil, invalidf("a cursor value of %s is NULL", c.Name)
	}
	switch c.Kind {
	case KindInteger, KindBigint:
		i, err := encodeScalar(Postgres, c.Kind, rv)
		if err != nil {
			return nil, err
		}
		return strconv.FormatInt(i.(int64), 10), nil
	case KindTimestamp:
		if rv.Type() == timeType {
			return rv.Interface().(time.Time).UTC().Format(time.RFC3339Nano), nil
		}
	case KindReal:
		return rv.Float(), nil
	case KindBoolean:
		return rv.Bool(), nil
	default:
		if rv.Kind() == reflect.String {
			return rv.String(), nil
		}
	}
	return nil, invalidf("a cursor cannot hold %s", rv.Type())
}

// fromCursor reads a cursor value back into a Go value that encode takes.
func fromCursor(c *ColumnDef, raw json.RawMessage) (any, error) {
	bad := invalidf("the cursor does not fit column %s", c.Name)
	switch c.Kind {
	case KindInteger, KindBigint:
		var s string
		if json.Unmarshal(raw, &s) != nil {
			return nil, bad
		}
		i, err := strconv.ParseInt(s, 10, 64)
		if err != nil {
			return nil, bad
		}
		return i, nil
	case KindTimestamp:
		var s string
		if json.Unmarshal(raw, &s) != nil {
			return nil, bad
		}
		t, err := time.Parse(time.RFC3339Nano, s)
		if err != nil {
			return nil, bad
		}
		return t, nil
	case KindReal:
		var f float64
		if json.Unmarshal(raw, &f) != nil {
			return nil, bad
		}
		return f, nil
	case KindBoolean:
		var b bool
		if json.Unmarshal(raw, &b) != nil {
			return nil, bad
		}
		return b, nil
	}
	var s string
	if json.Unmarshal(raw, &s) != nil {
		return nil, bad
	}
	return s, nil
}
