package opngw

import (
	"bytes"
	"crypto/tls"
	"crypto/x509"
	"net/http"
	"slices"
	"strings"
	"time"
)

// mTLS between the components of an application (opngw ADR-0162 §3, addendum 2026-12-08): a
// component with components.<c>.mtls gets OPNGW_MTLS=optional|required, its server presents the
// identity of OPNGW_IDENTITY_DIR and checks client certificates against ca.pem; its siblings see
// "tls": true in OPNGW_COMPONENTS and call it with their own certificate. The files are re-read
// for every new handshake when they change, so a renewed certificate never drops a connection.

// MTLSMode is the value of OPNGW_MTLS.
type MTLSMode string

const (
	// MTLSOff is an unset OPNGW_MTLS: plain HTTP, no server helper.
	MTLSOff MTLSMode = ""
	// MTLSOptional asks for a client certificate and accepts a handshake without one.
	MTLSOptional MTLSMode = "optional"
	// MTLSRequired refuses a handshake without a client certificate.
	MTLSRequired MTLSMode = "required"

	mtlsVariable     = "OPNGW_MTLS"
	gatewayIDPrefix  = "spiffe://opngw/gateway/"
	edgeIDPrefix     = "spiffe://opngw/edge/"
	tenantMTLSPrefix = "opngw tenant mtls"
)

// IsGateway reports whether the caller is one of the tenant's gateways (a certificate of the
// tenant mTLS CA with the URI spiffe://opngw/gateway/<node> or spiffe://opngw/edge/<node>), as
// [PeerCaller] returns it; its Application, Environment and Component are empty then.
func (c Caller) IsGateway() bool {
	return strings.HasPrefix(c.ID, gatewayIDPrefix) || strings.HasPrefix(c.ID, edgeIDPrefix)
}

// MTLS returns OPNGW_MTLS: [MTLSOff] when unset, else optional or required; any other value is
// an [Error] of the category [ErrConfiguration] with the code invalid.
func MTLS() (MTLSMode, error) { return callerIdentity().MTLSMode() }

// MTLSServerConfig is [CallerIdentity.ServerTLSConfig] for the identity in OPNGW_IDENTITY_DIR and
// the mode in OPNGW_MTLS; an unset OPNGW_MTLS is an [Error] of the category [ErrConfiguration].
func MTLSServerConfig() (*tls.Config, error) {
	mode, err := MTLS()
	if err != nil {
		return nil, err
	}
	if mode == MTLSOff {
		return nil, newError("", "invalid", mtlsVariable+" is not set: this component serves plain HTTP", ErrConfiguration)
	}
	return callerIdentity().ServerTLSConfig(mode)
}

// MTLSClientConfig is [CallerIdentity.ClientTLSConfig] for the identity in OPNGW_IDENTITY_DIR.
func MTLSClientConfig(component string) (*tls.Config, error) {
	return callerIdentity().ClientTLSConfig(component)
}

// MTLSHTTPClient is [CallerIdentity.HTTPClient] for the identity in OPNGW_IDENTITY_DIR.
func MTLSHTTPClient(component string) (*http.Client, error) {
	return callerIdentity().HTTPClient(component)
}

// PeerCaller is [CallerIdentity.PeerCaller] for the identity in OPNGW_IDENTITY_DIR.
func PeerCaller(state *tls.ConnectionState) (*Caller, error) {
	return callerIdentity().PeerCaller(state)
}

// MTLSMode returns OPNGW_MTLS as this identity's LookupEnv sees it; see [MTLS].
func (c *CallerIdentity) MTLSMode() (MTLSMode, error) {
	v, _ := c.lookupEnv(mtlsVariable)
	switch MTLSMode(strings.TrimSpace(v)) {
	case MTLSOff:
		return MTLSOff, nil
	case MTLSOptional:
		return MTLSOptional, nil
	case MTLSRequired:
		return MTLSRequired, nil
	}
	return MTLSOff, newError("", "invalid", mtlsVariable+": must be optional or required, not "+v, ErrConfiguration)
}

