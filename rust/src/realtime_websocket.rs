//! The default socket of a [`RealtimeClient`](crate::realtime_changes::RealtimeClient): a small
//! RFC 6455 client (text frames, pings answered) on the crate's own HTTP client, so the crate
//! needs no WebSocket dependency. `ws://` always, `wss://` with the crate feature `rustls`.

use std::future::Future;
use std::hash::{BuildHasher, Hasher};
use std::pin::Pin;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, SystemTime};

use bytes::Bytes;
use http::{Request, StatusCode, header};
use http_body_util::Empty;
use hyper_util::client::legacy::Client;
use hyper_util::rt::{TokioExecutor, TokioIo};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, BufReader, ReadHalf};
use tokio::sync::mpsc;

use crate::realtime_changes::{RealtimeChangesError, RealtimeClose, RealtimeSocket};
use crate::util;

const GUID: &str = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
const MAX_MESSAGE: u64 = 16 << 20;
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(30);

const CONTINUATION: u8 = 0x0;
const TEXT: u8 = 0x1;
const BINARY: u8 = 0x2;
const CLOSE: u8 = 0x8;
const PING: u8 = 0x9;
const PONG: u8 = 0xA;

/// Opens a WebSocket to `url` (`ws://` or `wss://`).
pub(crate) async fn dial(url: String) -> Result<Box<dyn RealtimeSocket>, RealtimeChangesError> {
    let http_url = if let Some(rest) = url.strip_prefix("wss://") {
        format!("https://{rest}")
    } else if let Some(rest) = url.strip_prefix("ws://") {
        format!("http://{rest}")
    } else if url.starts_with("https://") || url.starts_with("http://") {
        url.clone()
    } else {
        return Err(RealtimeChangesError::new(
            "unsupported",
            format!("not a ws:// or wss:// URL: {url}"),
            true,
        ));
    };
    #[cfg(not(feature = "rustls"))]
    if http_url.starts_with("https://") {
        return Err(RealtimeChangesError::new(
            "unsupported",
            "wss:// needs the crate feature `rustls` (or options.dial)",
            true,
        ));
    }
    let lost = |message: String| RealtimeChangesError::new("connection_lost", message, false);
    let mut nonce = [0u8; 16];
    nonce[..8].copy_from_slice(&random().to_be_bytes());
    nonce[8..].copy_from_slice(&random().to_be_bytes());
    let key = util::base64_encode(&nonce);
    let request = Request::get(&http_url)
        .header(header::UPGRADE, "websocket")
        .header(header::CONNECTION, "Upgrade")
        .header(header::SEC_WEBSOCKET_KEY, &key)
        .header(header::SEC_WEBSOCKET_VERSION, "13")
        .body(Empty::<Bytes>::new())
        .map_err(|e| RealtimeChangesError::new("unsupported", e.to_string(), true))?;
    let client: Client<_, Empty<Bytes>> =
        Client::builder(TokioExecutor::new()).build(crate::rpc::connector());
    let response = tokio::time::timeout(HANDSHAKE_TIMEOUT, client.request(request))
        .await
        .map_err(|_| lost("the WebSocket handshake timed out".into()))?
        .map_err(|e| lost(format!("the WebSocket handshake failed: {e}")))?;
    let accept = util::base64_encode(&sha1(format!("{key}{GUID}").as_bytes()));
    if response.status() != StatusCode::SWITCHING_PROTOCOLS
        || response
            .headers()
            .get(header::SEC_WEBSOCKET_ACCEPT)
            .and_then(|v| v.to_str().ok())
            != Some(accept.as_str())
    {
        return Err(lost(format!(
            "the server refused the WebSocket ({})",
            response.status()
        )));
    }
    let upgraded = tokio::time::timeout(HANDSHAKE_TIMEOUT, hyper::upgrade::on(response))
        .await
        .map_err(|_| lost("the WebSocket upgrade timed out".into()))?
        .map_err(|e| lost(format!("the WebSocket upgrade failed: {e}")))?;
    let (read, write) = tokio::io::split(TokioIo::new(upgraded));
    let (tx, rx) = mpsc::unbounded_channel();
    tokio::spawn(writer(write, rx));
    Ok(Box::new(WebSocket {
        tx,
        reader: tokio::sync::Mutex::new(BufReader::new(read)),
    }))
}

