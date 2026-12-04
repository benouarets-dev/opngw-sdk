package opngw

import "fmt"

// DurableObjectNamespace would be a client for a Durable Object namespace (opngw ADR-0091).
// Durable Objects are classes of the environment's isolate components, run by workerd, and this
// version has no client for containers: [Env.DurableObject] never returns one.
type DurableObjectNamespace struct {
	name      string
	className string
	component string
}

// Name returns the binding's name.
func (d *DurableObjectNamespace) Name() string { return d.name }

// ClassName returns the class the namespace runs.
func (d *DurableObjectNamespace) ClassName() string { return d.className }

// Component returns the isolate component whose main module exports the class.
func (d *DurableObjectNamespace) Component() string { return d.component }

// DurableObject is for a Durable Object namespace binding (KindDurableObject, opngw ADR-0091).
// Containers see the entry in OPNGW_BINDINGS but cannot reach the objects: this version always
// fails, for a durable_object binding with an *[Error] of code unsupported_in_containers that
// matches [ErrUnsupported], otherwise with ErrBindingNotFound or ErrWrongKind. Reach the objects
// through an isolate component of the environment, over its route or a service binding.
func (e *Env) DurableObject(name string) (*DurableObjectNamespace, error) {
	_, err := e.binding(name, KindDurableObject, func(c BindingConfig) (any, error) {
		via := "an isolate component of the environment"
		if c.Component != "" {
			via = fmt.Sprintf("the isolate component %s", c.Component)
		}
		return nil, newError(name, "unsupported_in_containers",
			fmt.Sprintf("Durable Objects are reached through the environment's isolates (opngw ADR-0091), not from containers; call %s over its route or a service binding", via),
			ErrUnsupported)
	})
	return nil, err
}
