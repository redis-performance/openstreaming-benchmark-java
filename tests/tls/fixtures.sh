#!/bin/sh
# Run INSIDE the disposable Redis container. OPENSSL must use OpenSSL 3.5+.
set -eu
cd /data
export OPENSSL_CONF=${OPENSSL_CONF:-/dev/null}
openssl=${OPENSSL:-openssl}
"$openssl" version > versions.txt
redis-server --version >> versions.txt
"$openssl" req -x509 -newkey rsa:2048 -nodes -keyout ca.key -out ca.crt -days 1 -subj /CN=osb-test-ca -addext basicConstraints=critical,CA:TRUE >/dev/null 2>&1
"$openssl" req -newkey rsa:2048 -nodes -keyout server.key -out server.csr -subj /CN=localhost >/dev/null 2>&1
printf 'subjectAltName=DNS:localhost,IP:127.0.0.1,IP:%s\nextendedKeyUsage=serverAuth\n' "$TLS_TEST_HOST" > server.ext
"$openssl" x509 -req -in server.csr -CA ca.crt -CAkey ca.key -CAcreateserial -out server.crt -days 1 -extfile server.ext >/dev/null 2>&1
printf 'subjectAltName=DNS:wrong.invalid\nextendedKeyUsage=serverAuth\n' > wrong.ext
"$openssl" x509 -req -in server.csr -CA ca.crt -CAkey ca.key -CAcreateserial -out wrong.crt -days 1 -extfile wrong.ext >/dev/null 2>&1
"$openssl" req -newkey rsa:2048 -nodes -keyout client.key -out client.csr -subj /CN=osb-client >/dev/null 2>&1
printf 'extendedKeyUsage=clientAuth\n' > client.ext
"$openssl" x509 -req -in client.csr -CA ca.crt -CAkey ca.key -CAcreateserial -out client.crt -days 1 -extfile client.ext >/dev/null 2>&1
"$openssl" pkcs12 -export -in client.crt -inkey client.key -certfile ca.crt -out client.p12 -passout pass:test-only
for spec in '6380 X25519 TLSv1.3 server.crt no' '6381 X25519MLKEM768 TLSv1.3 server.crt no' '6382 X25519 TLSv1.2 server.crt no' '6383 X25519 TLSv1.3 wrong.crt no' '6384 X25519MLKEM768 TLSv1.3 server.crt yes'; do
    set -- $spec
    cat > "$1.conf" <<CONFIG
bind 0.0.0.0
protected-mode no
port 0
tls-port $1
tls-cert-file /data/$4
tls-key-file /data/server.key
tls-ca-cert-file /data/ca.crt
tls-auth-clients $5
tls-protocols "$3"
tls-groups $2
tls-ciphersuites TLS_AES_128_GCM_SHA256
save ""
appendonly no
daemonize yes
pidfile /data/$1.pid
logfile /data/$1.log
CONFIG
    redis-server "$1.conf"
    # Wait for the daemon, and fail if it rejected a setting rather than passing vacuously.
    tries=0
    until [ -f "$1.pid" ]; do
        tries=$((tries + 1))
        if [ "$tries" -ge 30 ]; then cat "$1.log"; exit 1; fi
        sleep 0.1
    done
done
redis-server --bind 0.0.0.0 --protected-mode no --port 6379 --save '' --appendonly no --daemonize yes --pidfile /data/plain.pid --logfile /data/plain.log
for group in X25519 X25519MLKEM768; do
    port=6380
    if [ "$group" = X25519MLKEM768 ]; then port=6381; fi
    redis-cli --tls --cacert ca.crt -p "$port" CONFIG GET tls-groups tls-protocols tls-ciphersuites > "$group-restriction.txt"
    printf 'PING\r\n' | "$openssl" s_client -connect "127.0.0.1:$port" -servername localhost -verify_hostname localhost -verify_return_error -CAfile ca.crt -tls1_3 -groups "$group" -ciphersuites TLS_AES_128_GCM_SHA256 > "$group-handshake.txt" 2>&1
    grep 'TLSv1.3' "$group-handshake.txt"
    other=X25519MLKEM768
    if [ "$group" = X25519MLKEM768 ]; then other=X25519; fi
    if "$openssl" s_client -connect "127.0.0.1:$port" -CAfile ca.crt -tls1_3 -groups "$other" </dev/null > "$group-mismatch.txt" 2>&1; then
        echo "ERROR: mismatched group unexpectedly succeeded" >&2
        exit 1
    fi
done
