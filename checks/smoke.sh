#!/bin/sh
set -eu
cd /opt/project
clojure -M:web >/dev/null 2>&1 &
app=$!
trap 'kill "$app" 2>/dev/null || :; wait "$app" || :' EXIT

status=$(curl -q --noproxy '*' --retry 15 --retry-delay 2 --retry-connrefused \
    --max-time 4 -s -D /tmp/headers -o /dev/null \
    -w '%{http_code}%{onerror}%{stderr}curl: (%{exitcode}) %{errormsg}\n' http://127.0.0.1:8080/)
cat /tmp/headers
[ "$status" = 200 ]
grep -Eqi '^Content-Security-Policy:[[:blank:]]*[^[:space:]]' /tmp/headers
grep -Eqi '^X-Content-Type-Options:[[:blank:]]*nosniff[[:space:]]*$' /tmp/headers
