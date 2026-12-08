#!/usr/bin/env bash
# Disposable local Docker integration test. Requires the project's existing Streams 0.3.0 jar.
set -euo pipefail
: "${STREAMS_JAR:?Set STREAMS_JAR to an existing redis-streams-java-0.3.0.jar}"
root=$(cd "$(dirname "$0")/../.." && pwd)
streams_jar=$(cd "$(dirname "$STREAMS_JAR")" && pwd)/$(basename "$STREAMS_JAR")
run_id="osb-tls-$$"
server="$run_id-server"
builder="$run_id-client"
cleanup() { docker rm -f "$builder" "$server" >/dev/null 2>&1 || true; }
trap cleanup EXIT
cd "$root"
mkdir -p target/tls-evidence
docker build -t osb-tls-fixture -f tests/tls/Dockerfile tests/tls
docker build -t osb-tls-client -f tests/tls/Client.Dockerfile tests/tls
docker run -d --name "$server" --tmpfs /data:exec,size=128m osb-tls-fixture
host=$(docker inspect -f '{{range.NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$server")
# No published ports: neither fixture nor client leaves the local Docker bridge.
docker run -d --name "$builder" --tmpfs /work:exec,size=1g --tmpfs /root/.m2:size=1g \
    --entrypoint sleep osb-tls-client infinity
cat tests/tls/fixtures.sh | docker exec -i "$server" sh -c 'cat > /data/fixtures.sh'
docker exec -e TLS_TEST_HOST="$host" "$server" sh /data/fixtures.sh
tar -cf - pom.xml src | docker exec -i "$builder" tar -C /work -xf -
cat "$streams_jar" | docker exec -i "$builder" sh -c 'cat > /work/streams.jar'
docker exec "$builder" mkdir /work/fixtures
docker exec "$server" tar -C /data -cf - ca.crt client.p12 | docker exec -i "$builder" tar -C /work/fixtures -xf -
docker exec -w /work "$builder" mvn -q install:install-file -Dfile=/work/streams.jar \
    -DgroupId=com.redis.streams -DartifactId=redis-streams-java -Dversion=0.3.0 -Dpackaging=jar
docker exec -w /work -e TLS_TEST_HOST="$host" "$builder" mvn -B package
# Export only non-secret evidence (never fixture private keys or client keystore).
docker exec "$server" sh -c 'cd /data && tar -cf - versions.txt *-restriction.txt *-handshake.txt *-mismatch.txt' \
    | tar -xf - -C target/tls-evidence
docker exec "$server" cat /opt/revision.txt > target/tls-evidence/redis-revision.txt
docker exec "$server" cat /opt/compiler.txt > target/tls-evidence/server-compiler.txt
docker exec "$builder" tar -C /work/target -cf - surefire-reports | tar -xf - -C target/tls-evidence
