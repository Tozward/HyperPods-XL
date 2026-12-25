#!/usr/bin/env bash
# Build standalone tests into a caller-supplied directory outside the source tree.
set -euo pipefail
out=${1:?Pass an output directory for host test binaries}
mkdir -p "$out"
test_dir=$(cd "$(dirname "$0")" && pwd)
src=$test_dir/../../main/cpp/codecinjector
for name in packet_test tx_boundary_test; do
    "${CXX:-c++}" -std=c++20 -O2 -Wall -Wextra -Werror -pthread -I"$src/aeld" -I"$src/core" \
        "$test_dir/$name.cpp" "$src/aeld/aeld_packet.cpp" "$src/aeld/aeld_source.cpp" -o "$out/$name"
    "$out/$name"
done