// ServerTLSConfig returns a server configuration (TLS 1.2 or newer) that presents tls.crt and
// tls.key, asks for a client certificate ([MTLSOptional]) or requires one ([MTLSRequired]), and
// accepts a client certificate only when its chain leads to ca.pem through the workload CA (a
// component, with its SPIFFE ID) or through the tenant mTLS CA (a gateway, with
// spiffe://opngw/gateway|edge/<node>), and only when its extended key usage contains clientAuth.
// Every new handshake uses the files as they are then, so a
// renewed certificate takes effect without touching established connections. Use it with
// [http.Server.TLSConfig], [tls.Listen] or gRPC's credentials.NewTLS, and [CallerIdentity.PeerCaller]
// to learn who called.
func (c *CallerIdentity) ServerTLSConfig(mode MTLSMode) (*tls.Config, error) {
	auth := tls.RequestClientCert
	switch mode {
	case MTLSOptional:
	case MTLSRequired:
		auth = tls.RequireAnyClientCert
	default:
		return nil, newError("", "invalid", "mtls: mode must be optional or required", ErrConfiguration)
	}
	if _, err := c.tlsCertificate(); err != nil {
		return nil, err
	}
	return &tls.Config{
		MinVersion: tls.VersionTLS12,
		ClientAuth: auth,
		GetCertificate: func(*tls.ClientHelloInfo) (*tls.Certificate, error) {
			return c.tlsCertificate()
		},
		VerifyPeerCertificate: func(raw [][]byte, _ [][]*x509.Certificate) error {
			if len(raw) == 0 {
				return nil // optional; RequireAnyClientCert refused it before
			}
			_, err := c.checkPeer(raw, true, "")
			return err
		},
	}, nil
}

// ClientTLSConfig returns a client configuration for the sibling component of that name: it
// presents tls.crt and tls.key (re-read for new connections when they change), trusts only
// ca.pem and accepts the server only with a chain through the workload CA, the component's
// name among its DNS names and serverAuth in its extended key usage. Pass it to an [http.Transport], [tls.Dial] or gRPC's
// credentials.NewTLS.
func (c *CallerIdentity) ClientTLSConfig(component string) (*tls.Config, error) {
	if component == "" {
		return nil, newError("", "invalid", "mtls: the component name is empty", ErrConfiguration)
	}
	if _, err := c.tlsCertificate(); err != nil {
		return nil, err
	}
	return &tls.Config{
		MinVersion: tls.VersionTLS12,
		ServerName: component,
		// The chain and the name are checked by VerifyConnection against ca.pem as it is now.
		InsecureSkipVerify: true, //nolint:gosec
		VerifyConnection: func(state tls.ConnectionState) error {
			raw := make([][]byte, len(state.PeerCertificates))
			for i, cert := range state.PeerCertificates {
				raw[i] = cert.Raw
			}
			_, err := c.checkPeer(raw, false, component)
			return err
		},
		GetClientCertificate: func(*tls.CertificateRequestInfo) (*tls.Certificate, error) {
			return c.tlsCertificate()
		},
	}, nil
}

// HTTPClient returns an HTTP client that calls the sibling component of that name over mTLS
// (HTTP/2 when the server offers it), e.g. client.Get(component.URL + "/v1/pay") with the
// component from [LookupComponent], whose URL is https:// when its Component.TLS is set.
func (c *CallerIdentity) HTTPClient(component string) (*http.Client, error) {
	cfg, err := c.ClientTLSConfig(component)
	if err != nil {
		return nil, err
	}
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.TLSClientConfig = cfg
	transport.ForceAttemptHTTP2 = true
	return &http.Client{Transport: transport}, nil
}

// PeerCaller returns who is on the other end of a connection the [CallerIdentity.ServerTLSConfig]
// accepted (r.TLS of an HTTP request, tls.Conn.ConnectionState()): nil without a client
// certificate; a gateway ([Caller.IsGateway]); or a component, admitted by OPNGW_CALLERS as in
// [CallerIdentity.Verify]. A component not among the callers, and a certificate the server
// configuration would not accept, are an [Error] of the category [ErrRejected] with the code
// unauthorized.
func (c *CallerIdentity) PeerCaller(state *tls.ConnectionState) (*Caller, error) {
	if state == nil || len(state.PeerCertificates) == 0 {
		return nil, nil
	}
	raw := make([][]byte, len(state.PeerCertificates))
	for i, cert := range state.PeerCertificates {
		raw[i] = cert.Raw
	}
	caller, err := c.checkPeer(raw, true, "")
	if err != nil {
		return nil, err
	}
	if caller.IsGateway() {
		return &caller, nil
	}
	text, _ := c.lookupEnv(callersVariable)
	patterns, err := ParseCallers(text)
	if err != nil {
		return nil, err
	}
	if patterns == nil {
		return nil, mtlsRefused(callersVariable + " is not set")
	}
	if !callerAllowed(patterns, caller.ID) {
		return nil, mtlsRefused(caller.ID + " is not among the callers")
	}
	return &caller, nil
}

