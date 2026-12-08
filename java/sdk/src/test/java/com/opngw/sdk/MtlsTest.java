package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonNull;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonValue;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.KeyFactory;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** mTLS handshakes against the cases shared by every SDK (testdata/identity/mtls.json). */
class MtlsTest {
  private static final Path IDENTITY = IdentityTest.root().resolve("testdata/identity");
  private static final Path DIRS = IDENTITY.resolve("mtls");
  private static final JsonObject VECTORS = vectors();
  private static final Pattern PEM =
      Pattern.compile("-----BEGIN ([A-Z0-9 ]+)-----([A-Za-z0-9+/=\\s]+)-----END \\1-----");

  private static JsonObject vectors() {
    try {
      return (JsonObject) Json.parse(Files.readAllBytes(IDENTITY.resolve("mtls.json")));
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  static Stream<JsonObject> serverCases() {
    return VECTORS.getArray("server").elements().stream().map(v -> (JsonObject) v);
  }

  static Stream<JsonObject> clientCases() {
    return VECTORS.getArray("client").elements().stream().map(v -> (JsonObject) v);
  }

  private static CallerIdentity identity(Path dir, String mode) {
    return CallerIdentity.builder()
        .dir(dir)
        .env(
            mode == null
                ? Map.of("OPNGW_CALLERS", VECTORS.getString("callers"))
                : Map.of("OPNGW_CALLERS", VECTORS.getString("callers"), "OPNGW_MTLS", mode))
        .build();
  }

  // ---- a plain test peer: presents a directory's files and checks nothing ----

  private static List<byte[]> pem(Path file, String label) throws IOException {
    List<byte[]> out = new ArrayList<>();
    Matcher m = PEM.matcher(Files.readString(file));
    while (m.find()) {
      if (m.group(1).equals(label)) {
        out.add(Base64.getMimeDecoder().decode(m.group(2)));
      }
    }
    return out;
  }

  private static X509Certificate[] chain(Path dir) throws Exception {
    CertificateFactory f = CertificateFactory.getInstance("X.509");
    List<X509Certificate> out = new ArrayList<>();
    for (byte[] der : pem(dir.resolve("tls.crt"), "CERTIFICATE")) {
      out.add((X509Certificate) f.generateCertificate(new ByteArrayInputStream(der)));
    }
    return out.toArray(new X509Certificate[0]);
  }

  private static final class FixedKeys extends X509ExtendedKeyManager {
    private final X509Certificate[] chain;
    private final PrivateKey key;

    FixedKeys(Path dir) throws Exception {
      chain = chain(dir);
      key =
          KeyFactory.getInstance("EC")
              .generatePrivate(
                  new PKCS8EncodedKeySpec(pem(dir.resolve("tls.key"), "PRIVATE KEY").get(0)));
    }

    @Override
    public String[] getClientAliases(String t, Principal[] i) {
      return new String[] {"k"};
    }

    @Override
    public String chooseClientAlias(String[] t, Principal[] i, Socket s) {
      return "k";
    }

    @Override
    public String chooseEngineClientAlias(String[] t, Principal[] i, SSLEngine e) {
      return "k";
    }

    @Override
    public String[] getServerAliases(String t, Principal[] i) {
      return new String[] {"k"};
    }

    @Override
    public String chooseServerAlias(String t, Principal[] i, Socket s) {
      return "EC".equalsIgnoreCase(t) ? "k" : null;
    }

    @Override
    public String chooseEngineServerAlias(String t, Principal[] i, SSLEngine e) {
      return "EC".equalsIgnoreCase(t) ? "k" : null;
    }

    @Override
    public X509Certificate[] getCertificateChain(String alias) {
      return chain;
    }

    @Override
    public PrivateKey getPrivateKey(String alias) {
      return key;
    }
  }

  private static final class TrustAll extends X509ExtendedTrustManager {
    @Override
    public void checkClientTrusted(X509Certificate[] c, String a) {}

    @Override
    public void checkClientTrusted(X509Certificate[] c, String a, Socket s) {}

    @Override
    public void checkClientTrusted(X509Certificate[] c, String a, SSLEngine e) {}

    @Override
    public void checkServerTrusted(X509Certificate[] c, String a) {}

    @Override
    public void checkServerTrusted(X509Certificate[] c, String a, Socket s) {}

    @Override
    public void checkServerTrusted(X509Certificate[] c, String a, SSLEngine e) {}

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      return new X509Certificate[0];
    }
  }

  private static SSLContext plain(Path dir) throws Exception {
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(
        dir == null ? null : new KeyManager[] {new FixedKeys(dir)},
        new TrustManager[] {new TrustAll()},
        null);
    return context;
  }

  // ---- one connection: the server's handshake result ----

  private record Result(SSLSession session, Exception error) {}

  private static SSLServerSocket listen(SSLContext context, MtlsMode mode) throws IOException {
    SSLServerSocket server =
        (SSLServerSocket)
            context
                .getServerSocketFactory()
                .createServerSocket(0, 50, InetAddress.getLoopbackAddress());
    if (mode != null) {
      server.setSSLParameters(CallerIdentity.configureServer(server.getSSLParameters(), mode));
    }
    return server;
  }

  private static CompletableFuture<Result> serveOnce(SSLServerSocket server) {
    return CompletableFuture.supplyAsync(
        () -> {
          try (server;
              SSLSocket socket = (SSLSocket) server.accept()) {
            socket.setSoTimeout(10_000);
            try {
              socket.startHandshake();
            } catch (IOException e) {
              return new Result(null, e);
            }
            SSLSession session = socket.getSession();
            socket.getOutputStream().write("ok\n".getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            return new Result(session, null);
          } catch (IOException e) {
            return new Result(null, e);
          }
        });
  }

  private static Exception connect(SSLContext context, int port) {
    try (SSLSocket socket =
        (SSLSocket)
            context.getSocketFactory().createSocket(InetAddress.getLoopbackAddress(), port)) {
      socket.setSoTimeout(10_000);
      socket.startHandshake();
      try {
        socket.getInputStream().readAllBytes();
      } catch (IOException ignored) {
        // the server may refuse the certificate after the client's handshake is done (TLS 1.3)
      }
      return null;
    } catch (IOException e) {
      return e;
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("serverCases")
  void serverCase(JsonObject c) throws Exception {
    String mode = c.getString("mode");
    CallerIdentity id = identity(DIRS.resolve(c.getString("server")), mode);
    MtlsMode m = id.mtlsMode().orElseThrow();
    assertEquals(mode, m.name().toLowerCase(java.util.Locale.ROOT));
    SSLServerSocket server = listen(id.serverContext(), m);
    CompletableFuture<Result> result = serveOnce(server);
    JsonValue client = c.members().get("client");
    Path clientDir =
        client == null || client instanceof JsonNull ? null : DIRS.resolve(c.getString("client"));
    connect(plain(clientDir), server.getLocalPort());
    Result r = result.get(20, TimeUnit.SECONDS);
    String expect = c.getString("expect");
    if (expect.equals("refused")) {
      assertNotNull(r.error(), "handshake accepted");
      return;
    }
    if (r.error() != null) {
      fail("handshake: " + r.error());
    }
    if (expect.equals("unauthorized")) {
      RejectedException e = assertThrows(RejectedException.class, () -> id.peerCaller(r.session()));
      assertEquals("unauthorized", e.code());
      return;
    }
    Optional<Caller> peer = id.peerCaller(r.session());
    JsonObject want = c.getObject("peer");
    switch (want.getString("kind")) {
      case "none" -> assertTrue(peer.isEmpty(), () -> "peer " + peer);
      case "gateway" -> {
        assertEquals(want.getString("id"), peer.orElseThrow().id());
        assertTrue(peer.get().isGateway());
        assertEquals("", peer.get().component());
      }
      case "component" -> {
        Caller p = peer.orElseThrow();
        assertEquals(want.getString("id"), p.id());
        assertFalse(p.isGateway());
        assertEquals(VECTORS.getString("application"), p.application());
        assertEquals(VECTORS.getString("environment"), p.environment());
      }
      default -> fail("kind " + want.getString("kind"));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("clientCases")
  void clientCase(JsonObject c) throws Exception {
    SSLServerSocket server = listen(plain(DIRS.resolve(c.getString("server"))), null);
    CompletableFuture<Result> result = serveOnce(server);
    CallerIdentity id = identity(DIRS.resolve(c.getString("client")), null);
    Exception error = connect(id.clientContext(c.getString("component")), server.getLocalPort());
    result.get(20, TimeUnit.SECONDS);
    if (c.getString("expect").equals("ok")) {
      assertEquals(null, error);
    } else {
      assertNotNull(error, "handshake accepted");
    }
  }

  private static void copyIdentity(Path from, Path to, Instant mod) throws IOException {
    for (String name : new String[] {"tls.crt", "tls.key", "ca.pem"}) {
      Path target = to.resolve(name);
      Files.copy(from.resolve(name), target, StandardCopyOption.REPLACE_EXISTING);
      Files.setLastModifiedTime(target, FileTime.from(mod));
    }
  }

  private static String echo(SSLSocket socket, BufferedReader in, String text) throws IOException {
    OutputStream out = socket.getOutputStream();
    out.write((text + "\n").getBytes(StandardCharsets.US_ASCII));
    out.flush();
    return in.readLine();
  }

  @Test
  void rotationKeepsConnections(@TempDir Path dir) throws Exception {
    JsonObject r = VECTORS.getObject("rotation");
    copyIdentity(DIRS.resolve(r.getString("server")), dir, Instant.now().minusSeconds(3600));
    CallerIdentity serverId = identity(dir, null);
    SSLServerSocket server = listen(serverId.serverContext(), MtlsMode.REQUIRED);
    Thread acceptor =
        Thread.ofVirtual()
            .start(
                () -> {
                  try (server) {
                    while (true) {
                      Socket s = server.accept();
                      Thread.ofVirtual()
                          .start(
                              () -> {
                                try (s) {
                                  s.getInputStream().transferTo(s.getOutputStream());
                                } catch (IOException ignored) {
                                  // the client went away
                                }
                              });
                    }
                  } catch (IOException ignored) {
                    // closed
                  }
                });
    CallerIdentity client = identity(DIRS.resolve(r.getString("client")), null);
    String component = r.getString("component");
    // A context per connection: a resumed session would show the first certificate again.
    SSLSocket first =
        (SSLSocket)
            client
                .clientContext(component)
                .getSocketFactory()
                .createSocket(InetAddress.getLoopbackAddress(), server.getLocalPort());
    try (first) {
      BufferedReader firstIn =
          new BufferedReader(
              new InputStreamReader(first.getInputStream(), StandardCharsets.US_ASCII));
      assertEquals("before", echo(first, firstIn, "before"));
      assertArrayEquals(
          chain(DIRS.resolve(r.getString("server")))[0].getEncoded(),
          first.getSession().getPeerCertificates()[0].getEncoded());
      copyIdentity(DIRS.resolve(r.getString("renewed")), dir, Instant.now().plusSeconds(5));
      try (SSLSocket second =
          (SSLSocket)
              client
                  .clientContext(component)
                  .getSocketFactory()
                  .createSocket(InetAddress.getLoopbackAddress(), server.getLocalPort())) {
        BufferedReader secondIn =
            new BufferedReader(
                new InputStreamReader(second.getInputStream(), StandardCharsets.US_ASCII));
        assertEquals("renewed", echo(second, secondIn, "renewed"));
        assertArrayEquals(
            chain(DIRS.resolve(r.getString("renewed")))[0].getEncoded(),
            second.getSession().getPeerCertificates()[0].getEncoded());
      }
      assertEquals("still open", echo(first, firstIn, "still open"));
    } finally {
      server.close();
      acceptor.join(5000);
    }
  }

  @Test
  void modeAndHelpers() {
    assertTrue(identity(DIRS.resolve("pay"), null).mtlsMode().isEmpty());
    assertEquals(
        MtlsMode.REQUIRED, identity(DIRS.resolve("pay"), "required").mtlsMode().orElseThrow());
    ConfigurationException e =
        assertThrows(
            ConfigurationException.class,
            () -> identity(DIRS.resolve("pay"), "sometimes").mtlsMode());
    assertEquals("invalid", e.code());
    assertTrue(identity(DIRS.resolve("pay"), null).peerCaller(null).isEmpty());
    assertTrue(new Caller("spiffe://opngw/edge/n", "", "", "").isGateway());
    assertFalse(new Caller("spiffe://opngw/component/a/b/c", "a", "b", "c").isGateway());
    assertThrows(
        ConfigurationException.class, () -> identity(DIRS.resolve("pay"), null).clientContext(""));
  }

  @Test
  void httpsServerAndClient() throws Exception {
    CallerIdentity serverId = identity(DIRS.resolve("pay"), "required");
    HttpsServer server =
        HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.setHttpsConfigurator(
        new HttpsConfigurator(serverId.serverContext()) {
          @Override
          public void configure(HttpsParameters params) {
            params.setSSLParameters(
                CallerIdentity.configureServer(
                    getSSLContext().getDefaultSSLParameters(), MtlsMode.REQUIRED));
          }
        });
    server.createContext(
        "/",
        exchange -> {
          Optional<Caller> peer = serverId.peerCaller(((HttpsExchange) exchange).getSSLSession());
          byte[] body = peer.map(Caller::component).orElse("?").getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, body.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
          }
        });
    server.start();
    try {
      HttpClient client = identity(DIRS.resolve("api"), null).httpClient("pay");
      HttpResponse<String> res =
          client.send(
              HttpRequest.newBuilder(
                      URI.create("https://127.0.0.1:" + server.getAddress().getPort() + "/"))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(200, res.statusCode());
      assertEquals("api", res.body());
    } finally {
      server.stop(0);
    }
  }
}
