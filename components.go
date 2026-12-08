package opngw

import (
	"encoding/json"
	"fmt"
	"os"
	"sort"
	"strings"
)

const componentsVariable = "OPNGW_COMPONENTS"

// Component is one component of the environment's private network (opngw ADR-0162 §1), as the
// runner names it in OPNGW_COMPONENTS. The names resolve only inside that network, never from a
// browser.
type Component struct {
	// Host is the host name inside the private network, e.g. api.
	Host string
	// Port is the port the component listens on.
	Port int
	// Protocol is http, http2, grpc or tcp.
	Protocol string
	// URL is the base URL (http://api:8080, https://api:8080 with TLS); empty for tcp.
	URL string
	// TLS is set when the component serves mTLS (components.<c>.mtls, opngw ADR-0162 §3): call
	// it with [MTLSHTTPClient] or [MTLSClientConfig].
	TLS bool
}

// Address is host:port, e.g. the target of a gRPC connection.
func (c Component) Address() string { return fmt.Sprintf("%s:%d", c.Host, c.Port) }

type componentsDoc struct {
	Version    *json.Number               `json:"version"`
	Components map[string]json.RawMessage `json:"components"`
}

type componentEntry struct {
	Host     *string `json:"host"`
	Port     *int    `json:"port"`
	Protocol *string `json:"protocol"`
	URL      *string `json:"url"`
	TLS      *bool   `json:"tls"`
}

func componentsError(format string, args ...any) *Error {
	return newError("", "invalid", componentsVariable+": "+fmt.Sprintf(format, args...), ErrConfiguration)
}

// ParseComponents parses the value of OPNGW_COMPONENTS: {"version": 1, "components":
// {"<name>": {"host", "port", "protocol", "url", "tls"}}}. Empty text means no components; unknown
// fields are ignored. Malformed JSON and a version newer than 1 are an [Error] of the category
// [ErrConfiguration].
func ParseComponents(text string) (map[string]Component, error) {
	out := map[string]Component{}
	if strings.TrimSpace(text) == "" {
		return out, nil
	}
	var doc componentsDoc
	dec := json.NewDecoder(strings.NewReader(text))
	dec.UseNumber()
	if err := dec.Decode(&doc); err != nil || dec.More() {
		return nil, componentsError("not a valid JSON object")
	}
	if doc.Version != nil {
		v, err := doc.Version.Int64()
		if err != nil {
			return nil, componentsError("version must be an integer")
		}
		if v > 1 {
			return nil, componentsError("version %d is newer than this SDK understands (1)", v)
		}
	}
	for name, raw := range doc.Components {
		var e componentEntry
		if err := json.Unmarshal(raw, &e); err != nil {
			return nil, componentsError("component %s is not valid", name)
		}
		switch {
		case e.Host == nil || *e.Host == "":
			return nil, componentsError("component %s has no host", name)
		case e.Port == nil || *e.Port < 1 || *e.Port > 65535:
			return nil, componentsError("component %s has no valid port", name)
		case e.Protocol == nil || *e.Protocol == "":
			return nil, componentsError("component %s has no protocol", name)
		}
		c := Component{Host: *e.Host, Port: *e.Port, Protocol: *e.Protocol}
		if e.URL != nil {
			c.URL = *e.URL
		}
		if e.TLS != nil {
			c.TLS = *e.TLS
		}
		out[name] = c
	}
	return out, nil
}

// Components returns the components the runner names in OPNGW_COMPONENTS; none where it is unset.
func Components() (map[string]Component, error) {
	return ParseComponents(os.Getenv(componentsVariable))
}

// LookupComponent returns the component of that name from OPNGW_COMPONENTS; an unknown name is an
// [Error] of the category [ErrConfiguration] with the code component_not_found.
func LookupComponent(name string) (Component, error) {
	all, err := Components()
	if err != nil {
		return Component{}, err
	}
	c, ok := all[name]
	if !ok {
		names := make([]string, 0, len(all))
		for n := range all {
			names = append(names, n)
		}
		sort.Strings(names)
		msg := componentsVariable + ": no component " + name
		if len(names) > 0 {
			msg += " (components: " + strings.Join(names, ", ") + ")"
		} else {
			msg += " (" + componentsVariable + " is not set)"
		}
		return Component{}, newError("", "component_not_found", msg, ErrConfiguration)
	}
	return c, nil
}
