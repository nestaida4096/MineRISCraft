#include "mineriscraft/rv64_dbt_c.h"
#include "mineriscraft/rv64_dbt.hpp"

#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstddef>
#include <cstring>
#include <exception>
#include <mutex>
#include <new>

struct mcrv64_dbt {
    mineriscraft::dbt::Rv64Dbt engine;
    mineriscraft::dbt::CpuState active_state{};
    std::atomic<mineriscraft::dbt::CpuState*> active{nullptr};
    std::atomic<bool> pending_stop{false};
    mutable std::mutex run_mutex;
};

namespace {
void copy_in(mineriscraft::dbt::CpuState&, const mcrv64_cpu_state&);
void copy_out(mineriscraft::dbt::CpuState&, mcrv64_cpu_state&);
void write_error(char*, size_t, const char*);



void copy_in(mineriscraft::dbt::CpuState& destination, const mcrv64_cpu_state& source) {
    for (unsigned i = 0; i < 32; ++i) destination.x[i] = source.x[i];
    destination.ram = source.ram;
    destination.ram_base = source.ram_base;
    destination.ram_size = source.ram_size;
    destination.pc = source.pc;
    destination.retired = source.retired;
    destination.halted = source.halted != 0;
    // Stop requests are controlled through the handle API, not copied from
    // an unsynchronized byte in the caller-owned state structure.
    std::atomic_ref<std::uint8_t>(destination.stop_requested)
            .store(0, std::memory_order_release);
    destination.exit_reason = source.exit_reason;
    destination.fault_pc = source.fault_pc;
    destination.fault_value = source.fault_value;
    destination.exception_cause = source.exception_cause;
    destination.fault_instruction = source.fault_instruction;
    destination.memory_write_address = source.memory_write_address;
    destination.memory_write_size = source.memory_write_size;
    destination.reservation_valid = source.reservation_valid;
    destination.reservation_width = source.reservation_width;
    destination.reservation_address = source.reservation_address;
    destination.reservation_epoch = source.reservation_epoch;
    destination.reservation_ram = source.reservation_ram;
}

void copy_out(mineriscraft::dbt::CpuState& source, mcrv64_cpu_state& destination) {
    for (unsigned i = 0; i < 32; ++i) destination.x[i] = source.x[i];
    destination.ram = source.ram;
    destination.ram_base = source.ram_base;
    destination.ram_size = source.ram_size;
    destination.pc = source.pc;
    destination.retired = source.retired;
    destination.halted = source.halted ? 1 : 0;
    destination.stop_requested = std::atomic_ref<std::uint8_t>(
            source.stop_requested).load(std::memory_order_acquire);
    destination.exit_reason = source.exit_reason;
    destination.fault_pc = source.fault_pc;
    destination.fault_value = source.fault_value;
    destination.exception_cause = source.exception_cause;
    destination.fault_instruction = source.fault_instruction;
    destination.memory_write_address = source.memory_write_address;
    destination.memory_write_size = source.memory_write_size;
    destination.reservation_valid = source.reservation_valid;
    destination.reservation_width = source.reservation_width;
    destination.reservation_address = source.reservation_address;
    destination.reservation_epoch = source.reservation_epoch;
    destination.reservation_ram = source.reservation_ram;
}

void write_error(char* destination, size_t capacity, const char* message) {
    if (!destination || capacity == 0) return;
    const auto length = std::strlen(message);
    const auto copied = length < capacity - 1 ? length : capacity - 1;
    std::memcpy(destination, message, copied);
    destination[copied] = '\0';
}

static bool c_api_timing_enabled() {
    static const bool enabled = [] {
        const char* value = std::getenv("MINE_RV64_DBT_TIMING");
        return value && value[0] != '\0' && value[0] != '0';
    }();
    return enabled;
}

struct CApiTimingStats {
    std::atomic<std::uint64_t> calls{0};
    std::atomic<std::uint64_t> lock_wait_ns{0};
};

static CApiTimingStats& c_api_timing_stats() {
    static CApiTimingStats stats;
    return stats;
}

static void c_api_timing_record(std::chrono::steady_clock::duration duration) {
    auto& stats = c_api_timing_stats();
    stats.lock_wait_ns.fetch_add(static_cast<std::uint64_t>(
            std::chrono::duration_cast<std::chrono::nanoseconds>(duration).count()),
            std::memory_order_relaxed);
    const auto call = stats.calls.fetch_add(1, std::memory_order_relaxed) + 1;
    if ((call % 64) == 0) {
        const auto total = stats.lock_wait_ns.exchange(0, std::memory_order_relaxed);
        std::fprintf(stderr,
                "[rv64-dbt-timing] c-api-calls=64 c-api-lock-wait-ms=%.3f\n",
                total / 1.0e6);
    }
}
int run_common(mcrv64_dbt* dbt, mcrv64_cpu_state* state,
        uint64_t instruction_budget, uint64_t* executed,
        char* error_message, size_t error_capacity, bool scheduler_block) {
    if (executed) *executed = 0;
    if (!dbt || !state || !executed) {
        write_error(error_message, error_capacity, "null DBT, state, or executed pointer");
        return -1;
    }

    std::unique_lock<std::mutex> lock(dbt->run_mutex, std::defer_lock);
    if (c_api_timing_enabled()) {
        const auto timing_start = std::chrono::steady_clock::now();
        lock.lock();
        c_api_timing_record(std::chrono::steady_clock::now() - timing_start);
    } else {
        lock.lock();
    }
    copy_in(dbt->active_state, *state);
    const auto starting_retired = dbt->active_state.retired;
    dbt->active.store(&dbt->active_state, std::memory_order_release);
    if (dbt->pending_stop.exchange(false, std::memory_order_acq_rel)) {
        dbt->engine.request_stop(dbt->active_state);
    }

    try {
        *executed = scheduler_block
                ? dbt->engine.run_scheduler_block(dbt->active_state, instruction_budget)
                : dbt->engine.run(dbt->active_state, instruction_budget);
        copy_out(dbt->active_state, *state);
        // Consume stop requests delivered to this run before publishing idle.
        dbt->pending_stop.store(false, std::memory_order_release);
        dbt->active.store(nullptr, std::memory_order_release);
        if (error_message && error_capacity) error_message[0] = '\0';
        return 0;
    } catch (const std::exception& exception) {
        *executed = dbt->active_state.retired - starting_retired;
        copy_out(dbt->active_state, *state);
        dbt->pending_stop.store(false, std::memory_order_release);
        dbt->active.store(nullptr, std::memory_order_release);
        write_error(error_message, error_capacity, exception.what());
        return -1;
    } catch (...) {
        *executed = dbt->active_state.retired - starting_retired;
        copy_out(dbt->active_state, *state);
        dbt->pending_stop.store(false, std::memory_order_release);
        dbt->active.store(nullptr, std::memory_order_release);
        write_error(error_message, error_capacity, "unknown native DBT failure");
        return -1;
    }
}
} // namespace

