#!/usr/bin/env bash
# Test certificates of the caller identity vectors (opngw ADR-0162, addendum 2026-12-08), in
# testdata/identity/: an installation root (ECDSA P-384, signed with SHA-384 like opngw's), the
# "opngw workload CA" (P-256) and the components api and pay of one application in production,
# each as a component sees them (<component>/tls.crt = leaf + workload CA, tls.key = PKCS#8,
# ca.pem = root). foreign/ is a second hierarchy with the same names and an api leaf of its own.
# Everything is valid for about 100 years; the keys are test keys, never use them elsewhere.
#
# testdata/identity/mtls/ holds the certificates of the mTLS handshake cases (mtls.json, opngw
# ADR-0162 addendum "§3 in detail"), a hierarchy of its own so that it can be remade without
# touching the token vectors: `scripts/identity-vectors.sh mtls` rewrites only mtls/. Under one root
# it has the workload CA with the components api, pay and pay-renewed (pay's next certificate, for
# the rotation tests) and api-staging (another environment), and the tenant mTLS CA ("opngw tenant
# mTLS CA") with a gateway, an edge node (URI spiffe://opngw/gateway|edge/<node id>, clientAuth) and
# an API consumer without a URI. Component leaves carry serverAuth and clientAuth, gateway and edge
# leaves clientAuth only; api-serveronly (serverAuth only, like a certificate of the internal ACME
# server) and pay-clientonly (clientAuth only) test the extended key usage checks of the helpers.
# mtls/foreign/ is an api leaf of a second hierarchy. Every
# directory is laid out like OPNGW_IDENTITY_DIR (tls.crt with the intermediate, tls.key, ca.pem).
#
# Regenerating replaces every key, so the tokens in vectors.json must be made again afterwards:
#   OPNGW_WRITE_CALLER_VECTORS=1 go test -run TestWriteCallerVectors .
# writes the cases from Go and keeps the "signed-by-<language>" cases, which each SDK's signer
# produced once (sign for "pay" at the vectors' clock, see the sign test of each language) and
# which must be replaced by hand.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="$ROOT/testdata/identity"
APP="00000000-0000-0000-0000-000000000001"
ENVIRONMENT="production"
DAYS=36500
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

key() { openssl genpkey -algorithm EC -pkeyopt "ec_paramgen_curve:$2" -pkeyopt ec_param_enc:named_curve -out "$1" 2>/dev/null; }

export SAN="DNS:unused"
cat >"$WORK/ext.cnf" <<CNF
[req]
distinguished_name = dn
[dn]
[root]
basicConstraints = critical, CA:true
keyUsage = critical, keyCertSign, cRLSign
subjectKeyIdentifier = hash
[workload]
basicConstraints = critical, CA:true, pathlen:0
keyUsage = critical, keyCertSign, cRLSign
subjectKeyIdentifier = hash
authorityKeyIdentifier = keyid
[leaf]
basicConstraints = critical, CA:false
keyUsage = critical, digitalSignature
extendedKeyUsage = serverAuth, clientAuth
subjectKeyIdentifier = hash
authorityKeyIdentifier = keyid
subjectAltName = \${ENV::SAN}
[client]
basicConstraints = critical, CA:false
keyUsage = critical, digitalSignature
extendedKeyUsage = clientAuth
subjectKeyIdentifier = hash
authorityKeyIdentifier = keyid
subjectAltName = \${ENV::SAN}
[server]
basicConstraints = critical, CA:false
keyUsage = critical, digitalSignature
extendedKeyUsage = serverAuth
subjectKeyIdentifier = hash
authorityKeyIdentifier = keyid
subjectAltName = \${ENV::SAN}
CNF