enum Out {
    Frame(u8, Vec<u8>),
    Close(u16, String),
}

type Io = TokioIo<hyper::upgrade::Upgraded>;

struct WebSocket {
    tx: mpsc::UnboundedSender<Out>,
    reader: tokio::sync::Mutex<BufReader<ReadHalf<Io>>>,
}

impl RealtimeSocket for WebSocket {
    fn send(&self, text: String) {
        let _ = self.tx.send(Out::Frame(TEXT, text.into_bytes()));
    }

    fn close(&self, code: u16, reason: &str) {
        let _ = self.tx.send(Out::Close(code, reason.to_owned()));
    }

    fn recv(&self) -> Pin<Box<dyn Future<Output = Result<String, RealtimeClose>> + Send + '_>> {
        Box::pin(async move {
            let mut reader = self.reader.lock().await;
            read_message(&mut *reader, &self.tx).await
        })
    }
}

/// Writes the queued frames until a close (or a failed write).
async fn writer<W: AsyncWrite + Unpin>(mut io: W, mut rx: mpsc::UnboundedReceiver<Out>) {
    while let Some(out) = rx.recv().await {
        match out {
            Out::Frame(opcode, payload) => {
                if write_frame(&mut io, opcode, &payload).await.is_err() {
                    return;
                }
            }
            Out::Close(code, reason) => {
                let code = if code == 1005 || code == 1006 {
                    1000
                } else {
                    code
                };
                let mut payload = code.to_be_bytes().to_vec();
                let mut end = reason.len().min(123);
                while !reason.is_char_boundary(end) {
                    end -= 1;
                }
                payload.extend_from_slice(&reason.as_bytes()[..end]);
                let _ = tokio::time::timeout(Duration::from_secs(1), async {
                    let _ = write_frame(&mut io, CLOSE, &payload).await;
                    let _ = io.shutdown().await;
                })
                .await;
                return;
            }
        }
    }
}

/// One masked frame (clients mask, RFC 6455 §5.3).
async fn write_frame<W: AsyncWrite + Unpin>(
    io: &mut W,
    opcode: u8,
    payload: &[u8],
) -> std::io::Result<()> {
    let mut frame = Vec::with_capacity(payload.len() + 14);
    frame.push(0x80 | opcode);
    match payload.len() {
        n if n < 126 => frame.push(0x80 | n as u8),
        n if n < 1 << 16 => {
            frame.push(0x80 | 126);
            frame.extend_from_slice(&(n as u16).to_be_bytes());
        }
        n => {
            frame.push(0x80 | 127);
            frame.extend_from_slice(&(n as u64).to_be_bytes());
        }
    }
    let mask = (random() as u32).to_be_bytes();
    frame.extend_from_slice(&mask);
    frame.extend(payload.iter().enumerate().map(|(i, b)| b ^ mask[i % 4]));
    io.write_all(&frame).await?;
    io.flush().await
}

fn closed(code: u16, reason: impl Into<String>) -> RealtimeClose {
    RealtimeClose {
        code,
        reason: reason.into(),
    }
}

async fn read_frame<R: AsyncRead + Unpin>(
    io: &mut R,
) -> Result<(bool, u8, Vec<u8>), RealtimeClose> {
    let lost = |e: std::io::Error| closed(1006, e.to_string());
    let mut head = [0u8; 2];
    io.read_exact(&mut head).await.map_err(lost)?;
    let (fin, opcode) = (head[0] & 0x80 != 0, head[0] & 0x0F);
    let mut n = u64::from(head[1] & 0x7F);
    if n == 126 {
        n = u64::from(io.read_u16().await.map_err(lost)?);
    } else if n == 127 {
        n = io.read_u64().await.map_err(lost)?;
    }
    if n > MAX_MESSAGE {
        return Err(closed(1009, "message too big"));
    }
    let mut mask = [0u8; 4];
    let masked = head[1] & 0x80 != 0;
    if masked {
        io.read_exact(&mut mask).await.map_err(lost)?;
    }
    let mut payload = vec![0u8; n as usize];
    io.read_exact(&mut payload).await.map_err(lost)?;
    if masked {
        for (i, b) in payload.iter_mut().enumerate() {
            *b ^= mask[i % 4];
        }
    }
    Ok((fin, opcode, payload))
}

