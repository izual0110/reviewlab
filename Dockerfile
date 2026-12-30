FROM quay.io/fedora/fedora:45 AS clojure
RUN dnf install -y bash ca-certificates curl git tar gzip findutils procps-ng python3 fontconfig libstdc++ tzdata zlib rlwrap \
    && dnf clean all

COPY --from=eclipse-temurin:27-jdk /opt/java/openjdk /opt/java/openjdk
ENV JAVA_HOME=/opt/java/openjdk
ENV PATH="${JAVA_HOME}/bin:${PATH}"
RUN java --version && javac --version

ARG CLOJURE_VERSION=1.12.6.1673
RUN curl -fsSL -o /tmp/linux-install.sh \
      "https://github.com/clojure/brew-install/releases/download/${CLOJURE_VERSION}/linux-install.sh" \
    && cd /tmp \
    && bash linux-install.sh \
    && rm -f linux-install.sh \
    && clojure -Sdescribe

FROM clojure AS tools
RUN set -eu; \
    case "$(uname -m)" in \
      x86_64) arch=amd64; sha=017d945ab796fc47b72a155d3dd4d5d5377f898d2582a77c356d2a229239138f ;; \
      aarch64) arch=aarch64; sha=a7f3b2572906740bc6522d7b9fb3ec39880c7d1ecf2497611d2fec3c7d0384dd ;; \
      *) echo 'Unsupported clj-kondo architecture' >&2; exit 1 ;; \
    esac; \
    curl -fsSL -o /tmp/kondo.zip "https://github.com/clj-kondo/clj-kondo/releases/download/v2026.12.07/clj-kondo-2026.12.07-linux-${arch}.zip"; \
    echo "$sha  /tmp/kondo.zip" | sha256sum -c -; \
    python3 -m zipfile -e /tmp/kondo.zip /tmp/kondo; \
    install -m 0755 /tmp/kondo/clj-kondo /usr/local/bin/clj-kondo; \
    rm -rf /tmp/kondo /tmp/kondo.zip; \
    clj-kondo --version

RUN python3 -m venv /opt/semgrep \
    && /opt/semgrep/bin/pip install --no-cache-dir --only-binary=:all: semgrep==1.190.0 \
    && ln -s /opt/semgrep/bin/semgrep /usr/local/bin/semgrep \
    && semgrep --version --disable-version-check

FROM tools AS dev
RUN dnf install -y binutils docker-cli docker-compose \
    && dnf clean all
RUN git config --system --add safe.directory '/workspaces/*'

WORKDIR /workspaces
CMD ["sleep", "infinity"]

FROM tools AS checks
COPY --chmod=0644 checks/scan.sh /opt/scan.sh
# Create traversable directories before COPY applies the file-only mode 0644.
RUN command -v find && command -v cp && install -d -m 0755 /opt/kondo /opt/rules /opt/project/resources
COPY --chmod=0644 checks/debug.yaml /opt/rules/debug.yaml
ENV SEMGREP_SEND_METRICS=off SEMGREP_ENABLE_VERSION_CHECK=0
ENV CLJ_CONFIG=/opt/clojure-config CLJ_CACHE=/opt/classpath \
    CLJ_JVM_OPTS=-Duser.home=/opt/clojure-home
WORKDIR /opt/project
COPY --chmod=0644 deps.edn ./deps.edn
COPY --chmod=0644 resources/config.edn resources/logback.xml ./resources/
COPY --chmod=0644 checks/smoke.sh /opt/smoke.sh
RUN command -v git && command -v curl && command -v grep && \
    mkdir -p "$CLJ_CONFIG" "$CLJ_CACHE" /opt/clojure-home && \
    chown -R 65534:65534 "$CLJ_CONFIG" "$CLJ_CACHE" /opt/clojure-home && \
    ln -s /tmp/work/src src && ln -s /tmp/work/test test && \
    ln -s /tmp/work/resources/public resources/public && \
    ln -s /tmp data
