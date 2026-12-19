# HQEMU-inspired tiered Native DBT design

## Goal

Reduce cold-region compilation latency without sacrificing steady-state MIPS. The first tier must remain executable while a hotter optimized version is prepared. The existing interpreter fallback and Native DBT opt-in behavior remain unchanged.

## Current constraints

- `rebuild_region` currently builds LLVM IR, runs the configured module pipeline, registers the module in one `LLJIT`, calls `lookup` (which may materialize machine code), validates the shared RAM `code_epoch`, and then publishes a `CompiledRegion`.
- The decoded-block cache and region index are currently owned by one DBT handle and are accessed under the C API's per-handle run serialization.
- Shared guest RAM execution is protected by `RamSync::execution`. `rebuild_region` deliberately releases that lock while LLVM and ORC work runs, then reacquires it and validates `code_epoch`.
- Region eviction calls `ResourceTracker::remove()`. A background worker must never remove a tracker for code that can still be executing.
- The current hotness counter measures region entry frequency by PC; it is not a runtime basic-block edge/trace profile.

## Required implementation shape

1. **Immutable compilation snapshot**
   - Under the existing per-handle serialization and shared-RAM lock, capture the selected decoded blocks, entry PC, scheduler mode, and `code_epoch`.
   - Build a self-contained LLVM module from that snapshot. The worker must not read `CpuState`, guest RAM, or the mutable decoded-block cache.
   - Preserve the existing translated-code-range guard semantics.

2. **Tier 1**
   - Keep the existing configurable O1 behavior as the compatibility baseline.
   - Do not globally change the default optimization level to O0.
   - If a low-latency first-tier mode is introduced, make it opt-in until cross-platform MIPS measurements show it is acceptable.

3. **Bounded background tier-2 queue**
   - Queue only hot regions, deduplicated by stable region identity and code epoch.
   - Bound queue length and drop/defer requests when saturated; never block the guest execution thread waiting for queue capacity.
   - Worker lifetime is owned by `Impl`; shutdown must stop and join the worker before destroying the ORC JIT.

4. **ORC and publication synchronization**
   - Serialize ORC operations unless the exact LLVM version's concurrency guarantees are explicitly relied upon and tested.
   - Compile the optimized module under a distinct symbol identity and resource tracker.
   - Publish a tier-2 region only after checking that its captured epoch still matches the shared `code_epoch`.
   - Keep the tier-1 region and its tracker alive until no execution can hold its function pointer. Do not perform eager tracker removal during promotion.
   - Make region lookup prefer tier 2, while preserving a safe fallback to tier 1.

5. **Invalidation and eviction**
   - Code writes, range invalidation, full invalidation, shared-epoch changes, and LRU eviction must cancel or stale-mark queued work.
   - A stale worker result must remove only its own unpublished tracker and must never clear a newer region.
   - Resource reclamation must be deferred until active calls have left the region.

## Validation gates

- Existing Native DBT CTest suite and Sedna/JNI differential tests pass on Linux and Windows.
- New deterministic tests cover promotion, duplicate queue suppression, queue saturation, invalidation during compilation, stale-result rejection, shutdown with queued work, and execution during promotion.
- Benchmark the same guest workload with identical region sizes and cache settings. Record cold compile latency, time-to-first-execution, steady-state MIPS, and variance.
- Do not enable tiered mode by default unless steady-state MIPS remains within the agreed regression budget and cold latency improves materially.

## Current status

This document records the implementation contract. It does not claim that background compilation or tier promotion is implemented. The existing synchronous path remains the only active execution path until the above invariants are implemented and tested.
