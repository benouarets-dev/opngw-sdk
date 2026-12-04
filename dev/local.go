package dev

import (
	"fmt"

	opngw "github.com/benouarets-dev/opngw-sdk"
)

func init() { opngw.RegisterLocalTargets(serveLocal) }

// serveLocal serves one binding configured with File or Memory (OPNGW_BINDINGS or
// opngw.Options.Bindings) on a runtime of its own, for the life of the process.
func serveLocal(name string, c opngw.BindingConfig) (string, error) {
	b := Binding{Kind: c.Kind}
	switch {
	case c.Kind == opngw.KindSQLite && c.File != "":
		b.File = c.File
	case (c.Kind == opngw.KindBucket || c.Kind == opngw.KindKV || c.Kind == opngw.KindQueue) && c.Memory:
	default:
		return "", fmt.Errorf("dev: a %s binding has no local target (file is for sqlite, memory for bucket, kv and queue)", c.Kind)
	}
	r, err := Start(Options{Bindings: map[string]Binding{name: b}})
	if err != nil {
		return "", err
	}
	return r.URL(), nil
}
