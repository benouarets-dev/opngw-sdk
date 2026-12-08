//! mTLS between the components of an application (opngw ADR-0162 §3, addendum 2026-12-08).
//!
//! A component with `components.<c>.mtls` gets `OPNGW_MTLS=optional|required`: its server presents
//! the identity of `OPNGW_IDENTITY_DIR` (`tls.crt`, `tls.key`) and checks client certificates
//! against `ca.pem`. Its siblings see `"tls": true` and an `https://` URL in `OPNGW_COMPONENTS` and
//! call it with their own certificate. The files are re-read for every new handshake when they
//! change, so a renewed certificate never drops an established connection. The server accepts a
//! client certificate only with clientAuth in its extended key usage, the client a server
//! certificate only with serverAuth; both are checked by this module's verifier in the handshake.
//!
//! ```no_run
//! # fn demo(certs: &[rustls::pki_types::CertificateDer<'_>]) -> opngw::Result<()> {
//! // Server ("pay"): a rustls ServerConfig for tokio-rustls, axum-server, hyper or tonic.
//! let config = opngw::mtls::mtls_server_config()?;
//! // After the handshake: None without a client certificate, a gateway or a component.
//! if let Some(peer) = opngw::mtls::peer_caller(certs)? {
//!     if peer.is_gateway() { /* a public route or a readiness check */ }
//! }
//!
//! // Client ("api"): a rustls ClientConfig that accepts only the component "pay".
//! let config = opngw::mtls::mtls_client_config("pay")?;
//! # Ok(()) }
//! ```
//!
//! gRPC: tonic's `ServerTlsConfig`/`ClientTlsConfig` build their own rustls configurations, so
//! serve a tonic `Server` on a listener wrapped by `tokio_rustls::TlsAcceptor::from(Arc::new(config))`
//! (`serve_with_incoming`) and connect a channel through a connector that wraps
//! `tokio_rustls::TlsConnector::from(Arc::new(config))` (`Endpoint::connect_with_connector`), with
//! the ALPN `h2` this module's client configuration offers.

use std::fmt;
use std::sync::{Arc, Mutex, PoisonError};

use rustls::client::ResolvesClientCert;
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::{CryptoProvider, verify_tls12_signature, verify_tls13_signature};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer, ServerName, UnixTime};
use rustls::server::danger::{ClientCertVerified, ClientCertVerifier};
use rustls::server::{ClientHello, ResolvesServerCert};
use rustls::sign::CertifiedKey;
use rustls::{
    ClientConfig, DigitallySignedStruct, DistinguishedName, ServerConfig, SignatureScheme,
};

use crate::caller_identity::{Caller, CallerIdentity, Loaded, default_identity, unavailable};
use crate::error::{Error, Result};

const MTLS_VARIABLE: &str = "OPNGW_MTLS";

/// The value of `OPNGW_MTLS`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum MtlsMode {
    /// Ask for a client certificate and accept a handshake without one.
    Optional,
    /// Refuse a handshake without a client certificate.
    Required,
}

fn invalid(message: impl Into<String>) -> Error {
    Error::configuration(None, "invalid", message)
}

/// `OPNGW_MTLS`: `None` when unset (plain HTTP), else optional or required; any other value is
/// [`ErrorKind::Configuration`](crate::ErrorKind::Configuration) with the code `invalid`.
pub fn mtls_mode() -> Result<Option<MtlsMode>> {
    default_identity().mtls_mode()
}

/// [`CallerIdentity::server_config`] for the identity in `OPNGW_IDENTITY_DIR` and the mode in
/// `OPNGW_MTLS`; an unset `OPNGW_MTLS` is
/// [`ErrorKind::Configuration`](crate::ErrorKind::Configuration).
pub fn mtls_server_config() -> Result<ServerConfig> {
    let mode = mtls_mode()?.ok_or_else(|| {
        invalid(format!(
            "{MTLS_VARIABLE} is not set: this component serves plain HTTP"
        ))
    })?;
    server(Source::Static(default_identity()), mode)
}

/// [`CallerIdentity::client_config`] for the identity in `OPNGW_IDENTITY_DIR`.
pub fn mtls_client_config(component: &str) -> Result<ClientConfig> {
    client(Source::Static(default_identity()), component)
}

