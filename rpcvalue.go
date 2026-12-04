package opngw

// The values of Durable Object RPC and storage across languages (opngw ADR-0121 §4): JSON with
// tagged values, a subset of structured clone every SDK can represent.
//
//	JSON's own values                as themselves
//	integers beyond ±(2^53 − 1)      {"$opngw": "bigint", "v": "<decimal>"}
//	[]byte                           {"$opngw": "bytes", "v": "<base64>"}
//	time.Time                        {"$opngw": "date", "v": <unix ms>}
//	Undefined                        {"$opngw": "undefined"}
//	Map                              {"$opngw": "map", "v": [[k, v], …]}
//	Set                              {"$opngw": "set", "v": […]}
//	error                            {"$opngw": "error", "name", "message"}
//	an object with a "$opngw" key    {"$opngw": "object", "v": {…}}

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"math/big"
	"reflect"
	"sort"
	"strconv"
	"time"
)

// tagKey marks a tagged value.
const tagKey = "$opngw"

// maxSafeInteger is JavaScript's Number.MAX_SAFE_INTEGER.
const maxSafeInteger = 1<<53 - 1

// Undefined is JavaScript's undefined: what a method without a result returns, and a value of
// its own in arrays and maps.
type Undefined struct{}

// MapEntry is one entry of a [Map].
type MapEntry struct {
	Key   any
	Value any
}

// Map is a JavaScript Map: entries in insertion order, keys of any type.
type Map []MapEntry

// Set is a JavaScript Set: values in insertion order.
type Set []any

// ObjectError is an exception a Durable Object's method threw (opngw ADR-0121 §6): the remote
// error's name ("Error", "TypeError", a class of the application, …) and message. It is also the
// value an error decodes to, and a method that returns one throws it with that name.
type ObjectError struct {
	Name    string
	Message string
}

func (e *ObjectError) Error() string {
	if e.Name == "" {
		return e.Message
	}
	return e.Name + ": " + e.Message
}

// unsupportedValue is the error of a value §4 cannot carry (functions, channels, …).
func unsupportedValue(format string, args ...any) *Error {
	return newError("", "unsupported_value", fmt.Sprintf(format, args...), ErrUnsupported)
}

// EncodeValue turns v into the tagged JSON of opngw ADR-0121 §4:
//
//   - nil, nil pointers, nil maps and slices → null; bool, string → themselves
//   - integers → numbers, or bigint tags beyond ±(2^53 − 1); *big.Int → a bigint tag
//   - float32, float64 → numbers (NaN and infinities are refused)
//   - []byte → bytes; time.Time → date; [Undefined] → undefined; [Map], [Set] → map, set
//   - error → an error tag (an [*ObjectError] keeps its name, other errors are "Error")
//   - maps with string keys → objects (one with a "$opngw" key is wrapped); other maps → map
//   - slices and arrays → arrays; json.RawMessage → as it is (already tagged JSON)
//   - structs and other types → their encoding/json form, then as above
//
// Functions, channels and complex numbers fail with an *[Error] of code unsupported_value
// that matches [ErrUnsupported].
func EncodeValue(v any) (json.RawMessage, error) {
	var buf bytes.Buffer
	if err := encodeValue(&buf, v, 0); err != nil {
		return nil, err
	}
	return buf.Bytes(), nil
}

func writeJSONString(buf *bytes.Buffer, s string) {
	data, _ := json.Marshal(s)
	buf.Write(data)
}

func encodeTag(buf *bytes.Buffer, tag string, v any) error {
	buf.WriteString(`{"$opngw":`)
	writeJSONString(buf, tag)
	buf.WriteString(`,"v":`)
	data, err := json.Marshal(v)
	if err != nil {
		return err
	}
	buf.Write(data)
	buf.WriteByte('}')
	return nil
}

func encodeInt(buf *bytes.Buffer, n *big.Int) {
	if n.IsInt64() && n.Int64() <= maxSafeInteger && n.Int64() >= -maxSafeInteger {
		buf.WriteString(n.String())
		return
	}
	_ = encodeTag(buf, "bigint", n.String())
}

