# Reviewlab · GitHub repository and pull request review

Reviewlab queues an open GitHub PR, checks a specific revision, previews fixes and publishes one GitHub `COMMENT` review **only after manual confirmation**. For a repository URL it can instead commit approved fixes to a new branch and open a PR. It never approves or merges a PR.

This specification defines the target deployment and review workflow. The **web UI** owns the review workflow. See [README](../README.md) for setup and build instructions.

## Status at a glance

| Area | Required behavior | Missing or not yet verified |
| --- | --- | --- |
| Web UI | Queue, history, live progress, changed files, check logs, findings, before/after suggestions, settings | Browser workflow still needs an end-to-end check. |
| GitHub | Pagination, duplicate filtering, revision checks, one inline review | Publication tested with stubbed responses, not confirmed on a disposable GitHub PR. |
| Git | Bare fetch, verify the head, stream an archive per check | Verify both Git object formats. No submodules or Git LFS objects. |
| Storage | RocksDB queue, settings and results; expiring reports on disk | No expiration of RocksDB history. No automatic cleanup of legacy layouts. |
| Checks | Web starts disposable Docker containers directly | Verify real resource limits, stream separation and cleanup on the VM. |
| [AI review](AI_REVIEW.md) | Optional advisory review of PR patches in a separate container | Verify provider access and network isolation on the VM. |
| Security checks | One example Semgrep rule and a passive HTTP smoke check | Not comprehensive SAST or DAST. No application-specific service stack or mock dependencies. |

## Interfaces and trust boundary

