# Reviewlab · GitHub pull request review

Reviewlab queues an open GitHub PR, checks a specific revision, previews fixes and publishes one GitHub `COMMENT` review **only after manual confirmation**. It never applies fixes, commits, approves the PR or merges it.

This specification describes the current working tree. The original CLI-only proposal is superseded: the **web UI** owns the review workflow. See [README](../README.md) for setup and [worker images](../checks/README.md) for build instructions.

## Status at a glance

| Area | Implemented | Missing or not yet verified |
| --- | --- | --- |
| Web UI | Queue, history, live progress, changed files, check logs, findings, before/after suggestions, settings | No per-suggestion selection. Browser workflow still needs an end-to-end check. |
| CLI | Validates input, reads PR metadata and files, prints `files=N` | No analysis, publication or success counters from the CLI. |
| GitHub | Pagination, duplicate filtering, revision checks, one inline review | Publication tested with stubbed responses, not confirmed on a disposable GitHub PR. |
| Checkout | Fetch the PR ref, verify the head, detach at the exact SHA-1 or SHA-256 commit | Both formats tested locally. Verify the GitHub SHA-256 checkout after the fix. No submodules or Git LFS objects. |
| Storage | RocksDB queue, settings and results; source and raw reports on disk; expiration | No expiration of RocksDB history. No automatic cleanup of legacy layouts. |
| Local checks | Direct execution for trusted revisions, timeout, bounded logs, optional diff-only flow | No isolation, per-check CPU or memory enforcement. The dev container includes `clj-kondo` and `semgrep`. |
| Isolated checks | Rootless Podman by default, optional Docker worker and SSH transport | Nested Podman shares the outer memory limit; no per-check cgroup. Verify each runtime separately. |
| Security checks | One example Semgrep rule and a passive HTTP smoke check | Not comprehensive SAST or DAST. No application-specific service stack or mock dependencies. |

## Interfaces and trust boundary

- Web: `clojure -M:web`. `resources/config.edn` sets `:web {:host "0.0.0.0" :port 8080}`. Docker publishes `127.0.0.1:8080` on the host. Open `http://127.0.0.1:8080`, not `localhost`. The server checks `Host` and the API checks `Origin`; neither authenticates users. Do not expose the service to an untrusted network.
- CLI: `clojure -M -m reviewer https://github.com/owner/repo/pull/42`. Success exits 0. Failure exits 1 and prints zero counts and a sanitized reason to stderr. This command does not open RocksDB, check out code or run checks.
- Input: one `https://github.com/{owner}/{repo}/pull/{number}` URL, optionally ending in `/`. The number matches `[1-9][0-9]*`. Reject credentials, ports, queries, fragments and invalid paths before requesting data.
- GitHub: require a nonblank, repository-scoped `GITHUB_TOKEN`. PR reads need **Pull requests: read**, checkout needs **Contents: read**, publication needs **Pull requests: write**. Use Bearer authentication for `api.github.com` and a process-only HTTPS authorization header for Git fetch from `github.com`. Reject redirects. Never put credentials in the remote URL, logs, job records or browser responses.
- Local checks are **not sandboxed**. The child environment excludes the token, but PR code has the server user's permissions, filesystem and network access. A dev container does not isolate the checks from Reviewlab. Use **Skip checks** for untrusted code unless a separate isolated worker is available.

### Web API

All routes below use same-origin `POST` with `Content-Type: application/json`. The request body must be a JSON object of at most 8192 bytes.

| Route | Request and result |
| --- | --- |
| `/api/queue` | `{url}` creates a job (202); `{}` lists summaries, newest first. |
| `/api/job` | `{id}` returns the stored job, including settings, revisions, files, checks and suggestions when available. |
| `/api/run` | `{id, head, run}` resumes a waiting job (202). `run` must be a boolean. This does not publish anything. |
| `/api/report` | `{id, name}` returns the stored check output. Unknown or expired reports return 404. |
| `/api/approve` | `{id, preview}` requests publication of the whole displayed batch. Inspect the returned job status to determine the outcome. |
| `/api/repos` | `{}` lists repository names from GitHub, history and saved settings. `github: false` indicates local results only. |
| `/api/settings` | `{repo}` loads effective settings; `{repo, settings}` replaces overrides. An empty settings object restores defaults. |