/// The next text message; binary messages are skipped, pings answered.
async fn read_message<R: AsyncRead + Unpin>(
    io: &mut R,
    tx: &mpsc::UnboundedSender<Out>,
) -> Result<String, RealtimeClose> {
    let mut message = Vec::new();
    let mut text = false;
    loop {
        let (fin, opcode, payload) = read_frame(io).await?;
        match opcode {
            TEXT | BINARY => {
                text = opcode == TEXT;
                message = payload;
            }
            CONTINUATION => {
                if (message.len() + payload.len()) as u64 > MAX_MESSAGE {
                    return Err(closed(1009, "message too big"));
                }
                message.extend_from_slice(&payload);
            }
            PING => {
                let _ = tx.send(Out::Frame(PONG, payload));
                continue;
            }
            CLOSE => {
                let (code, reason) = if payload.len() >= 2 {
                    (
                        u16::from_be_bytes([payload[0], payload[1]]),
                        String::from_utf8_lossy(&payload[2..]).into_owned(),
                    )
                } else {
                    (1005, String::new())
                };
                let _ = tx.send(Out::Close(code, String::new()));
                return Err(closed(code, reason));
            }
            _ => continue,
        }
        if fin {
            if text {
                return String::from_utf8(std::mem::take(&mut message))
                    .map_err(|_| closed(1007, "a text message is not UTF-8"));
            }
            message.clear();
        }
    }
}

/// 64 unpredictable bits for the handshake's key and the frames' masks: SipHash with the
/// process's random keys over a counter and the time (masking needs no cryptographic strength,
/// only values an observer cannot predict).
fn random() -> u64 {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let mut hasher = std::collections::hash_map::RandomState::new().build_hasher();
    hasher.write_u64(COUNTER.fetch_add(1, Ordering::Relaxed));
    let nanos = SystemTime::now()
        .duration_since(SystemTime::UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos());
    hasher.write_u128(nanos);
    hasher.finish()
}

