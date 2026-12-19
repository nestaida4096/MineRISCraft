# Runtime performance observation: bd6834f / latest(2).log

## Provenance

- Source revision under investigation: `bd6834f0c004400fdf95fd5d997bdc81e9eb3a12`
- Log: `latest(2).log` (user-provided)
- Purpose: validate MIPS accounting and retain all potentially useful measurements for later bottleneck analysis.
- This is a transcription/analysis record, not a claim that the values were independently reproduced.

## Progress samples

| Retired | Delta | sampleMs | execMs | execMs interval increase |
|---:|---:|---:|---:|---:|
| 1,000,000 | 0 | 49,995.8 | 49,995.8 | baseline |
| 2,000,000 | 1,000,000 | 11,894.9785 | 61,708.6 | 11,712.7 |
| 3,000,011 | 1,000,011 | 14,724.77 | 76,428.5 | 14,719.9 |
| 4,000,011 | 1,000,000 | 49,883.32 | 126,310.5 | 49,882.1 |

The MIPS formula used by the current worker is:

`MIPS = instructionsDelta * 1000 / elapsedNanos`

This is dimensionally correct for millions of instructions per second. Wall-clock MIPS and board-step-derived execution MIPS are different measurements. Board-step time is not guaranteed to be native-only execution time.

## Batch observations

| Sample | lastBatch retired | lastBatch nanos | maxBatchMs |
|---:|---:|---:|---:|
| 1 | 45 | 113.2 ms | 20,263.7937 |
| 2 | 250,000 | 1,573.0089 ms | 20,263.7937 |
| 3 | 250,011 | 11,210.2 ms | 20,263.7937 |
| 4 | 12 | 0.0416 ms | 26,978.64 |

- batches: 5, 9, 13, 18.
- The third reported batch is especially slow and should be retained as an outlier for investigation.

## Scheduler and board timing fields

| Sample | managerTickAvgUs | sliceAvgUs | boardStepAvgUs |
|---:|---:|---:|---:|
| 2 | 11,712,813 | 50,182,761 | 2,928,182 |
| 3 | 14,719,965 | 11,717,943 | 3,679,971 |
| 4 | 49,882,125 | 14,721,243 | 9,976,425 |

The field names suggest averages, but the observed magnitudes and relationships need source-level interpretation. Preserve both raw totals and averages in future logs; do not infer semantics from names alone.

## Native DBT observations

- nativeRuns: 36, 92, 155, 207.
- nativeRetired: approximately 3,095,146 at the final sample.
- nativeFallbacks: 6 at the final sample.
- nativeCachedBlocks: 361, 235, 0, 736.
- nativeLastExit included `BUDGET_EXHAUSTED` and `INTERPRETER_REQUIRED`.

The cache count reaching zero is an observation, not a proven explanation. Possible invalidation/rebuild or snapshot timing must be distinguished by additional instrumentation.

## Interpretation and open questions

1. MIPS unit conversion is dimensionally correct; confirm the exact runtime source and interval boundaries in subsequent tests.
2. The measured wall interval and board-step cumulative-time delta are close in later samples, so the long delay is not explained solely by logging or scheduler idle time.
3. `R5Board.step()` time may include interpreter fallback, DBT work, memory handling, compilation, locking, and other internal costs; it is not native-only time.
4. The 250,011-instruction / 11,210.2 ms batch needs per-batch timing and exit/fallback context.
5. Determine the exact aggregation semantics of `managerTickAvgUs`, `sliceAvgUs`, and `boardStepAvgUs`.
6. Correlate GC, scheduler wait, worker slice gap, guest I/O, batch overhead, native run/fallback deltas, and cache invalidation.
7. Do not discard zero values, outliers, unavailable values, or errors. Label unavailable metrics explicitly.

## Required fields for future performance records

Always retain:

- Provenance: commit SHA, branch, artifact/build ID, log filename, timestamp.
- Environment: OS/version, architecture, CPU model and logical processor count, Java/JVM version, heap settings, Minecraft/mod/loader versions, native library and LLVM versions.
- Runtime configuration: interpreter/native mode, native batch, tiered-JIT settings, optimization level, VM RAM, vCPU count, scheduler/budget settings.
- Progress: retired, delta, sample elapsed, wall MIPS, execution elapsed, execution MIPS.
- Batch: count, last batch retired/time/start PC/end PC, max batch time, interval batch count and interval total/max/mean where available.
- Scheduler: slice count/total/max/mean, manager tick total/max/mean, executor total, scheduler overhead, slice gap, budget wait, guest I/O.
- Native: hook/run/retired/fallback cumulative counters and interval deltas, fallback reasons, last exit, cached and peak blocks, invalidation counts.
- JIT/locking: compile requests/completions/failures, queue depth/full events, compile duration, publication wait, mutex wait/hold time.
- Memory: read/write counts and bytes, RAM invalidations, translation/cache invalidations, memory-path timings.
- Runtime health: GC count/time, exceptions, crash details, missing/unsupported metrics.

Use `not_measured`, `unsupported`, and `collection_failed` as distinct states. Never silently omit an unavailable metric.

## Implementation status

- Added interval-total and interval-delta logging in `VmExecutionWorker` in commit `5fbe66f2d22c2107aa6585c05ab694e6c4dd2d4a`.
- Build and test status for that commit: pending; no successful CI run is recorded here.