## Job lifecycle

One background executor handles queued analyses in order. Waiting for user input does not occupy it. Publication is a separate, serialized action.

| State | Meaning and next action |
| --- | --- |
| `queued` | Persisted before submission. Pending jobs resume on restart. |
| `running` | Load the PR, check out source if needed, run checks or prepare suggestions. Interrupted analysis becomes `failed`. |
| `waiting` | Local checks are enabled. Show the head SHA. **Run local checks** or **Skip checks** returns the job to the queue. Waiting persists across restart. |
| `ready` | Analysis finished. This does not mean every check passed. Only a nonempty preview can be published. |
| `publishing` | Persisted before revalidation and submission. An interrupted publication becomes `unknown`. |
| `published` | GitHub returned HTTP 200. Store the number of comments published. |
| `failed` | Show the failed stage and a sanitized reason. Queue a new review after correcting the problem. |
| `unknown` | Publication may have succeeded. Inspect GitHub before another attempt. Never retry automatically. |

1. Fetch the open PR, capture `head.sha` and `base.sha`, and reject more than 3,000 changed files. Read all pages of `/files` and verify the total. Snapshot the effective repository settings.
2. In local mode, ask for trust **before checkout or execution**. On resume, verify the submitted head and re-fetch the PR. Reject a changed head, base or execution mode. Skipping checks or disabling all checks requires no checkout and still produces built-in diff suggestions.
3. Otherwise fetch `refs/pull/{number}/head` into `:workdir/<id>/source`, compare `FETCH_HEAD` to the captured head and check out that commit. Accept only full 40- or 64-character hexadecimal Git IDs and initialize the matching object format.
4. Run enabled checks in order, store each result and prepare the preview. A failed or unavailable check does not by itself block publication. The UI warns about unsuccessful checks before confirmation.

## Checks, configuration and storage

`resources/config.edn` controls the web listener, paths, execution mode, allowed profiles and defaults. `worker.edn` defines trusted commands, images and timeout ceilings. Repository overrides can change check flags, execution profile and limits, retention and suggestion count, **not** commands, worker transport, web listener or storage paths.

| Check | Default | Current behavior |
| --- | --- | --- |
| Tests | On | `clojure -M:test`. Local mode uses the PR's dependencies and aliases. |
| Lint | On | Normalize clj-kondo JSON findings. Selected `unused-binding` findings can produce suggestions. |
| SAST | On | Semgrep with `checks/debug.yaml` (`reviewlab.debug-print`). Findings are advisory. |
| DAST | On | Start a temporary Reviewlab-compatible app. Check HTTP 200, CSP and `X-Content-Type-Options: nosniff` on loopback. No external target. |

- `:worker :podman` starts the bundled worker with `podman-rootless` automatically. An argv vector selects a custom worker process. The server sends a bounded JSON header and a Git archive over stdin. Rootless Podman and Docker run each check in a fresh nonroot container without workspace mounts, external networking or image pulls. No fallback to local execution. Only `:worker :local` runs commands directly in the checkout.
- Defaults: profile `clojure`, 300 seconds per check, 1024 MiB and 2 CPUs. Use the smaller of the configured timeout and the check ceiling. Per-check CPU and memory limits apply only to Docker. Nested Podman uses a process limit and shares the dev container's memory limit.
- Check statuses: `disabled`, `passed`, `failed`, `timeout`, `unavailable`, `invalid report`. Capture at most 64 KiB of combined output. Malformed scanner JSON must not count as a clean result.
- RocksDB (`:storage :path`) stores job metadata, settings, check summaries, normalized findings, suggestions and publication state. Raw check output is loaded on demand from `:workdir/<id>/reports/<check>.json`. Job transitions and sanitized Git errors go to server stderr. A checkout failure can occur before any check report exists.
- Check expiration at startup and hourly between jobs. Default retention from completion: source **1 day**, reports **30 days**. Delete only managed subdirectories without following symlinks. The database still contains potentially sensitive findings and snippets after cleanup.

## Suggestions and publication

