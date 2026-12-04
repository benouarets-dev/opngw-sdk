package objects

import (
	"context"
	"encoding/json"
	"fmt"
	"reflect"
	"unicode"
	"unicode/utf8"

	opngw "github.com/benouarets-dev/opngw-sdk"
)

// handlers are the methods of the platform's events, which are no RPC methods.
var handlers = map[string]bool{
	"Fetch": true, "Alarm": true, "WebSocketMessage": true, "WebSocketClose": true, "WebSocketError": true,
}

var (
	contextType = reflect.TypeOf((*context.Context)(nil)).Elem()
	errorType   = reflect.TypeOf((*error)(nil)).Elem()
)

// rpcName is a Go method's RPC name: the first letter lowercased.
func rpcName(method string) string {
	r, size := utf8.DecodeRuneInString(method)
	return string(unicode.ToLower(r)) + method[size:]
}

// callMethod calls the object's RPC method with the arguments' tagged JSON (opngw ADR-0121 §4):
// an optional context.Context first, then one parameter per argument (missing arguments are zero
// values, extra ones are ignored), and a variadic tail. Results: none (undefined), a value, an
// error, or a value and an error.
func callMethod(ctx context.Context, obj any, method string, args []json.RawMessage) (json.RawMessage, error) {
	rv := reflect.ValueOf(obj)
	t := rv.Type()
	var fn reflect.Value
	for i := 0; i < t.NumMethod(); i++ {
		m := t.Method(i)
		if handlers[m.Name] || rpcName(m.Name) != method {
			continue
		}
		fn = rv.Method(i)
		break
	}
	if !fn.IsValid() || method == "constructor" {
		return nil, &opngw.ObjectError{Name: "TypeError", Message: fmt.Sprintf("The RPC receiver does not implement the method %q.", method)}
	}
	ft := fn.Type()
	in := []reflect.Value{}
	next := 0
	params := ft.NumIn()
	if params > 0 && ft.In(0) == contextType {
		in = append(in, reflect.ValueOf(ctx))
		next = 1
	}
	decode := func(raw json.RawMessage, typ reflect.Type, index int) (reflect.Value, error) {
		p := reflect.New(typ)
		if err := opngw.DecodeValue(raw, p.Interface()); err != nil {
			return reflect.Value{}, &opngw.ObjectError{Name: "TypeError", Message: fmt.Sprintf("argument %d of %s: %v", index+1, method, err)}
		}
		return p.Elem(), nil
	}
	fixed := params
	if ft.IsVariadic() {
		fixed--
	}
	a := 0
	for i := next; i < fixed; i++ {
		if a < len(args) {
			v, err := decode(args[a], ft.In(i), a)
			if err != nil {
				return nil, err
			}
			in = append(in, v)
		} else {
			in = append(in, reflect.Zero(ft.In(i)))
		}
		a++
	}
	if ft.IsVariadic() {
		elem := ft.In(params - 1).Elem()
		for ; a < len(args); a++ {
			v, err := decode(args[a], elem, a)
			if err != nil {
				return nil, err
			}
			in = append(in, v)
		}
	}
	var out []reflect.Value
	if err := safely(func() error { out = fn.Call(in); return nil }); err != nil {
		return nil, err
	}
	var result any = opngw.Undefined{}
	for i, o := range out {
		if ft.Out(i) == errorType {
			if !o.IsNil() {
				return nil, o.Interface().(error)
			}
			continue
		}
		result = o.Interface()
	}
	return opngw.EncodeValue(result)
}
