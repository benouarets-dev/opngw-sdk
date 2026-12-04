//! Bodies: [`Body`] streams an answer (an object, a service's response), [`RequestBody`] is
//! what an upload or a service request sends.

use std::fmt;
use std::pin::Pin;
use std::task::{Context, Poll};

use bytes::{Bytes, BytesMut};
use futures_core::Stream;
use http_body::{Frame, SizeHint};
use http_body_util::combinators::UnsyncBoxBody;
use http_body_util::{BodyExt, Empty, Full, StreamBody};
use hyper::body::Incoming;
use tokio::io::{AsyncRead, ReadBuf};

use crate::error::{BoxError, Error, Result};

/// A streamed answer body. Read it to the end (or drop it): the connection goes back to the
/// pool once the body is read completely.
///
/// It is an [`http_body::Body`] and a [`Stream`] of chunks, so it can be passed on as it is,
/// e.g. as an axum response body: `axum::body::Body::new(object.body)`.
pub struct Body {
    inner: Option<Incoming>,
    binding: Option<String>,
}

impl Body {
    pub(crate) fn new(inner: Incoming, binding: Option<&str>) -> Self {
        Self {
            inner: Some(inner),
            binding: binding.map(str::to_string),
        }
    }

    fn wrap_error(&self, error: hyper::Error) -> Error {
        crate::rpc::network_error(self.binding.as_deref(), &error).with_source(error)
    }

    /// The next chunk, `None` at the end.
    pub async fn chunk(&mut self) -> Result<Option<Bytes>> {
        loop {
            let Some(inner) = self.inner.as_mut() else {
                return Ok(None);
            };
            match inner.frame().await {
                None => {
                    self.inner = None;
                    return Ok(None);
                }
                Some(Ok(frame)) => {
                    if let Ok(data) = frame.into_data() {
                        return Ok(Some(data));
                    }
                }
                Some(Err(e)) => {
                    self.inner = None;
                    return Err(self.wrap_error(e));
                }
            }
        }
    }

    /// The whole (rest of the) body.
    pub async fn bytes(mut self) -> Result<Bytes> {
        let mut first: Option<Bytes> = None;
        let mut buf = BytesMut::new();
        while let Some(chunk) = self.chunk().await? {
            match first.take() {
                None if buf.is_empty() => first = Some(chunk),
                prev => {
                    if let Some(p) = prev {
                        buf.extend_from_slice(&p);
                    }
                    buf.extend_from_slice(&chunk);
                }
            }
        }
        Ok(first.unwrap_or_else(|| buf.freeze()))
    }

    /// The body as UTF-8 text.
    pub async fn text(self) -> Result<String> {
        let binding = self.binding.clone();
        let bytes = self.bytes().await?;
        String::from_utf8(bytes.to_vec())
            .map_err(|e| Error::invalid(binding.as_deref(), "the body is not UTF-8").with_source(e))
    }

    /// The body as JSON.
    pub async fn json<T: serde::de::DeserializeOwned>(self) -> Result<T> {
        let binding = self.binding.clone();
        let bytes = self.bytes().await?;
        serde_json::from_slice(&bytes).map_err(|e| {
            Error::invalid(
                binding.as_deref(),
                format!("the body is not the expected JSON: {e}"),
            )
            .with_source(e)
        })
    }
}

impl fmt::Debug for Body {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Body")
            .field("done", &self.inner.is_none())
            .finish()
    }
}

impl http_body::Body for Body {
    type Data = Bytes;
    type Error = Error;

    fn poll_frame(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
    ) -> Poll<Option<Result<Frame<Bytes>, Error>>> {
        let Some(inner) = self.inner.as_mut() else {
            return Poll::Ready(None);
        };
        match Pin::new(inner).poll_frame(cx) {
            Poll::Pending => Poll::Pending,
            Poll::Ready(None) => {
                self.inner = None;
                Poll::Ready(None)
            }
            Poll::Ready(Some(Ok(frame))) => Poll::Ready(Some(Ok(frame))),
            Poll::Ready(Some(Err(e))) => {
                self.inner = None;
                Poll::Ready(Some(Err(self.wrap_error(e))))
            }
        }
    }

    fn is_end_stream(&self) -> bool {
        self.inner
            .as_ref()
            .is_none_or(http_body::Body::is_end_stream)
    }

    fn size_hint(&self) -> SizeHint {
        self.inner
            .as_ref()
            .map_or_else(|| SizeHint::with_exact(0), http_body::Body::size_hint)
    }
}

impl Stream for Body {
    type Item = Result<Bytes>;

    fn poll_next(self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Result<Bytes>>> {
        let mut this = self;
        loop {
            match http_body::Body::poll_frame(this.as_mut(), cx) {
                Poll::Pending => return Poll::Pending,
                Poll::Ready(None) => return Poll::Ready(None),
                Poll::Ready(Some(Err(e))) => return Poll::Ready(Some(Err(e))),
                Poll::Ready(Some(Ok(frame))) => {
                    if let Ok(data) = frame.into_data() {
                        return Poll::Ready(Some(Ok(data)));
                    }
                }
            }
        }
    }
}

pub(crate) type WireBody = UnsyncBoxBody<Bytes, BoxError>;

/// What an upload or a service request sends: bytes in memory, or a stream.
///
/// Bytes, `Vec<u8>`, `String` and `&'static str` convert with `into()`. A streamed body is sent
/// with its length when you give one ([`RequestBody::with_length`]), else chunked.
pub struct RequestBody {
    pub(crate) kind: Kind,
    pub(crate) length: Option<u64>,
}

pub(crate) enum Kind {
    Full(Bytes),
    Stream(WireBody),
}

impl RequestBody {
    /// No body.
    pub fn empty() -> Self {
        Self {
            kind: Kind::Full(Bytes::new()),
            length: Some(0),
        }
    }