func encodeValue(buf *bytes.Buffer, v any, depth int) error {
	if depth > 256 {
		return unsupportedValue("the value nests deeper than 256 levels")
	}
	switch x := v.(type) {
	case nil:
		buf.WriteString("null")
		return nil
	case json.RawMessage:
		if x == nil {
			buf.WriteString("null")
			return nil
		}
		if !json.Valid(x) {
			return unsupportedValue("json.RawMessage is not valid JSON")
		}
		buf.Write(x)
		return nil
	case json.Number:
		if i, ok := new(big.Int).SetString(string(x), 10); ok {
			encodeInt(buf, i)
			return nil
		}
		f, err := strconv.ParseFloat(string(x), 64)
		if err != nil {
			return unsupportedValue("json.Number %q is not a number", string(x))
		}
		return encodeValue(buf, f, depth)
	case Undefined:
		buf.WriteString(`{"$opngw":"undefined"}`)
		return nil
	case *big.Int:
		if x == nil {
			buf.WriteString("null")
			return nil
		}
		return encodeTag(buf, "bigint", x.String())
	case []byte:
		if x == nil {
			buf.WriteString("null")
			return nil
		}
		return encodeTag(buf, "bytes", base64.StdEncoding.EncodeToString(x))
	case time.Time:
		return encodeTag(buf, "date", x.UnixMilli())
	case Map:
		buf.WriteString(`{"$opngw":"map","v":[`)
		for i, e := range x {
			if i > 0 {
				buf.WriteByte(',')
			}
			buf.WriteByte('[')
			if err := encodeValue(buf, e.Key, depth+1); err != nil {
				return err
			}
			buf.WriteByte(',')
			if err := encodeValue(buf, e.Value, depth+1); err != nil {
				return err
			}
			buf.WriteByte(']')
		}
		buf.WriteString("]}")
		return nil
	case Set:
		buf.WriteString(`{"$opngw":"set","v":`)
		if err := encodeValue(buf, []any(x), depth+1); err != nil {
			return err
		}
		buf.WriteByte('}')
		return nil
	case *ObjectError:
		if x == nil {
			buf.WriteString("null")
			return nil
		}
		return encodeError(buf, x.Name, x.Message)
	case error:
		var oe *ObjectError
		if errors.As(x, &oe) {
			return encodeError(buf, oe.Name, oe.Message)
		}
		return encodeError(buf, "Error", x.Error())
	}
	rv := reflect.ValueOf(v)
	switch rv.Kind() {
	case reflect.Bool:
		if rv.Bool() {
			buf.WriteString("true")
		} else {
			buf.WriteString("false")
		}
		return nil
	case reflect.Int, reflect.Int8, reflect.Int16, reflect.Int32, reflect.Int64:
		encodeInt(buf, big.NewInt(rv.Int()))
		return nil
	case reflect.Uint, reflect.Uint8, reflect.Uint16, reflect.Uint32, reflect.Uint64, reflect.Uintptr:
		encodeInt(buf, new(big.Int).SetUint64(rv.Uint()))
		return nil
	case reflect.Float32, reflect.Float64:
		f := rv.Float()
		if math.IsNaN(f) || math.IsInf(f, 0) {
			return unsupportedValue("NaN and infinities have no JSON form")
		}
		data, _ := json.Marshal(f)
		buf.Write(data)
		return nil
	case reflect.String:
		writeJSONString(buf, rv.String())
		return nil
	case reflect.Pointer, reflect.Interface:
		if rv.IsNil() {
			buf.WriteString("null")
			return nil
		}
		if _, ok := v.(json.Marshaler); !ok {
			return encodeValue(buf, rv.Elem().Interface(), depth+1)
		}
	case reflect.Slice, reflect.Array:
		if rv.Kind() == reflect.Slice && rv.IsNil() {
			buf.WriteString("null")
			return nil
		}
		if rv.Type().Elem().Kind() == reflect.Uint8 {
			b := make([]byte, rv.Len())
			reflect.Copy(reflect.ValueOf(b), rv)
			return encodeValue(buf, b, depth)
		}
		buf.WriteByte('[')
		for i := 0; i < rv.Len(); i++ {
			if i > 0 {
				buf.WriteByte(',')
			}
			if err := encodeValue(buf, rv.Index(i).Interface(), depth+1); err != nil {
				return err
			}
		}
		buf.WriteByte(']')
		return nil
	case reflect.Map:
		if rv.IsNil() {
			buf.WriteString("null")
			return nil
		}
		if rv.Type().Key().Kind() != reflect.String {
			keys := rv.MapKeys()
			sort.Slice(keys, func(i, j int) bool { return fmt.Sprint(keys[i].Interface()) < fmt.Sprint(keys[j].Interface()) })
			m := make(Map, 0, len(keys))
			for _, k := range keys {
				m = append(m, MapEntry{Key: k.Interface(), Value: rv.MapIndex(k).Interface()})
			}
			return encodeValue(buf, m, depth)
		}
		keys := make([]string, 0, rv.Len())
		values := map[string]reflect.Value{}
		for _, k := range rv.MapKeys() {
			keys = append(keys, k.String())
			values[k.String()] = rv.MapIndex(k)
		}
		sort.Strings(keys)
		_, wrapped := values[tagKey]
		if wrapped {
			buf.WriteString(`{"$opngw":"object","v":`)
		}
		buf.WriteByte('{')
		for i, k := range keys {
			if i > 0 {
				buf.WriteByte(',')
			}
			writeJSONString(buf, k)
			buf.WriteByte(':')
			if err := encodeValue(buf, values[k].Interface(), depth+1); err != nil {
				return err
			}
		}
		buf.WriteByte('}')
		if wrapped {
			buf.WriteByte('}')
		}
		return nil
	case reflect.Func, reflect.Chan, reflect.Complex64, reflect.Complex128, reflect.UnsafePointer:
		return unsupportedValue("a %s cannot be sent (opngw ADR-0121 §4)", rv.Kind())
	}
	// Structs and types with their own JSON form: encoding/json, then the generic value.
	data, err := json.Marshal(v)
	if err != nil {
		return unsupportedValue("%T: %v", v, err)
	}
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.UseNumber()
	var generic any
	if err := dec.Decode(&generic); err != nil {
		return unsupportedValue("%T: %v", v, err)
	}
	return encodeValue(buf, generic, depth+1)
}

