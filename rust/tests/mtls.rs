//! mTLS (opngw ADR-0162 §3): the handshake cases shared by every SDK (testdata/identity/mtls.json),
//! over loopback with real TLS, and the rotation of the server's certificate.
#![cfg(feature = "mtls")]

use std::collections::HashMap;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::thread::JoinHandle;
use std::time::{Duration, SystemTime};

use opngw::ErrorKind;
use opngw::caller_identity::CallerIdentity;
use opngw::mtls::MtlsMode;
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::{CryptoProvider, verify_tls12_signature, verify_tls13_signature};
use rustls::pki_types::pem::PemObject;
use rustls::pki_types::{CertificateDer, PrivateKeyDer, ServerName, UnixTime};
use rustls::{
    ClientConfig, ClientConnection, DigitallySignedStruct, ServerConfig, ServerConnection,
    SignatureScheme, StreamOwned,
};
use serde_json::Value;

fn root() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("../testdata/identity")
}

fn dir(name: &str) -> PathBuf {
    root().join("mtls").join(name)
}

fn vectors() -> Value {
    serde_json::from_str(&std::fs::read_to_string(root().join("mtls.json")).unwrap()).unwrap()
}

#[allow(deprecated)]
fn provider() -> Arc<CryptoProvider> {
    Arc::new(rustls::crypto::ring::default_provider())
}

fn identity(dir: PathBuf, vars: &[(&str, &str)]) -> Arc<CallerIdentity> {
    let vars: HashMap<String, String> = vars
        .iter()
        .map(|(k, v)| ((*k).to_owned(), (*v).to_owned()))
        .collect();
    Arc::new(
        CallerIdentity::builder()
            .dir(dir)
            .env(move |name| vars.get(name).cloned())
            .build(),
    )
}

fn chain(dir: &Path) -> Vec<CertificateDer<'static>> {
    CertificateDer::pem_file_iter(dir.join("tls.crt"))
        .unwrap()
        .map(Result::unwrap)
        .collect()
}

fn key(dir: &Path) -> PrivateKeyDer<'static> {
    PrivateKeyDer::from_pem_file(dir.join("tls.key")).unwrap()
}

/// A test client's verifier that accepts any server.
#[derive(Debug)]
struct AnyServer(Arc<CryptoProvider>);

