package com.opngw.sdk;

import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * The key and trust managers behind {@link CallerIdentity#serverContext()} and {@link
 * CallerIdentity#clientContext(String)}.
 */
final class Mtls {
  private static final String ALIAS = "opngw-";

  private Mtls() {}

  /** A context of {@code identity}: a server one without a component, else a client one. */
  static SSLContext context(CallerIdentity identity, String component) {
    identity.snapshot(); // fails early when the identity cannot be read
    try {
      SSLContext context = SSLContext.getInstance("TLS");
      context.init(
          new KeyManager[] {new Keys(identity)},
          new TrustManager[] {new Trust(identity, component)},
          null);
      return context;
    } catch (GeneralSecurityException e) {
      throw new ConfigurationException(
          "identity_unavailable", "mtls: no TLS context: " + e.getMessage(), 0, null, e);
    }
  }

  /**
   * Presents tls.crt and tls.key as they are at each handshake. The alias names the files' version,
   * so the key and the chain of one handshake always belong together.
   */
  static final class Keys extends X509ExtendedKeyManager {
    private final CallerIdentity identity;
    private final Map<String, CallerIdentity.Loaded> recent =
        new LinkedHashMap<>() {
          private static final long serialVersionUID = 1L;

          @Override
          protected boolean removeEldestEntry(Map.Entry<String, CallerIdentity.Loaded> eldest) {
            return size() > 4;
          }
        };

    Keys(CallerIdentity identity) {
      this.identity = identity;
    }

    private String current(String keyType) {
      if (keyType != null && !keyType.equalsIgnoreCase("EC")) {
        return null;
      }
      CallerIdentity.Loaded id;
      try {
        id = identity.snapshot();
      } catch (OpngwException e) {
        return null;
      }
      String alias = ALIAS + id.generation();
      synchronized (recent) {
        recent.put(alias, id);
      }
      return alias;
    }

    private String any(String[] keyTypes) {
      if (keyTypes == null) {
        return current(null);
      }
      for (String t : keyTypes) {
        String alias = current(t);
        if (alias != null) {
          return alias;
        }
      }
      return null;
    }

    private CallerIdentity.Loaded of(String alias) {
      synchronized (recent) {
        return alias == null ? null : recent.get(alias);
      }
    }

    @Override
    public String[] getClientAliases(String keyType, Principal[] issuers) {
      String alias = current(keyType);
      return alias == null ? null : new String[] {alias};
    }

    @Override
    public String chooseClientAlias(String[] keyTypes, Principal[] issuers, Socket socket) {
      return any(keyTypes);
    }

    @Override
    public String chooseEngineClientAlias(String[] keyTypes, Principal[] issuers, SSLEngine e) {
      return any(keyTypes);
    }

    @Override
    public String[] getServerAliases(String keyType, Principal[] issuers) {
      String alias = current(keyType);
      return alias == null ? null : new String[] {alias};
    }

    @Override
    public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
      return current(keyType);
    }

    @Override
    public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine e) {
      return current(keyType);
    }

    @Override
    public X509Certificate[] getCertificateChain(String alias) {
      CallerIdentity.Loaded id = of(alias);
      return id == null ? null : new X509Certificate[] {id.leaf(), id.inter()};
    }

    @Override
    public PrivateKey getPrivateKey(String alias) {
      CallerIdentity.Loaded id = of(alias);
      return id == null ? null : id.key();
    }
  }

  /**
   * Checks the peer's chain against ca.pem: clients (components and gateways) on a server context,
   * the named component on a client context.
   */
  static final class Trust extends X509ExtendedTrustManager {
    private final CallerIdentity identity;
    private final String component;

    Trust(CallerIdentity identity, String component) {
      this.identity = identity;
      this.component = component;
    }

    private void check(X509Certificate[] chain, boolean client) throws CertificateException {
      if (client != (component == null)) {
        throw new CertificateException("mtls: this context does not accept " + side(client));
      }
      try {
        identity.checkPeer(chain, client, component);
      } catch (OpngwException e) {
        throw new CertificateException(e.getMessage(), e);
      }
    }

    private static String side(boolean client) {
      return client ? "clients" : "servers";
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      check(chain, true);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      check(chain, true);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      check(chain, true);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      check(chain, false);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      check(chain, false);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      check(chain, false);
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      return new X509Certificate[0];
    }
  }
}
