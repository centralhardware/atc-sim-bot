#!/bin/sh
# usage: tools/asr_bench/run.sh <dir with 01.oga … 10.oga> [image tag for the parser, default latest]
set -e
here=$(cd "$(dirname "$0")" && pwd)
[ -d "$here/.venv" ] || { uv venv -q "$here/.venv" && uv pip install -q -p "$here/.venv/bin/python" -r "$here/requirements.txt"; }
[ -f "$here/.cache/parser/classpath" ] || python3 -I "$here/fetch_parser.py" "${2:-latest}"
"$here/.venv/bin/python" -I "$here/bench.py" "$1"
