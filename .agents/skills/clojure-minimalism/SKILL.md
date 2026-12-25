---
name: clojure-minimalism
description: Use when writing, reviewing, or refactoring Clojure code in this project. Keep the number of concepts, functions, namespaces, dependencies, and moving parts small while preserving observable behavior.
---

# Minimal Clojure

Start with one concrete input and its expected output. Trace the shortest readable path between them. Implement that path first.

## Design choices

- Start with one production namespace and a matching test namespace. Split when two parts change independently or become difficult to read together.
- Pass ordinary values. Destructure existing maps and reuse their keys. Introduce a new shape only when it makes the next operation simpler.
- Use a local binding for a one-off calculation. Extract a function when it names a meaningful operation, isolates an effect, or makes tricky logic independently testable.
- Prefer core functions and ordinary control flow. Use a loop when it makes parser state explicit. Avoid clever reductions and long threading chains with hidden shape changes.
- Keep HTTP, environment access, and printing at the edges. Pass data into pure logic. Read configuration once per invocation.
- Add a dependency when it removes substantial complexity, such as JSON parsing. Check the existing dependencies first.
- Wait for concrete variation before introducing protocols, records, macros, multimethods, plugin registries, or provider abstractions. A planned GitLab integration can wait for its first working request.

## Example

Given a GitHub file map and a line number, construct the target directly.

```clojure
(defn target [{:keys [filename]} line]
  {:path filename :line line :side "RIGHT"})
```

If this map occurs once and reads clearly in the request body, inline it. Keep the function if several callers share the same mapping.

## Before finishing

Run the relevant tests. Check the normal case, an empty result, and the most likely boundary error. Delete unused options and wrappers that only forward arguments. Keep explicit checks for invalid input, stale data, and failed writes. Favor an extra clear binding over a shorter expression that hides a decision.