# hierarchy <dir>: root.pem, workload-ca.pem and their keys in $WORK/<dir>
hierarchy() {
  local d="$WORK/$1"
  mkdir -p "$d"
  key "$d/root.key" P-384
  openssl req -new -x509 -key "$d/root.key" -sha384 -days "$DAYS" -subj "/CN=opngw root CA" \
    -extensions root -config "$WORK/ext.cnf" -out "$d/root.pem" 2>/dev/null
  key "$d/workload.key" P-256
  openssl req -new -key "$d/workload.key" -subj "/CN=opngw workload CA" -out "$d/workload.csr" 2>/dev/null
  openssl x509 -req -in "$d/workload.csr" -CA "$d/root.pem" -CAkey "$d/root.key" -set_serial "0x$(openssl rand -hex 16)" \
    -sha384 -days "$DAYS" -extfile "$WORK/ext.cnf" -extensions workload -out "$d/workload.pem" 2>/dev/null
}

# intermediate <hierarchy> <name> <common name>: a second intermediate under the hierarchy's root
intermediate() {
  local d="$WORK/$1"
  key "$d/$2.key" P-256
  openssl req -new -key "$d/$2.key" -subj "/CN=$3" -out "$d/$2.csr" 2>/dev/null
  openssl x509 -req -in "$d/$2.csr" -CA "$d/root.pem" -CAkey "$d/root.key" -set_serial "0x$(openssl rand -hex 16)" \
    -sha384 -days "$DAYS" -extfile "$WORK/ext.cnf" -extensions workload -out "$d/$2.pem" 2>/dev/null
}

# issue <hierarchy> <intermediate> <extensions> <common name> <SAN> <out dir>
issue() {
  local d="$WORK/$1" out="$6"
  mkdir -p "$out"
  key "$out/tls.key" P-256
  openssl req -new -key "$out/tls.key" -subj "/CN=$4" -out "$WORK/leaf.csr" 2>/dev/null
  SAN="$5" openssl x509 -req -in "$WORK/leaf.csr" -CA "$d/$2.pem" -CAkey "$d/$2.key" -set_serial "0x$(openssl rand -hex 16)" \
    -sha256 -days "$DAYS" -extfile "$WORK/ext.cnf" -extensions "$3" -out "$WORK/leaf.pem" 2>/dev/null
  cat "$WORK/leaf.pem" "$d/$2.pem" >"$out/tls.crt"
  cp "$d/root.pem" "$out/ca.pem"
}

# leaf <hierarchy> <component> <out dir> [environment] [extensions]
leaf() {
  local env="${4:-$ENVIRONMENT}"
  issue "$1" workload "${5:-leaf}" "$2" "URI:spiffe://opngw/component/$APP/$env/$2, DNS:$2, DNS:$2.$env.$APP.internal" "$3"
}

mtls() {
  local m="$OUT/mtls"
  rm -rf "$m"
  hierarchy mtls
  hierarchy mtls-foreign
  intermediate mtls tenant "opngw tenant mTLS CA"
  leaf mtls api "$m/api"
  leaf mtls pay "$m/pay"
  leaf mtls pay "$m/pay-renewed"
  leaf mtls api "$m/api-staging" staging
  leaf mtls api "$m/api-serveronly" "$ENVIRONMENT" server
  leaf mtls pay "$m/pay-clientonly" "$ENVIRONMENT" client
  issue mtls tenant client gateway "URI:spiffe://opngw/gateway/00000000-0000-0000-0000-00000000000a" "$m/gateway"
  issue mtls tenant client edge "URI:spiffe://opngw/edge/00000000-0000-0000-0000-00000000000b" "$m/edge"
  issue mtls tenant client consumer "DNS:consumer.example" "$m/consumer"
  leaf mtls-foreign api "$m/foreign"
  echo "mTLS certificates written to $m"
}

if [ "${1:-}" = "mtls" ]; then
  mtls
  exit 0
fi

rm -rf "$OUT/api" "$OUT/pay" "$OUT/foreign"
hierarchy opngw
hierarchy foreign
leaf opngw api "$OUT/api"
leaf opngw pay "$OUT/pay"
leaf foreign api "$OUT/foreign"
mtls
echo "certificates written to $OUT; now regenerate vectors.json (see the comment at the top)"
