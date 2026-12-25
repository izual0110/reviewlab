# GitHub PR reviewer · Clojure proof of concept

## Goal

Run one CLI command against an open GitHub pull request. Find a small, actionable improvement and publish a native inline suggestion that a maintainer can apply. The CLI never commits, approves, or merges changes.

## Interface

```sh
# Supply GITHUB_TOKEN through the calling environment.
clojure -M -m reviewer https://github.com/owner/repo/pull/42
```

Accept exactly one URL of the form `https://github.com/{owner}/{repo}/pull/{number}` with an optional trailing slash. Require nonempty owner and repo segments and a number matching `[1-9][0-9]*`. Reject credentials, ports, queries and fragments. Require a nonblank `GITHUB_TOKEN`. Reject invalid input before any request.

Use a repository-scoped token with Pull requests read and write access. Send it only to `https://api.github.com` as a Bearer token, including during pagination. Reject redirects. Never print or persist the token, request headers, raw responses or exception details. Set finite connection and request timeouts.

## First analysis rule

Start with one deterministic check so the entire flow works with GitHub credentials alone. Review added lines in .clj, .cljs and .cljc files. Normalize missing spaces after a double-semicolon comment marker. Match only lines that begin with zero or more spaces or tabs, exactly two semicolons and an ASCII letter. Insert one space after the marker. Preserve everything else. Skip lines containing triple backticks.

## One run

All endpoints below are relative to `/repos/{owner}/{repo}/pulls/{number}`. Use the GitHub REST API with JSON responses.

1. GET the PR. Require state `open`. Capture `head.sha` and `base.sha`. Reject PRs over the API limit of 3,000 files before publishing.
2. GET `/files` across all pages. Use each current `filename` and its unified `patch`. Skip deleted files and report eligible files missing a patch as skipped.
3. For each hunk, reset the new-file counter to the number after `+` in the header. On an addition, analyze the text after the first `+` at the current line, then increment. Context advances the counter. Deletions and the no-newline marker leave it unchanged. Ignore headers outside hunks.
4. Keep the first five distinct findings in file and patch order. Apply this limit before checking existing comments so an unchanged rerun cannot publish another batch. If there are no findings, finish without fetching comments.
5. GET `/comments` across all pages. A duplicate must match `original_commit_id` (captured head SHA), `path`, `original_line` (new-file line), `side` (`RIGHT`) and `body` exactly. Use the same key within the run. If all selected findings are duplicates, finish without publishing.
6. Immediately before publishing, GET the PR again. If it closed or either SHA changed, stop and request a rerun. This is a best-effort check, not an atomic guarantee. Send one POST to `/reviews` with the captured head SHA, `event: COMMENT` and all remaining suggestions in `comments`. Never submit an empty review. Never retry a POST automatically, even on timeout: GitHub may have accepted it.
7. Print `published=N duplicate=N skipped=N` on success and exit 0, including when there are no findings. On failure, print the counts so far and a sanitized reason to stderr and exit 1.

### Counts

- `published`: number of comments in the review confirmed by HTTP 200. Report zero if publication is unconfirmed and flag an unknown outcome on timeout.
- `duplicate`: repeated findings within the run plus selected findings already on GitHub. Count each suppressed occurrence once, even if multiple existing comments match.
- `skipped`: eligible non-deleted files without a patch plus distinct findings beyond the five-finding limit. Do not count unrelated files or nonmatching lines.

## Acceptance fixture

Given this patch in `src/app.clj`, the added comment is on new-file line 12.

```diff
@@ -10,3 +10,4 @@
 (ns app)
-;; old
+;; new
+;;TODO: handle empty input
 (def retries 3)
```

Expect one POST to `/reviews` with this JSON body. Substitute the captured SHA.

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

### Checks

Test the rule with spaces and tabs, already spaced comments, one or three semicolons, non-ASCII initials, digits, inline comments and triple backticks. Verify that later hunks reset line numbering and unchanged and deleted lines never produce findings.

Use stubbed HTTP responses to verify:

- Invalid arguments or a blank token cause no requests. A closed PR or 3,001 changed files cause no POST.
- With no findings, skip `/comments`. A missing patch in an eligible file increments `skipped`.
- Find a match on page two of `/files` and a duplicate on page two of `/comments`. A `LEFT` comment does not suppress a `RIGHT` suggestion.
- With six distinct findings across files, submit one review with five comments. On HTTP 200 report `published=5 duplicate=0 skipped=1`. On an unchanged rerun, report `published=0 duplicate=5 skipped=1`.
- A changed head, changed base or closed PR at recheck prevents publication.
- A 422 or timeout results in exit 1 and `published=0`. Do not retry or fall back to individual comments.
- A redirect causes no follow-up request. Neither stdout nor stderr reveals the token on 403 or 422, even if the response echoes it.

In a disposable PR, confirm GitHub renders a one-line replacement under Files changed.

## Scope

Use a single Clojure entry point and a pure rule that returns a replacement string or nil. No server, database, webhook, checkout, or execution of PR code. Defer AI and external linters until native suggestions work end to end. The text rule cannot distinguish comments from lines inside multiline strings. Keep every change subject to human review.

[Pull request files](https://docs.github.com/en/rest/pulls/pulls#list-pull-requests-files) · [Review comments](https://docs.github.com/en/rest/pulls/comments#list-review-comments-on-a-pull-request) · [Create a review](https://docs.github.com/en/rest/pulls/reviews#create-a-review-for-a-pull-request)
