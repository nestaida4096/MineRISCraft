#include "mineriscraft/rv64_dbt.hpp"
#include <chrono>
#include <cstdint>
#include <iomanip>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>

using mineriscraft::dbt::CpuState;
using mineriscraft::dbt::Rv64Dbt;

namespace {
constexpr std::uint64_t base = 0x80000000ULL;

void put32(std::vector<std::uint8_t>& ram, std::size_t off, std::uint32_t v) {
    for (unsigned i = 0; i < 4; ++i) ram[off + i] = static_cast<std::uint8_t>(v >> (i * 8U));
}

std::uint32_t enc_i(unsigned imm, unsigned rs1, unsigned funct3, unsigned rd, unsigned opcode = 0x13) {
    return ((imm & 0xfffU) << 20U) | (rs1 << 15U) | (funct3 << 12U) | (rd << 7U) | opcode;
}
std::uint32_t enc_r(unsigned funct7, unsigned rs2, unsigned rs1, unsigned funct3, unsigned rd) {
    return (funct7 << 25U) | (rs2 << 20U) | (rs1 << 15U) | (funct3 << 12U) | (rd << 7U) | 0x33U;
}
std::uint32_t enc_b(int imm, unsigned rs2, unsigned rs1, unsigned funct3) {
    const auto u = static_cast<std::uint32_t>(imm) & 0x1fffU;
    return (((u >> 12U) & 1U) << 31U) | (((u >> 5U) & 0x3fU) << 25U) |
           (rs2 << 20U) | (rs1 << 15U) | (funct3 << 12U) |
           (((u >> 1U) & 0xfU) << 8U) | (((u >> 11U) & 1U) << 7U) | 0x63U;
}

std::uint32_t enc_j(int imm, unsigned rd = 0) {
    const auto u = static_cast<std::uint32_t>(imm) & 0x1fffffU;
    return (((u >> 20U) & 1U) << 31U) | (((u >> 1U) & 0x3ffU) << 21U)
            | (((u >> 11U) & 1U) << 20U) | (((u >> 12U) & 0xffU) << 12U)
            | (rd << 7U) | 0x6fU;
}

void run_exact(Rv64Dbt& dbt, CpuState& s, std::uint64_t count, std::uint64_t batch,
        const char* phase, bool progress) {
    const auto start = s.retired;
    std::uint64_t calls = 0;
    while (s.retired - start < count) {
        const auto remain = count - (s.retired - start);
        const auto request = remain < batch ? remain : batch;
        if (progress) {
            std::cerr << "phase=" << phase << " call=" << calls
                      << " beforeRetired=" << s.retired
                      << " pc=0x" << std::hex << s.pc << std::dec
                      << " request=" << request << " cachedBlocks=" << dbt.cached_blocks()
                      << " status=enter" << std::endl;
        }
        const auto call_start = std::chrono::steady_clock::now();
        const auto executed = dbt.run(s, request);
        const auto call_ns = std::chrono::duration_cast<std::chrono::nanoseconds>(
                std::chrono::steady_clock::now() - call_start).count();
        ++calls;
        if (progress) {
            std::cerr << "phase=" << phase << " call=" << (calls - 1)
                      << " executed=" << executed << " callElapsedMs="
                      << std::fixed << std::setprecision(3)
                      << static_cast<double>(call_ns) / 1.0e6
                      << " afterRetired=" << s.retired
                      << " pc=0x" << std::hex << s.pc << std::dec
                      << " cachedBlocks=" << dbt.cached_blocks()
                      << " status=leave" << std::endl;
        }
        if (!executed && !s.halted) {
            throw std::runtime_error("DBT returned zero instructions during benchmark");
        }
    }
    if (s.retired - start != count) throw std::runtime_error("retired count mismatch");
}

void build_mixed(std::vector<std::uint8_t>& ram) {
    const std::uint32_t code[] = {
        enc_i(1, 1, 0, 1),                         // addi x1,x1,1
        enc_i(3, 1, 0, 2),                         // addi x2,x1,3
        enc_r(0, 1, 2, 4, 3),                     // xor x3,x2,x1
        enc_i(2, 3, 1, 4),                         // slli x4,x3,2
        enc_r(0, 2, 4, 0, 5),                     // add x5,x4,x2
        enc_i(1, 5, 5, 6),                         // srli x6,x5,1
        enc_r(0, 3, 6, 7, 7),                     // and x7,x6,x3
        enc_r(0, 1, 7, 6, 8),                     // or x8,x7,x1
        enc_r(0x20, 2, 8, 0, 9),                  // sub x9,x8,x2
        enc_i(7, 9, 0, 10),                        // addi x10,x9,7
        enc_r(0, 5, 10, 4, 11),                   // xor x11,x10,x5
        enc_i(1, 11, 1, 12),                       // slli x12,x11,1
        enc_r(0, 6, 12, 0, 13),                   // add x13,x12,x6
        enc_i(0xfff, 31, 0, 31),                   // addi x31,x31,-1
        enc_i(5, 13, 0, 14),                       // addi x14,x13,5
        enc_b(-60, 0, 31, 1)                       // bne x31,x0,-60
    };
    for (std::size_t i = 0; i < sizeof(code) / sizeof(code[0]); ++i) put32(ram, i * 4, code[i]);
}

void build_region(std::vector<std::uint8_t>& ram) {
    // Three cached guest blocks form a loop with a conditional diamond.
    // Both branch successors jump back to the entry, forcing cross-block
    // register PHIs in the generated native region.
    put32(ram, 0, enc_i(1, 1, 0, 1));       // addi x1,x1,1
    put32(ram, 4, enc_i(0xfff, 31, 0, 31)); // addi x31,x31,-1
    put32(ram, 8, enc_b(12, 0, 31, 1));    // bne x31,x0,+12
    put32(ram, 12, enc_i(3, 1, 0, 2));     // fallthrough: addi x2,x1,3
    put32(ram, 16, enc_j(-16));            // jal x0,entry
    put32(ram, 20, enc_i(5, 1, 0, 2));     // taken: addi x2,x1,5
    put32(ram, 24, enc_j(-24));            // jal x0,entry
}

void reference_region(CpuState& s, std::uint64_t iterations) {
    for (std::uint64_t i = 0; i < iterations; ++i) {
        ++s.x[1];
        --s.x[31];
        s.x[2] = s.x[31] == 0 ? s.x[1] + 3 : s.x[1] + 5;
    }
    s.pc = base;
    s.x[0] = 0;
}

void reference_mixed(CpuState& s, std::uint64_t iterations) {
    for (std::uint64_t i = 0; i < iterations; ++i) {
        s.x[1] += 1;
        s.x[2] = s.x[1] + 3;
        s.x[3] = s.x[2] ^ s.x[1];
        s.x[4] = s.x[3] << 2U;
        s.x[5] = s.x[4] + s.x[2];
        s.x[6] = s.x[5] >> 1U;
        s.x[7] = s.x[6] & s.x[3];
        s.x[8] = s.x[7] | s.x[1];
        s.x[9] = s.x[8] - s.x[2];
        s.x[10] = s.x[9] + 7;
        s.x[11] = s.x[10] ^ s.x[5];
        s.x[12] = s.x[11] << 1U;
        s.x[13] = s.x[12] + s.x[6];
        --s.x[31];
        s.x[14] = s.x[13] + 5;
    }
    s.pc = base + 64;
    s.x[0] = 0;
}
}