extern "C" {

mcrv64_dbt* mcrv64_dbt_create(void) {
    try {
        return new mcrv64_dbt();
    } catch (...) {
        return nullptr;
    }
}

void mcrv64_dbt_destroy(mcrv64_dbt* dbt) {
    delete dbt;
}

int mcrv64_dbt_run(mcrv64_dbt* dbt, mcrv64_cpu_state* state,
        uint64_t instruction_budget, uint64_t* executed,
        char* error_message, size_t error_capacity) {
    return run_common(dbt, state, instruction_budget, executed,
            error_message, error_capacity, false);
}

int mcrv64_dbt_run_scheduler_block(mcrv64_dbt* dbt, mcrv64_cpu_state* state,
        uint64_t instruction_budget, uint64_t* executed,
        char* error_message, size_t error_capacity) {
    return run_common(dbt, state, instruction_budget, executed,
            error_message, error_capacity, true);
}

void mcrv64_dbt_request_stop(mcrv64_dbt* dbt) {
    if (!dbt) return;
    dbt->pending_stop.store(true, std::memory_order_release);
    if (auto* state = dbt->active.load(std::memory_order_acquire)) {
        dbt->engine.request_stop(*state);
    }
}

void mcrv64_dbt_clear_stop(mcrv64_dbt* dbt) {
    if (!dbt) return;
    dbt->pending_stop.store(false, std::memory_order_release);
    if (auto* state = dbt->active.load(std::memory_order_acquire)) {
        dbt->engine.clear_stop(*state);
    }
}

void mcrv64_dbt_invalidate_range(mcrv64_dbt* dbt, uint64_t address, uint64_t size) {
    if (!dbt) return;
    std::lock_guard<std::mutex> lock(dbt->run_mutex);
    dbt->engine.invalidate_range(address, size);
}

void mcrv64_dbt_invalidate_code_translations(mcrv64_dbt* dbt) {
    if (!dbt) return;
    std::lock_guard<std::mutex> lock(dbt->run_mutex);
    dbt->engine.invalidate_code_translations();
}

void mcrv64_dbt_invalidate_all(mcrv64_dbt* dbt) {
    if (!dbt) return;
    std::lock_guard<std::mutex> lock(dbt->run_mutex);
    dbt->engine.invalidate_all();
}

size_t mcrv64_dbt_cached_blocks(const mcrv64_dbt* dbt) {
    if (!dbt) return 0;
    std::lock_guard<std::mutex> lock(dbt->run_mutex);
    return dbt->engine.cached_blocks();
}

} // extern "C"
