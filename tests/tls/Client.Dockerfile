FROM maven:3.9-eclipse-temurin-25
# Earlier JDK 25 updates accept setNamedGroups but lack the hybrid group in JSSE.
RUN set -eu; \
    case "$(uname -m)" in \
      x86_64) arch=x64; digest=760f91b22c3efc9bd1b64ff950598231be82928cc807e30691a0e7a2995a62c0 ;; \
      aarch64) arch=aarch64; digest=c37879e0d08eeb1baa69fcbb7758cd455b7b1c0ceab1e2a136ccb1713c530984 ;; \
      *) echo "Unsupported fixture architecture: $(uname -m)" >&2; exit 1 ;; \
    esac; \
    curl -fsSL --retry 3 "https://github.com/adoptium/temurin25-binaries/releases/download/jdk-25.0.5.1%2B2/OpenJDK25U-jdk_${arch}_linux_hotspot_25.0.5.1_2.tar.gz" -o /tmp/jdk.tar.gz; \
    echo "$digest  /tmp/jdk.tar.gz" | sha256sum -c -; \
    mkdir /opt/tls-test-jdk; tar -xzf /tmp/jdk.tar.gz -C /opt/tls-test-jdk --strip-components=1; rm /tmp/jdk.tar.gz
ENV JAVA_HOME=/opt/tls-test-jdk
ENV PATH="$JAVA_HOME/bin:$PATH"