- Deploy from a trusted checkout with `docker compose build` and `docker compose up -d` on a dedicated, single-purpose Linux VM. Use the local rootful Docker Engine and Compose. Deny access to infrastructure, metadata endpoints and unrelated workloads outside the VM. Permit only necessary build and GitHub traffic, plus restricted model access for the optional AI container. Do not store unrelated secrets on the VM.
- Compose runs one persistent service, `web`, with Docker CLI and the host `/var/run/docker.sock`. **Socket access is equivalent to root on the VM**, even for a nonroot process. A compromised web service can control the daemon, read the token and review data, and bypass container restrictions. Checks share the VM kernel. Resource limits do not eliminate escape or denial-of-service risks.
- Publish only `127.0.0.1:8090` by default. Access the UI through an [SSH tunnel](../README.md#deployment-on-a-dedicated-vm) at `http://127.0.0.1:8090`. SSH is not a check transport. Reject wildcard listeners. Validate `Host` and API `Origin`; neither authenticates users. Restrict access to trusted operators.
- Development: `clojure -M:web` defaults to `http://127.0.0.1:8080`. Docker checks require Docker CLI, a local daemon and the prebuilt check image. The Dev Container has no Docker endpoint. It supports UI development and diff-only reviews, not Docker checks.
- Input: one `https://github.com/{owner}/{repo}` or `https://github.com/{owner}/{repo}/pull/{number}` URL, optionally ending in `/`. The number matches `[1-9][0-9]*`. Reject credentials, ports, queries, fragments and invalid paths before requesting data.
- GitHub: require a nonblank, repository-scoped `GITHUB_TOKEN`. PR reads need **Pull requests: read**, fetch needs **Contents: read**, publication needs **Pull requests: write**. Use Bearer authentication for `api.github.com` and a process-only HTTPS authorization header for Git fetch from `github.com`. Reject redirects. Never put credentials in the remote URL, logs, job records or browser responses.

### Repository mode

A repository URL checks the default branch. Resolve the branch and head through GitHub, fetch `refs/heads/{branch}` and verify the SHA before running checks. Even without Docker checks, scan the immutable commit for supported Clojure lines using `git grep` (8 MiB output limit). Apply the same spacing and lint rules across the repository. Never turn free-form findings into edits. Bind the preview to the repository, branch, SHA and ordered fixes.

Only an explicit **Create PR** confirmation with selected fixes authorizes writes. This needs **Contents: write** and **Pull requests: write**. Recheck branch and head, obtain the full tree and original blobs, and verify every selected line. Only regular UTF-8 files up to 1 MiB each and 8 MiB total are eligible for publication. Reject truncated trees. Preserve file modes and line endings. Create a tree, a child commit, recheck the base, then create a new `reviewlab/<job-id>` ref and one PR (HTTP 201). Never update an existing ref. These requests are not atomic: a branch can remain after an error. Do not retry automatically. Store the created PR link as `pull-url`. The PR-specific diff and COMMENT rules below do not apply to repository jobs.

### Web API

All routes below use same-origin `POST` with `Content-Type: application/json`. The request body must be a JSON object of at most 8192 bytes.

| Route | Request and result |
| --- | --- |
| `/api/queue` | `{url}` creates a job (202); `{}` lists all summaries. `{start, known}` requests a page of up to 50 summaries, newest first. |
| `/api/job` | `{id}` returns the stored job, including settings, revisions, files, checks and suggestions when available. |
| `/api/report` | `{id, name}` returns the stored check output. Unknown or expired reports return 404. |
| `/api/approve` | `{id, preview, approved, action}` requests publication of a nonempty, strictly increasing array of zero-based suggestion indices. `action` defaults to `comment` for PRs; repository jobs require explicit `create-pr`. Missing or invalid selections are rejected. Inspect the returned job status to determine the outcome. |
| `/api/repos` | `{}` lists repository names from GitHub, history and saved settings. `github: false` indicates local results only. |
| `/api/settings` | `{repo}` loads effective settings; `{repo, settings}` replaces overrides. An empty settings object restores defaults. |

For a page, send `start: null` for the newest jobs or the inclusive job ID from `older` or `newer`. A null `older` means the end; a null `newer` returns to the newest page. Ties on creation time use descending job ID. `known` is an optional array of `[id, updated]` pairs in the order currently displayed. The response contains `total`, `size`, `older`, `newer` and `changes`. Copy the previous page to `size` slots and apply each `[position, value]`: an object is a new or updated summary; an integer references a slot in the original page. Positions are zero-based.

## Job lifecycle

One background executor handles queued analyses in order. Publication is a separate, serialized action.

| State | Meaning and next action |
| --- | --- |
| `queued` | Persisted before submission. Pending jobs resume on restart. |
| `running` | Load the PR, verify the revision if checks are enabled, run checks and prepare suggestions. Interrupted analysis becomes `failed`. |
| `ready` | Analysis finished. This does not mean every check passed. Only a nonempty preview can be published. |
| `publishing` | Persisted before revalidation and submission. An interrupted publication becomes `unknown`. |
| `published` | GitHub confirmed a COMMENT review (200) or a new PR (201). Store the number of published comments or fixes. |
| `failed` | Show the failed stage and a sanitized reason. Queue a new review after correcting the problem. |
| `unknown` | Publication may have succeeded. Inspect GitHub before another attempt. Never retry automatically. |

1. Fetch the open PR, capture `head.sha` and `base.sha`, and reject more than 3,000 changed files. Read all pages of `/files` and verify the total. Snapshot the effective repository settings.
2. Start enabled checks automatically. With all checks disabled, skip Git fetch and prepare built-in diff suggestions from the GitHub patches alone.
3. Accept only full 40- or 64-character hexadecimal Git IDs. Initialize a temporary bare repository for this job with the matching object format. Fetch `refs/pull/{number}/head` over HTTPS. Compare the fetched commit (`FETCH_HEAD`) with the captured `head.sha`. On mismatch, fail before executing any check. Never check out PR files on the host or in web.
4. For each enabled check in order, stream `git archive --format=tar <verified-sha>` from that bare repository to a new container on stdin. Use the verified commit, not a moving ref. Do not treat an archive error as a successful check. Store each result. Remove the bare repository in cleanup on success, failure or timeout, including a failed fetch or SHA mismatch. Do not wait for report expiration.
5. For explicitly allowed PR repositories, run [AI review](AI_REVIEW.md) independently of offline checks. Keep its findings separate from suggestions.
6. Prepare the preview. A failed or unavailable check does not by itself block publication. The UI warns about unsuccessful checks before confirmation.

## Checks, configuration and storage

`resources/config.edn` controls the web listener, paths, allowed profiles and defaults. Its `:profiles` map defines trusted commands, images and timeout ceilings. The settings API returns profile names only. Repository overrides can change check flags, execution profile and limits, report retention and suggestion count, **not** commands, images, web listener or storage paths.

| Check | Default | Current behavior |
| --- | --- | --- |
| Tests | On | `clojure -M:test` with trusted aliases and preloaded dependencies, not the PR’s `deps.edn`. |
| Lint | On | Normalize clj-kondo JSON findings. Selected `unused-binding` findings can produce suggestions. |
| SAST | On | Semgrep with `checks/debug.yaml` (`reviewlab.debug-print`). Findings are advisory. |
| DAST | On | Start a temporary Reviewlab-compatible app. Check HTTP 200, CSP and `X-Content-Type-Options: nosniff` on loopback. No external target. |

- Web invokes Docker CLI directly. No worker process, application socket, SSH execution or host execution fallback. Use the prebuilt `reviewlab-checks:local` image with `--pull=never`. Each check runs as nonroot with `--network=none`, a read-only root and private temporary storage. No host mounts, Docker socket, GitHub token, database or shared workspace. Remove the container after each attempt.
- Defaults: profile `clojure`, 300 seconds per check, 1024 MiB RAM, 2 CPUs and 128 PIDs. Use the smaller of the job timeout and the check ceiling. Tests and the HTTP smoke check execute PR code. Offline checks cannot fetch missing dependencies or reach external services.
- Check statuses: `disabled`, `passed`, `failed`, `timeout`, `unavailable`, `invalid report`. Keep bounded output (64 KiB). Parse only stdout as the report; stderr is diagnostic data. Check exit status independently. Missing, malformed or truncated scanner JSON cannot count as a clean result. Both streams can contain sensitive or misleading text. Never publish raw reports or diagnostics to GitHub.
- RocksDB (`:storage :path`) stores job metadata, settings, check summaries, normalized findings, suggestions and publication state. Load raw output on demand from `:workdir/<id>/reports/<check>.json`. Log job transitions and sanitized Git errors, not raw check output. A fetch failure can occur before any report exists.
- Only reports have a retention period (`:report-days`, default **30 days** from completion). Check expiration at startup and hourly between jobs. Delete only managed directories without following symlinks. Inspect for leftover containers and bare repositories after abrupt termination. Database findings and snippets remain sensitive after cleanup.

## Suggestions and publication

Only added lines in non-deleted `.clj`, `.cljs` and `.cljc` files are eligible. Use the current filename. Reset the new-file line number at each hunk. Additions and context advance it; deletions and the no-newline marker do not. Ignore headers outside hunks and skip lines containing triple backticks.

- **Comment spacing:** match `^[ \t]*;;[A-Za-z]`, insert one space after `;;` and preserve the rest. This text rule can also match lines inside multiline strings.
- **Unused argument:** require a clj-kondo `unused-binding` finding at the exact path, line and column of a simple single parameter on a `defn` or `defn-` line. Prefix the argument with `_`. Never treat a tool's message as replacement code.

Keep distinct findings in file and patch order. Apply `:review :max-suggestions` (default **50**) **before** reading existing review comments. With no candidates, skip `/comments`. Otherwise read all pages and suppress exact matches on `original_commit_id`, `path`, `original_line`, `side: RIGHT` and `body`. Do not fill vacated slots from later findings.

- `duplicate`: repeated findings in this run plus selected findings already present on GitHub. Count a suppressed occurrence only once.
- `skipped`: eligible files missing a patch plus distinct findings over the limit.
- `published`: comments confirmed by HTTP 200. Do not imply success when the result is unknown.

**Approve** and **Reject** are reversible, page-local choices for each suggestion. Nothing is approved by default. **Publish review (N)** confirms only the approved suggestions, not the PR. Bind the preview to the PR path, head, base and pending suggestions. Re-fetch files and comments and recompute using stored check findings and the original limit. Do not rerun checks. Reject an empty or changed preview before selecting comments by index from the recomputed list. Immediately before posting, recheck open state and both SHAs. This is not atomic. Send one `POST /reviews` with `event: COMMENT`; never retry the POST or fall back to individual comments.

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

Run `clojure -M:test` for regression coverage. Stubbed GitHub writes and container execution do not verify deployment or live publication.

### P0 — close the end-to-end review loop

- [ ] From a clean checkout, rebuild the dev container, verify workspace mounting and open `http://127.0.0.1:8080` from the host. With checks disabled, exercise queue, history and preview in a real browser. Verify the production UI through the loopback tunnel on port 8090.
- [ ] On a trusted disposable GitHub PR, verify the fetched head SHA and archive contents, preview the fixture, confirm once and check that **Files changed** offers a one-line replacement. Verify no GitHub write when confirmation is cancelled.
- [ ] With 51 distinct findings and the default limit, confirm 50 comments in one review and one skipped finding. Requeue the same revision: expect 50 duplicates, one skipped finding and no second review. Verify that a changed base or head blocks the old preview.

### P1 — verify the check environments

- [ ] Verify real JSON reports, source coordinates, the unused-argument suggestion and the debug-print finding. Missing tools must remain distinguishable from passing checks.
- [ ] Deploy on the isolated VM. Verify only web has socket access and only loopback publishes the UI. Run all four checks and verify network isolation, limits, timeout and teardown. Confirm a moved ref prevents execution and no bare repository remains after success or failure.
- [ ] Send valid scanner JSON on stdout with warnings on stderr. Verify parsing, truncation handling and absence of raw output in the GitHub review.

### Not implemented or committed to the MVP

Additional language profiles, full security scanning, webhooks, multi-user authentication and automatic removal of database history are not part of the current workflow. Do not treat these as available capabilities.

[Pull request files](https://docs.github.com/en/rest/pulls/pulls#list-pull-requests-files) · [Review comments](https://docs.github.com/en/rest/pulls/comments#list-review-comments-on-a-pull-request) · [Create a review](https://docs.github.com/en/rest/pulls/reviews#create-a-review-for-a-pull-request)
