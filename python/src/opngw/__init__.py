"""opngw SDK for Python: bindings to the data services of an application's environment.

The runner injects ``OPNGW_BINDINGS_URL`` and ``OPNGW_BINDINGS`` into every component; this
package speaks the bindings RPC (version 1) of opngw's ADR-0083 to the host's bindings proxy::

    import opngw

    env = opngw.from_env()
    carts = env.sqlite("cache").prepare("select * from carts where id = ?").bind(7).all()
    env.bucket("files").put("receipts/7.pdf", pdf)
    env.kv("config").put("flags", '{"beta": true}', expiration_ttl=3600)
    env.queue("jobs").send({"order": 7})
    env.workflow("checkout").create(id="order-7", params={"order": 7})

Every method has an ``async`` twin in :mod:`opngw.aio` (``opngw.aio.from_env()`` or
``env.aio``). :class:`Invocations` answers cron fires, queue batches, received mail and
workflow calls in
ASGI and WSGI applications; :mod:`opngw.workflows` runs durable workflows.
"""

from __future__ import annotations

from . import aio, workflows
from ._env import KINDS, BindingConfig, Env, Kind, from_env, parse_bindings, password_variable
from ._errors import (
    BindingNotFoundError,
    BusyError,
    ConfigurationError,
    FullError,
    InstanceExistsError,
    InstanceFinishedError,
    InstanceNotFoundError,
    InvalidRequestError,
    KeyNotFoundError,
    MethodNotAllowedError,
    NotFoundError,
    NotModifiedError,
    ObjectNotFoundError,
    OpngwError,
    PreconditionFailedError,
    RangeNotSatisfiableError,
    SQLiteError,
    TimeoutError,  # noqa: A004
    TooLargeError,
    UnavailableError,
    UnknownCallError,
    UnsupportedError,
    WorkflowNotFoundError,
    WrongKindError,
)
from ._http import Body, Headers
from .bucket import Bucket, HTTPMetadata, Listing, Object, ObjectBody, ObjectRange, Range
from .email import EmailAttachment, EmailAuth, EmailMessage
from .invocations import (
    EMAIL_PATH,
    QUEUE_PATH,
    SCHEDULED_PATH,
    TOKEN_VARIABLE,
    WORKFLOW_PATH,
    InvocationResponse,
    Invocations,
    ScheduledController,
    is_invocation,
)
from .kv import KV, KVKey, KVList, KVValue
from .postgres import ConnInfo, Postgres, Role, parse_connection_string
from .queue import Message, MessageBatch, Queue, QueueMessage, Retry
from .service import Service, ServiceResponse
from .sqlite import ExecResult, Meta, Result, Row, SQLite, SQLiteValue, Statement, to_int
from .workflow_binding import (
    InstanceError,
    InstanceStatus,
    WorkflowBinding,
    WorkflowInstance,
    valid_instance_id,
)
from .workflows import (
    AsyncStep,
    NonRetryableError,
    Step,
    StepConfig,
    StepEvent,
    WorkflowEntrypoint,
    WorkflowEvent,
    WorkflowStepError,
    run_workflow,
    run_workflow_async,
)

__version__ = "0.1.0"

__all__ = [
    "EMAIL_PATH",
    "KINDS",
    "KV",
    "QUEUE_PATH",
    "SCHEDULED_PATH",
    "TOKEN_VARIABLE",
    "WORKFLOW_PATH",
    "AsyncStep",
    "BindingConfig",
    "BindingNotFoundError",
    "Body",
    "Bucket",
    "BusyError",
    "ConfigurationError",
    "ConnInfo",
    "EmailAttachment",
    "EmailAuth",
    "EmailMessage",
    "Env",
    "ExecResult",
    "FullError",
    "HTTPMetadata",
    "Headers",
    "InstanceError",
    "InstanceExistsError",
    "InstanceFinishedError",
    "InstanceNotFoundError",
    "InstanceStatus",
    "InvalidRequestError",
    "InvocationResponse",
    "Invocations",
    "KVKey",
    "KVList",
    "KVValue",
    "KeyNotFoundError",
    "Kind",
    "Listing",
    "Message",
    "MessageBatch",
    "Meta",
    "MethodNotAllowedError",
    "NonRetryableError",
    "NotFoundError",
    "NotModifiedError",
    "Object",
    "ObjectBody",
    "ObjectNotFoundError",
    "ObjectRange",
    "OpngwError",
    "Postgres",
    "PreconditionFailedError",
    "Queue",
    "QueueMessage",
    "Range",
    "RangeNotSatisfiableError",
    "Result",
    "Retry",
    "Role",
    "Row",
    "SQLite",
    "SQLiteError",
    "SQLiteValue",
    "ScheduledController",
    "Service",
    "ServiceResponse",
    "Statement",
    "Step",
    "StepConfig",
    "StepEvent",
    "TimeoutError",
    "TooLargeError",
    "UnavailableError",
    "UnknownCallError",
    "UnsupportedError",
    "WorkflowBinding",
    "WorkflowEntrypoint",
    "WorkflowEvent",
    "WorkflowInstance",
    "WorkflowNotFoundError",
    "WorkflowStepError",
    "WrongKindError",
    "__version__",
    "aio",
    "from_env",
    "is_invocation",
    "parse_bindings",
    "parse_connection_string",
    "password_variable",
    "run_workflow",
    "run_workflow_async",
    "to_int",
    "valid_instance_id",
    "workflows",
]