/// [`CallerIdentity::peer_caller`] for the identity in `OPNGW_IDENTITY_DIR`.
pub fn peer_caller(certs: &[CertificateDer<'_>]) -> Result<Option<Caller>> {
    default_identity().peer_caller(certs)
}

impl CallerIdentity {
    /// `OPNGW_MTLS` as this identity's environment sees it; see [`mtls_mode`].
    pub fn mtls_mode(&self) -> Result<Option<MtlsMode>> {
        let value = (self.env)(MTLS_VARIABLE).unwrap_or_default();
        match value.trim() {
            "" => Ok(None),
            "optional" => Ok(Some(MtlsMode::Optional)),
            "required" => Ok(Some(MtlsMode::Required)),
            other => Err(invalid(format!(
                "{MTLS_VARIABLE}: must be optional or required, not {other}"
            ))),
        }
    }

    /// A rustls server configuration (TLS 1.3 and 1.2) that presents `tls.crt` and `tls.key`,
    /// asks for ([`MtlsMode::Optional`]) or requires ([`MtlsMode::Required`]) a client
    /// certificate, and accepts one only when its chain leads to `ca.pem` through the workload CA
    /// (a component, with its SPIFFE ID) or through the tenant mTLS CA (a gateway, with
    /// `spiffe://opngw/gateway|edge/<node>`). Every new handshake uses the files as they are
    /// then. Set `alpn_protocols` for HTTP/2; learn the caller with
    /// [`peer_caller`](Self::peer_caller).
    pub fn server_config(self: &Arc<Self>, mode: MtlsMode) -> Result<ServerConfig> {
        server(Source::Shared(self.clone()), mode)
    }

    /// A rustls client configuration for the sibling component of that name: it presents
    /// `tls.crt` and `tls.key` (re-read for new connections when they change), trusts only
    /// `ca.pem` and accepts the server only with a chain through the workload CA and the
    /// component's name among its DNS names. ALPN offers `h2` and `http/1.1`. Connect to the
    /// component's URL from [`component`](crate::component) (`https://` when its `tls` is set),
    /// e.g. with hyper-rustls' `HttpsConnectorBuilder::with_tls_config` or tokio-rustls.
    pub fn client_config(self: &Arc<Self>, component: &str) -> Result<ClientConfig> {
        client(Source::Shared(self.clone()), component)
    }

    /// Who is on the other end of a connection the [server configuration](Self::server_config)
    /// accepted (rustls' `peer_certificates()`): `None` without a client certificate; a gateway
    /// ([`Caller::is_gateway`]); or a component admitted by `OPNGW_CALLERS` as in
    /// [`verify`](Self::verify). A component not among the callers, and a certificate the server
    /// would not accept, are [`ErrorKind::Rejected`](crate::ErrorKind::Rejected) with the code
    /// `unauthorized`.
    pub fn peer_caller(&self, certs: &[CertificateDer<'_>]) -> Result<Option<Caller>> {
        if certs.is_empty() {
            return Ok(None);
        }
        let chain: Vec<&[u8]> = certs.iter().map(|c| c.as_ref()).collect();
        let caller = self.check_peer(&chain, true, None)?;
        self.admit_peer(caller).map(Some)
    }
}

/// The identity behind a configuration: the process-wide one or the caller's own.
enum Source {
    Static(&'static CallerIdentity),
    Shared(Arc<CallerIdentity>),
}

impl std::ops::Deref for Source {
    type Target = CallerIdentity;
    fn deref(&self) -> &CallerIdentity {
        match self {
            Source::Static(id) => id,
            Source::Shared(id) => id,
        }
    }
}

/// tls.crt and tls.key as rustls wants them, rebuilt when the files change.
struct Keys {
    id: Source,
    provider: Arc<CryptoProvider>,
    cache: Mutex<Option<(Arc<Loaded>, Arc<CertifiedKey>)>>,
}

impl Keys {
    fn current(&self) -> Result<Arc<CertifiedKey>> {
        let loaded = self.id.load()?;
        let mut cache = self.cache.lock().unwrap_or_else(PoisonError::into_inner);
        if let Some((at, key)) = cache.as_ref() {
            if Arc::ptr_eq(at, &loaded) {
                return Ok(key.clone());
            }
        }
        let der = loaded.key_der.as_ref().ok_or_else(|| {
            unavailable("tls.key is missing, not a P-256 PKCS#8 key or not the key of tls.crt")
        })?;
        let signer = self
            .provider
            .key_provider
            .load_private_key(PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(der.clone())))
            .map_err(|e| unavailable(format!("tls.key: {e}")))?;
        let chain = loaded
            .chain
            .iter()
            .map(|d| CertificateDer::from(d.clone()))
            .collect();
        let key = Arc::new(CertifiedKey::new(chain, signer));
        *cache = Some((loaded, key.clone()));
        Ok(key)
    }
}

impl fmt::Debug for Keys {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("opngw::mtls::Keys").finish_non_exhaustive()
    }
}

impl ResolvesServerCert for Keys {
    fn resolve(&self, _: ClientHello<'_>) -> Option<Arc<CertifiedKey>> {
        self.current().ok()
    }
}

impl ResolvesClientCert for Keys {
    fn resolve(&self, _: &[&[u8]], _: &[SignatureScheme]) -> Option<Arc<CertifiedKey>> {
        self.current().ok()
    }

    fn has_certs(&self) -> bool {
        true
    }
}

/// Checks the peer's chain against `ca.pem`, as a server (client certificates) or as a client of
/// one component.
struct Verifier {
    keys: Arc<Keys>,
    mandatory: bool,
    component: Option<String>,
}

impl fmt::Debug for Verifier {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("opngw::mtls::Verifier")
            .field("component", &self.component)
            .finish_non_exhaustive()
    }
}

