#!/usr/bin/env bash
# Test certificates of the caller identity vectors (opngw ADR-0162, addendum 2026-12-08), in
# testdata/identity/: an installation root (ECDSA P-384, signed with SHA-384 like opngw's), the
# "opngw workload CA" (P-256) and the components api and pay of one application in production,
# each as a component sees them (<component>/tls.crt = leaf + workload CA, tls.key = PKCS#8,
# ca.pem = root). foreign/ is a second hierarchy with the same names and an api leaf of its own.
# Everything is valid for about 100 years; the keys are test keys, never use them elsewhere.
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

# leaf <hierarchy> <component> <out dir>
leaf() {
  local d="$WORK/$1" out="$3"
  mkdir -p "$out"
  key "$out/tls.key" P-256
  openssl req -new -key "$out/tls.key" -subj "/CN=$2" -out "$WORK/leaf.csr" 2>/dev/null
  SAN="URI:spiffe://opngw/component/$APP/$ENVIRONMENT/$2, DNS:$2" \
    openssl x509 -req -in "$WORK/leaf.csr" -CA "$d/workload.pem" -CAkey "$d/workload.key" -set_serial "0x$(openssl rand -hex 16)" \
      -sha256 -days "$DAYS" -extfile "$WORK/ext.cnf" -extensions leaf -out "$WORK/leaf.pem" 2>/dev/null
  cat "$WORK/leaf.pem" "$d/workload.pem" >"$out/tls.crt"
  cp "$d/root.pem" "$out/ca.pem"
}

rm -rf "$OUT/api" "$OUT/pay" "$OUT/foreign"
hierarchy opngw
hierarchy foreign
leaf opngw api "$OUT/api"
leaf opngw pay "$OUT/pay"
leaf foreign api "$OUT/foreign"
echo "certificates written to $OUT; now regenerate vectors.json (see the comment at the top)"