impl ServerCertVerifier for AnyServer {
    fn verify_server_cert(
        &self,
        _: &CertificateDer<'_>,
        _: &[CertificateDer<'_>],
        _: &ServerName<'_>,
        _: &[u8],
        _: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        Ok(ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        m: &[u8],
        c: &CertificateDer<'_>,
        d: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        verify_tls12_signature(m, c, d, &self.0.signature_verification_algorithms)
    }

    fn verify_tls13_signature(
        &self,
        m: &[u8],
        c: &CertificateDer<'_>,
        d: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        verify_tls13_signature(m, c, d, &self.0.signature_verification_algorithms)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.0.signature_verification_algorithms.supported_schemes()
    }
}

fn plain_client(client: Option<&Path>) -> ClientConfig {
    let p = provider();
    let builder = ClientConfig::builder_with_provider(p.clone())
        .with_safe_default_protocol_versions()
        .unwrap()
        .dangerous()
        .with_custom_certificate_verifier(Arc::new(AnyServer(p)));
    match client {
        Some(d) => builder.with_client_auth_cert(chain(d), key(d)).unwrap(),
        None => builder.with_no_client_auth(),
    }
}

fn plain_server(server: &Path) -> ServerConfig {
    ServerConfig::builder_with_provider(provider())
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_no_client_auth()
        .with_single_cert(chain(server), key(server))
        .unwrap()
}

type Peer = Result<Vec<CertificateDer<'static>>, String>;

/// Accepts one connection, completes the handshake and returns the client's certificates.
fn serve_once(config: ServerConfig) -> (SocketAddr, JoinHandle<Peer>) {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let config = Arc::new(config);
    let handle = std::thread::spawn(move || {
        let (mut tcp, _) = listener.accept().map_err(|e| e.to_string())?;
        tcp.set_read_timeout(Some(Duration::from_secs(10))).unwrap();
        let mut conn = ServerConnection::new(config).map_err(|e| e.to_string())?;
        while conn.is_handshaking() {
            conn.complete_io(&mut tcp).map_err(|e| e.to_string())?;
        }
        let peer = conn
            .peer_certificates()
            .map(|c| c.iter().map(|d| d.clone().into_owned()).collect())
            .unwrap_or_default();
        let mut stream = StreamOwned::new(conn, tcp);
        let _ = stream.write_all(b"ok\n");
        let _ = stream.flush();
        stream.conn.send_close_notify();
        let _ = stream.flush();
        Ok(peer)
    });
    (addr, handle)
}

/// Connects, completes the handshake and reads what the server sends.
fn connect(addr: SocketAddr, config: ClientConfig, name: &str) -> Result<Vec<u8>, String> {
    let mut tcp = TcpStream::connect(addr).unwrap();
    tcp.set_read_timeout(Some(Duration::from_secs(10))).unwrap();
    let server_name = ServerName::try_from(name.to_owned()).unwrap();
    let mut conn =
        ClientConnection::new(Arc::new(config), server_name).map_err(|e| e.to_string())?;
    while conn.is_handshaking() {
        conn.complete_io(&mut tcp).map_err(|e| e.to_string())?;
    }
    let mut stream = StreamOwned::new(conn, tcp);
    let mut out = Vec::new();
    let _ = stream.read_to_end(&mut out);
    Ok(out)
}

#[test]
fn server_cases() {
    let v = vectors();
    let callers = v["callers"].as_str().unwrap();
    for case in v["server"].as_array().unwrap() {
        let name = case["name"].as_str().unwrap();
        let mode = case["mode"].as_str().unwrap();
        let id = identity(
            dir(case["server"].as_str().unwrap()),
            &[("OPNGW_CALLERS", callers), ("OPNGW_MTLS", mode)],
        );
        let parsed = id.mtls_mode().unwrap().unwrap();
        assert_eq!(
            parsed,
            if mode == "required" {
                MtlsMode::Required
            } else {
                MtlsMode::Optional
            },
            "{name}"
        );
        let (addr, server) = serve_once(id.server_config(parsed).unwrap());
        let client = case["client"].as_str().map(dir);
        let _ = connect(addr, plain_client(client.as_deref()), "pay");
        let result = server.join().unwrap();
        let expect = case["expect"].as_str().unwrap();
        if expect == "refused" {
            assert!(result.is_err(), "{name}: handshake accepted");
            continue;
        }
        let certs = result.unwrap_or_else(|e| panic!("{name}: handshake: {e}"));
        let peer = id.peer_caller(&certs);
        if expect == "unauthorized" {
            let err = peer.expect_err(name);
            assert_eq!(err.kind(), ErrorKind::Rejected, "{name}");
            assert_eq!(err.code(), "unauthorized", "{name}");
            continue;
        }
        let peer = peer.unwrap_or_else(|e| panic!("{name}: {e}"));
        match case["peer"]["kind"].as_str().unwrap() {
            "none" => assert!(peer.is_none(), "{name}: {peer:?}"),
            kind => {
                let peer = peer.unwrap_or_else(|| panic!("{name}: no peer"));
                assert_eq!(peer.id, case["peer"]["id"].as_str().unwrap(), "{name}");
                assert_eq!(peer.is_gateway(), kind == "gateway", "{name}");
                if kind == "component" {
                    assert_eq!(peer.application, v["application"].as_str().unwrap());
                    assert_eq!(peer.environment, v["environment"].as_str().unwrap());
                }
            }
        }
    }
}

#[test]
fn client_cases() {
    let v = vectors();
    for case in v["client"].as_array().unwrap() {
        let name = case["name"].as_str().unwrap();
        let component = case["component"].as_str().unwrap();
        let (addr, server) = serve_once(plain_server(&dir(case["server"].as_str().unwrap())));
        let id = identity(dir(case["client"].as_str().unwrap()), &[]);
        let result = connect(addr, id.client_config(component).unwrap(), component);
        let _ = server.join();
        match case["expect"].as_str().unwrap() {
            "ok" => assert_eq!(result.as_deref(), Ok(&b"ok\n"[..]), "{name}"),
            _ => assert!(result.is_err(), "{name}: handshake accepted"),
        }
    }
}

fn copy_identity(from: &Path, to: &Path, modified: SystemTime) {
    for name in ["tls.crt", "tls.key", "ca.pem"] {
        std::fs::copy(from.join(name), to.join(name)).unwrap();
        std::fs::File::options()
            .write(true)
            .open(to.join(name))
            .unwrap()
            .set_modified(modified)
            .unwrap();
    }
}

type Client = StreamOwned<ClientConnection, TcpStream>;

fn echo(stream: &mut Client, text: &str) {
    stream.write_all(format!("{text}\n").as_bytes()).unwrap();
    stream.flush().unwrap();
    let mut line = String::new();
    let mut byte = [0u8; 1];
    while !line.ends_with('\n') {
        stream.read_exact(&mut byte).unwrap();
        line.push(char::from(byte[0]));
    }
    assert_eq!(line, format!("{text}\n"));
}

#[test]
fn rotation_keeps_connections() {
    let v = vectors();
    let r = &v["rotation"];
    let tmp = std::env::temp_dir().join(format!("opngw-mtls-rotation-{}", std::process::id()));
    std::fs::create_dir_all(&tmp).unwrap();
    let server_dir = dir(r["server"].as_str().unwrap());
    let renewed_dir = dir(r["renewed"].as_str().unwrap());
    copy_identity(
        &server_dir,
        &tmp,
        SystemTime::now() - Duration::from_secs(3600),
    );
    let server = identity(
        tmp.clone(),
        &[("OPNGW_CALLERS", v["callers"].as_str().unwrap())],
    );
    let config = Arc::new(server.server_config(MtlsMode::Required).unwrap());
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    std::thread::spawn(move || {
        for tcp in listener.incoming() {
            let Ok(tcp) = tcp else { return };
            let config = config.clone();
            std::thread::spawn(move || {
                let conn = ServerConnection::new(config).unwrap();
                let stream = StreamOwned::new(conn, tcp);
                let mut reader = BufReader::new(stream);
                let mut line = String::new();
                while reader.read_line(&mut line).is_ok_and(|n| n > 0) {
                    let stream = reader.get_mut();
                    if stream.write_all(line.as_bytes()).is_err() || stream.flush().is_err() {
                        return;
                    }
                    line.clear();
                }
            });
        }
    });
    let component = r["component"].as_str().unwrap();
    let client = identity(dir(r["client"].as_str().unwrap()), &[]);
    let mut config = client.client_config(component).unwrap();
    // A resumed TLS 1.3 session sends no certificate; the test wants full handshakes.
    config.resumption = rustls::client::Resumption::disabled();
    let config = Arc::new(config);
    let dial = |want: &Path| -> Client {
        let tcp = TcpStream::connect(addr).unwrap();
        tcp.set_read_timeout(Some(Duration::from_secs(10))).unwrap();
        let mut conn = ClientConnection::new(
            config.clone(),
            ServerName::try_from(component.to_owned()).unwrap(),
        )
        .unwrap();
        let mut tcp = tcp;
        while conn.is_handshaking() {
            conn.complete_io(&mut tcp).unwrap();
        }
        assert_eq!(
            conn.peer_certificates().unwrap()[0],
            chain(want)[0],
            "the server presented another certificate"
        );
        StreamOwned::new(conn, tcp)
    };
    let mut first = dial(&server_dir);
    echo(&mut first, "before");
    copy_identity(&renewed_dir, &tmp, SystemTime::now());
    let mut second = dial(&renewed_dir);
    echo(&mut second, "renewed");
    echo(&mut first, "still open");
    let _ = std::fs::remove_dir_all(&tmp);
}

#[test]
fn mode_and_helpers() {
    for (value, want) in [
        ("", None),
        ("optional", Some(MtlsMode::Optional)),
        ("required", Some(MtlsMode::Required)),
    ] {
        let id = identity(dir("pay"), &[("OPNGW_MTLS", value)]);
        assert_eq!(id.mtls_mode().unwrap(), want, "{value:?}");
    }
    let id = identity(dir("pay"), &[("OPNGW_MTLS", "sometimes")]);
    assert_eq!(id.mtls_mode().unwrap_err().kind(), ErrorKind::Configuration);
    let id = identity(dir("pay"), &[]);
    assert_eq!(id.peer_caller(&[]).unwrap(), None);
    assert_eq!(
        id.client_config("").unwrap_err().kind(),
        ErrorKind::Configuration
    );
    let missing = identity(root().join("nowhere"), &[]);
    assert_eq!(
        missing
            .server_config(MtlsMode::Optional)
            .unwrap_err()
            .code(),
        "identity_unavailable"
    );
}
