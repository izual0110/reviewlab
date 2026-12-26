# Clojure worker images

The dev container uses `.devcontainer/prepare.sh` to build all three images
from its own freshly built tools image. Docker exports them on the host;
`podman-rootless load` imports them into the dedicated worker account. Checks
use `--pull=never`. Run `podman-rootless images` to verify the three local tags.

## Separate Docker worker

Build only from the root of a clean, reviewed Reviewlab revision, never from a PR checkout. Use BuildKit. `Dockerfile.dockerignore` limits the context to the trusted `deps.edn`, `resources/logback.xml`, scripts and rule. No application or test sources enter the build.

Supply three approved Linux image references **by digest** (`registry/repository@sha256:…`) in the variables below. Record the references, platform and trusted Git revision together for repeat builds. There are no default or floating base tags.

- `CLOJURE_BASE`: full Clojure CLI/JDK image with Git, curl and grep (project dev environment: CLI 1.12.6.1673, JDK 27).
- `KONDO_BASE`: clj-kondo CLI image.
- `SEMGREP_BASE`: Semgrep CLI image with `scan --no-rewrite-rule-ids` support.

Use bases with `/bin/sh`, `mkdir`, `cat`, and `tar`; scanners also need `find`, `ln` and `grep`. Example for Linux amd64, after setting the variables:

```sh
set -eu
build() {
    case "$1" in *@sha256:*) ;; *) echo 'Expected a pinned base digest' >&2; exit 2 ;; esac
    docker buildx build --load --platform linux/amd64 -f checks/Dockerfile \
        --build-arg "BASE=$1" --target "$2" -t "$3" .
}
build "$CLOJURE_BASE" runtime reviewlab-clojure:local
build "$KONDO_BASE" lint reviewlab-kondo:local
build "$SEMGREP_BASE" sast reviewlab-semgrep:local
```

Builds may fetch bases and resolve existing Maven dependencies. Use trusted artifact sources. Rebuild after changing `deps.edn`. The runtime prepares `:test` and `:web` in `/opt` and checks both classpaths without networking. Scanner builds check JSON output on synthetic input offline. The local tags are for the runner, not base version pins.

The worker reads `worker.edn` in its trusted working directory. The default `clojure` profile uses the three image tags above. Keep the runner's isolation, including a fresh `/tmp` tmpfs per check. Tests and web execute untrusted code; use a dedicated isolated worker.

- **Tests**: `clojure -M:test`, normal `clojure.test` text and process status. Only `src`, `test` and `resources/public` are linked from `/tmp/work` into the trusted project. Archive aliases and classpath caches are not used.
- **Lint**: clj-kondo JSON (`findings`, `summary`), built-in defaults, rule IDs in `findings[].type`. No custom lint rules.
- **SAST**: Semgrep native JSON (`results`, `errors`), only `results[].check_id = reviewlab.debug-print`. This text pattern flags `(println "DEBUG" value)` and can match comments. Findings return exit 1. No registry rules or active probes.
- **DAST**: `clojure -M:web` with temporary storage, then curl GET `http://127.0.0.1:8080/` with startup retries, no proxy or redirects. Raw HTTP response headers and exit status: require 200, nonempty `Content-Security-Policy` and `X-Content-Type-Options: nosniff`. No rule IDs.

Scanners hard-link only regular `.clj`, `.cljs` and `.cljc` files into a clean tree on the same tmpfs, preserving relative paths. No checkout config or ignore files are loaded. Scanner stderr is suppressed because the runner merges streams. Check exit status too: tool failures may yield no JSON, and the runner truncates combined output at 64 KiB.
