// Package opngw is the Go client for applications that run on opngw (https://opngw.com): the
// bindings to the data services of their environment, over the bindings RPC, version 1
// (opngw ADR-0083).
//
// The runner injects OPNGW_BINDINGS_URL and OPNGW_BINDINGS into every component; [FromEnv]
// reads them and hands out the bindings by name.
package opngw
