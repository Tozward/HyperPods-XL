# Performance benchmarks

The micro-benchmarks under `bench/` measure the protocol and logging hot paths that run at
50-100 Hz (motion frames, advertisement decodes, head-tracker updates) or on every host
command (log records, MAC validation).

## Running

Both runners execute each benchmark in its own process (median of 9 samples after warm-up),
so JIT state and heap from one benchmark cannot skew the next.

- JVM: `./gradlew :bench:run` or `JAVA_HOME=... scripts/bench.sh jvm`
- Device (any attached Android with `dalvikvm`): `scripts/bench.sh device`
- Both, into `bench/out`: `scripts/bench.sh both` (override with `BENCH_OUT=dir`)
- Compare two runs: `scripts/bench-report.py bench/baseline bench/after`

`scripts/bench.sh` builds `bench/build/device/hyperpods-bench.jar`, dexes it with the newest
`d8` under `$ANDROID_HOME/build-tools`, pushes it to `/data/local/tmp/hyperpods-bench.dex` and
runs `bench.BenchMainKt` with the device's `dalvikvm`. The same jar runs on the JVM; allocation
counters are only available on the JVM (`com.sun.management.ThreadMXBean`).

## Baseline (before the optimisations)

Recorded from `3a30556` with the benchmark harness from this change (the harness itself is not
in the baseline tree; `bench/baseline` holds the raw JSON).

### JVM

| benchmark | ns/op | alloc B/op |
| --- | ---: | ---: |
| framer/motion-stream | 271.2 | 674.3 |
| reports/motion-stream | 662.4 | 1620.4 |
| aacp/decode-control | 153.5 | 168.1 |
| aacp/decode-battery | 319.7 | 1080.1 |
| aacp/decode-conversation | 63.7 | 24.1 |
| motion/services | 189.4 | 440.2 |
| motion/decode | 385.8 | 1040.4 |
| motion/services+decode | 535.4 | 1480.4 |
| motion/headtracker-update | 434.3 | 1207.5 |
| proximity/matches-identity | 3754.4 | 8160.2 |
| proximity/decode-encrypted | 6096.3 | 7072.1 |
| proximity/decode-plain | 318.8 | 352.1 |
| case/decode | 2419.3 | 5432.1 |
| adv/proximity-messages | 5742.6 | 7264.1 |
| diag/redact | 1182.6 | 794.4 |
| diag/limit-utf8 | 528.7 | 880.1 |
| diag/buffer-add | 1402.1 | 1007.5 |
| diag/write | 4004.7 | 2092.6 |
| smartrouting/is-valid-mac | 151.3 | 216.1 |
| smartrouting/snapshot | 138.6 | 304.1 |

### Device (Xiaomi 25098PN5AC, Android 17 / API 37, dalvikvm)

| benchmark | ns/op |
| --- | ---: |
| framer/motion-stream | 2375.7 |
| reports/motion-stream | 5978.2 |
| aacp/decode-control | 2142.4 |
| aacp/decode-battery | 2773.5 |
| aacp/decode-conversation | 1509.9 |
| motion/services | 2094.8 |
| motion/decode | 5626.3 |
| motion/services+decode | 2621.1 |
| motion/headtracker-update | 2986.1 |
| proximity/matches-identity | 15649.0 |
| proximity/decode-encrypted | 8963.9 |
| proximity/decode-plain | 573.5 |
| case/decode | 5150.7 |
| adv/proximity-messages | 9142.7 |
| diag/redact | 8044.1 |
| diag/limit-utf8 | 318.3 |
| diag/buffer-add | 8518.8 |
| diag/write | 20861.3 |
| smartrouting/is-valid-mac | 2025.7 |
| smartrouting/snapshot | 741.9 |

## After the optimisations

Raw data in `bench/after`; run `scripts/bench-report.py` for the before/after table.

JVM (allocation counters from the JVM runner; device runner has none):

| benchmark | before ns | after ns | speedup | before B/op | after B/op |
| --- | ---: | ---: | ---: | ---: | ---: |
| framer/motion-stream | 271.2 | 192.5 | 1.41x | 674.3 | 124.1 |
| reports/motion-stream | 662.4 | 235.7 | 2.81x | 1620.4 | 129.3 |
| aacp/decode-control | 153.5 | 108.2 | 1.42x | 168.1 | 80.1 |
| aacp/decode-battery | 319.7 | 109.1 | 2.93x | 1080.1 | 160.1 |
| aacp/decode-conversation | 63.7 | 62.9 | 1.01x | 24.1 | 24.1 |
| motion/services | 189.4 | 118.1 | 1.60x | 440.2 | 208.2 |
| motion/decode | 385.8 | 246.9 | 1.56x | 1040.4 | 504.4 |
| motion/services+decode | 535.4 | 347.3 | 1.54x | 1480.4 | 712.4 |
| motion/headtracker-update | 434.3 | 262.6 | 1.65x | 1207.5 | 193.0 |
| proximity/matches-identity | 3754.4 | 293.1 | 12.81x | 8160.2 | 136.1 |
| proximity/decode-encrypted | 6096.3 | 458.7 | 13.29x | 7072.1 | 336.1 |
| proximity/decode-plain | 318.8 | 245.0 | 1.30x | 352.1 | 192.1 |
| case/decode | 2419.3 | 380.0 | 6.37x | 5432.1 | 200.1 |
| adv/proximity-messages | 5742.6 | 429.6 | 13.37x | 7264.1 | 472.1 |
| diag/redact | 1182.6 | 1190.3 | 0.99x | 794.4 | 794.4 |
| diag/limit-utf8 | 528.7 | 539.1 | 0.98x | 880.1 | 880.1 |
| diag/buffer-add | 1402.1 | 1417.0 | 0.99x | 1007.5 | 1031.5 |
| diag/write | 4004.7 | 3988.5 | 1.00x | 2092.6 | 2113.9 |
| smartrouting/is-valid-mac | 151.3 | 26.2 | 5.77x | 216.1 | 0.1 |
| smartrouting/snapshot | 138.6 | 136.3 | 1.02x | 304.1 | 304.1 |

