#pragma once
#include <cstddef>
#include <cstdint>
#include <memory>
#include <string>

namespace mineriscraft::dbt {
struct CpuState {
    std::uint64_t x[32]{};
    std::uint8_t* ram{};
    std::uint64_t ram_base{};
    std::uint64_t ram_size{};
    std::uint64_t pc{};
    std::uint64_t retired{};
    bool halted{};
};

class Rv64Dbt final {
public:
    static constexpr std::size_t max_block_instructions = 256;
    Rv64Dbt();
    ~Rv64Dbt();
    Rv64Dbt(const Rv64Dbt&) = delete;
    Rv64Dbt& operator=(const Rv64Dbt&) = delete;
    Rv64Dbt(Rv64Dbt&&) noexcept;
    Rv64Dbt& operator=(Rv64Dbt&&) noexcept;

    // Executes exactly instruction_count instructions. The count must end at a
    // translation-block boundary; partial blocks are never executed.
    std::uint64_t run(CpuState& state, std::uint64_t instruction_count);
    // Call after modifying guest code. Compiled code is reclaimed at destruction.
    void invalidate_all();
    [[nodiscard]] std::size_t cached_blocks() const noexcept;
    [[nodiscard]] const std::string& host_triple() const noexcept;
private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};
} // namespace mineriscraft::dbt
