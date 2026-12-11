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
```

Translation and warm-up are excluded from the measured interval. Native block dispatch and retired-state accounting are included. The benchmark validates exact retirement count, PC, x0 and expected integer registers. Synthetic results are not a claim about Linux performance.

## Implemented subset

RV64I integer operations: ADDI, XORI, ORI, ANDI, SLLI, SRLI, SRAI, ADD, SUB, XOR, OR, AND, SLL, SRL, SRA, LUI, AUIPC, JAL, JALR, BEQ, BNE, BLT, BGE, BLTU and BGEU.

RV64C, loads/stores, CSR, privileged instructions, MMU, interrupts, atomics, self-modifying-code tracking and Java integration are not yet included. Unsupported instructions fail explicitly.

## Execution model

The decoder emits translation blocks ending at a control-flow instruction or the maximum block length. Guest integer registers remain LLVM SSA values within a block; LLVM O2 lowers the IR through ORC LLJIT to host machine code. Blocks are cached by guest PC. The initial dispatcher returns to C++ lookup after each block; direct block chaining is a later optimization.

Guest code writes require `invalidate_all()`. The prototype currently uses flat identity-mapped RAM and 32-bit instruction fetches.
