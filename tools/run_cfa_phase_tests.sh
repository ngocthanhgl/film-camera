#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

OUT="$(mktemp)"
trap 'rm -f "$OUT"' EXIT
g++ -std=c++17 -Wall -Wextra -Werror -I. tools/cfa_phase_test.cpp -o "$OUT"
"$OUT"
