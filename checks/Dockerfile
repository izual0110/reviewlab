ARG BASE
FROM ${BASE} AS base
USER 0:0
RUN command -v mkdir && command -v tar && command -v cat && test -x /bin/sh

FROM base AS runtime
ENV CLJ_CONFIG=/opt/clojure-config CLJ_CACHE=/opt/classpath \
    CLJ_JVM_OPTS=-Duser.home=/opt/clojure-home
WORKDIR /opt/project
COPY deps.edn ./deps.edn
COPY resources/logback.xml ./resources/logback.xml
COPY checks/smoke.sh /opt/smoke.sh
RUN command -v git && command -v curl && command -v grep && \
    mkdir -p "$CLJ_CONFIG" "$CLJ_CACHE" /opt/clojure-home && \
    chown -R 65534:65534 "$CLJ_CONFIG" "$CLJ_CACHE" /opt/clojure-home && \
    ln -s /tmp/work/src src && ln -s /tmp/work/test test && \
    ln -s /tmp/work/resources/public resources/public && \
    echo '{:web {:host "127.0.0.1" :port 8080} :workdir "/tmp/jobs" :storage {:path "/tmp/db"} :worker :podman :profiles ["clojure"] :analysis {:tests {:enabled true} :lint {:enabled true} :sast {:enabled true} :dast {:enabled true}} :execution {:profile "clojure" :timeout 300 :memory-mb 1024 :cpus 2} :retention {:source-days 1 :report-days 30} :review {:max-suggestions 5}}' > resources/config.edn
# Resolve in the same non-writable project directory and as the same UID as at runtime.
USER 65534:65534
ENV HOME=/tmp
RUN clojure -P -M:test && clojure -P -M:web
RUN --network=none clojure -Spath -M:test && clojure -Spath -M:web

FROM base AS scanner
COPY checks/scan.sh /opt/scan.sh
RUN command -v find && command -v ln && mkdir -p /opt/kondo
USER 65534:65534
ENV HOME=/tmp

FROM scanner AS lint
RUN --network=none mkdir /tmp/sample && cd /tmp/sample && echo '(ns sample)' > sample.clj && \
    sh /opt/scan.sh lint > /tmp/report && grep -q '"findings"' /tmp/report

FROM scanner AS sast
COPY checks/debug.yaml /opt/rules/debug.yaml
ENV SEMGREP_SEND_METRICS=off SEMGREP_ENABLE_VERSION_CHECK=0
RUN --network=none mkdir /tmp/sample && cd /tmp/sample && echo '(println "DEBUG" value)' > sample.clj && \
    (sh /opt/scan.sh sast > /tmp/report; test "$?" = 1) && grep -q '"reviewlab.debug-print"' /tmp/report
