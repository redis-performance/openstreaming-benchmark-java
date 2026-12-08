FROM debian:trixie-slim AS build
RUN apt-get update && apt-get install -y --no-install-recommends \
    ca-certificates curl gcc libc6-dev make libssl-dev && rm -rf /var/lib/apt/lists/*
# First upstream commit implementing tls-groups. Read-only source download, no patches.
ARG REDIS_REF=78432ed8e48aba009721a15a88ea8f5c9597b8e5
RUN mkdir /src && curl -fsSL "https://codeload.github.com/redis/redis/tar.gz/${REDIS_REF}" \
    | tar -xz --strip-components=1 -C /src
RUN make -C /src -j2 BUILD_TLS=yes MALLOC=libc OPTIMIZATION=-O2 redis-server \
    && make -C /src -j2 BUILD_TLS=yes MALLOC=libc OPTIMIZATION=-O2 redis-cli
RUN printf '%s\n' "$REDIS_REF" > /src/revision.txt && gcc --version > /src/compiler.txt
FROM debian:trixie-slim
RUN apt-get update && apt-get install -y --no-install-recommends openssl libssl3t64 libatomic1 \
    && rm -rf /var/lib/apt/lists/*
COPY --from=build /src/src/redis-server /src/src/redis-cli /usr/local/bin/
COPY --from=build /src/revision.txt /src/compiler.txt /opt/
CMD ["sleep", "infinity"]
