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

- **Pull request** shows changed files, line counts and commit SHAs. Set
  `GITHUB_TOKEN` on the server before starting it. No token is sent to the browser.
- **Settings** loads, saves and resets settings for `owner/repo` without a token.
  SAST, DAST and the review limit are preferences only. No scanners run and
  no review is published.

Use only on a trusted local machine. There is no user authentication. Do not
expose the server over a network. The server holds the RocksDB lock while running.

## Configuration

`config.edn` defines a shared `:workdir` for future repository clones and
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
EDN overrides; use `{}` to restore defaults. Only analysis flags and the review
limit can be overridden. Keep `GITHUB_TOKEN` in the environment.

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