/// SHA-1 (RFC 3174), which RFC 6455 §4.2.2 uses for `Sec-WebSocket-Accept`.
fn sha1(data: &[u8]) -> [u8; 20] {
    let mut h: [u32; 5] = [0x67452301, 0xEFCDAB89, 0x98BADCFE, 0x10325476, 0xC3D2E1F0];
    let mut message = data.to_vec();
    message.push(0x80);
    while message.len() % 64 != 56 {
        message.push(0);
    }
    message.extend_from_slice(&((data.len() as u64) * 8).to_be_bytes());
    for chunk in message.chunks_exact(64) {
        let mut w = [0u32; 80];
        for (i, word) in chunk.chunks_exact(4).enumerate() {
            w[i] = u32::from_be_bytes([word[0], word[1], word[2], word[3]]);
        }
        for i in 16..80 {
            w[i] = (w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16]).rotate_left(1);
        }
        let [mut a, mut b, mut c, mut d, mut e] = h;
        for (i, word) in w.iter().enumerate() {
            let (f, k) = match i {
                0..=19 => ((b & c) | (!b & d), 0x5A827999),
                20..=39 => (b ^ c ^ d, 0x6ED9EBA1),
                40..=59 => ((b & c) | (b & d) | (c & d), 0x8F1BBCDC),
                _ => (b ^ c ^ d, 0xCA62C1D6),
            };
            let t = a
                .rotate_left(5)
                .wrapping_add(f)
                .wrapping_add(e)
                .wrapping_add(k)
                .wrapping_add(*word);
            e = d;
            d = c;
            c = b.rotate_left(30);
            b = a;
            a = t;
        }
        for (x, y) in h.iter_mut().zip([a, b, c, d, e]) {
            *x = x.wrapping_add(y);
        }
    }
    let mut out = [0u8; 20];
    for (i, x) in h.iter().enumerate() {
        out[i * 4..i * 4 + 4].copy_from_slice(&x.to_be_bytes());
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sha1_and_accept() {
        // RFC 6455 §1.3's example.
        let key = "dGhlIHNhbXBsZSBub25jZQ=="; // gitleaks:allow (RFC 6455 §1.3 example key)
        let accept = util::base64_encode(&sha1(format!("{key}{GUID}").as_bytes()));
        assert_eq!(accept, "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=");
        assert_eq!(
            util::base64_encode(&sha1(b"")),
            util::base64_encode(&[
                0xda, 0x39, 0xa3, 0xee, 0x5e, 0x6b, 0x4b, 0x0d, 0x32, 0x55, 0xbf, 0xef, 0x95, 0x60,
                0x18, 0x90, 0xaf, 0xd8, 0x07, 0x09
            ])
        );
    }

    #[tokio::test]
    async fn frames_round_trip() {
        let (client, mut server) = tokio::io::duplex(1 << 20);
        let (read, write) = tokio::io::split(client);
        let (tx, rx) = mpsc::unbounded_channel();
        tokio::spawn(writer(write, rx));
        let long = "x".repeat(70_000);
        tx.send(Out::Frame(TEXT, long.clone().into_bytes()))
            .unwrap();
        let (fin, opcode, payload) = read_frame(&mut server).await.unwrap();
        assert!(fin);
        assert_eq!((opcode, payload.len()), (TEXT, long.len()));
        // A fragmented text message with a ping between its frames, then a close.
        server.write_all(&[0x01, 3]).await.unwrap();
        server.write_all(b"abc").await.unwrap();
        server.write_all(&[0x89, 1, b'p']).await.unwrap();
        server.write_all(&[0x80, 2]).await.unwrap();
        server.write_all(b"de").await.unwrap();
        server
            .write_all(&[0x88, 4, 0x0F, 0xA1, b'o', b'k'])
            .await
            .unwrap();
        let mut reader = BufReader::new(read);
        assert_eq!(read_message(&mut reader, &tx).await.unwrap(), "abcde");
        let close = read_message(&mut reader, &tx).await.unwrap_err();
        assert_eq!((close.code, close.reason.as_str()), (4001, "ok"));
        let (_, opcode, payload) = read_frame(&mut server).await.unwrap();
        assert_eq!((opcode, payload), (PONG, b"p".to_vec()));
        let (_, opcode, _) = read_frame(&mut server).await.unwrap();
        assert_eq!(opcode, CLOSE);
    }

    /// The whole default socket against a minimal server: handshake, a masked frame from the
    /// client, a text frame and a close from the server.
    #[tokio::test]
    async fn dials_a_server() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let server = tokio::spawn(async move {
            let (stream, _) = listener.accept().await.unwrap();
            let mut stream = BufReader::new(stream);
            let mut head = String::new();
            while !head.ends_with("\r\n\r\n") {
                let mut line = String::new();
                tokio::io::AsyncBufReadExt::read_line(&mut stream, &mut line)
                    .await
                    .unwrap();
                head.push_str(&line);
            }
            assert!(head.starts_with("GET /realtime/v1/websocket?apikey=k&vsn=2.0.0 HTTP/1.1"));
            let key = head
                .lines()
                .find_map(|l| l.strip_prefix("sec-websocket-key: "))
                .unwrap()
                .trim()
                .to_owned();
            let accept = util::base64_encode(&sha1(format!("{key}{GUID}").as_bytes()));
            let answer = format!(
                "HTTP/1.1 101 Switching Protocols\r\nupgrade: websocket\r\nconnection: Upgrade\r\nsec-websocket-accept: {accept}\r\n\r\n"
            );
            stream.write_all(answer.as_bytes()).await.unwrap();
            let (fin, opcode, payload) = read_frame(&mut stream).await.unwrap();
            assert_eq!(
                (fin, opcode, payload.as_slice()),
                (true, TEXT, &b"[null]"[..])
            );
            stream.write_all(&[0x81, 2, b'h', b'i']).await.unwrap();
            stream.write_all(&[0x88, 2, 0x0F, 0xA3]).await.unwrap();
            let (_, opcode, _) = read_frame(&mut stream).await.unwrap();
            assert_eq!(opcode, CLOSE);
        });
        let socket = dial(format!(
            "ws://{addr}/realtime/v1/websocket?apikey=k&vsn=2.0.0"
        ))
        .await
        .unwrap();
        socket.send("[null]".into());
        assert_eq!(socket.recv().await.unwrap(), "hi");
        let close = socket.recv().await.unwrap_err();
        assert_eq!(close.code, 4003);
        server.await.unwrap();
    }
}