func mtlsRefused(reason string) *Error {
	return newError("", "unauthorized", "mtls: "+reason, ErrRejected)
}

// tlsCertificate returns tls.crt and tls.key as they are now.
func (c *CallerIdentity) tlsCertificate() (*tls.Certificate, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	id, err := c.load()
	if err != nil {
		return nil, err
	}
	if id.keyErr != nil {
		return nil, id.keyErr
	}
	if !id.key.PublicKey.Equal(id.leaf.PublicKey) {
		return nil, unavailable("tls.key does not belong to tls.crt in %s", c.dir)
	}
	return &tls.Certificate{Certificate: id.chain, PrivateKey: id.key, Leaf: id.leaf}, nil
}

// checkPeer checks a presented chain (leaf first, then its intermediate) against ca.pem: a
// component through the workload CA; with client, also a gateway through the tenant mTLS CA;
// with a server name, the leaf must carry it as a DNS name. The leaf's extended key usage must
// contain clientAuth (client) or serverAuth (a server).
func (c *CallerIdentity) checkPeer(raw [][]byte, client bool, serverName string) (Caller, error) {
	if len(raw) < 2 {
		return Caller{}, mtlsRefused("the peer must present its certificate and the intermediate")
	}
	leaf, err := x509.ParseCertificate(raw[0])
	if err != nil {
		return Caller{}, mtlsRefused("the peer's certificate is not valid")
	}
	inter, err := x509.ParseCertificate(raw[1])
	if err != nil {
		return Caller{}, mtlsRefused("the peer's intermediate is not valid")
	}
	c.mu.Lock()
	id, err := c.load()
	c.mu.Unlock()
	if err != nil {
		return Caller{}, err
	}
	if !inter.BasicConstraintsValid || !inter.IsCA {
		return Caller{}, mtlsRefused("the intermediate is no CA")
	}
	trusted := false
	for _, root := range id.roots {
		if bytes.Equal(inter.RawIssuer, root.RawSubject) && checkCertSignature(inter, root) == nil {
			trusted = true
			break
		}
	}
	if !trusted {
		return Caller{}, mtlsRefused("the chain does not lead to the installation root")
	}
	if !bytes.Equal(leaf.RawIssuer, inter.RawSubject) || checkCertSignature(leaf, inter) != nil {
		return Caller{}, mtlsRefused("the certificate is not signed by the intermediate")
	}
	// Extended key usage: a client certificate must name clientAuth, a server certificate
	// serverAuth (gateway leaves carry clientAuth only, server-profile leaves serverAuth only).
	usage, role := x509.ExtKeyUsageServerAuth, "server's certificate does not allow serverAuth"
	if client {
		usage, role = x509.ExtKeyUsageClientAuth, "client's certificate does not allow clientAuth"
	}
	if !slices.Contains(leaf.ExtKeyUsage, usage) {
		return Caller{}, mtlsRefused("the " + role)
	}
	now := c.now()
	for _, cert := range []*x509.Certificate{leaf, inter} {
		if now.Before(cert.NotBefore) || now.After(cert.NotAfter) {
			return Caller{}, mtlsRefused("a certificate is not valid now (" + now.UTC().Format(time.RFC3339) + ")")
		}
	}
	switch {
	case inter.Subject.CommonName == workloadCAName:
		caller, ok := certComponentID(leaf)
		if !ok {
			return Caller{}, mtlsRefused("the certificate names no component")
		}
		if serverName != "" && !slices.Contains(leaf.DNSNames, serverName) {
			return Caller{}, mtlsRefused("the server's certificate is not for " + serverName)
		}
		return caller, nil
	case client && strings.HasPrefix(strings.ToLower(inter.Subject.CommonName), tenantMTLSPrefix):
		if gw, ok := certGatewayID(leaf); ok {
			return Caller{ID: gw}, nil
		}
		return Caller{}, mtlsRefused("the tenant certificate names no gateway")
	}
	return Caller{}, mtlsRefused("the intermediate is neither the workload CA nor the tenant mTLS CA")
}

// certGatewayID returns the leaf's only URI when it is spiffe://opngw/gateway|edge/<node>.
func certGatewayID(cert *x509.Certificate) (string, bool) {
	if len(cert.URIs) != 1 {
		return "", false
	}
	u := cert.URIs[0].String()
	for _, prefix := range []string{gatewayIDPrefix, edgeIDPrefix} {
		if node, ok := strings.CutPrefix(u, prefix); ok && node != "" && !strings.Contains(node, "/") {
			return u, true
		}
	}
	return "", false
}