int main(int argc, char** argv) try {
    const auto warm = argc > 1 ? std::stoull(argv[1]) : 100'000'000ULL;
    const auto measure = argc > 2 ? std::stoull(argv[2]) : 1'000'000'000ULL;
    const auto requested_batch = argc > 3 ? std::stoull(argv[3]) : 250'000ULL;
    const std::string mode = argc > 4 ? argv[4] : "--integer";
    const bool mixed = mode == "--mixed";
    const bool trace = mode == "--trace";
    const bool region = mode == "--region";
    if (mode != "--integer" && !mixed && !trace && !region) throw std::invalid_argument("mode must be --integer, --mixed, --trace, or --region");
    if (!warm || !measure || !requested_batch) throw std::invalid_argument("counts must be positive");
    const auto block_size = mixed ? 16ULL : (trace ? 256ULL : (region ? 5ULL : 4ULL));
    const auto batch = requested_batch - requested_batch % block_size;
    if (!batch) throw std::invalid_argument("batch is smaller than one translation block");
    if (warm % block_size || measure % block_size || batch % block_size)
        throw std::invalid_argument("warmup, measured and batch counts must be multiples of the workload block size");

    std::vector<std::uint8_t> ram(4096);
    if (mixed) {
        build_mixed(ram);
    } else if (region) {
        build_region(ram);
    } else if (trace) {
        for (std::size_t i = 0; i < 255; ++i) put32(ram, i * 4, 0x00108093U);
        put32(ram, 255 * 4, 0xc05ff06fU); // JAL x0,-1020
    } else {
        put32(ram, 0, 0x00108093U);
        put32(ram, 4, 0x00110113U);
        put32(ram, 8, 0x00118193U);
        put32(ram, 12, 0xff5ff06fU); // JAL x0,-12
    }

    CpuState state{};
    state.ram = ram.data();
    state.ram_base = base;
    state.ram_size = ram.size();
    state.pc = base;
    if (mixed) state.x[31] = (warm + measure) / block_size;
    else if (region) state.x[31] = warm / block_size;

    const bool progress = region;
    if (progress) std::cerr << "phase=jit-init status=enter" << std::endl;
    Rv64Dbt dbt;
    if (progress) std::cerr << "phase=jit-init status=leave" << std::endl;
    if (progress) std::cerr << "phase=warmup status=enter instructions=" << warm << std::endl;
    run_exact(dbt, state, warm, batch, "warmup", progress);
    if (progress) std::cerr << "phase=warmup status=leave retired=" << state.retired << std::endl;
    const auto start = state.retired;
    const auto t0 = std::chrono::steady_clock::now();
    if (progress) std::cerr << "phase=measure status=enter instructions=" << measure << std::endl;
    run_exact(dbt, state, measure, batch, "measure", progress);
    if (progress) std::cerr << "phase=measure status=leave retired=" << state.retired << std::endl;
    const auto ns = std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now() - t0).count();
    const auto retired = state.retired - start;
    const double seconds = static_cast<double>(ns) / 1.0e9;
    const double mips = static_cast<double>(retired) / seconds / 1.0e6;

    CpuState expected{};
    const auto total = warm + measure;
    if (mixed) {
        expected.x[31] = total / block_size;
        reference_mixed(expected, total / block_size);
    } else if (region) {
        expected.x[31] = warm / block_size;
        reference_region(expected, total / block_size);
    } else {
        const auto loops = total / block_size;
        expected.x[1] = loops * (trace ? 255ULL : 1ULL);
        if (!trace) expected.x[2] = expected.x[3] = loops;
        expected.pc = base;
    }

    bool state_ok = retired == measure && state.pc == expected.pc && state.x[0] == 0;
    for (unsigned i = 1; i < 32; ++i) state_ok = state_ok && state.x[i] == expected.x[i];
    if (!state_ok) throw std::runtime_error("CPU state validation failed against independent reference");

    std::cout << "MineRISCraft RV64 ORC DBT benchmark\n"
              << "hostTriple=" << dbt.host_triple()
              << "\nworkload=" << (mixed ? "mixed-dependent-alu-branch" : (region ? "multi-block-ssa-diamond-loop" : (trace ? "linear-alu-trace" : "integer-loop")))
              << "\nwarmupInstructions=" << warm << "\nmeasuredInstructions=" << retired
              << "\nbatchInstructions=" << batch << "\nblockInstructions=" << block_size
              << "\nelapsedMs=" << std::fixed << std::setprecision(3) << seconds * 1000
              << "\nmips=" << mips << "\npc=0x" << std::hex << state.pc
              << " expectedPc=0x" << expected.pc << std::dec
              << "\ncachedBlocks=" << dbt.cached_blocks() << "\nvalidation=PASS\n";
    for (unsigned i = 1; i < 32; ++i) {
        if (state.x[i] != 0 || expected.x[i] != 0)
            std::cout << "x" << i << "=" << state.x[i] << " expectedX" << i << "=" << expected.x[i] << "\n";
    }
    return 0;
} catch (const std::exception& e) {
    std::cerr << "benchmark-error: " << e.what() << '\n';
    return 1;
}
