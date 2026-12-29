#!/usr/bin/env bash
set -euo pipefail
export LC_ALL=C
cd "$(dirname "$0")/../.."
base=${NETQ_BENCH_BASE:-}
out="$PWD/build/netq-six/bench"
mkdir -p "$out"
run=$(mktemp -d "$out/run.XXXXXXXX")
echo "Sources, builds and measurements: $run"
mkdir "$run/current"
cp -R native/{CMakeLists.txt,src,include} "$run/current/"
versions=()
if [[ -n "$base" ]]; then
    echo "Base: $base"
    mkdir "$run/base"
    git archive -- "$base:native" CMakeLists.txt src include | tar -xf - -C "$run/base"
    versions+=(base)
fi
if [[ -d "$out/before" ]]; then
    cp -R "$out/before" "$run/before"
    versions+=(before)
fi
versions+=(current)
for v in "${versions[@]}"; do
    cmake -S tools/native-bench -B "$run/$v-build" -DCMAKE_BUILD_TYPE=Release \
        -DNETQ_SOURCE="$run/$v" > "$run/$v-build.log"
    cmake --build "$run/$v-build" --config Release --parallel 2 \
        >> "$run/$v-build.log"
    printf '%-9s ' "$v"
    "$run/$v-build/netq-alloc" | tee "$run/$v-alloc.txt"
done

# Rotate which executable runs first. Each prints name, p50 and p95 in ns/op.
for round in 0 1 2; do
    for i in "${!versions[@]}"; do
        v=${versions[(i + round) % ${#versions[@]}]}
        "$run/$v-build/netq-bench" > "$run/$v-$round.tsv"
    done
done

printf '%-9s %-23s %10s %10s\n' version operation p50_ns p95_ns
for v in "${versions[@]}"; do
    paste "$run/$v-"{0,1,2}.tsv | awk -v v="$v" '
        function median(a,b,c) {
            if ((a <= b && b <= c) || (a >= b && b >= c)) return b
            if ((b <= a && a <= c) || (b >= a && a >= c)) return a
            return c
        }
        NF != 9 || $1 != $4 || $1 != $7 { exit 1 }
        { printf "%-9s %-23s %10.2f %10.2f\n", v, $1, median($2,$5,$8), median($3,$6,$9) }
    '
done