Device:

| benchmark | before ns | after ns | speedup |
| --- | ---: | ---: | ---: |
| framer/motion-stream | 2375.7 | 755.2 | 3.15x |
| reports/motion-stream | 5978.2 | 761.7 | 7.85x |
| aacp/decode-control | 2142.4 | 777.3 | 2.76x |
| aacp/decode-battery | 2773.5 | 745.1 | 3.72x |
| aacp/decode-conversation | 1509.9 | 652.6 | 2.31x |
| motion/services | 2094.8 | 1639.1 | 1.28x |
| motion/decode | 5626.3 | 2991.9 | 1.88x |
| motion/services+decode | 2621.1 | 1975.5 | 1.33x |
| motion/headtracker-update | 2986.1 | 1358.7 | 2.20x |
| proximity/matches-identity | 15649.0 | 1310.9 | 11.94x |
| proximity/decode-encrypted | 8963.9 | 1502.8 | 5.96x |
| proximity/decode-plain | 573.5 | 727.4 | 0.79x |
| case/decode | 5150.7 | 1560.6 | 3.30x |
| adv/proximity-messages | 9142.7 | 2553.2 | 3.58x |
| diag/redact | 8044.1 | 7986.3 | 1.01x |
| diag/limit-utf8 | 318.3 | 357.9 | 0.89x |
| diag/buffer-add | 8518.8 | 8534.0 | 1.00x |
| diag/write | 20861.3 | 21252.2 | 0.98x |
| smartrouting/is-valid-mac | 2025.7 | 163.2 | 12.41x |
| smartrouting/snapshot | 741.9 | 851.0 | 0.87x |

Device numbers are noisier (per-process ART compilation, shared device), so a few tiny
benchmarks read slower than baseline; the allocation reductions on the JVM side and the
structural changes are the meaningful signal. `proximity/decode-plain` allocates less but the
device run was noisy; repeated runs swing between ~400 and ~730 ns.

## Changes covered by the benchmarks

- `AacpFramer`/`AacpReports`: growable buffer + cursor instead of `pending += data`/`drop()`
  copies; shared `Aacp.header`; motion frames are framed but never decoded into the replay
  snapshot; `decode(packet, offset, end)` avoids slicing when the caller already owns the frame.
- `MotionCodec`: zero-copy protobuf field ranges (`Field.start/end`) instead of
  `copyOfRange` per field; `IoSerial.dictionary(bytes, start, length)`; `inspect()` returns
  pose and descriptors from one envelope pass; `motionOrAcknowledgement()` parses the
  envelope once; `Quaternion.rotationVectorInto` / `MotionCalibration.applyInto` /
  `toHeadToStageInto`; `AdaptiveHeadTracker.update(..., out)` keeps neutral/previous
  quaternions as doubles and reuses scratch arrays (zero per-frame allocations).
- `ProximityCodec`/`CaseStatusCodec`: cached per-thread AES-ECB ciphers keyed by key bytes
  (`AesEcb`), hand-written MAC parse and hex formatting, no `Regex`/`split`/`format` per
  advertisement.
- `SmartRoutingCodec.isValidMac`: character scan instead of regex (zero allocations).
- `HostSpatialTracker`: `inspect()` per packet, reused scratch arrays, single-flight pose
  dispatch (`poseScheduled`), `SpatialWire.POSE_FAST` Parcel path (no Bundles), calibration
  cache keyed by `addr|model|fw|side`, and `prepareMotion` waits on a condition with the same
  timeouts instead of sleeping through fixed delays.
- `SpatialHost`: `POSE_FAST` handler, cached localized status strings, cached legacy-preference
  migration result, watchdog refresh throttled to 2 s (pose-timeout check stays at 250 ms).
- `SpatialBridgeClient`: pose fast path; one reusable single-thread executor for
  `syncPlaybackState` instead of a new `Thread` per call; request() no longer copies the
  caller's fresh Bundle.
- `NativeAacpHost`/`HostControlSession`: frames fed in place (no `Arrays.copyOfRange`), packet
  delivery outside the host lock, and 0x17 motion frames bypass the `ioHandler` queue.
- `AdvertisementParser`/`HubHost`: check manufacturer data before IRK resolution; `parse()`
  reports whether anything changed so unrelated advertisers do not rebuild the state snapshot;
  hot preferences cached with a change listener; `HostSmartRouting.localBluetoothMac/Name`
  cached for 30 s.
- `HookStrings`: module Resources cached per host context and configuration.
- `NativeControlPanelAdapter`: resource IDs cached per package/type/name; `%02X` replaced.
- `ConversationAudioHost`: playback callback marks configs dirty; the 250 ms watchdog only
  walks the reflection path when dirty or once per second.
- `DiagnosticLog`/`DiagnosticLogBuffer`: buffer trusts pre-redacted records (`add(record, true)`)
  and stores per-record byte size so eviction does not re-encode; PID cached.
- `DeviceRepository.saveDiagnostics`: deferred write skipped when nothing is dirty.
- C++ `stack.cpp`: `logs_left` does a plain load once the limit is reached; route helpers
  resolve `codec_for_info` once and pass it to `VendorDispatch` overloads.
