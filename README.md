# Reviewlab

A Clojure web application for checking GitHub repositories and pull requests.
Publish inline suggestions on a PR or open a new PR with selected fixes. See the [specification](spec/SPEC.md).

## Deployment on a dedicated VM

Verify the [deployment requirements](spec/SPEC.md#interfaces-and-trust-boundary)
before running checks. Compose does not provision or isolate the VM.

Use a single-purpose Linux VM with no access to internal infrastructure, cloud
metadata, shared storage or other workloads. Enforce this outside the VM. Allow
only required outbound traffic for builds and GitHub. Keep infrastructure
credentials and forwarded SSH agents off the VM.

**The web service has effective root access to the VM** through the host's
rootful Docker socket (`/var/run/docker.sock`). A nonroot UID and a read-only
container filesystem do not restrict what the daemon can do. Compromise of web
can expose the VM, GitHub token, private source and review data. Check containers
share the host kernel. Do not treat them as a security boundary for hostile code.

1. Install rootful Docker Engine, Docker CLI, BuildKit and Compose on the VM.
   Use the local daemon. Export `GITHUB_TOKEN` in the deployment shell. Limit it
   to the required repositories with **Contents: read** and **Pull requests: read**.
   Grant **Pull requests: write** to publish reviews or create PRs. Only creating
   a fixes PR also requires **Contents: write**. Use a repository-scoped token.
2. From a trusted Reviewlab checkout on the VM, run:

   ```sh
   docker compose build
   docker compose up -d
   ```

   Compose builds `web` and `reviewlab-checks:local` from one `Dockerfile`.
   Only `GITHUB_TOKEN` is required. At startup the entrypoint reads the Docker
   socket group and drops root privileges before starting Java as `reviewlab`.
   Only `web` stays running. `checks` has zero replicas: web starts a fresh
   container from that image for each check. Use one web instance per data
   volume. Check `docker compose ps` for health. When migrating from the old
   Compose setup, use `docker compose up -d --remove-orphans` once to stop the
   obsolete worker.
3. Keep the published port on `127.0.0.1:8090`. From your workstation, replace
   `user@vm` with your SSH destination and open a tunnel:

   ```sh
   ssh -N -L 127.0.0.1:8090:127.0.0.1:8090 user@vm
   ```

   Open [http://127.0.0.1:8090](http://127.0.0.1:8090). SSH forwards the UI
   only. **There is no user authentication.** Restrict access to the VM and
   both loopback endpoints. Use the exact address, not `localhost`: the server
   validates `Host` and the API checks `Origin`.

## Optional AI review

Off by default. Each eligible PR analysis sends Clojure patches, including context and deleted lines, to an external provider. This may expose secrets and incur charges. Only enable it for approved repositories. [Contract and limits](spec/AI_REVIEW.md).

1. Store the provider key **outside the checkout** in a file readable by web (UID 10001). Export `AI_API_KEY_FILE` with its absolute path, not the key. Compose mounts it as `/run/secrets/AI_API_KEY` in web only.
2. Set the API root (including the version prefix), model, prompt and exact, case-sensitive repository names. For example:

   ```sh
   export AI_BASE_URL=https://model.example/v1
   export AI_MODEL=review-model
   export AI_PROMPT='Report correctness bugs. Explain the failing input and its effect.'
   export AI_REPOS=org/repo,org/other
   ```

3. Provision a dedicated Docker network `reviewlab-ai-egress` on the VM. Enforce and test outbound access **only** to the provider's HTTPS endpoint with VM network policy. Set the network label `reviewlab.ai.endpoint` to the exact `AI_BASE_URL` to attest to that policy. The label does not filter traffic. Do not use an unrestricted bridge. Missing network or mismatched label prevents launch.
4. Use the optional Compose file for both build and startup:

   ```sh
   docker compose -f compose.yaml -f compose.ai.yaml build
   docker compose -f compose.yaml -f compose.ai.yaml up -d
   ```

Queue a PR and inspect **AI review**. Findings are advisory and never published. To disable AI, recreate web with the base Compose file only. The agent runs Clojure on JRE 27. `clojure -M:test` includes its tests and requires no provider key.

## Local development

For trusted development only, install JDK 27, Clojure CLI, Git and Docker CLI
with access to a local Docker Engine with BuildKit. Use the same Docker context
for the build and web process. From the trusted project root, run:

```sh
docker build --target checks -t reviewlab-checks:local .
clojure -M:web
```

Open [http://127.0.0.1:8080](http://127.0.0.1:8080). Stop with Ctrl+C.
Running web locally still runs checks in Docker, never directly on the host.
Access to a rootful daemon carries the same risk as on the VM.

The optional Dev Container publishes `127.0.0.1:8080` by default. It builds
the `dev` target and has no Docker endpoint. Use it for UI development and
unit tests, not Docker checks. Disable all checks for diff-only reviews or run
`clojure -M:web` outside the Dev Container. Do not mount the socket into it.

## Check a repository

Enter `https://github.com/owner/repo` in the queue to check the default branch.
Reviewlab fetches the pinned revision even when all Docker checks are disabled.
It looks for comment spacing and supported unused arguments across Clojure files,
not only a PR diff. Other warnings and failed checks remain advisory.

Select fixes with **Approve**, then confirm **Create PR**. Reviewlab rechecks the
default branch, creates one commit on a new `reviewlab/<job-id>` branch and opens
a PR. It never merges or pushes to the default branch. A push or PR can run CI.
No fixable findings means no PR. If publication fails, inspect GitHub before
retrying: the branch may already exist. Use the job ID to identify it.

## Review queue

1. Web uses `GITHUB_TOKEN` for GitHub API calls and HTTPS Git fetches only.
   Never pass it to the browser or check containers.
2. Enter `https://github.com/owner/repo/pull/123` and select **Add to queue**.
   Enabled checks start automatically. Web fetches the
   PR ref into a temporary bare Git repository and verifies the head SHA. If the
   ref moved, queue the PR again. Web streams `git archive` of that SHA to each
   check on stdin without a checkout, then removes the bare repository after
   checks, including on failure. No submodules or Git LFS objects are fetched.
   With all checks disabled, built-in diff analysis needs no Git fetch.
3. Select a job in **History** to inspect checks, logs, files and suggested fixes.
   Use **Older** and **Newer** to move between pages of 50 jobs.
   A `ready` job has finished analysis; individual checks can still have failed
   or been unavailable. On added `.clj`, `.cljs` and `.cljc` lines the built-in
   rule suggests `;;TODO` → `;; TODO` (also possible in multiline strings).
   For a matching clj-kondo `unused-binding` location on a simple single-argument
   `defn` line, Reviewlab suggests prefixing the unused argument with `_`.
   It never uses a tool's message as replacement code. Other findings are advisory.
4. Choose **Approve** or **Reject** for each suggestion. Nothing is selected by
   default. You can change decisions until publication. They are local to the
   page and reset on reload. Neither button writes to GitHub.
5. **Publish review (N)** asks for confirmation, rechecks the full preview,
   existing comments and both SHAs, then posts only the approved suggestions in
   one `COMMENT` review. It does not approve the PR, apply changes or send logs.
   If the outcome is unknown, check GitHub before queueing another review.

RocksDB stores job status, timestamps, revisions, file metadata, settings, check
results, suggestions and publication state. On the first start with an existing
DB, Reviewlab builds compact history entries automatically. Subsequent writes
save the job and its history entry atomically. After restart, queued work resumes;
interrupted analysis is marked failed and interrupted publication is marked
unknown. Raw check output is in `:workdir/<job-id>/reports/<check>.json` and
is loaded on demand. The queue checks expiration on startup and hourly, between
jobs. Reports expire 30 days after completion by default. There is no source
retention period. After a crash, check for leftover Git data and containers.
Older layouts are not deleted. RocksDB retains history, normalized findings and
suggestions even after cleanup. Protect both directories as sensitive data.

In **Settings**, choose a repository or type `owner/repo`. Opening Settings lists
repositories accessible to `GITHUB_TOKEN`, including private names, alongside
review history and saved repositories. Manual entry works without GitHub access.

**Settings** controls the maximum number of suggestions per repository (default
50). The limit applies before filtering existing comments, so rerunning the same
analysis does not publish the next batch. Skipped items include eligible files
without a patch and findings over the limit. All four checks are enabled by default. Saved repository settings override these defaults.

### Checks and logs

Web invokes Docker CLI directly. There is no separate worker, SSH execution or
host fallback. Each check gets a disposable offline container, not the Docker
socket, credentials, database or host workspace. See the [check limits and scanner coverage](spec/SPEC.md#checks-configuration-and-storage). Treat stdout reports and stderr diagnostics as
untrusted, potentially sensitive data. Review the preview before confirming.
Never publish raw logs to GitHub.

`clojure.tools.logging` uses SLF4J and Logback. `clojure -M:web` writes to
stderr and `data/logs/reviewlab.log`. Logback rotates files daily (UTC) or at
10 MB and keeps up to 14 days of compressed archives (100 MB total). Tests log to stderr only.
The default log level is `INFO`. Use `LOG_LEVEL=DEBUG clojure -M:web`
for diagnostics. Filter by `job=<id>` to follow a review.

## Configuration

`resources/config.edn` defines `:workdir` for temporary bare repositories and
reports, a separate RocksDB directory (`:storage :path`), and defaults for
analysis and review. Paths are relative to the process working directory.
To manage repository settings from the REPL:

```clojure
(require '[config :as config])
(let [defaults (config/load-config)]
  (with-open [db (config/open-db defaults)]
    (config/save! db "owner/repo" {:review {:max-suggestions 3}})
    (config/for-repo db defaults "owner/repo")))
```

Opening the database creates both directories. `save!` replaces the repository's
EDN overrides; use `{}` to restore defaults. Only analysis flags, the review
limit, execution limits, allowed profile and report retention can be overridden.
Keep `GITHUB_TOKEN` in the server environment.

## Development

GitHub Actions runs the tests on pushes and pull requests using the `clojure`
stage of the Dockerfile. To run them locally, use the Clojure CLI and JDK 27.
No GitHub token is needed.

```sh
clojure -M:test
```

Start nREPL with CIDER middleware on `127.0.0.1:5000`:

```sh
clojure -M:repl
```

Build and start the same web server from the JAR:

```sh
clojure -T:build uber
java -jar target/reviewlab.jar
```
