FROM quay.io/fedora/fedora:45 AS tools

RUN dnf install -y bash ca-certificates curl git tar gzip findutils procps-ng python3 fontconfig libstdc++ tzdata zlib binutils docker-cli docker-compose rlwrap \
        podman crun containers-common shadow-utils libcap util-linux \
    && dnf clean all

# Docker reads seccomp profiles on the client, before the dev container starts.
FROM tools AS profile
RUN python3 - <<'PY'
import json
from pathlib import Path

profile = json.loads(Path('/usr/share/containers/seccomp.json').read_text())
assert profile['defaultAction'] == 'SCMP_ACT_ERRNO'
# crun joins namespaces and sets the hostname inside the worker's user namespace.
for rule in profile['syscalls']:
    if rule.get('excludes', {}).get('caps') == ['CAP_SYS_ADMIN']:
        rule['names'] = [n for n in rule['names'] if n not in ('setns', 'sethostname')]
profile['syscalls'].append({'names': ['sethostname'], 'action': 'SCMP_ACT_ALLOW'})
Path('/seccomp.json').write_text(json.dumps(profile))
PY

FROM scratch AS podman-seccomp
COPY --from=profile /seccomp.json /seccomp.json

FROM tools AS dev
RUN groupadd --gid 1000 worker \
    && useradd --uid 1000 --gid worker --create-home worker \
    && grep -q '^worker:' /etc/subuid && grep -q '^worker:' /etc/subgid \
    && setcap cap_setuid=ep /usr/bin/newuidmap \
    && setcap cap_setgid=ep /usr/bin/newgidmap \
    && install -d -m 0700 -o worker -g worker /home/worker/.config /home/worker/.config/containers

# The outer cgroup is not delegated. Keep these defaults local to the worker.
COPY --chown=worker:worker <<'EOF' /home/worker/.config/containers/containers.conf
[containers]
cgroups = "disabled"
netns = "none"
[engine]
runtime = "crun"
cgroup_manager = "cgroupfs"
events_logger = "file"
EOF

COPY --chmod=0755 <<'EOF' /usr/local/bin/podman-rootless
#!/bin/sh
exec runuser -u worker -- env -i HOME=/home/worker USER=worker PATH=/usr/bin:/bin \
    XDG_RUNTIME_DIR=/run/user/1000 /usr/bin/podman --storage-driver=vfs --log-level=error "$@"
EOF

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

RUN git config --system --add safe.directory '/workspaces/*'

WORKDIR /workspaces
CMD ["sleep", "infinity"]