Only added lines in non-deleted `.clj`, `.cljs` and `.cljc` files are eligible. Use the current filename. Reset the new-file line number at each hunk. Additions and context advance it; deletions and the no-newline marker do not. Ignore headers outside hunks and skip lines containing triple backticks.

- **Comment spacing:** match `^[ \t]*;;[A-Za-z]`, insert one space after `;;` and preserve the rest. This text rule can also match lines inside multiline strings.
- **Unused argument:** require a clj-kondo `unused-binding` finding at the exact path, line and column of a simple single parameter on a `defn` or `defn-` line. Prefix the argument with `_`. Never treat a tool's message as replacement code.

Keep distinct findings in file and patch order. Apply `:review :max-suggestions` (default **5**) **before** reading existing review comments. With no candidates, skip `/comments`. Otherwise read all pages and suppress exact matches on `original_commit_id`, `path`, `original_line`, `side: RIGHT` and `body`. Do not fill vacated slots from later findings.

- `duplicate`: repeated findings in this run plus selected findings already present on GitHub. Count a suppressed occurrence only once.
- `skipped`: eligible files missing a patch plus distinct findings over the limit.
- `published`: comments confirmed by HTTP 200. Do not imply success when the result is unknown.

**Approve** confirms the entire preview, not the PR. Bind the preview to the PR path, head, base and pending suggestions. Re-fetch files and comments and recompute using stored check findings and the original limit. Do not rerun checks. Reject an empty or changed preview. Immediately before posting, recheck open state and both SHAs. This is not atomic. Send one `POST /reviews` with `event: COMMENT`; never retry the POST or fall back to individual comments.

### Acceptance fixture

Given this patch in `src/app.clj`, the added comment is on new-file line 12:

```diff
@@ -10,3 +10,4 @@
 (ns app)
-;; old
+;; new
+;;TODO: handle empty input
 (def retries 3)
```

With no duplicate, expect no write before confirmation and one review after confirmation:

```json
{
  "commit_id": "<head.sha>",
  "event": "COMMENT",
  "body": "Reviewlab suggestions",
  "comments": [
    {
      "path": "src/app.clj",
      "line": 12,
      "side": "RIGHT",
      "body": "Add a space after the comment marker.\n\n```suggestion\n;; TODO: handle empty input\n```"
    }
  ]
}
```

## Verification and remaining work

**Verified locally:** `clojure -M:test` covers diff parsing, eligibility, pagination, duplicate and revision guards, publication errors, settings, queue recovery, retention, Git checkout, runner limits and the HTTP API. GitHub writes and container execution use test doubles. `clojure -M checks/local-smoke.clj` checks a real temporary HTTP server, not the published Docker port.

### P0 — close the end-to-end review loop

- [ ] From a clean checkout, rebuild the dev container, verify workspace mounting and open `http://127.0.0.1:8080` from the host. Exercise queue, trust prompt, skip, history, logs and approval in a real browser.
- [ ] On a trusted disposable GitHub PR, verify checkout against the real head SHA, preview the fixture, confirm once and check that **Files changed** offers a one-line replacement. Verify no GitHub write when confirmation is cancelled.
- [ ] With six distinct findings and the default limit, confirm five comments in one review and one skipped finding. Requeue the same revision: expect five duplicates, one skipped finding and no second review. Verify that a changed base or head blocks the old preview.

### P1 — verify the check environments

- [ ] Verify real JSON reports, source coordinates, the unused-argument suggestion and the debug-print finding. Missing tools must remain distinguishable from passing checks.
- [ ] Build the trusted images and run all four checks on an isolated worker. Verify timeouts, resource limits, teardown and report delivery over the selected transport. Verify VM operation separately from local execution.
- [ ] Verify all four checks after dev container recreation with rootless Podman and VFS.

### Not implemented or committed to the MVP

Individual suggestion approval, CLI publication, additional language profiles, full security scanning, AI review, webhooks, multi-user authentication and automatic removal of database history are not part of the current workflow. Do not treat these as available capabilities.

[Pull request files](https://docs.github.com/en/rest/pulls/pulls#list-pull-requests-files) · [Review comments](https://docs.github.com/en/rest/pulls/comments#list-review-comments-on-a-pull-request) · [Create a review](https://docs.github.com/en/rest/pulls/reviews#create-a-review-for-a-pull-request)
