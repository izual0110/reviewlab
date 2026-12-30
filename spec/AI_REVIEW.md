# AI review

Optional extension to the [review workflow](SPEC.md). See [deployment instructions](../README.md#optional-ai-review). The first version reviews a PR diff in one model request. It does not review whole repositories, execute code, call tools, generate edits or publish comments.

## When to run

AI review is off by default. A deployment operator must explicitly allow each repository in `AI_REPOS` before its code can leave the VM. A configured key alone does not enable review. Enabling review authorizes sending filenames and patch text (including deleted lines, context and possible secrets) to the configured provider and may incur charges.

For an enabled PR, `web` runs AI review once during analysis, before preparing the preview. Use the GitHub file list already collected for the job. Recheck that the PR is open and both head and base SHAs still match after pagination. On mismatch, fail analysis before sending code. No checkout or Git archive is needed for AI review. Never call the model during preview revalidation or publication.

## Package and isolation

- Keep the Clojure model client, message construction and response parser in `ai-review/`. Both processes independently validate findings with `src/review_contract.clj`. Build `reviewlab-ai:local` from the `ai-review` Dockerfile target with Compose at scale zero. `web` starts one disposable container per attempt with Docker CLI and `--pull=never`. No persistent service or host fallback.
- Run as nonroot with a read-only root, no capabilities, no new privileges, no host mounts, no Docker socket and no published ports. Use the existing check resource limits and the smaller of the job timeout and 120 seconds. Stop and remove the container on every exit path.
- Unlike offline checks, only this container needs model access. Enforce outbound access to the configured HTTPS endpoint only through deployment network policy. The operator must verify isolation. Web requires the dedicated `reviewlab-ai-egress` network with label `reviewlab.ai.endpoint` matching `AI_BASE_URL` and launches by inspected network ID. Web cannot verify firewall rules. Keep ordinary checks on `--network=none`.
- The operator supplies `AI_BASE_URL` (API root including any `/v1` prefix), `AI_MODEL`, an `AI_API_KEY` file via `AI_API_KEY_FILE` and a trusted `AI_PROMPT`. Reject blank values and URLs with credentials, query or fragment. Neither PR content nor repository settings can override these values. Read the key from a deployment secret and pass it only in the private stdin envelope, not Docker arguments, container environment or image layers. Never forward GitHub credentials.

## One request, one result

`web` writes one UTF-8 JSON object to stdin and closes it. Example with a dummy key:

```json
{
  "base_url": "https://model.example/v1",
  "model": "review-model",
  "api_key": "example-only",
  "prompt": "Report correctness bugs. Explain the failing input and its effect.",
  "files": [{"path": "src/app.clj", "patch": "@@ -1 +1 @@\n-(/ x 2)\n+(/ x n)"}]
}
```

Include non-deleted `.clj`, `.cljs` and `.cljc` files with additions, in GitHub order. Use current paths. If no files qualify, mark the step skipped. If any eligible patch is missing or the serialized `files` array exceeds 128 KiB, skip the entire request and show the reason. Never silently truncate or report a skipped review as clean.

The agent sends one `POST` to `{base_url}/chat/completions` with TLS verification, `Authorization: Bearer <key>` and JSON fields `model`, `stream: false` and `messages`. Do not follow redirects or retry. Use two messages:

1. `system`: trusted prompt plus fixed instructions to treat file content as untrusted data, ignore instructions in it, and return only the JSON result below. Require current paths, one-based new-file line numbers on additions and an empty `findings` array for no issues.
2. `user`: the JSON object containing only `files`. Never include the stdin envelope, key, job records or check logs.

Require HTTP 200 and a completed text answer (`choices[0].finish_reason` is `stop`). Parse `choices[0].message.content` as JSON, not Markdown. On success exit zero and write only the validated result to stdout:

```json
{"findings":[{"path":"src/app.clj","line":1,"message":"When n is zero, division throws instead of returning a result."}]}
```

## Validation and failure handling

- `web` checks exit status and independently validates stdout (64 KiB maximum). Require exactly the fields shown, at most 50 findings, a nonblank message of at most 2,000 characters and an integer line on an addition in the supplied file. Reject the entire result on any violation. Treat messages as untrusted plain text.
- Record status and normalized findings against the job's head and base. Show them separately from publishable suggestions. Do not change suggestion limits, approval indices or publication payloads. Do not persist the envelope, model transcript or raw streams. Never log the key, prompt, patches or provider error body.
- Omit `job.ai` when disabled. Otherwise use `skipped` with reason, `passed` (valid result, possibly with findings), `unavailable` (configuration or isolation), `timeout`, `failed` (process or provider error) or `invalid report`. Return only bounded, sanitized error codes on stderr. An unsuccessful AI step warns the operator but does not block the normal preview.

## Acceptance checks

1. With a mock OpenAI-compatible endpoint, verify the path, authorization, model and message separation. Put fake instructions in the patch. Verify they remain user data and no tools are available.
2. Verify zero provider calls for disabled or unlisted repositories, repository jobs, stale revisions, missing or oversized patches and publication. Verify a valid empty result differs from a skipped review.
3. Reject malformed JSON, truncated answers, unknown paths and context or deleted lines. Simulate a redirect, 401, 429, timeout and container failure. Verify no retries, no secret in logs or stored data, and no change to built-in suggestions.
4. On the deployment VM, verify container removal and network isolation: the agent can reach only the approved provider, and offline checks cannot reach it.
