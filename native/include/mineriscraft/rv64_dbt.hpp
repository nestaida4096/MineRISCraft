#pragma once
#include <cstddef>
#include <cstdint>
#include <atomic>
#include <memory>
#include <string>

namespace mineriscraft::dbt {
enum class ExitReason : std::uint32_t {
    None = 0,
    BudgetExhausted = 1,
    StopRequested = 2,
    UntranslatedTarget = 3,
    GuestException = 4,
    CodeWrite = 5,
    FenceI = 6,
    Fence = 7,
    Atomic = 8,
    SchedulerYield = 9,
    InterpreterRequired = 10,
    UnsupportedFetch = 11,
    ColdRegion = 12
};

using MmioLoadCallback = int (*)(void*, std::uint64_t, std::uint32_t, std::uint64_t*);
using MmioStoreCallback = int (*)(void*, std::uint64_t, std::uint64_t, std::uint32_t);

struct CpuState {
    std::uint64_t x[32]{};
    std::uint8_t* ram{};
    std::uint64_t ram_base{};
    std::uint64_t ram_size{};
    std::uint64_t pc{};
    std::uint64_t retired{};
    bool halted{};
    std::uint8_t stop_requested{};
    std::uint32_t exit_reason{};
    std::uint64_t fault_pc{};
    std::uint64_t fault_value{};
    std::uint32_t exception_cause{};
    std::uint32_t fault_instruction{};
    std::uint64_t memory_write_address{};
    std::uint64_t memory_write_size{};
    // LR/SC reservation state, retained across run() calls.
    std::uint8_t reservation_valid{};
    std::uint32_t reservation_width{};
    std::uint64_t reservation_address{};
    std::uint64_t reservation_epoch{};
    std::uint8_t* reservation_ram{};
    // Internal shared epoch source; set by run_internal and never crosses the C/JNI ABI.
    std::atomic<std::uint64_t>* reservation_epoch_source{};
    // Internal, run-scoped view of decoded instruction ranges used by generated stores.
    // These fields are populated by run_internal and are not part of the C/JNI ABI.
    const std::uint64_t* translated_code_ranges{}; // flat [begin, end) pairs
    std::uint64_t translated_code_range_count{};
    std::uint64_t translated_code_range_begin{};
    std::uint64_t translated_code_range_end{};
    // Per-run callback for the platform's byte-wide UART window. Not part of the JNI state array.
    void* mmio_context{};
    MmioLoadCallback mmio_load{};
    MmioStoreCallback mmio_store{};
    // Run-scoped, non-ABI diagnostic counters populated only when DBT timing is enabled.
    std::uint64_t native_ram_stores{};
    std::uint64_t reservation_epoch_updates{};
    std::uint64_t code_envelope_checks{};
    std::uint64_t code_range_checks{};
    std::uint64_t code_write_exits{};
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

    // Executes at most instruction_count instructions and returns the exact
    // number retired. Execution may stop early at a host stop request or halt.
    std::uint64_t run(CpuState& state, std::uint64_t instruction_count);

    // Sedna scheduler mode: execute only the current decoded guest basic block.
    // The ordinary run() API retains multi-block region chaining.
    std::uint64_t run_scheduler_block(CpuState& state, std::uint64_t instruction_count);

    // Call after external guest RAM writes (CPU stores are checked automatically).
    // Range invalidation removes every translated block whose instruction bytes
    // overlap [address, address + size).
    void request_stop(CpuState& state) noexcept;
    void clear_stop(CpuState& state) noexcept;
    void invalidate_range(std::uint64_t address, std::uint64_t size);
    // Drop translated code without disturbing an in-flight LR/SC reservation.
    void invalidate_code_translations();
    // Call after external guest RAM writes; also invalidates LR/SC reservations.
    void invalidate_all();

    [[nodiscard]] std::size_t cached_blocks() const noexcept;
    // Diagnostics for bounded native-region reuse across non-aligned run budgets.
    [[nodiscard]] std::size_t cached_region_count() const noexcept;
    [[nodiscard]] std::uint64_t region_build_count() const noexcept;
    [[nodiscard]] const std::string& host_triple() const noexcept;
private:
    std::uint64_t run_internal(CpuState& state, std::uint64_t instruction_count,
            bool scheduler_block);
    void invalidate_range_internal(std::uint64_t address, std::uint64_t size,
            bool invalidate_reservations);
    struct Impl;
    std::unique_ptr<Impl> impl_;
};
} // namespace mineriscraft::dbt
