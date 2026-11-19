#!/bin/sh
set -eu

if ! command -v node >/dev/null 2>&1; then
    echo 'node is required (Node.js 18 or newer)' >&2
    exit 2
fi

here=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
exec node "$here/upload-app.js" "$@"
