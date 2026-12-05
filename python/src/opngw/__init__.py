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
    env.email("mail").send_raw("noreply@example.com", "a@example.com", mime_bytes)
    env.vectorize("docs").query(embedding, top_k=3, filter={"genre": "doc"})
    env.browser("browser").content({"url": "https://example.com"})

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
    EmailSendError,
    FullError,
    InstanceExistsError,
    InstanceFinishedError,
    InstanceNotFoundError,
    InvalidRequestError,
    KeyNotFoundError,
    MessageNotFoundError,
    MethodNotAllowedError,
    NotFoundError,
    NotModifiedError,
    ObjectError,
    ObjectNotFoundError,
    OpngwError,
    PreconditionFailedError,
    RangeNotSatisfiableError,
    RateLimitedError,
    RejectedError,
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
from ._rpcvalue import UNDEFINED, Undefined, decode_value, encode_value
from ._websocket import forward_websocket
from .browser import (
    Browser,
    BrowserHistoryEntry,
    BrowserLimits,
    BrowserSession,
    LiveView,
    QuickActionResponse,
    ScrapedAttribute,
    ScrapedElement,
    ScrapeResult,
)
from .bucket import (
    Bucket,
    HTTPMetadata,
    Listing,
    Object,
    ObjectBody,
    ObjectRange,
    ObjectVersion,
    Range,
    VersionListing,
)
from .database_change import DatabaseChange, parse_database_change
from .durable_object import DurableObjectId, DurableObjectNamespace, DurableObjectStub
from .email import EmailAttachment, EmailAuth, EmailMessage
from .email_binding import (
    Attachment,
    EmailAddress,
    EmailBinding,
    EmailEvent,
    EmailMessageBuilder,
    EmailSendResult,
    EmailStatus,
    OutgoingAttachment,
    OutgoingEmail,
    RawEmail,
)
from .identity import (
    IDENTITY_HEADER,
    IDENTITY_LEEWAY,
    Identity,
    IdentityError,
    IdentityKeys,
    RemoteIdentityKeys,
    verify_identity,
)
from .images import ImageInfo, ImageResult, ImagesBinding, ImagesError, ImageTransformer
from .invocations import (
    EMAIL_PATH,
    OBJECTS_PATH,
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
from .postgres import (
    CLAIMS_SETTING,
    ConnInfo,
    Postgres,
    Role,
    claims_statement,
    identity_claims,
    parse_connection_string,
)
from .queue import Message, MessageBatch, Queue, QueueMessage, Retry
from .service import Service, ServiceResponse
from .sqlite import (
    FIRST_PRIMARY,
    FIRST_UNCONSTRAINED,
    ExecResult,
    Meta,
    Result,
    Row,
    Session,
    SQLite,
    SQLiteValue,
    Statement,
    to_int,
)
from .vectorize import (
    Vector,
    VectorIndexInfo,
    VectorizeIndex,
    VectorMatch,
    VectorMatches,
    VectorMutation,
)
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

from . import objects  # needs __version__

__all__ = [
    "CLAIMS_SETTING",
    "EMAIL_PATH",
    "FIRST_PRIMARY",
    "FIRST_UNCONSTRAINED",
    "IDENTITY_HEADER",
    "IDENTITY_LEEWAY",
    "KINDS",
    "KV",
    "OBJECTS_PATH",
    "QUEUE_PATH",
    "SCHEDULED_PATH",
    "TOKEN_VARIABLE",
    "UNDEFINED",
    "WORKFLOW_PATH",
    "AsyncStep",
    "Attachment",
    "BindingConfig",
    "BindingNotFoundError",
    "Body",
    "Browser",
    "BrowserHistoryEntry",
    "BrowserLimits",
    "BrowserSession",
    "Bucket",
    "BusyError",
    "ConfigurationError",
    "ConnInfo",
    "DatabaseChange",
    "DurableObjectId",
    "DurableObjectNamespace",
    "DurableObjectStub",
    "EmailAddress",
    "EmailAttachment",
    "EmailAuth",
    "EmailBinding",
    "EmailEvent",
    "EmailMessage",
    "EmailMessageBuilder",
    "EmailSendError",
    "EmailSendResult",
    "EmailStatus",
    "Env",
    "ExecResult",
    "FullError",
    "HTTPMetadata",
    "Headers",
    "Identity",
    "IdentityError",
    "IdentityKeys",
    "ImageInfo",
    "ImageResult",
    "ImageTransformer",
    "ImagesBinding",
    "ImagesError",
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
    "LiveView",
    "Message",
    "MessageBatch",
    "MessageNotFoundError",
    "Meta",
    "MethodNotAllowedError",
    "NonRetryableError",
    "NotFoundError",
    "NotModifiedError",
    "Object",
    "ObjectBody",
    "ObjectError",
    "ObjectNotFoundError",
    "ObjectRange",
    "ObjectVersion",
    "OpngwError",
    "OutgoingAttachment",
    "OutgoingEmail",
    "Postgres",
    "PreconditionFailedError",
    "Queue",
    "QueueMessage",
    "QuickActionResponse",
    "Range",
    "RangeNotSatisfiableError",
    "RateLimitedError",
    "RawEmail",
    "RejectedError",
    "RemoteIdentityKeys",
    "Result",
    "Retry",
    "Role",
    "Row",
    "SQLite",
    "SQLiteError",
    "SQLiteValue",
    "ScheduledController",
    "ScrapeResult",
    "ScrapedAttribute",
    "ScrapedElement",
    "Service",
    "ServiceResponse",
    "Session",
    "Statement",
    "Step",
    "StepConfig",
    "StepEvent",
    "TimeoutError",
    "TooLargeError",
    "UnavailableError",
    "Undefined",
    "UnknownCallError",
    "UnsupportedError",
    "Vector",
    "VectorIndexInfo",
    "VectorMatch",
    "VectorMatches",
    "VectorMutation",
    "VectorizeIndex",
    "VersionListing",
    "WorkflowBinding",
    "WorkflowEntrypoint",
    "WorkflowEvent",
    "WorkflowInstance",
    "WorkflowNotFoundError",
    "WorkflowStepError",
    "WrongKindError",
    "__version__",
    "aio",
    "claims_statement",
    "decode_value",
    "encode_value",
    "forward_websocket",
    "from_env",
    "identity_claims",
    "is_invocation",
    "objects",
    "parse_bindings",
    "parse_connection_string",
    "parse_database_change",
    "password_variable",
    "run_workflow",
    "run_workflow_async",
    "to_int",
    "valid_instance_id",
    "verify_identity",
    "workflows",
]
