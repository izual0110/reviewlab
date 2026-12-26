# Reviewlab

A Clojure CLI proof of concept for inline GitHub pull request suggestions.
See [the specification](spec/SPEC.md) for the target behavior.

`reviewer/added-lines` extracts numbered additions from a unified patch.
`reviewer/suggestions` checks one file for missing spaces after `;;`.
`reviewer/review` groups comments into one `COMMENT` review or returns `nil`
when there are no comments.

The CLI currently reads an open PR and its files and prints `files=N`.
It does not publish a review. Set `GITHUB_TOKEN` in the environment using
a repository-scoped token with Pull requests read access.

```sh
clojure -M -m reviewer https://github.com/owner/repo/pull/42
```

## Local web UI

From the project root, run `clojure -M:web` (JDK 21+) and open
[http://127.0.0.1:8080](http://127.0.0.1:8080). Stop with Ctrl+C.

The `:web` section of `resources/config.edn` sets the listener to `0.0.0.0:8080` for Docker.
The dev container publishes it only on the host's `127.0.0.1`. If you change the
port, update both sides of `--publish` in `.devcontainer/devcontainer.json` and
rebuild. For use outside Docker, set `:host` to `"127.0.0.1"` first.

Use `127.0.0.1:8080` in the browser. The server rejects `localhost` and the
container IP in the `Host` header with HTTP 403. To check the container's
network interface while keeping the expected `Host`, run inside the container:

```sh
curl --noproxy '*' --max-time 5 --connect-to 127.0.0.1:8080:"$HOSTNAME":8080 -sS -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8080/
```

Expect `200`. If this works but the host cannot connect, check `docker port`
on the host and rebuild the dev container if the mapping is missing.

### Review queue

1. Set `GITHUB_TOKEN` on the server. Use a repository-scoped token with Contents
   read and Pull requests read access. Publishing also requires Pull requests
   write access. The token goes to the GitHub API and the HTTPS Git fetch from
   `github.com`. It is not passed to the browser or in the check environment.
2. Select **Add to queue**. Rootless Podman starts enabled checks automatically.
   Only in local mode, the job waits for a decision before
   running any enabled checks. Verify the PR and head SHA, then select **Run
   local checks** only for trusted code. **Skip checks** runs only built-in diff
   analysis, without checkout. The server checks both SHAs again and fetches
   the exact head into `:workdir/<job-id>/source` for checks. If the ref moved,
   queue the PR again. Submodules and Git LFS objects are not downloaded.
3. Select a job in **History** to inspect checks, logs, files and suggested fixes.
   A `ready` job has finished analysis; individual checks can still have failed
   or been unavailable. On added `.clj`, `.cljs` and `.cljc` lines the built-in
   rule suggests `;;TODO` → `;; TODO` (also possible in multiline strings).
   For a matching clj-kondo `unused-binding` location on a simple single-argument
   `defn` line, Reviewlab suggests prefixing the unused argument with `_`.
   It never uses a tool's message as replacement code. Other findings are advisory.
4. **Approve** asks for confirmation, checks the preview, existing comments and
   both SHAs again, then posts one `COMMENT` review. It does not approve the PR,
   apply changes, or send check logs. If the outcome is unknown, check GitHub
   before queueing another review.

RocksDB stores job status, timestamps, revisions, file metadata, settings, check
results, suggestions and publication state. After restart, queued work resumes;
interrupted analysis is marked failed and interrupted publication is marked
unknown. Raw check output is in `:workdir/<job-id>/reports/<check>.json` and
is loaded on demand. The queue checks expiration on startup and hourly, between
jobs. New jobs retain source for one day and reports for 30 days by default,
measured from completion. These periods are captured when analysis starts.
Older layouts are not deleted. RocksDB retains history, normalized findings and
suggestions even after cleanup. Protect both directories as sensitive data.

In **Settings**, choose a repository or type `owner/repo`. Opening Settings lists
repositories accessible to `GITHUB_TOKEN`, including private names, alongside
review history and saved repositories. Manual entry works without GitHub access.

**Settings** controls the maximum number of suggestions per repository (default
five). The limit applies before filtering existing comments, so rerunning the same
analysis does not publish the next batch. Skipped items include eligible files
without a patch and findings over the limit. All four checks are enabled by default. Saved repository settings override these defaults.

### Logs

`clojure.tools.logging` uses SLF4J and Logback. `clojure -M:web` writes to
`data/logs/reviewlab.log` and `clojure -M:worker` to `data/logs/worker.log`,
relative to each process's working directory. Logback creates the directory,
rotates files daily (UTC) or at 10 MB, and keeps up to 14 days of compressed
archives (100 MB per service). Logs also go to stderr; worker stdout is reserved
for JSON. Tests use stderr only. The default level is `INFO`. Use `LOG_LEVEL=DEBUG clojure -M:web`
for container diagnostics. To change just one namespace, add
`<logger name="worker" level="DEBUG"/>` before `<root>` in `resources/logback.xml`.
Filter by `job=<id>` to follow a review. Raw check output stays in the job reports.

### Check runner

The default `:worker :podman` in `resources/config.edn` runs each check in a fresh
rootless Podman container. Only the Git archive goes to the check, not the
workspace, credentials or database. No Docker socket is mounted. There is no
fallback to local execution.

Rebuild the dev container from a trusted checkout. The host needs `sh` and
Docker with BuildKit. `.devcontainer/prepare.sh` builds the check images and
exports them to `target/devcontainer/checks.tar`. On creation the container
loads them into the `worker` user's Podman storage. Check with `podman-rootless images`.
Recreate the container after changing the images or `deps.edn`. Restart the web
server after changing `:worker` and queue a new job; old waiting jobs retain
their original mode.

**Isolation limits:** nested mounts require the outer dev container to run
without Docker's default AppArmor profile. The seccomp profile stays active.
The outer container has a shared 4 GiB memory limit and a 1024-process limit.
Nested Podman has no delegated cgroup. It limits time and processes, not CPU or
memory per check. For hostile code, use a separate worker VM.

### Optional local checks

Setting `:worker :local` in `resources/config.edn` runs `:local` commands from the
server's `worker.edn` directly in the checked-out PR. No Docker or Podman needed.
**Trusted revisions only:** checks share the server user's filesystem access,
network and permissions, including access to mounted files, other processes and
potentially credentials. A dev container does not separate them from Reviewlab.
The child environment only inherits `PATH`, `HOME`, `LANG` and `JAVA_HOME`.
Timeouts and the 64 KiB output cap apply; per-check CPU and RAM limits do not.

- Tests use `clojure -M:test` and the PR's own aliases. Dependencies may be
  downloaded. Checks share a working tree and can change it.
- The dev container includes `clj-kondo` and `semgrep`. Outside the container,
  put both on PATH for lint and SAST. A missing tool is
  reported as `unavailable`. The local Semgrep rule is `checks/debug.yaml`.
- The local HTTP smoke check targets Reviewlab-compatible projects. It starts
  a temporary app with a fresh database on a loopback port chosen by the OS.
  It does not contact the running server on port 8080.

### Optional Docker worker

For untrusted PRs use a separate isolated VM and do not mount the Docker socket
in the web container. The worker needs Docker CLI, Docker Engine and the
[prebuilt check images](checks/README.md). To run the Docker worker on the same
machine instead, set `:worker ["clojure" "-M:worker"]`.

1. Install a trusted copy of `deps.edn`, `worker.edn`, `src/worker.clj`, `resources/logback.xml`, the
   Clojure CLI and JDK 21+ on the VM. Run `clojure -P -M:worker` from that
   directory and build the images there. Keep GitHub credentials, the database
   and the server workdir off the VM. The VM receives the repository snapshot.
2. Configure an SSH account restricted to a forced command that changes into the
   trusted worker directory and runs `exec clojure -M:worker`. Disable forwarding,
   PTY and interactive shells. Verify the VM host key before use. Keep stdout
   reserved for the result. Use a dedicated credential, not agent forwarding.
3. In the server's `resources/config.edn`, set `:worker ["ssh" "-T" "-o" "BatchMode=yes"
   "-o" "StrictHostKeyChecking=yes" "reviewlab-vm"]` using your SSH host alias.
   Restart the web service. The server sends one JSON header with a check name,
   profile and resource limits followed by the Git archive on stdin. The worker
   returns one bounded JSON result. No shell commands are taken from a PR or UI.

Only `worker.edn` selects images, commands and hard timeouts. The `clojure`
profile uses the trusted Reviewlab classpath for tests, clj-kondo for lint,
Semgrep with a local example rule, and a passive loopback HTTP smoke test for
CSP and `nosniff`. This is not comprehensive security testing. Other projects
need their own trusted profile and preloaded dependencies.

Each check gets a fresh nonroot container with no external network, host mounts
or image pulls. The root is read-only with 256 MiB of temporary space. Docker defaults
to 1024 MiB RAM and two CPUs. The lower of the job and worker timeouts applies.
Output is capped at 64 KiB. Invalid or truncated scanner JSON is not a clean
result. Missing runtimes or images produce `unavailable`, never a host fallback.

Use only on a trusted local machine. There is no user authentication. Do not
expose the server over a network. The server holds the RocksDB lock while running.

## Configuration

`resources/config.edn` defines a shared `:workdir` for repository checkouts and
analysis, a separate RocksDB directory (`:storage :path`), and defaults for
analysis and review. Paths are relative to the process working directory.
The read-only PR command does not clone repositories, run scanners or open
the database. To manage repository settings from the REPL:

```clojure
(require '[config :as config])
(let [defaults (config/load-config)]
  (with-open [db (config/open-db defaults)]
    (config/save! db "owner/repo" {:review {:max-suggestions 3}})
    (config/for-repo db defaults "owner/repo")))
```

Opening the database creates both directories. `save!` replaces the repository's
EDN overrides; use `{}` to restore defaults. Only analysis flags, the review
limit, execution limits, allowed profile and retention can be overridden.
Keep `GITHUB_TOKEN` in the server environment.

On JDK 24+, RocksDB JNI can trigger a native access warning. To explicitly
allow native access for classpath libraries in the test process, run
`clojure -J--enable-native-access=ALL-UNNAMED -M:test`.

## Development

Run the tests with the Clojure CLI and a JDK. No GitHub token is needed.

```sh
clojure -M:test
```

Start nREPL with CIDER middleware on `127.0.0.1:5000`:

```sh
clojure -M:repl
```

Build and run the standalone CLI:

```sh
clojure -T:build uber
java -jar target/reviewlab.jar https://github.com/owner/repo/pull/42
```
