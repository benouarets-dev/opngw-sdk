package opngw

// The default socket of RealtimeClient: a small WebSocket client (RFC 6455) of the standard
// library, so the module stays without dependencies. It speaks what the realtime listener needs:
// ws:// and wss://, text frames (fragmented or not), ping/pong and the close handshake; no
// extensions, no subprotocols, no proxies.

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/sha1" // #nosec G505 -- RFC 6455 §4.2.2 defines Sec-WebSocket-Accept with SHA-1
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

const (
	wsContinuation = 0x0
	wsText         = 0x1
	wsBinary       = 0x2
	wsClose        = 0x8
	wsPing         = 0x9
	wsPong         = 0xA
	// wsMaxMessage bounds a message the server sends (events are at most 64 KiB).
	wsMaxMessage = 4 << 20
	wsGUID       = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
)

// realtimeClosed is the end of a socket: the close code and reason the server sent (1005: none;
// 1006: the connection broke without a close frame).
type realtimeClosed struct {
	code   int
	reason string
}

func (e *realtimeClosed) Error() string {
	return fmt.Sprintf("websocket closed (%d %s)", e.code, e.reason)
}

func (e *realtimeClosed) CloseStatus() (int, string) { return e.code, e.reason }

type realtimeWebSocket struct {
	conn   net.Conn
	reader *bufio.Reader
	wmu    sync.Mutex
	closed bool
}

// dialRealtime opens a WebSocket to u (ws:// or wss://).
func dialRealtime(ctx context.Context, u string) (RealtimeSocket, error) {
	parsed, err := url.Parse(u)
	if err != nil {
		return nil, err
	}
	var secure bool
	switch parsed.Scheme {
	case "ws":
	case "wss":
		secure = true
	default:
		return nil, fmt.Errorf("realtime: %s is not a ws:// or wss:// URL", u)
	}
	host := parsed.Hostname()
	port := parsed.Port()
	if port == "" {
		port = "80"
		if secure {
			port = "443"
		}
	}
	var dialer net.Dialer
	conn, err := dialer.DialContext(ctx, "tcp", net.JoinHostPort(host, port))
	if err != nil {
		return nil, err
	}
	if secure {
		tlsConn := tls.Client(conn, &tls.Config{ServerName: host, MinVersion: tls.VersionTLS12, NextProtos: []string{"http/1.1"}})
		if err := tlsConn.HandshakeContext(ctx); err != nil {
			_ = conn.Close()
			return nil, err
		}
		conn = tlsConn
	}
	socket, err := wsHandshake(ctx, conn, parsed)
	if err != nil {
		_ = conn.Close()
		return nil, err
	}
	return socket, nil
}

func wsHandshake(ctx context.Context, conn net.Conn, u *url.URL) (*realtimeWebSocket, error) {
	if deadline, ok := ctx.Deadline(); ok {
		_ = conn.SetDeadline(deadline)
	}
	stop := context.AfterFunc(ctx, func() { _ = conn.SetDeadline(time.Now()) })
	defer stop()
	nonce := make([]byte, 16)
	if _, err := rand.Read(nonce); err != nil {
		return nil, err
	}
	key := base64.StdEncoding.EncodeToString(nonce)
	request := "GET " + u.RequestURI() + " HTTP/1.1\r\n" +
		"Host: " + u.Host + "\r\n" +
		"Upgrade: websocket\r\n" +
		"Connection: Upgrade\r\n" +
		"Sec-WebSocket-Key: " + key + "\r\n" +
		"Sec-WebSocket-Version: 13\r\n" +
		"User-Agent: opngw-sdk-go\r\n\r\n"
	if _, err := io.WriteString(conn, request); err != nil {
		return nil, err
	}
	reader := bufio.NewReader(conn)
	res, err := http.ReadResponse(reader, &http.Request{Method: http.MethodGet})
	if err != nil {
		return nil, err
	}
	if res.StatusCode != http.StatusSwitchingProtocols {
		body, _ := io.ReadAll(io.LimitReader(res.Body, 4<<10))
		_ = res.Body.Close()
		return nil, fmt.Errorf("realtime: the upgrade was refused: %s %s", res.Status, strings.TrimSpace(string(body)))
	}
	sum := sha1.Sum([]byte(key + wsGUID)) // #nosec G401 -- RFC 6455 §4.2.2
	if !strings.EqualFold(res.Header.Get("Upgrade"), "websocket") ||
		res.Header.Get("Sec-WebSocket-Accept") != base64.StdEncoding.EncodeToString(sum[:]) {
		return nil, errors.New("realtime: not a WebSocket upgrade")
	}
	_ = conn.SetDeadline(time.Time{})
	return &realtimeWebSocket{conn: conn, reader: reader}, nil
}