impl Verifier {
    fn check(
        &self,
        end_entity: &CertificateDer<'_>,
        intermediates: &[CertificateDer<'_>],
    ) -> std::result::Result<(), rustls::Error> {
        let chain: Vec<&[u8]> = std::iter::once(end_entity.as_ref())
            .chain(intermediates.iter().map(|c| c.as_ref()))
            .collect();
        self.keys
            .id
            .check_peer(&chain, self.component.is_none(), self.component.as_deref())
            .map(|_| ())
            .map_err(|e| rustls::Error::General(e.to_string()))
    }

    fn tls12(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> std::result::Result<HandshakeSignatureValid, rustls::Error> {
        verify_tls12_signature(
            message,
            cert,
            dss,
            &self.keys.provider.signature_verification_algorithms,
        )
    }

    fn tls13(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> std::result::Result<HandshakeSignatureValid, rustls::Error> {
        verify_tls13_signature(
            message,
            cert,
            dss,
            &self.keys.provider.signature_verification_algorithms,
        )
    }

    fn schemes(&self) -> Vec<SignatureScheme> {
        self.keys
            .provider
            .signature_verification_algorithms
            .supported_schemes()
    }
}

impl ClientCertVerifier for Verifier {
    fn offer_client_auth(&self) -> bool {
        true
    }

    fn client_auth_mandatory(&self) -> bool {
        self.mandatory
    }

    fn root_hint_subjects(&self) -> &[DistinguishedName] {
        &[]
    }

    fn verify_client_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        intermediates: &[CertificateDer<'_>],
        _: UnixTime,
    ) -> std::result::Result<ClientCertVerified, rustls::Error> {
        self.check(end_entity, intermediates)
            .map(|()| ClientCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> std::result::Result<HandshakeSignatureValid, rustls::Error> {
        self.tls12(message, cert, dss)
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> std::result::Result<HandshakeSignatureValid, rustls::Error> {
        self.tls13(message, cert, dss)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.schemes()
    }
}

impl ServerCertVerifier for Verifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        intermediates: &[CertificateDer<'_>],
        _: &ServerName<'_>,
        _: &[u8],
        _: UnixTime,
    ) -> std::result::Result<ServerCertVerified, rustls::Error> {
        self.check(end_entity, intermediates)
            .map(|()| ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> std::result::Result<HandshakeSignatureValid, rustls::Error> {
        self.tls12(message, cert, dss)
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> std::result::Result<HandshakeSignatureValid, rustls::Error> {
        self.tls13(message, cert, dss)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.schemes()
    }
}

/// rustls with ring, as the caller tokens use it (no aws-lc). rustls 0.23.48 deprecates the ring
/// provider for its lack of post-quantum key exchange; inside an environment's network that is
/// accepted until the SDK moves to a provider that has it.
#[allow(deprecated)]
fn ring_provider() -> CryptoProvider {
    rustls::crypto::ring::default_provider()
}

fn keys(id: Source) -> Result<Arc<Keys>> {
    let keys = Arc::new(Keys {
        id,
        provider: Arc::new(ring_provider()),
        cache: Mutex::new(None),
    });
    keys.current()?;
    Ok(keys)
}

const VERSIONS: &[&rustls::SupportedProtocolVersion] =
    &[&rustls::version::TLS13, &rustls::version::TLS12];

fn server(id: Source, mode: MtlsMode) -> Result<ServerConfig> {
    let keys = keys(id)?;
    let verifier = Verifier {
        keys: keys.clone(),
        mandatory: mode == MtlsMode::Required,
        component: None,
    };
    Ok(ServerConfig::builder_with_provider(keys.provider.clone())
        .with_protocol_versions(VERSIONS)
        .map_err(|e| invalid(format!("mtls: {e}")))?
        .with_client_cert_verifier(Arc::new(verifier))
        .with_cert_resolver(keys))
}

fn client(id: Source, component: &str) -> Result<ClientConfig> {
    if component.is_empty() {
        return Err(invalid("mtls: the component name is empty"));
    }
    let keys = keys(id)?;
    let verifier = Verifier {
        keys: keys.clone(),
        mandatory: true,
        component: Some(component.to_owned()),
    };
    let mut config = ClientConfig::builder_with_provider(keys.provider.clone())
        .with_protocol_versions(VERSIONS)
        .map_err(|e| invalid(format!("mtls: {e}")))?
        .dangerous()
        .with_custom_certificate_verifier(Arc::new(verifier))
        .with_client_cert_resolver(keys);
    config.alpn_protocols = vec![b"h2".to_vec(), b"http/1.1".to_vec()];
    Ok(config)
}
