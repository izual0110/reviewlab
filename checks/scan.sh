#!/bin/sh
set -eu

# Keep relative paths, but exclude symlinks, project configs and ignore files.
mkdir /tmp/input
find . -type f \( -name '*.clj' -o -name '*.cljs' -o -name '*.cljc' \) \
    -exec cp --link --parents --target-directory=/tmp/input -- {} +
cd /tmp/input
case "$1" in
    lint)
        exec clj-kondo --lint . --cache false --config-dir /opt/kondo \
            --config '{:output {:format :json}}' ;;
    sast)
        exec semgrep scan --quiet --json --error --metrics=off --disable-version-check \
            --no-git-ignore --disable-nosem --no-rewrite-rule-ids \
            --config /opt/rules/debug.yaml . ;;
    *) exit 2 ;;
esac