func encodeError(buf *bytes.Buffer, name, message string) error {
	if name == "" {
		name = "Error"
	}
	buf.WriteString(`{"$opngw":"error","name":`)
	writeJSONString(buf, name)
	buf.WriteString(`,"message":`)
	writeJSONString(buf, message)
	buf.WriteByte('}')
	return nil
}

// DecodeValue reads tagged JSON (opngw ADR-0121 §4) into v. With a *any, v receives the generic
// value: nil, bool, float64, string, []any, map[string]any, *big.Int (bigint), []byte (bytes),
// time.Time (date), [Undefined], [Map], [Set] and *[ObjectError] (error). Any other pointer
// receives the value through encoding/json, with bytes as base64 text (which decodes into
// []byte), dates as RFC 3339 text (time.Time), bigints as numbers (int64, uint64, *big.Int),
// undefined as null, maps with string keys as objects (others as [key, value] pairs), sets as
// arrays and errors as {"name", "message"}.
func DecodeValue(data []byte, v any) error {
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.UseNumber()
	var raw any
	if err := dec.Decode(&raw); err != nil {
		return unsupportedValue("not a tagged JSON value: %v", err)
	}
	if p, ok := v.(*any); ok {
		out, err := fromTagged(raw)
		if err != nil {
			return err
		}
		*p = out
		return nil
	}
	plain, err := plainOf(raw)
	if err != nil {
		return err
	}
	text, err := json.Marshal(plain)
	if err != nil {
		return unsupportedValue("%v", err)
	}
	if err := json.Unmarshal(text, v); err != nil {
		return newError("", "invalid", fmt.Sprintf("the value does not decode into %T: %v", v, err), ErrInvalid)
	}
	return nil
}

// tagOf returns the tag of a tagged object, if it is one.
func tagOf(m map[string]any) (string, bool) {
	t, ok := m[tagKey].(string)
	return t, ok
}

