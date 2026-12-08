"""mTLS between the components of an application (opngw ADR-0162 §3, addendum 2026-12-08).

A component with ``components.<c>.mtls`` gets ``OPNGW_MTLS=optional|required``; its server
presents the identity of ``OPNGW_IDENTITY_DIR`` and checks client certificates against
``ca.pem``. Its siblings see ``tls: true`` in ``OPNGW_COMPONENTS`` and call it with their own
certificate::

    # in pay: any server that takes an ssl.SSLContext (uvicorn's ssl, asyncio, http.server)
    context = opngw.mtls_server_context()
    caller = opngw.peer_caller(ssl_object)  # None without a client certificate

    # in api
    httpx.get(f"{opngw.component('pay').url}/charge", verify=opngw.mtls_client_context("pay"))

The contexts re-read the files for every new connection when they change, so a renewed
certificate never drops an established connection. A server accepts a client certificate only
with clientAuth in its extended key usage, a client a server certificate only with serverAuth;
where OpenSSL lets such a certificate through, the handshake is refused right after it, before
any data. gRPC (grpcio) takes PEM bytes instead of a
context: ``grpc.ssl_channel_credentials(ca.pem, tls.key, tls.crt)`` with the channel option
``grpc.ssl_target_name_override`` set to the component's name.
"""

from __future__ import annotations

import os
import ssl
import threading
from typing import Any, Literal

from . import _caller_identity as ci
from ._errors import ConfigurationError, RejectedError

__all__ = ["MtlsMode", "mtls_client_context", "mtls_mode", "mtls_server_context", "peer_caller"]

MtlsMode = Literal["optional", "required"]
"""``OPNGW_MTLS``: ``optional`` asks for a client certificate, ``required`` refuses a handshake
without one."""

_MTLS = "OPNGW_MTLS"
_TENANT_CA = "opngw tenant mtls"
_GATEWAY_PREFIXES = ("spiffe://opngw/gateway/", "spiffe://opngw/edge/")
_SERVER_AUTH = bytes.fromhex("2b06010505070301")  # 1.3.6.1.5.5.7.3.1
_CLIENT_AUTH = bytes.fromhex("2b06010505070302")  # 1.3.6.1.5.5.7.3.2


def _refused(reason: str) -> RejectedError:
    return RejectedError(f"mtls: {reason}", code="unauthorized")


def mode_of(value: str | None) -> MtlsMode | None:
    v = (value or "").strip()
    if not v:
        return None
    if v == "optional":
        return "optional"
    if v == "required":
        return "required"
    raise ConfigurationError(f"{_MTLS}: must be optional or required, not {value}", code="invalid")


def _issuer_cn(cert: ci._Cert) -> str:
    _, start, end = ci._tlv(cert.issuer, 0)
    return ci._common_name(cert.issuer, start, end) or ""


def _gateway(cert: ci._Cert) -> str | None:
    if len(cert.uris) != 1:
        return None
    uri = cert.uris[0]
    for prefix in _GATEWAY_PREFIXES:
        node = uri[len(prefix) :] if uri.startswith(prefix) else ""
        if node and "/" not in node:
            return uri
    return None


def classify(identity: ci.CallerIdentity, der: bytes, client: bool) -> ci.Caller:
    """Who a peer certificate names, once OpenSSL checked its chain to ``ca.pem``: a component
    when the workload CA issued it, with ``client`` also a gateway of the tenant mTLS CA. The
    extended key usage must contain clientAuth (a client) or serverAuth (a server); gateway
    certificates carry clientAuth only, those of the internal ACME server serverAuth only."""
    try:
        leaf = ci._parse_cert(der)
    except (ci._DerError, ValueError):
        raise _refused("the peer's certificate is not valid") from None
    if client and _CLIENT_AUTH not in leaf.ext_key_usage:
        raise _refused("the client's certificate does not allow clientAuth")
    if not client and _SERVER_AUTH not in leaf.ext_key_usage:
        raise _refused("the server's certificate does not allow serverAuth")
    now = identity._now()
    if not leaf.not_before <= now <= leaf.not_after:
        raise _refused("the certificate is not valid now")
    issuer = _issuer_cn(leaf)
    if issuer == ci._WORKLOAD_CA:
        caller = ci._cert_component(leaf)
        if caller is None:
            raise _refused("the certificate names no component")
        return caller
    if client and issuer.lower().startswith(_TENANT_CA):
        gateway = _gateway(leaf)
        if gateway is None:
            raise _refused("the tenant certificate names no gateway")
        return ci.Caller(id=gateway, application="", environment="", component="")
    raise _refused("the issuer is neither the workload CA nor the tenant mTLS CA")


def _check_handshake(conn: ssl.SSLSocket | ssl.SSLObject) -> None:
    ctx = conn.context
    if not isinstance(ctx, _MtlsContext):
        return
    der = conn.getpeercert(binary_form=True)
    if der is None:
        if conn.server_side:
            return  # optional; required failed in OpenSSL
        raise ssl.SSLError("mtls: the server presented no certificate")
    try:
        classify(ctx._opngw_identity, der, client=conn.server_side)
    except RejectedError as e:
        raise ssl.SSLError(str(e)) from None


