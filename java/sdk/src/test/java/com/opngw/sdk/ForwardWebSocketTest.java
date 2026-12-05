package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Passing a client's WebSocket to an object through the proxy (opngw ADR-0121 §7), like
 * test_forward_websocket in python/tests/test_objects.py: a raw socket stands in for the proxy.
 */
class ForwardWebSocketTest {
  private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

  /** Records what the object sends to the client. */
  static final class Peer implements WebSocketPeer {
    final BlockingQueue<String> events = new LinkedBlockingQueue<>();

    @Override
    public void sendText(String text) {
      events.add("text:" + text);
    }

    @Override
    public void sendBinary(ByteBuffer data) {
      events.add("binary:" + data.remaining());
    }

    @Override
    public void close(int code, String reason) {
      events.add("close:" + code + ":" + reason);
    }
  }

  @Test
  void forwardsBothWays() throws Exception {
    List<String> seen = new CopyOnWriteArrayList<>();
    try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
      Thread proxy =
          Thread.startVirtualThread(
              () -> {
                try (Socket s = server.accept()) {
                  InputStream in = s.getInputStream();
                  OutputStream out = s.getOutputStream();
                  List<String> head = head(in);
                  seen.add(head.get(0));
                  String key = "";
                  for (String line : head) {
                    String lower = line.toLowerCase(Locale.ROOT);
                    if (lower.startsWith("x-opngw-object-")) {
                      seen.add(
                          lower.substring(0, lower.indexOf(':'))
                              + line.substring(line.indexOf(':')));
                    }
                    if (lower.startsWith("sec-websocket-key:")) {
                      key = line.substring(line.indexOf(':') + 1).trim();
                    }
                  }
                  out.write(
                      ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n"
                              + "Connection: Upgrade\r\nSec-WebSocket-Accept: "
                              + accept(key)
                              + "\r\n\r\n")
                          .getBytes(StandardCharsets.ISO_8859_1));
                  byte[] data = frame(in);
                  byte[] upper =
                      new String(data, StandardCharsets.UTF_8)
                          .toUpperCase(Locale.ROOT)
                          .getBytes(StandardCharsets.UTF_8);
                  out.write(0x81);
                  out.write(upper.length);
                  out.write(upper);
                  out.write(new byte[] {(byte) 0x88, 2, 0x03, (byte) 0xE8});
                  out.flush();
                  frame(in); // the client's close
                } catch (Exception e) {
                  seen.add("error: " + e);
                }
              });
      Peer peer = new Peer();
      DurableObjectStub stub = env(server).durableObject("counters").getByName("lobby");
      WebSocket ws =
          stub.forwardWebSocket("http://rooms/ws", Map.of("x-extra", List.of("1")), peer);
      ws.sendText("hello", true).get(5, TimeUnit.SECONDS);
      assertEquals("text:HELLO", peer.events.poll(5, TimeUnit.SECONDS));
      assertEquals("close:1000:", peer.events.poll(5, TimeUnit.SECONDS));
      proxy.join(5000);
    }
    assertEquals(
        "GET /v1/objects/counters/" + DurableObjectTest.LOBBY + "/fetch/ws HTTP/1.1", seen.get(0));
    assertTrue(seen.contains("x-opngw-object-url: http://rooms/ws"), seen.toString());
    assertTrue(seen.contains("x-opngw-object-name: lobby"), seen.toString());
  }

  @Test
  void refusedUpgradesCloseTheClient() throws Exception {
    for (String answer :
        List.of(
            "HTTP/1.1 404 Not Found\r\nx-opngw-error: binding_not_found\r\n"
                + "content-length: 0\r\n\r\n",
            "HTTP/1.1 400 Bad Request\r\ncontent-length: 0\r\n\r\n")) {
      try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
        Thread.startVirtualThread(
            () -> {
              try (Socket s = server.accept()) {
                head(s.getInputStream());
                s.getOutputStream().write(answer.getBytes(StandardCharsets.ISO_8859_1));
                s.getOutputStream().flush();
              } catch (IOException e) {
                // the test fails on its own
              }
            });
        Peer peer = new Peer();
        DurableObjectStub stub = env(server).durableObject("counters").getByName("lobby");
        OpngwException e =
            assertThrows(OpngwException.class, () -> stub.forwardWebSocket("/ws", Map.of(), peer));
        if (answer.contains("404")) {
          assertEquals(BindingNotFoundException.class, e.getClass());
        } else {
          assertEquals("websocket_refused", e.code());
          assertEquals(400, e.status());
        }
        assertEquals("close:1011:", peer.events.poll(5, TimeUnit.SECONDS));
      }
    }
  }

  static Env env(ServerSocket server) {
    return Env.builder()
        .environment(
            Map.of(
                "OPNGW_BINDINGS_URL",
                "http://127.0.0.1:" + server.getLocalPort(),
                "OPNGW_BINDINGS",
                DurableObjectTest.BINDINGS))
        .build();
  }

  static List<String> head(InputStream in) throws IOException {
    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    int last = 0;
    while (last != 0x0D0A0D0A) {
      int b = in.read();
      if (b < 0) {
        break;
      }
      buffer.write(b);
      last = (last << 8) | b;
    }
    List<String> lines = new ArrayList<>();
    for (String line : buffer.toString(StandardCharsets.ISO_8859_1).split("\r\n")) {
      if (!line.isEmpty()) {
        lines.add(line);
      }
    }
    return lines;
  }

  /** Reads one frame (masked or not) and returns its payload. */
  static byte[] frame(InputStream in) throws IOException {
    int first = in.read();
    int second = in.read();
    if (first < 0 || second < 0) {
      return new byte[0];
    }
    long n = second & 0x7F;
    if (n == 126) {
      n = (in.read() << 8) | in.read();
    } else if (n == 127) {
      n = 0;
      for (int i = 0; i < 8; i++) {
        n = (n << 8) | in.read();
      }
    }
    byte[] mask = (second & 0x80) != 0 ? in.readNBytes(4) : null;
    byte[] data = in.readNBytes((int) n);
    if (mask != null) {
      for (int i = 0; i < data.length; i++) {
        data[i] ^= mask[i % 4];
      }
    }
    return data;
  }

  static String accept(String key) throws Exception {
    byte[] sha1 =
        MessageDigest.getInstance("SHA-1").digest((key + GUID).getBytes(StandardCharsets.UTF_8));
    return Base64.getEncoder().encodeToString(sha1);
  }
}
