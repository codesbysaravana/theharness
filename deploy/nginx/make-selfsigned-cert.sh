#!/bin/bash
# Self-signed certificate for the box, until a domain points at it.
# Usage: make-selfsigned-cert.sh [dns name] [public ip]
set -eu
DIR=/etc/ssl/theharness
NAME=${1:-theharness.local}
IP=${2:-}
if [ -z "$IP" ]; then
    TOKEN=$(curl -s -X PUT --max-time 3 -H 'X-aws-ec2-metadata-token-ttl-seconds: 60' \
        http://169.254.169.254/latest/api/token || true)
    if [ -n "${TOKEN:-}" ]; then
        IP=$(curl -s --max-time 3 -H "X-aws-ec2-metadata-token: $TOKEN" \
            http://169.254.169.254/latest/meta-data/public-ipv4 || true)
    fi
fi
mkdir -p "$DIR"
SAN="DNS:$NAME"
if [ -n "${IP:-}" ]; then
    SAN="$SAN,IP:$IP"
fi
openssl req -x509 -nodes -newkey rsa:2048 -days 365 \
    -keyout "$DIR/theharness.key" -out "$DIR/theharness.crt" \
    -subj "/CN=$NAME" \
    -addext "subjectAltName=$SAN" \
    -addext "basicConstraints=critical,CA:FALSE" \
    -addext "keyUsage=critical,digitalSignature,keyEncipherment" \
    -addext "extendedKeyUsage=serverAuth" 2>/dev/null
chmod 600 "$DIR/theharness.key"
openssl x509 -in "$DIR/theharness.crt" -noout -subject -ext subjectAltName