class _MtlsSocket(ssl.SSLSocket):
    def do_handshake(self, block: bool = False) -> None:
        super().do_handshake(block)
        try:
            _check_handshake(self)
        except ssl.SSLError:
            self.close()
            raise


class _MtlsObject(ssl.SSLObject):
    def do_handshake(self) -> None:
        super().do_handshake()
        _check_handshake(self)


class _MtlsContext(ssl.SSLContext):
    """An SSLContext that re-reads the identity for new connections and refuses peers that are
    neither a component nor (on a server) a gateway right after the handshake."""

    sslsocket_class = _MtlsSocket
    sslobject_class = _MtlsObject

    _opngw_identity: ci.CallerIdentity
    _opngw_component: str | None
    _opngw_loaded: object
    _opngw_lock: threading.Lock

    def _opngw_init(self, identity: ci.CallerIdentity, component: str | None) -> None:
        self._opngw_identity = identity
        self._opngw_component = component
        self._opngw_loaded = None
        self._opngw_lock = threading.Lock()
        self._opngw_refresh(first=True)

    def _opngw_refresh(self, first: bool = False) -> None:
        identity = self._opngw_identity
        with self._opngw_lock:
            try:
                with identity._lock:
                    loaded = identity._load()
                if loaded is self._opngw_loaded:
                    return
                if loaded.key is None:
                    raise loaded.key_error or ci._unavailable("no key")
                directory = identity._dir
                try:
                    self.load_cert_chain(
                        os.path.join(directory, "tls.crt"), os.path.join(directory, "tls.key")
                    )
                except (ssl.SSLError, OSError) as e:
                    raise ci._unavailable(f"tls.crt and tls.key in {directory}: {e}") from None
                cadata = "".join(ssl.DER_cert_to_PEM_cert(root.der) for root in loaded.roots)
                self.load_verify_locations(cadata=cadata)
                self._opngw_loaded = loaded
            except ConfigurationError:
                if first:
                    raise
                # keep the files already loaded until the new ones are whole

    def wrap_socket(self, *args: Any, **kwargs: Any) -> ssl.SSLSocket:
        self._opngw_refresh()
        if self._opngw_component is not None:
            kwargs["server_hostname"] = self._opngw_component
        return super().wrap_socket(*args, **kwargs)

    def wrap_bio(self, *args: Any, **kwargs: Any) -> ssl.SSLObject:
        self._opngw_refresh()
        if self._opngw_component is not None:
            kwargs["server_hostname"] = self._opngw_component
        return super().wrap_bio(*args, **kwargs)


def server_context(identity: ci.CallerIdentity, mode: MtlsMode) -> ssl.SSLContext:
    if mode not in ("optional", "required"):
        raise ConfigurationError("mtls: mode must be optional or required", code="invalid")
    ctx = _MtlsContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.verify_mode = ssl.CERT_REQUIRED if mode == "required" else ssl.CERT_OPTIONAL
    ctx._opngw_init(identity, None)
    return ctx


def client_context(identity: ci.CallerIdentity, component: str) -> ssl.SSLContext:
    if not component:
        raise ConfigurationError("mtls: the component name is empty", code="invalid")
    ctx = _MtlsContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.check_hostname = True
    ctx.verify_mode = ssl.CERT_REQUIRED
    ctx.set_alpn_protocols(["h2", "http/1.1"])
    ctx._opngw_init(identity, component)
    return ctx


def peer(identity: ci.CallerIdentity, conn: ssl.SSLSocket | ssl.SSLObject) -> ci.Caller | None:
    der = conn.getpeercert(binary_form=True)
    if der is None:
        return None
    caller = classify(identity, der, client=True)
    if caller.is_gateway:
        return caller
    patterns = ci.parse_callers(identity._environ.get(ci._CALLERS))
    if patterns is None:
        raise _refused(f"{ci._CALLERS} is not set")
    if not ci._allowed(patterns, caller.id):
        raise _refused(f"{caller.id} is not among the callers")
    return caller


def mtls_mode() -> MtlsMode | None:
    """``OPNGW_MTLS``: ``optional``, ``required``, or ``None`` when unset (plain HTTP); any other
    value raises :class:`ConfigurationError` (code ``invalid``)."""
    return ci._identity().mtls_mode()


def mtls_server_context() -> ssl.SSLContext:
    """:meth:`CallerIdentity.server_context` for the identity in ``OPNGW_IDENTITY_DIR`` and the
    mode in ``OPNGW_MTLS``; an unset ``OPNGW_MTLS`` raises :class:`ConfigurationError`."""
    mode = mtls_mode()
    if mode is None:
        raise ConfigurationError(
            f"{_MTLS} is not set: this component serves plain HTTP", code="invalid"
        )
    return ci._identity().server_context(mode)


def mtls_client_context(component: str) -> ssl.SSLContext:
    """:meth:`CallerIdentity.client_context` for the identity in ``OPNGW_IDENTITY_DIR``."""
    return ci._identity().client_context(component)


def peer_caller(conn: ssl.SSLSocket | ssl.SSLObject) -> ci.Caller | None:
    """:meth:`CallerIdentity.peer_caller` for the identity in ``OPNGW_IDENTITY_DIR``."""
    return ci._identity().peer_caller(conn)
