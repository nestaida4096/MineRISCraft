#include "mineriscraft/rv64_dbt.hpp"

#include <cstdint>
#include <cstdlib>
#include <iostream>
#include <stdexcept>
#include <vector>

using mineriscraft::dbt::CpuState;
using mineriscraft::dbt::Rv64Dbt;

namespace {
constexpr std::uint64_t base = 0x80000000ULL;
void emit(std::vector<std::uint8_t>& ram, std::size_t offset, std::uint32_t instruction) {
    for (unsigned i = 0; i < 4; ++i) {
        ram[offset + i] = static_cast<std::uint8_t>(instruction >> (i * 8U));
    }
}
void set_environment(const char* name, const char* value) {
#ifdef _WIN32
    if (_putenv_s(name, value) != 0) throw std::runtime_error("could not set environment");
#else
    if (setenv(name, value, 1) != 0) throw std::runtime_error("could not set environment");
#endif
}
}

int main() try {
    set_environment("MINE_RV64_DBT_JIT_COMPILE_THRESHOLD", "1");
    set_environment("MINE_RV64_DBT_SUCCESSOR_HINT", "1");
    set_environment("MINE_RV64_DBT_TRACE_SUCCESSOR_HINT", "1");
    set_environment("MINE_RV64_DBT_VALIDATE_REGION_HINT", "1");

    std::vector<std::uint8_t> ram(1024);
    // Two independent indirect-jump regions form a stable A -> B -> A edge pair.
    // JALR targets are register-derived, so the region builder cannot merge them.
    emit(ram, 0, 0x00008067U);       // A: JALR x0, x1, 0
    emit(ram, 0x100, 0x00010067U);   // B: JALR x0, x2, 0

    CpuState state{};
    state.ram = ram.data();
    state.ram_base = base;
    state.ram_size = ram.size();
    state.pc = base;
    state.x[1] = base + 0x100;
    state.x[2] = base;

    Rv64Dbt dbt;
    const auto retired = dbt.run(state, 12);
    if (retired != 12 || state.retired != 12 || state.pc != base) {
        throw std::runtime_error("A/B successor loop did not retire exactly 12 instructions");
    }
    if (dbt.cached_region_count() != 2) {
        throw std::runtime_error("A/B successor loop did not retain exactly two regions");
    }
    std::cout << "rv64-dbt-successor-hint: PASS retired=12 regions=2\n";
    return 0;
} catch (const std::exception& error) {
    std::cerr << "rv64-dbt-successor-hint: FAIL: " << error.what() << '\n';
    return 1;
}
