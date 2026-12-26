#!/bin/sh
set -eu

# Keep relative paths, but exclude symlinks, project configs and ignore files.
mkdir /tmp/input
find . -type f \( -name '*.clj' -o -name '*.cljs' -o -name '*.cljc' \) -exec sh -ec '
    for file do
        mkdir -p "/tmp/input/${file%/*}"
        ln "$file" "/tmp/input/$file"
    done
' sh {} +
cd /tmp/input
case "$1" in
    lint)
        exec clj-kondo --lint . --cache false --config-dir /opt/kondo \
            --config '{:output {:format :json}}' 2>/dev/null ;;
    sast)
        exec semgrep scan --quiet --json --error --metrics=off --disable-version-check \
            --no-git-ignore --disable-nosem --no-rewrite-rule-ids \
            --config /opt/rules/debug.yaml . 2>/dev/null ;;
    *) exit 2 ;;
esac
