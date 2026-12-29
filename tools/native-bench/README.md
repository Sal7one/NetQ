# NetQ native hot path

Run `tools/native-bench/run.sh` from the repository root. Requires Bash,
CMake 3.18+ (single-config generator),
a host C++17 compiler and POSIX thread CPU clocks. No Gradle, device or network.
Each run keeps snapshots, Release builds, logs and per-round TSV files in a new
`build/netq-six/bench/run.*` directory.

The runner builds the actual `netq-core` target from each snapshot:

- **base** (optional): set `NETQ_BENCH_BASE` to a local Git revision, for
  example `NETQ_BENCH_BASE=HEAD tools/native-bench/run.sh` when testing local edits.
- **before** (if present): working tree copied into `build/netq-six/bench/before/`
  before the refactor. This includes the pre-existing EMA cache and same-tick
  counter reset fix. To capture a new baseline on a fresh checkout, make that
  directory and copy `native/{CMakeLists.txt,src,include}` into it before editing.
- **current**: fresh copy of those same inputs, including uncommitted sources.

## Recorded comparison

The original pre-release baseline and intermediate snapshot are historical
measurements, not revisions in the clean publication repository. The default
run measures the current checkout and does not fetch history.

Apple M4 Pro, macOS 26.5 arm64, Apple Clang 17, CMake 3.22.1 Release
(`-O3 -DNDEBUG`), concurrent host build activity. Recorded run `run.V3sSywCE`;
monitor/sampler source Git blobs `b43880c`/`0422d17` before, `268bc04`/`42ae51e` current.
Values are **p50 / p95 CPU ns per operation**, across batch averages.

| Operation | base | before | current |
| --- | ---: | ---: | ---: |
| Record fixed | 95.92 / 109.99 | 71.40 / 95.21 | 24.39 / 28.59 |
| Record varied | 93.59 / 110.29 | 91.20 / 109.49 | 83.69 / 107.53 |
| Record rejected | 11.18 / 12.86 | 11.51 / 13.25 | 4.59 / 5.10 |
| Read current report | 10.02 / 11.78 | 10.02 / 12.55 | 10.55 / 11.85 |
| Varied record + read | 108.74 / 127.67 | 102.02 / 126.67 | 99.10 / 123.50 |
| Link hint + read | 80.16 / 106.18 | 78.08 / 96.17 | 23.49 / 27.97 |
| Repeated reset + read | 22.96 / 26.16 | 22.98 / 26.35 | 23.08 / 25.39 |
| Active counter delta | 4.46 / 5.32 | 5.02 / 5.97 | 4.46 / 5.17 |
| Idle counter delta | 3.90 / 4.52 | 4.46 / 5.24 | 3.05 / 3.77 |

Separate **single-operation elapsed ns**, including timer overhead:

| Operation | base | before | current |
| --- | ---: | ---: | ---: |
| Clock only | 41 / 42 | 41 / 42 | 41 / 42 |
| Varied record + read | 125 / 167 | 125 / 167 | 84 / 166 |
| Repeated reset + read | 42 / 84 | 42 / 83 | 42 / 84 |

Monitor construction requested **4 scalar allocations / 504 bytes** in both
baselines and **1 / 432 bytes** in current. All three showed **0 / 0** over
10,000 counter + record + read updates. A separate executable counts ordinary
scalar C++ `new` (including nothrow), not arrays, aligned new, malloc, managed
allocations, allocator overhead or resident memory.

## Interpretation

One owner, default policy, synthetic disjoint 1 s windows. Fixed traffic is
1,200 kbps; varied cycles through four 128-window bands with small rate changes;
rejections use 7,999 bytes. Setup and destruction are outside timing. Inputs
and result checks are inside. Each case warms up 32,768 times. Batch costs use
101 batches of 16,384 operations (`CLOCK_THREAD_CPUTIME_ID`); latency uses
10,001 individual `steady_clock` intervals. The runner rotates executable order
and reports the median of three rounds' p50s and p95s separately.

Batch p95 is not a single-call tail. Clock quantization, CPU frequency, core
selection and concurrent work matter. The clock-only result is about as long
as an individual reset + read. Do not infer small speedups or
use these as CI thresholds. No JNI, TrafficStats I/O, lock contention, Android
callbacks, polling delay, network detection or time to a usable quality label
is measured. A reset immediately produces UNKNOWN, not a connectivity verdict.
