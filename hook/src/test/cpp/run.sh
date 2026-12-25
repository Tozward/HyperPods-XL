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

# Optional codec round trip. FDK headers and static archive are supplied by the caller.
if [[ -n "${FDK_AAC_SOURCE:-}" || -n "${FDK_AAC_ARCHIVE:-}" ]]; then
    fdk=${FDK_AAC_SOURCE:?Set FDK_AAC_SOURCE to the external fdk-aac source directory}
    archive=${FDK_AAC_ARCHIVE:?Set FDK_AAC_ARCHIVE to the host-built libfdk-aac static archive}
    "${CXX:-c++}" -std=c++20 -O2 -Wall -Wextra -Werror -I"$src/aeld" -I"$src/core" \
        -isystem "$fdk/libAACdec/include" -isystem "$fdk/libAACenc/include" -isystem "$fdk/libSYS/include" \
        "$test_dir/handoff_fdk_test.cpp" "$src/aeld/aeld_packet.cpp" "$src/aeld/aeld_source.cpp" \
        "$src/aeld/aeld_fdk.cpp" "$archive" -o "$out/handoff_fdk_test"
    "$out/handoff_fdk_test"
fi
