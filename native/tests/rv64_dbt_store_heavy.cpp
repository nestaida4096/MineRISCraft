#include "mineriscraft/rv64_dbt.hpp"

#include <cstdint>
#include <iostream>
#include <stdexcept>
#include <vector>

using mineriscraft::dbt::CpuState;
using mineriscraft::dbt::Rv64Dbt;

namespace {
constexpr std::uint64_t base = 0x80000000ULL;
void require(bool value, const char* message) {
    if (!value) throw std::runtime_error(message);
}
void emit(std::vector<std::uint8_t>& ram, std::size_t offset, std::uint32_t value) {
    for (unsigned i = 0; i < 4; ++i)
        ram[offset + i] = static_cast<std::uint8_t>(value >> (i * 8U));
}
std::uint32_t enc_s(unsigned funct3, unsigned rs1, unsigned rs2, std::int32_t immediate) {
    const auto value = static_cast<std::uint32_t>(immediate) & 0xfffU;
    return (((value >> 5U) & 0x7fU) << 25U) | (rs2 << 20U) | (rs1 << 15U)
            | (funct3 << 12U) | ((value & 0x1fU) << 7U) | 0x23U;
}
std::uint32_t enc_b(unsigned funct3, unsigned rs1, unsigned rs2, std::int32_t offset) {
    const auto value = static_cast<std::uint32_t>(offset) & 0x1fffU;
    return (((value >> 12U) & 1U) << 31U) | (((value >> 5U) & 0x3fU) << 25U)
            | (rs2 << 20U) | (rs1 << 15U) | (funct3 << 12U)
            | (((value >> 1U) & 0xfU) << 8U) | (((value >> 11U) & 1U) << 7U)
            | 0x63U;
}
}

int main() try {
    constexpr std::uint64_t iterations = 512;
    constexpr std::uint64_t expected_instructions = iterations * 4;
    std::vector<std::uint8_t> ram(4096);

    // Each loop iteration performs one native SW, advances the destination,
    // decrements the loop counter, and branches. The workload is intentionally
    // store-heavy while keeping the translated instruction stream small and hot.
    emit(ram, 0, enc_s(2, 1, 2, 0));                  // SW x2,0(x1)
    emit(ram, 4, 0x00408093U);                        // ADDI x1,x1,4
    emit(ram, 8, 0xfff18193U);                        // ADDI x3,x3,-1
    emit(ram, 12, enc_b(1, 3, 0, -12));                // BNE x3,x0,-12
    emit(ram, 16, 0x00100073U);                       // EBREAK (outside budget)

    CpuState state{};
    state.ram = ram.data();
    state.ram_base = base;
    state.ram_size = ram.size();
    state.pc = base;
    state.x[1] = base + 0x400;
    state.x[2] = 0x5a5aa5a5U;
    state.x[3] = iterations;

    Rv64Dbt dbt;
    const auto executed = dbt.run(state, expected_instructions);
    require(executed == expected_instructions, "store loop retired instruction count");
    require(state.retired == expected_instructions, "store loop architectural retired count");
    require(state.x[3] == 0, "store loop counter reaches zero");
    require(state.pc == base + 16, "store loop exits at the expected PC");

    for (std::size_t i = 0; i < iterations; ++i) {
        const auto offset = 0x400 + i * 4;
        const auto value = std::uint32_t(ram[offset])
                | (std::uint32_t(ram[offset + 1]) << 8U)
                | (std::uint32_t(ram[offset + 2]) << 16U)
                | (std::uint32_t(ram[offset + 3]) << 24U);
        require(value == 0x5a5aa5a5U, "every store reaches guest RAM");
    }

    std::cout << "rv64-dbt-store-heavy: PASS stores=" << iterations
              << " retired=" << executed << '\n';
    return 0;
} catch (const std::exception& error) {
    std::cerr << "rv64-dbt-store-heavy: FAIL: " << error.what() << '\n';
    return 1;
}
