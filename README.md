# Reviewlab

A Clojure CLI proof of concept for inline GitHub pull request suggestions.
See [the specification](spec/SPEC.md) for the target behavior.

Only the comment spacing rule is implemented. The CLI exits with status 1
without reading credentials or contacting GitHub.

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
java -jar target/reviewlab.jar
```