// writeFrame sends one masked frame (clients mask, RFC 6455 §5.3).
func (s *realtimeWebSocket) writeFrame(ctx context.Context, opcode byte, payload []byte) error {
	s.wmu.Lock()
	defer s.wmu.Unlock()
	if s.closed {
		return net.ErrClosed
	}
	deadline, ok := ctx.Deadline()
	if !ok {
		deadline = time.Now().Add(10 * time.Second)
	}
	_ = s.conn.SetWriteDeadline(deadline)
	header := []byte{0x80 | opcode}
	switch n := len(payload); {
	case n < 126:
		header = append(header, 0x80|byte(n))
	case n < 1<<16:
		header = append(header, 0x80|126)
		header = binary.BigEndian.AppendUint16(header, uint16(n))
	default:
		header = append(header, 0x80|127)
		header = binary.BigEndian.AppendUint64(header, uint64(n))
	}
	mask := make([]byte, 4)
	if _, err := rand.Read(mask); err != nil {
		return err
	}
	frame := make([]byte, 0, len(header)+4+len(payload))
	frame = append(append(frame, header...), mask...)
	for i, b := range payload {
		frame = append(frame, b^mask[i%4])
	}
	_, err := s.conn.Write(frame)
	return err
}

func (s *realtimeWebSocket) readFrame() (fin bool, opcode byte, payload []byte, err error) {
	var head [2]byte
	if _, err = io.ReadFull(s.reader, head[:]); err != nil {
		return
	}
	fin, opcode = head[0]&0x80 != 0, head[0]&0x0F
	n := uint64(head[1] & 0x7F)
	switch n {
	case 126:
		var ext [2]byte
		if _, err = io.ReadFull(s.reader, ext[:]); err != nil {
			return
		}
		n = uint64(binary.BigEndian.Uint16(ext[:]))
	case 127:
		var ext [8]byte
		if _, err = io.ReadFull(s.reader, ext[:]); err != nil {
			return
		}
		n = binary.BigEndian.Uint64(ext[:])
	}
	if n > wsMaxMessage {
		err = &realtimeClosed{code: 1009, reason: "message too big"}
		return
	}
	var mask [4]byte
	masked := head[1]&0x80 != 0
	if masked {
		if _, err = io.ReadFull(s.reader, mask[:]); err != nil {
			return
		}
	}
	payload = make([]byte, n)
	if _, err = io.ReadFull(s.reader, payload); err != nil {
		return
	}
	if masked {
		for i := range payload {
			payload[i] ^= mask[i%4]
		}
	}
	return
}

// Read returns the next text message; binary messages are skipped, pings answered.
func (s *realtimeWebSocket) Read(ctx context.Context) (string, error) {
	stop := context.AfterFunc(ctx, func() { _ = s.conn.SetReadDeadline(time.Now()) })
	defer stop()
	var message []byte
	var messageType byte
	for {
		fin, opcode, payload, err := s.readFrame()
		if err != nil {
			var closed *realtimeClosed
			if errors.As(err, &closed) {
				return "", err
			}
			if ctx.Err() != nil {
				return "", ctx.Err()
			}
			return "", &realtimeClosed{code: 1006, reason: err.Error()}
		}
		switch opcode {
		case wsText, wsBinary:
			messageType, message = opcode, payload
		case wsContinuation:
			if len(message)+len(payload) > wsMaxMessage {
				return "", &realtimeClosed{code: 1009, reason: "message too big"}
			}
			message = append(message, payload...)
		case wsPing:
			_ = s.writeFrame(context.Background(), wsPong, payload)
			continue
		case wsPong:
			continue
		case wsClose:
			code, reason := 1005, ""
			if len(payload) >= 2 {
				code, reason = int(binary.BigEndian.Uint16(payload)), string(payload[2:])
			}
			_ = s.Close(code, "")
			return "", &realtimeClosed{code: code, reason: reason}
		default:
			continue
		}
		if fin && opcode != wsPing {
			if messageType == wsText {
				return string(message), nil
			}
			message = nil
		}
	}
}

// Write sends one text message.
func (s *realtimeWebSocket) Write(ctx context.Context, text string) error {
	return s.writeFrame(ctx, wsText, []byte(text))
}

// Close sends a close frame and closes the connection without waiting for the server's.
func (s *realtimeWebSocket) Close(code int, reason string) error {
	if code == 1005 || code == 1006 {
		code = 1000
	}
	payload := binary.BigEndian.AppendUint16(nil, uint16(code))
	if len(reason) > 123 {
		reason = reason[:123]
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	err := s.writeFrame(ctx, wsClose, append(payload, reason...))
	s.wmu.Lock()
	s.closed = true
	s.wmu.Unlock()
	if cerr := s.conn.Close(); err == nil && !errors.Is(cerr, net.ErrClosed) {
		err = cerr
	}
	return err
}
