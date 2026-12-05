package opngw

import (
	"fmt"
	"time"
)

// Error is the error of every binding call. Match its category with [errors.Is] and the
// sentinels below (errors.Is(err, opngw.ErrObjectNotFound)); read the code and status with
// [errors.As].
type Error struct {
	// Code is the RPC error code (binding_not_found, object_not_found, sql, …) or one of the
	// SDK's own (not_configured, not_modified, canceled, …).
	Code string
	// Message describes the error, as the proxy sent it where there was an answer.
	Message string
	// Status is the HTTP status of the answer, 0 for errors raised before or without one.
	Status int
	// Binding is the name of the binding the call was for, if any.
	Binding string
	// Size is the object's size from content-range on range_not_satisfiable, else -1.
	Size int64
	// RetryAfter is the answer's Retry-After on rate_limited and queue_full (ErrRateLimited),
	// else 0.
	RetryAfter time.Duration
	// Err is the underlying error (a network error, a context error), if any.
	Err error

	kind error
}

func (e *Error) Error() string {
	msg := e.Message
	if msg == "" {
		msg = e.Code
	}
	if e.Binding != "" {
		return fmt.Sprintf("opngw: binding %s: %s (%s)", e.Binding, msg, e.Code)
	}
	return fmt.Sprintf("opngw: %s (%s)", msg, e.Code)
}

// Unwrap returns the underlying error, so errors.Is(err, context.DeadlineExceeded) works too.
func (e *Error) Unwrap() error { return e.Err }

// Is reports whether the error belongs to the category of target, one of the Err… sentinels.
func (e *Error) Is(target error) bool {
	if target == ErrRateLimited && e.Code == "E_RATE_LIMIT_EXCEEDED" {
		return true
	}
	return e.kind != nil && e.kind == target
}

type sentinel string

func (s sentinel) Error() string { return string(s) }

// Categories of [Error], for errors.Is.
var (
	// ErrBindingNotFound: the environment has no binding of that name (404 binding_not_found,
	// or no such entry in OPNGW_BINDINGS).
	ErrBindingNotFound error = sentinel("opngw: binding not found")
	// ErrWrongKind: the binding has another kind (409 wrong_kind).
	ErrWrongKind error = sentinel("opngw: binding of another kind")
	// ErrInvalid: the request was refused as invalid (400 invalid), or the SDK refused it
	// before sending (an empty key, an unsupported parameter type, …).
	ErrInvalid error = sentinel("opngw: invalid request")
	// ErrObjectNotFound: a bucket object does not exist (404 object_not_found).
	ErrObjectNotFound error = sentinel("opngw: object not found")
	// ErrKeyNotFound: a KV key does not exist or expired (404 key_not_found, ADR-0090).
	ErrKeyNotFound error = sentinel("opngw: key not found")
	// ErrFull: a KV namespace's or queue's database reached its size limit (507 full).
	ErrFull error = sentinel("opngw: full")
	// ErrInstanceNotFound: a workflow instance does not exist (404 instance_not_found,
	// ADR-0091).
	ErrInstanceNotFound error = sentinel("opngw: instance not found")
	// ErrWorkflowNotFound: no live deployment of the environment has the bound workflow
	// (404 workflow_not_found).
	ErrWorkflowNotFound error = sentinel("opngw: workflow not found")
	// ErrInstanceExists: an instance with that id exists already (409 instance_exists).
	ErrInstanceExists error = sentinel("opngw: instance exists")
	// ErrInstanceFinished: the instance has ended; pause, resume or an event after the end
	// (409 instance_finished).
	ErrInstanceFinished error = sentinel("opngw: instance finished")
	// ErrBusy: a call of the workflow engine holds the instance; restart it later (409 busy).
	ErrBusy error = sentinel("opngw: instance busy")
	// ErrMessageNotFound: a message of an email binding does not exist (404
	// message_not_found, ADR-0108).
	ErrMessageNotFound error = sentinel("opngw: message not found")
	// ErrRejected: the binding's policy or the sending setup refused the message (ADR-0108):
	// from_not_allowed, destination_not_allowed (403), domain_not_verified,
	// recipient_suppressed (422); [Error.Code] says which.
	ErrRejected error = sentinel("opngw: rejected")
	// ErrRateLimited: too many messages for now (429 rate_limited or queue_full, ADR-0108;
	// E_RATE_LIMIT_EXCEEDED, ADR-0117), or too many browser sessions (429 rate_limited or
	// too_many_sessions, ADR-0130); [Error.RetryAfter] is the answer's Retry-After.
	ErrRateLimited error = sentinel("opngw: rate limited")
	// ErrEmail: the email service refused a message sent through an email binding (ADR-0117
	// §3), like the errors of Cloudflare's send_email binding: [Error.Code] is one of
	// Cloudflare's E_* codes (E_VALIDATION_ERROR, E_TOO_MANY_RECIPIENTS, E_SENDER_NOT_VERIFIED,
	// E_RATE_LIMIT_EXCEEDED with [Error.RetryAfter], E_HEADER_NOT_ALLOWED, …).
	ErrEmail error = sentinel("opngw: email refused")
	// ErrPreconditionFailed: an if-match condition did not hold (412 precondition_failed).
	ErrPreconditionFailed error = sentinel("opngw: precondition failed")
	// ErrNotModified: an if-none-match condition did not hold (304).
	ErrNotModified error = sentinel("opngw: not modified")
	// ErrRangeNotSatisfiable: the range lies outside the object (416 range_not_satisfiable);
	// [Error.Size] carries the object's size.
	ErrRangeNotSatisfiable error = sentinel("opngw: range not satisfiable")
	// ErrTooLarge: a body, value or result over a limit (413 too_large).
	ErrTooLarge error = sentinel("opngw: too large")
	// ErrUnavailable: the data service was not reached or refused the environment's credential
	// (502 unavailable), a Durable Object's host is not running or has too many waiting events
	// (503 overloaded), or the network to the proxy failed.
	ErrUnavailable error = sentinel("opngw: unavailable")
	// ErrTimeout: the call took too long (504 timeout, 408 timeout), or its context's deadline
	// passed.
	ErrTimeout error = sentinel("opngw: timeout")
	// ErrSQLite: an error of the SQLite query API (ADR-0064) that passed through the proxy: SQL
	// errors (400 sql), refused statements (denied), a full database (full), …
	ErrSQLite error = sentinel("opngw: SQLite error")
	// ErrNoRows: [Statement.First] found no row.
	ErrNoRows error = sentinel("opngw: no rows")
	// ErrUnsupported: a value Durable Object RPC and storage cannot carry (unsupported_value,
	// ADR-0121 §4: functions, channels, …), refused by the SDK or the proxy.
	ErrUnsupported error = sentinel("opngw: unsupported here")
	// ErrConfiguration: the environment's configuration is missing or invalid
	// (OPNGW_BINDINGS_URL not set, OPNGW_BINDINGS not valid JSON, …).
	ErrConfiguration error = sentinel("opngw: configuration")
)