# Resolve in the same non-writable project directory and as the same UID as at runtime.
USER 65534:65534
ENV HOME=/tmp
RUN test -r /opt/rules/debug.yaml && test -r resources/config.edn && test -r resources/logback.xml
RUN clojure -P -M:test && clojure -P -M:web
RUN --network=none clojure -Spath -M:test && clojure -Spath -M:web

RUN --network=none <<'EOF'
set -eu
mkdir /tmp/sample
cd /tmp/sample
mkdir src
echo '(ns sample)' > src/sample.clj
ln -s src/sample.clj link.clj
touch config.edn
status=0
sh /opt/scan.sh lint > /tmp/report || status=$?
test src/sample.clj -ef /tmp/input/src/sample.clj
test ! -e /tmp/input/link.clj && test ! -L /tmp/input/link.clj
test ! -e /tmp/input/config.edn
if [ "$status" -ne 0 ] || ! grep -q '"findings"' /tmp/report; then
    echo "clj-kondo self-test failed: exit=$status, expected 0 and findings" >&2
    cat /tmp/report >&2
    exit 1
fi
rm -r /tmp/input /tmp/report /tmp/sample
EOF

RUN --network=none <<'EOF'
set -eu
mkdir /tmp/sample
cd /tmp/sample
echo '(println "DEBUG" 42)' > sample.clj
status=0
sh /opt/scan.sh sast > /tmp/report || status=$?
if [ "$status" -ne 1 ] || ! grep -q '"reviewlab.debug-print"' /tmp/report; then
    echo "Semgrep self-test failed: exit=$status, expected 1 and reviewlab.debug-print" >&2
    cat /tmp/report >&2
    exit 1
fi
rm -r /tmp/input /tmp/report /tmp/sample
EOF

FROM clojure AS ai-deps
WORKDIR /agent
COPY ai-review/deps.edn ./
RUN clojure -Spath > classpath && mkdir lib && tr ':' '\n' < classpath | grep '\.jar$' | xargs cp -t lib

FROM eclipse-temurin:27-jre AS ai-review
WORKDIR /agent
COPY --from=ai-deps /agent/lib/ lib/
COPY ai-review/agent.clj src/review_contract.clj ./
USER 65534:65534
ENTRYPOINT ["java", "-Djdk.httpclient.disableRetryConnect=true", "-cp", ".:lib/*", "clojure.main", "-m", "agent"]

FROM clojure AS build
WORKDIR /build
COPY deps.edn build.clj ./
RUN clojure -P -T:build uber && clojure -P
COPY src/ src/
COPY resources/ resources/
RUN clojure -T:build uber

FROM eclipse-temurin:27-jre AS web
COPY --from=docker:29-cli /usr/local/bin/docker /usr/bin/docker
RUN apt-get update && apt-get install -y --no-install-recommends git curl \
    && rm -rf /var/lib/apt/lists/* \
    && command -v setpriv \
    && groupadd --gid 10001 reviewlab \
    && useradd --uid 10001 --gid reviewlab --create-home reviewlab \
    && install -d -o reviewlab -g reviewlab -m 0700 /app/data
WORKDIR /app
COPY --from=build /build/target/reviewlab.jar ./reviewlab.jar
ENV REVIEWLAB_MODE=production REVIEWLAB_PORT=8090
ENV HOME=/home/reviewlab
COPY --chmod=755 <<'EOF' /usr/local/bin/as-reviewlab
#!/bin/sh
set -eu
gid=$(stat -c %g /var/run/docker.sock)
exec setpriv --reuid=reviewlab --regid=reviewlab --groups="$gid" "$@"
EOF
HEALTHCHECK --interval=15s --start-period=30s --timeout=5s CMD as-reviewlab docker image inspect reviewlab-checks:local >/dev/null \
    && as-reviewlab curl --noproxy '*' --connect-to "127.0.0.1:$REVIEWLAB_PORT:$HOSTNAME:$REVIEWLAB_PORT" -fsS "http://127.0.0.1:$REVIEWLAB_PORT/" >/dev/null || exit 1
ENTRYPOINT ["as-reviewlab", "java", "--enable-native-access=ALL-UNNAMED", "-jar", "reviewlab.jar"]
