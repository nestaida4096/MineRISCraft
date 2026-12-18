#include "mineriscraft/rv64_dbt.hpp"

#include <chrono>
#include <cstddef>
#include <cstdint>
#include <iostream>
#include <stdexcept>
#include <vector>

using mineriscraft::dbt::CpuState;
using mineriscraft::dbt::Rv64Dbt;

namespace {
constexpr std::uint64_t guest_base = 0x80000000ULL;
constexpr std::size_t region_count = 35;
constexpr std::size_t blocks_per_region = 16;
constexpr std::size_t alu_instructions_per_block = 32;
constexpr std::size_t instructions_per_block = alu_instructions_per_block + 3;
constexpr std::size_t total_blocks = region_count * blocks_per_region;
constexpr std::size_t total_instructions = total_blocks * instructions_per_block;
constexpr std::size_t external_invalidation_notifications = 544;

void require(bool condition, const char* message) {
    if (!condition) throw std::runtime_error(message);
}

void put32(std::vector<std::uint8_t>& ram, std::size_t offset, std::uint32_t value) {
    for (unsigned byte = 0; byte < 4; ++byte) {
        ram[offset + byte] = static_cast<std::uint8_t>(value >> (byte * 8U));
    }
}

std::uint32_t encode_i(unsigned immediate, unsigned rs1, unsigned funct3,
        unsigned rd, unsigned opcode = 0x13U) {
    return ((immediate & 0xfffU) << 20U) | (rs1 << 15U)
            | (funct3 << 12U) | (rd << 7U) | opcode;
}

std::uint32_t encode_s(unsigned immediate, unsigned rs1, unsigned rs2,
        unsigned funct3) {
    const auto value = immediate & 0xfffU;
    return (((value >> 5U) & 0x7fU) << 25U) | (rs2 << 20U)
            | (rs1 << 15U) | (funct3 << 12U)
            | ((value & 0x1fU) << 7U) | 0x23U;
}

std::uint32_t encode_j(int immediate) {
    const auto value = static_cast<std::uint32_t>(immediate) & 0x1fffffU;
    return (((value >> 20U) & 1U) << 31U)
            | (((value >> 1U) & 0x3ffU) << 21U)
            | (((value >> 11U) & 1U) << 20U)
            | (((value >> 12U) & 0xffU) << 12U)
            | 0x6fU; // JAL x0, immediate
}

void build_cold_region_chain(std::vector<std::uint8_t>& ram) {
    constexpr unsigned alu_funct3[] = {0U, 4U, 6U, 7U, 1U, 5U};
    for (std::size_t block = 0; block < total_blocks; ++block) {
        const auto block_offset = block * instructions_per_block * sizeof(std::uint32_t);

        // Use a varied, deterministic integer mix so each generated region has
        // a substantial LLVM IR body rather than only a tiny branch stub.
        for (std::size_t index = 0; index < alu_instructions_per_block; ++index) {
            const auto reg = 1U + static_cast<unsigned>(index % 29U); // x1..x29
            const auto funct3 = alu_funct3[index % (sizeof(alu_funct3) / sizeof(alu_funct3[0]))];
            const auto immediate = funct3 == 1U || funct3 == 5U
                    ? static_cast<unsigned>((index * 7U) % 64U)
                    : static_cast<unsigned>((index % 31U) + 1U);
            put32(ram, block_offset + index * 4U,
                    encode_i(immediate, reg, funct3, reg));
        }

        const auto store_offset = block_offset + alu_instructions_per_block * 4U;
        put32(ram, store_offset, encode_s(0U, 30U, 1U, 3U)); // SD x1,0(x30)
        put32(ram, store_offset + 4U, encode_i(0U, 30U, 3U, 2U, 0x03U)); // LD x2,0(x30)
        put32(ram, store_offset + 8U, encode_j(4)); // JAL to the next basic block
    }
}

std::uint64_t read_u64(const std::vector<std::uint8_t>& ram, std::size_t offset) {
    std::uint64_t value = 0;
    for (unsigned byte = 0; byte < 8; ++byte) {
        value |= std::uint64_t(ram[offset + byte]) << (byte * 8U);
    }
    return value;
}
} // namespace