// kindOf maps an RPC error code to its category.
func kindOf(code string, sqlite bool) error {
	if isEmailCode(code) {
		return ErrEmail
	}
	switch code {
	case "binding_not_found":
		return ErrBindingNotFound
	case "object_not_found":
		return ErrObjectNotFound
	case "key_not_found":
		return ErrKeyNotFound
	case "wrong_kind":
		return ErrWrongKind
	case "invalid":
		return ErrInvalid
	case "precondition_failed":
		return ErrPreconditionFailed
	case "not_modified":
		return ErrNotModified
	case "range_not_satisfiable":
		return ErrRangeNotSatisfiable
	case "too_large":
		return ErrTooLarge
	case "unavailable", "overloaded":
		return ErrUnavailable
	case "unsupported_value":
		return ErrUnsupported
	case "timeout":
		return ErrTimeout
	case "unknown_call", "method_not_allowed":
		return nil
	}
	if sqlite {
		return ErrSQLite
	}
	switch code {
	case "full":
		return ErrFull
	case "instance_not_found":
		return ErrInstanceNotFound
	case "workflow_not_found":
		return ErrWorkflowNotFound
	case "instance_exists":
		return ErrInstanceExists
	case "instance_finished":
		return ErrInstanceFinished
	case "busy":
		return ErrBusy
	case "message_not_found":
		return ErrMessageNotFound
	case "from_not_allowed", "destination_not_allowed", "domain_not_verified", "recipient_suppressed":
		return ErrRejected
	case "rate_limited", "queue_full", "too_many_sessions":
		return ErrRateLimited
	}
	return nil
}

func newError(binding, code, message string, kind error) *Error {
	return &Error{Code: code, Message: message, Binding: binding, Size: -1, kind: kind}
}

func invalid(binding, format string, args ...any) *Error {
	return newError(binding, "invalid", fmt.Sprintf(format, args...), ErrInvalid)
}

// isEmailCode reports whether code is one of the email service's E_* codes (ADR-0117 §3).
func isEmailCode(code string) bool {
	if len(code) < 3 || code[:2] != "E_" {
		return false
	}
	for _, c := range code[2:] {
		if (c < 'A' || c > 'Z') && (c < '0' || c > '9') && c != '_' {
			return false
		}
	}
	return true
}
