# RV64 native DBT prototype

This backend is isolated from the Minecraft runtime and Sedna. Its purpose is to validate the dynamic translation model and measure it independently before integration.

## Requirements

- CMake 3.20+
- C++20 compiler
- LLVM 18+ development package with ORC JIT and native target components

On Ubuntu, configure using the LLVM CMake package:

```bash
cmake -S native -B native/build -DLLVM_DIR="$(llvm-config-18 --cmakedir)" -DCMAKE_BUILD_TYPE=Release
cmake --build native/build --parallel
ctest --test-dir native/build --output-on-failure
```

Run deterministic workloads corresponding to the Java/Sedna baselines:

```bash
native/build/rv64-dbt-benchmark 100000000 1000000000 250000
native/build/rv64-dbt-benchmark 100000000 1000000000 250000 --trace
native/build/rv64-dbt-benchmark 100000000 1000000000 250000 --mixed
```

Translation and warm-up are excluded from the measured interval. Native block dispatch and retired-state accounting are included. The benchmark validates exact retirement count, PC, x0 and expected integer registers. Synthetic results are not a claim about Linux performance.

## Implemented subset

RV64I integer operations: ADDI, XORI, ORI, ANDI, SLLI, SRLI, SRAI, ADD, SUB, XOR, OR, AND, SLL, SRL, SRA, LUI, AUIPC, JAL, JALR, BEQ, BNE, BLT, BGE, BLTU and BGEU.

RV64C, loads/stores, CSR, privileged instructions, MMU, interrupts, atomics, self-modifying-code tracking and Java integration are not yet included. Unsupported instructions fail explicitly.

## Execution model

The decoder emits translation blocks ending at a control-flow instruction or the maximum block length. Guest integer registers remain LLVM SSA values within a block; LLVM O2 lowers the IR through ORC LLJIT to host machine code. Blocks are cached by guest PC. A generated LLVM dispatcher switches on guest PC and makes direct calls to already-compiled block functions. It runs across known successor blocks without returning to the C++ hash-map lookup for each block. If execution reaches an uncached PC, it returns to C++, compiles that block, and rebuilds the dispatcher. Each block still commits its architectural registers to CpuState; cross-block host-register retention is a separate optimization and is not yet implemented.

Guest code writes require `invalidate_all()`. The prototype currently uses flat identity-mapped RAM and 32-bit instruction fetches.

## Benchmark interpretation and code-generation inspection

The `--mixed` workload executes a 16-instruction loop containing dependent ADDI,
XOR, SLLI, ADD, SRLI, AND, OR, SUB and a conditional BNE. Its full register
state and final PC are checked against an independent scalar reference. Counts
and batch sizes must align to the workload's translation-block size. A requested
batch is rounded down to a whole block.

The `--trace` workload is intentionally a linear-ALU stress case. LLVM may
combine its repeated additions, so its MIPS number is a translated guest-work
throughput result, not a measure of one host operation per guest instruction.
Do not use it alone as evidence of general RV64 execution speed.

To capture pre- and post-optimization LLVM IR and the native object emitted by
ORC, run:

```bash
mkdir -p native/build/jit-dump
MINE_RV64_DBT_DUMP_DIR="$PWD/native/build/jit-dump" \
  native/build/rv64-dbt-benchmark 100000000 1000000000 250000 --mixed
llvm-objdump -d --demangle --no-show-raw-insn native/build/jit-dump/*.o
```

Each translated block produces `rv64_tb_N.pre.ll`, `rv64_tb_N.opt.ll`,
and a `jit-N.o` object. Compare the two IR files to see LLVM's transformations;
use the disassembly to inspect the host instructions. Object capture is opt-in
and has no intended effect on normal benchmark runs.