int main() try {
    constexpr std::size_t code_bytes = total_blocks * instructions_per_block * 4U;
    constexpr std::size_t data_offset = code_bytes + 128U;
    std::vector<std::uint8_t> ram(code_bytes + 4096U);
    build_cold_region_chain(ram);

    CpuState state{};
    state.ram = ram.data();
    state.ram_base = guest_base;
    state.ram_size = ram.size();
    state.pc = guest_base;
    state.x[30] = guest_base + data_offset;

    Rv64Dbt dbt;
    const auto started = std::chrono::steady_clock::now();
    const auto retired = dbt.run(state, total_instructions);
    const auto elapsed = std::chrono::steady_clock::now() - started;
    const auto elapsed_ms =
            std::chrono::duration<double, std::milli>(elapsed).count();

    require(retired == total_instructions, "cold JIT workload retired an unexpected instruction count");
    require(state.retired == total_instructions, "architectural retired count mismatch");
    require(state.pc == guest_base + code_bytes, "cold JIT workload ended at an unexpected PC");
    require(state.x[0] == 0, "x0 was modified");
    require(state.x[2] == state.x[1], "final load did not observe the preceding store");
    require(read_u64(ram, data_offset) == state.x[1], "guest RAM store result mismatch");
    require(dbt.region_build_count() == region_count,
            "cold JIT workload did not build the expected number of regions");
    require(dbt.cached_region_count() == region_count,
            "compiled region cache did not retain all cold JIT regions");
    require(dbt.cached_blocks() == total_blocks,
            "decoded block cache did not retain all generated basic blocks");

    // Reproduce the observed high notification count with writes well outside
    // every translated code range. These notifications must not evict code.
    const auto invalidation_address = guest_base + code_bytes + 2048U;
    const auto invalidation_started = std::chrono::steady_clock::now();
    for (std::size_t index = 0; index < external_invalidation_notifications; ++index) {
        dbt.invalidate_range(invalidation_address, 1U);
    }
    const auto invalidation_elapsed = std::chrono::steady_clock::now() - invalidation_started;
    const auto invalidation_ms =
            std::chrono::duration<double, std::milli>(invalidation_elapsed).count();

    // A cache hit flushes the accumulated timing counters without another build.
    state.pc = guest_base;
    require(dbt.run(state, 1U) == 1U,
            "cached region did not resume after non-overlapping invalidations");
    require(dbt.region_build_count() == region_count
            && dbt.cached_region_count() == region_count
            && dbt.cached_blocks() == total_blocks,
            "non-overlapping invalidations unexpectedly discarded translated code");

    std::cout << "MineRISCraft cold ORC region stress test\n"
              << "hostTriple=" << dbt.host_triple() << '\n'
              << "regionsRequested=" << region_count << '\n'
              << "blocksPerRegion=" << blocks_per_region << '\n'
              << "totalBlocks=" << total_blocks << '\n'
              << "instructionsPerBlock=" << instructions_per_block << '\n'
              << "totalInstructions=" << total_instructions << '\n'
              << "retired=" << retired << '\n'
              << "elapsedMs=" << elapsed_ms << '\n'
              << "averageRegionBuildWallMs=" << elapsed_ms / region_count << '\n'
              << "externalInvalidationNotifications=" << external_invalidation_notifications << '\n'
              << "externalInvalidationWallMs=" << invalidation_ms << '\n'
              << "regionBuilds=" << dbt.region_build_count() << '\n'
              << "cachedRegions=" << dbt.cached_region_count() << '\n'
              << "cachedBlocks=" << dbt.cached_blocks() << '\n'
              << "finalDataWord=" << read_u64(ram, data_offset) << '\n'
              << "validation=PASS\n";
    return 0;
} catch (const std::exception& error) {
    std::cerr << "cold-jit-stress-error: " << error.what() << '\n';
    return 1;
}
