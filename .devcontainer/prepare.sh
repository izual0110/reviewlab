#!/bin/sh
set -eu
cd "$1"
out=target/devcontainer
docker build --target podman-seccomp --output "type=local,dest=$out" .devcontainer

# Only trusted build inputs from checks/Dockerfile.dockerignore enter the images.
base=reviewlab-devtools:local
docker build --target dev -t "$base" .devcontainer
build() {
    docker build -f checks/Dockerfile --build-arg "BASE=$base" --target "$1" -t "$2" .
}
build runtime reviewlab-clojure:local
build lint reviewlab-kondo:local
build sast reviewlab-semgrep:local

# Load these into worker's private storage without exposing the Docker socket.
docker save -o "$out/checks.tar.tmp" reviewlab-clojure:local reviewlab-kondo:local reviewlab-semgrep:local
mv "$out/checks.tar.tmp" "$out/checks.tar"
