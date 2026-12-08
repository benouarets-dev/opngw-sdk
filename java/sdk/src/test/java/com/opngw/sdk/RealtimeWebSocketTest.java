package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonValue;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** The default socket ({@code java.net.http.WebSocket}) against a small RFC 6455 server. */
class RealtimeWebSocketTest {
  private static void frame(OutputStream out, int first, byte[] data) throws IOException {
    out.write(first);
    if (data.length < 126) {
      out.write(data.length);
    } else {
      out.write(126);
      out.write(data.length >> 8);
      out.write(data.length & 0xff);
    }
    out.write(data);
    out.flush();
  }

  private static String readFrame(DataInputStream in) throws IOException {
    in.readUnsignedByte();
    int len = in.readUnsignedByte() & 0x7f;
    if (len == 126) {
      len = in.readUnsignedShort();
    } else if (len == 127) {
      len = (int) in.readLong();
    }
    byte[] mask = in.readNBytes(4);
    byte[] data = in.readNBytes(len);
    for (int i = 0; i < data.length; i++) {
      data[i] ^= mask[i % 4];
    }
    return new String(data, StandardCharsets.UTF_8);
  }

  private static String[] serve(ServerSocket server) throws Exception {
    try (Socket s = server.accept()) {
      InputStream raw = s.getInputStream();
      ByteArrayOutputStream head = new ByteArrayOutputStream();
      while (!head.toString(StandardCharsets.ISO_8859_1).endsWith("\r\n\r\n")) {
        head.write(raw.read());
      }
      String request = head.toString(StandardCharsets.ISO_8859_1);
      String key = "";
      for (String line : request.split("\r\n")) {
        if (line.toLowerCase(java.util.Locale.ROOT).startsWith("sec-websocket-key:")) {
          key = line.substring(line.indexOf(':') + 1).trim();
        }
      }
      String accept =
          Base64.getEncoder()
              .encodeToString(
                  MessageDigest.getInstance("SHA-1")
                      .digest(
                          (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                              .getBytes(StandardCharsets.ISO_8859_1)));
      OutputStream out = s.getOutputStream();
      out.write(
          ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                  + "Sec-WebSocket-Accept: "
                  + accept
                  + "\r\n\r\n")
              .getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      DataInputStream in = new DataInputStream(raw);
      String join = readFrame(in);
      String joinRef = Json.parse(join).get(0).asString();
      frame(
          out,
          0x81,
          ("[\""
                  + joinRef
                  + "\",\""
                  + joinRef
                  + "\",\"realtime:todos\",\"phx_reply\",{\"status\":\"ok\",\"response\":"
                  + "{\"postgres_changes\":[{\"event\":\"*\",\"schema\":\"public\",\"table\":\"todos\",\"id\":7}]}}]")
              .getBytes(StandardCharsets.UTF_8));
      // A change in two fragments, so the client puts it together.
      String change =
          "[\""
              + joinRef
              + "\",null,\"realtime:todos\",\"postgres_changes\",{\"ids\":[7],\"data\":"
              + "{\"schema\":\"public\",\"table\":\"todos\",\"commit_timestamp\":\"2026-12-08T10:00:00Z\","
              + "\"type\":\"INSERT\",\"record\":{\"id\":1,\"title\":\""
              + "x".repeat(1000)
              + "\"},\"old_record\":null,\"cursor\":\"0/16B3748-0\"}}]";
      byte[] bytes = change.getBytes(StandardCharsets.UTF_8);
      int half = bytes.length / 2;
      frame(out, 0x01, java.util.Arrays.copyOfRange(bytes, 0, half));
      frame(out, 0x80, java.util.Arrays.copyOfRange(bytes, half, bytes.length));
      byte[] reason = "kicked".getBytes(StandardCharsets.UTF_8);
      byte[] close = new byte[2 + reason.length];
      close[0] = (byte) (4001 >> 8);
      close[1] = (byte) (4001 & 0xff);
      System.arraycopy(reason, 0, close, 2, reason.length);
      frame(out, 0x88, close);
      String line = request.substring(0, request.indexOf("\r\n"));
      return new String[] {line, join};
    }
  }

  @Test
  void talksToAWebSocketServer() throws Exception {
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      CompletableFuture<String[]> served =
          CompletableFuture.supplyAsync(
              () -> {
                try {
                  return serve(server);
                } catch (Exception e) {
                  throw new IllegalStateException(e);
                }
              });
      BlockingQueue<String> outputs = new LinkedBlockingQueue<>();
      RealtimeClient client =
          new RealtimeClient(
              "ws://127.0.0.1:" + server.getLocalPort() + "/realtime/v1",
              "rtpk_test",
              RealtimeClientOptions.defaults()
                  .withAccessToken("tok")
                  .withOnError(
                      e ->
                          outputs.add(
                              "error " + e.kind() + " " + e.closeCode() + " " + e.fatal())));
      client
          .channel("todos", RealtimeChannelOptions.defaults().withDatabase("app"))
          .onPostgresChanges(
              PostgresChangesFilter.table("todos"),
              c ->
                  outputs.add(
                      "change "
                          + c.id()
                          + " "
                          + c.engine()
                          + " "
                          + c.record().getString("title").length()))
          .subscribe(
              (status, error) ->
                  outputs.add("status " + status + " " + (error == null ? "" : error.kind())));
      assertEquals("status SUBSCRIBED ", outputs.poll(10, TimeUnit.SECONDS));
      assertEquals("change app:0/16B3748-0 POSTGRES 1000", outputs.poll(10, TimeUnit.SECONDS));
      assertEquals("error kicked 4001 true", outputs.poll(10, TimeUnit.SECONDS));
      assertEquals("status CLOSED kicked", outputs.poll(10, TimeUnit.SECONDS));
      String[] seen = served.get(10, TimeUnit.SECONDS);
      assertEquals("GET /realtime/v1/websocket?apikey=rtpk_test&vsn=2.0.0 HTTP/1.1", seen[0]);
      JsonValue join = Json.parse(seen[1]);
      assertEquals(
          "{\"config\":{\"postgres_changes\":[{\"event\":\"*\",\"schema\":\"public\",\"table\":\"todos\"}],"
              + "\"opngw\":{\"database\":\"app\"}},\"access_token\":\"tok\"}",
          Json.write(join.get(4)));
      client.disconnect();
    }
  }
}