    /// A stream of chunks, e.g. from a file or another request.
    pub fn stream<S, E>(stream: S) -> Self
    where
        S: Stream<Item = std::result::Result<Bytes, E>> + Send + 'static,
        E: Into<BoxError>,
    {
        let body = StreamBody::new(MapStream { inner: stream }).boxed_unsync();
        Self {
            kind: Kind::Stream(body),
            length: None,
        }
    }

    /// Any [`http_body::Body`], e.g. an incoming request's body (axum's `Body`).
    pub fn from_body<B>(body: B) -> Self
    where
        B: http_body::Body<Data = Bytes> + Send + 'static,
        B::Error: Into<BoxError>,
    {
        let exact = body.size_hint().exact();
        Self {
            kind: Kind::Stream(body.map_err(Into::into).boxed_unsync()),
            length: exact,
        }
    }

    /// Reads from an [`AsyncRead`] (a `tokio::fs::File`, …) in chunks of 64 KiB.
    pub fn reader<R: AsyncRead + Send + 'static>(reader: R) -> Self {
        Self::stream(ReaderStream {
            reader: Box::pin(reader),
            done: false,
        })
    }

    /// Sets the length of a streamed body (sent as `content-length`, in one request).
    pub fn with_length(mut self, length: u64) -> Self {
        self.length = Some(length);
        self
    }

    /// The length, when known.
    pub fn length(&self) -> Option<u64> {
        match &self.kind {
            Kind::Full(b) => Some(b.len() as u64),
            Kind::Stream(_) => self.length,
        }
    }

    pub(crate) fn is_empty(&self) -> bool {
        matches!(&self.kind, Kind::Full(b) if b.is_empty())
    }

    pub(crate) fn into_wire(self) -> WireBody {
        match self.kind {
            Kind::Full(b) if b.is_empty() => Empty::new().map_err(|e| match e {}).boxed_unsync(),
            Kind::Full(b) => Full::new(b).map_err(|e| match e {}).boxed_unsync(),
            Kind::Stream(s) => s,
        }
    }
}

impl Default for RequestBody {
    fn default() -> Self {
        Self::empty()
    }
}

impl fmt::Debug for RequestBody {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match &self.kind {
            Kind::Full(b) => write!(f, "RequestBody({} bytes)", b.len()),
            Kind::Stream(_) => write!(f, "RequestBody(stream, length {:?})", self.length),
        }
    }
}

impl From<Bytes> for RequestBody {
    fn from(b: Bytes) -> Self {
        Self {
            kind: Kind::Full(b),
            length: None,
        }
    }
}

impl From<Vec<u8>> for RequestBody {
    fn from(b: Vec<u8>) -> Self {
        Bytes::from(b).into()
    }
}

impl From<&'static [u8]> for RequestBody {
    fn from(b: &'static [u8]) -> Self {
        Bytes::from_static(b).into()
    }
}

impl<const N: usize> From<&'static [u8; N]> for RequestBody {
    fn from(b: &'static [u8; N]) -> Self {
        Bytes::from_static(b).into()
    }
}

impl From<String> for RequestBody {
    fn from(s: String) -> Self {
        Bytes::from(s).into()
    }
}

impl From<&'static str> for RequestBody {
    fn from(s: &'static str) -> Self {
        Bytes::from_static(s.as_bytes()).into()
    }
}

impl From<()> for RequestBody {
    fn from((): ()) -> Self {
        Self::empty()
    }
}

pin_project_lite::pin_project! {
    struct MapStream<S> {
        #[pin]
        inner: S,
    }
}

impl<S, E> Stream for MapStream<S>
where
    S: Stream<Item = std::result::Result<Bytes, E>>,
    E: Into<BoxError>,
{
    type Item = std::result::Result<Frame<Bytes>, BoxError>;

    fn poll_next(self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
        match self.project().inner.poll_next(cx) {
            Poll::Pending => Poll::Pending,
            Poll::Ready(None) => Poll::Ready(None),
            Poll::Ready(Some(Ok(b))) => Poll::Ready(Some(Ok(Frame::data(b)))),
            Poll::Ready(Some(Err(e))) => Poll::Ready(Some(Err(e.into()))),
        }
    }
}

struct ReaderStream<R> {
    reader: Pin<Box<R>>,
    done: bool,
}

impl<R: AsyncRead> Stream for ReaderStream<R> {
    type Item = std::io::Result<Bytes>;

    fn poll_next(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
        if self.done {
            return Poll::Ready(None);
        }
        let mut buf = vec![0u8; 64 << 10];
        let mut read = ReadBuf::new(&mut buf);
        match self.reader.as_mut().poll_read(cx, &mut read) {
            Poll::Pending => Poll::Pending,
            Poll::Ready(Err(e)) => {
                self.done = true;
                Poll::Ready(Some(Err(e)))
            }
            Poll::Ready(Ok(())) => {
                let n = read.filled().len();
                if n == 0 {
                    self.done = true;
                    return Poll::Ready(None);
                }
                buf.truncate(n);
                Poll::Ready(Some(Ok(Bytes::from(buf))))
            }
        }
    }
}