func fromTagged(raw any) (any, error) {
	switch x := raw.(type) {
	case json.Number:
		if f, err := x.Float64(); err == nil {
			return f, nil
		}
		return nil, unsupportedValue("number %s", x)
	case []any:
		out := make([]any, len(x))
		for i, e := range x {
			d, err := fromTagged(e)
			if err != nil {
				return nil, err
			}
			out[i] = d
		}
		return out, nil
	case map[string]any:
		tag, ok := tagOf(x)
		if !ok {
			if _, has := x[tagKey]; has {
				return nil, unsupportedValue("the tag %v is not a string", x[tagKey])
			}
			out := make(map[string]any, len(x))
			for k, e := range x {
				d, err := fromTagged(e)
				if err != nil {
					return nil, err
				}
				out[k] = d
			}
			return out, nil
		}
		switch tag {
		case "bigint":
			s, _ := x["v"].(string)
			n, ok := new(big.Int).SetString(s, 10)
			if !ok {
				return nil, unsupportedValue("bigint %q", s)
			}
			return n, nil
		case "bytes":
			s, _ := x["v"].(string)
			b, err := base64.StdEncoding.DecodeString(s)
			if err != nil {
				return nil, unsupportedValue("bytes: %v", err)
			}
			return b, nil
		case "date":
			n, ok := x["v"].(json.Number)
			if !ok {
				return nil, unsupportedValue("date without a number")
			}
			f, err := n.Float64()
			if err != nil {
				return nil, unsupportedValue("date %s", n)
			}
			return time.UnixMilli(int64(f)).UTC(), nil
		case "undefined":
			return Undefined{}, nil
		case "map":
			pairs, _ := x["v"].([]any)
			m := make(Map, 0, len(pairs))
			for _, p := range pairs {
				kv, ok := p.([]any)
				if !ok || len(kv) != 2 {
					return nil, unsupportedValue("a map entry is not a [key, value] pair")
				}
				k, err := fromTagged(kv[0])
				if err != nil {
					return nil, err
				}
				val, err := fromTagged(kv[1])
				if err != nil {
					return nil, err
				}
				m = append(m, MapEntry{Key: k, Value: val})
			}
			return m, nil
		case "set":
			items, _ := x["v"].([]any)
			s := make(Set, 0, len(items))
			for _, e := range items {
				d, err := fromTagged(e)
				if err != nil {
					return nil, err
				}
				s = append(s, d)
			}
			return s, nil
		case "error":
			name, _ := x["name"].(string)
			message, _ := x["message"].(string)
			return &ObjectError{Name: name, Message: message}, nil
		case "object":
			inner, ok := x["v"].(map[string]any)
			if !ok {
				return nil, unsupportedValue("object tag without an object")
			}
			out := make(map[string]any, len(inner))
			for k, e := range inner {
				d, err := fromTagged(e)
				if err != nil {
					return nil, err
				}
				out[k] = d
			}
			return out, nil
		}
		return nil, unsupportedValue("unknown tag %q", tag)
	}
	return raw, nil
}

// plainOf turns tagged JSON into plain JSON for encoding/json targets.
func plainOf(raw any) (any, error) {
	switch x := raw.(type) {
	case []any:
		out := make([]any, len(x))
		for i, e := range x {
			p, err := plainOf(e)
			if err != nil {
				return nil, err
			}
			out[i] = p
		}
		return out, nil
	case map[string]any:
		tag, ok := tagOf(x)
		if !ok {
			out := make(map[string]any, len(x))
			for k, e := range x {
				p, err := plainOf(e)
				if err != nil {
					return nil, err
				}
				out[k] = p
			}
			return out, nil
		}
		switch tag {
		case "bigint":
			s, _ := x["v"].(string)
			if _, ok := new(big.Int).SetString(s, 10); !ok {
				return nil, unsupportedValue("bigint %q", s)
			}
			return json.Number(s), nil
		case "bytes":
			return x["v"], nil
		case "date":
			n, _ := x["v"].(json.Number)
			f, err := n.Float64()
			if err != nil {
				return nil, unsupportedValue("date %v", x["v"])
			}
			return time.UnixMilli(int64(f)).UTC().Format(time.RFC3339Nano), nil
		case "undefined":
			return nil, nil
		case "map":
			pairs, _ := x["v"].([]any)
			obj := map[string]any{}
			list := make([]any, 0, len(pairs))
			stringKeys := true
			for _, p := range pairs {
				kv, ok := p.([]any)
				if !ok || len(kv) != 2 {
					return nil, unsupportedValue("a map entry is not a [key, value] pair")
				}
				k, err := plainOf(kv[0])
				if err != nil {
					return nil, err
				}
				val, err := plainOf(kv[1])
				if err != nil {
					return nil, err
				}
				if s, ok := k.(string); ok {
					obj[s] = val
				} else {
					stringKeys = false
				}
				list = append(list, []any{k, val})
			}
			if stringKeys {
				return obj, nil
			}
			return list, nil
		case "set":
			return plainOf(x["v"])
		case "error":
			return map[string]any{"name": x["name"], "message": x["message"]}, nil
		case "object":
			inner, ok := x["v"].(map[string]any)
			if !ok {
				return nil, unsupportedValue("object tag without an object")
			}
			out := make(map[string]any, len(inner))
			for k, e := range inner {
				p, err := plainOf(e)
				if err != nil {
					return nil, err
				}
				out[k] = p
			}
			return out, nil
		}
		return nil, unsupportedValue("unknown tag %q", tag)
	}
	return raw, nil
}
