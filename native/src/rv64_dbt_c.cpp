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
    std::atomic<std::uint64_t> pending_calls{0};
    std::atomic<std::uint64_t> wait_ns{0};
    std::atomic<std::uint64_t> hold_ns{0};
    std::atomic<std::uint64_t> wait_max_ns{0};
    std::atomic<std::uint64_t> hold_max_ns{0};
    std::atomic<std::uint64_t> wait_over_1s{0};
    std::atomic<std::uint64_t> wait_over_5s{0};
    std::atomic<std::uint64_t> wait_over_10s{0};
    std::atomic<std::uint64_t> hold_over_1s{0};
    std::atomic<std::uint64_t> hold_over_5s{0};
    std::atomic<std::uint64_t> hold_over_10s{0};
};

static CApiTimingStats& c_api_timing_stats() {
    static CApiTimingStats stats;
    return stats;
}

static std::uint64_t duration_ns(std::chrono::steady_clock::duration duration) {
    return static_cast<std::uint64_t>(
            std::chrono::duration_cast<std::chrono::nanoseconds>(duration).count());
}

static void update_maximum(std::atomic<std::uint64_t>& maximum, std::uint64_t value) {
    auto observed = maximum.load(std::memory_order_relaxed);
    while (value > observed && !maximum.compare_exchange_weak(
            observed, value, std::memory_order_relaxed, std::memory_order_relaxed)) {
    }
}

static void record_lock_duration(std::atomic<std::uint64_t>& total,
        std::atomic<std::uint64_t>& maximum,
        std::atomic<std::uint64_t>& over_1s,
        std::atomic<std::uint64_t>& over_5s,
        std::atomic<std::uint64_t>& over_10s,
        std::uint64_t elapsed) {
    total.fetch_add(elapsed, std::memory_order_relaxed);
    update_maximum(maximum, elapsed);
    if (elapsed >= 1'000'000'000ULL) over_1s.fetch_add(1, std::memory_order_relaxed);
    if (elapsed >= 5'000'000'000ULL) over_5s.fetch_add(1, std::memory_order_relaxed);
    if (elapsed >= 10'000'000'000ULL) over_10s.fetch_add(1, std::memory_order_relaxed);
}

static void c_api_timing_report_if_due(bool force = false) {
    auto& stats = c_api_timing_stats();
    if (!force && stats.pending_calls.load(std::memory_order_relaxed) < 64) return;
    const auto samples = stats.pending_calls.exchange(0, std::memory_order_relaxed);
    if (!samples) return;

    const auto wait = stats.wait_ns.exchange(0, std::memory_order_relaxed);
    const auto hold = stats.hold_ns.exchange(0, std::memory_order_relaxed);
    const auto wait_max = stats.wait_max_ns.exchange(0, std::memory_order_relaxed);
    const auto hold_max = stats.hold_max_ns.exchange(0, std::memory_order_relaxed);
    const auto wait_1s = stats.wait_over_1s.exchange(0, std::memory_order_relaxed);
    const auto wait_5s = stats.wait_over_5s.exchange(0, std::memory_order_relaxed);
    const auto wait_10s = stats.wait_over_10s.exchange(0, std::memory_order_relaxed);
    const auto hold_1s = stats.hold_over_1s.exchange(0, std::memory_order_relaxed);
    const auto hold_5s = stats.hold_over_5s.exchange(0, std::memory_order_relaxed);
    const auto hold_10s = stats.hold_over_10s.exchange(0, std::memory_order_relaxed);
    std::fprintf(stderr,
            "[rv64-dbt-lock] lock=c-api.run_mutex samples=%llu "
            "wait-total-ms=%.3f wait-max-ms=%.3f wait-over-1s=%llu wait-over-5s=%llu wait-over-10s=%llu "
            "hold-total-ms=%.3f hold-max-ms=%.3f hold-over-1s=%llu hold-over-5s=%llu hold-over-10s=%llu\n",
            static_cast<unsigned long long>(samples), wait / 1.0e6, wait_max / 1.0e6,
            static_cast<unsigned long long>(wait_1s),
            static_cast<unsigned long long>(wait_5s),
            static_cast<unsigned long long>(wait_10s),
            hold / 1.0e6, hold_max / 1.0e6,
            static_cast<unsigned long long>(hold_1s),
            static_cast<unsigned long long>(hold_5s),
            static_cast<unsigned long long>(hold_10s));
}

static void c_api_timing_record(std::chrono::steady_clock::duration wait_duration,
        std::chrono::steady_clock::duration hold_duration) {
    auto& stats = c_api_timing_stats();
    record_lock_duration(stats.wait_ns, stats.wait_max_ns,
            stats.wait_over_1s, stats.wait_over_5s, stats.wait_over_10s,
            duration_ns(wait_duration));
    record_lock_duration(stats.hold_ns, stats.hold_max_ns,
            stats.hold_over_1s, stats.hold_over_5s, stats.hold_over_10s,
            duration_ns(hold_duration));
    stats.calls.fetch_add(1, std::memory_order_relaxed);
    const auto pending = stats.pending_calls.fetch_add(1, std::memory_order_relaxed) + 1;
    const auto wait_ns = duration_ns(wait_duration);
    const auto hold_ns = duration_ns(hold_duration);
    if (wait_ns >= 1'000'000'000ULL || hold_ns >= 1'000'000'000ULL) {
        c_api_timing_report_if_due(true);
    } else if (pending >= 64) {
        c_api_timing_report_if_due();
    }
}

class CApiLockTiming {
public:
    CApiLockTiming(bool enabled, std::chrono::steady_clock::time_point wait_started,
            std::chrono::steady_clock::time_point acquired,
            std::unique_lock<std::mutex>& lock)
        : enabled_(enabled), wait_duration_(acquired - wait_started),
          acquired_(acquired), lock_(lock) {
    }

    ~CApiLockTiming() {
        if (enabled_) {
            const auto hold_duration = std::chrono::steady_clock::now() - acquired_;
            if (lock_.owns_lock()) lock_.unlock();
            c_api_timing_record(wait_duration_, hold_duration);
        }
    }

    CApiLockTiming(const CApiLockTiming&) = delete;
    CApiLockTiming& operator=(const CApiLockTiming&) = delete;

private:
    bool enabled_;
    std::chrono::steady_clock::duration wait_duration_;
    std::chrono::steady_clock::time_point acquired_;
    std::unique_lock<std::mutex>& lock_;
};

int run_common(mcrv64_dbt* dbt, mcrv64_cpu_state* state,
        uint64_t instruction_budget, uint64_t* executed,
        char* error_message, size_t error_capacity, bool scheduler_block,
        const mcrv64_mmio_callbacks* callbacks) {
    if (executed) *executed = 0;
    if (!dbt || !state || !executed) {
        write_error(error_message, error_capacity, "null DBT, state, or executed pointer");
        return -1;
    }

    std::unique_lock<std::mutex> lock(dbt->run_mutex, std::defer_lock);
    const bool measure_lock = c_api_timing_enabled();
    const auto wait_started = measure_lock
            ? std::chrono::steady_clock::now() : std::chrono::steady_clock::time_point{};
    lock.lock();
    const auto acquired = measure_lock
            ? std::chrono::steady_clock::now() : std::chrono::steady_clock::time_point{};
    CApiLockTiming lock_timing(measure_lock, wait_started, acquired, lock);
    copy_in(dbt->active_state, *state);
    dbt->active_state.mmio_context = callbacks ? callbacks->context : nullptr;
    dbt->active_state.mmio_load = callbacks ? callbacks->load : nullptr;
    dbt->active_state.mmio_store = callbacks ? callbacks->store : nullptr;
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
        dbt->active_state.mmio_context = nullptr;
        dbt->active_state.mmio_load = nullptr;
        dbt->active_state.mmio_store = nullptr;
        // Consume stop requests delivered to this run before publishing idle.
        dbt->pending_stop.store(false, std::memory_order_release);
        dbt->active.store(nullptr, std::memory_order_release);
        if (error_message && error_capacity) error_message[0] = '\0';
        return 0;
    } catch (const std::exception& exception) {
        *executed = dbt->active_state.retired - starting_retired;
        copy_out(dbt->active_state, *state);
        dbt->active_state.mmio_context = nullptr;
        dbt->active_state.mmio_load = nullptr;
        dbt->active_state.mmio_store = nullptr;
        dbt->pending_stop.store(false, std::memory_order_release);
        dbt->active.store(nullptr, std::memory_order_release);
        write_error(error_message, error_capacity, exception.what());
        return -1;
    } catch (...) {
        *executed = dbt->active_state.retired - starting_retired;
        copy_out(dbt->active_state, *state);
        dbt->active_state.mmio_context = nullptr;
        dbt->active_state.mmio_load = nullptr;
        dbt->active_state.mmio_store = nullptr;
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
    if (c_api_timing_enabled()) c_api_timing_report_if_due(true);
    delete dbt;
}

int mcrv64_dbt_run(mcrv64_dbt* dbt, mcrv64_cpu_state* state,
        uint64_t instruction_budget, uint64_t* executed,
        char* error_message, size_t error_capacity) {
    return run_common(dbt, state, instruction_budget, executed,
            error_message, error_capacity, false, nullptr);
}

int mcrv64_dbt_run_scheduler_block(mcrv64_dbt* dbt, mcrv64_cpu_state* state,
        uint64_t instruction_budget, uint64_t* executed,
        char* error_message, size_t error_capacity) {
    return run_common(dbt, state, instruction_budget, executed,
            error_message, error_capacity, true, nullptr);
}

int mcrv64_dbt_run_with_mmio(mcrv64_dbt* dbt, mcrv64_cpu_state* state,
        uint64_t instruction_budget, const mcrv64_mmio_callbacks* callbacks,
        int scheduler_block, uint64_t* executed,
        char* error_message, size_t error_capacity) {
    return run_common(dbt, state, instruction_budget, executed,
            error_message, error_capacity, scheduler_block != 0, callbacks);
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
    std::unique_lock<std::mutex> lock(dbt->run_mutex, std::defer_lock);
    const bool measure_lock = c_api_timing_enabled();
    const auto wait_started = measure_lock ? std::chrono::steady_clock::now()
            : std::chrono::steady_clock::time_point{};
    lock.lock();
    const auto acquired = measure_lock ? std::chrono::steady_clock::now()
            : std::chrono::steady_clock::time_point{};
    CApiLockTiming lock_timing(measure_lock, wait_started, acquired, lock);
    dbt->engine.invalidate_range(address, size);
}

void mcrv64_dbt_invalidate_code_translations(mcrv64_dbt* dbt) {
    if (!dbt) return;
    std::unique_lock<std::mutex> lock(dbt->run_mutex, std::defer_lock);
    const bool measure_lock = c_api_timing_enabled();
    const auto wait_started = measure_lock ? std::chrono::steady_clock::now()
            : std::chrono::steady_clock::time_point{};
    lock.lock();
    const auto acquired = measure_lock ? std::chrono::steady_clock::now()
            : std::chrono::steady_clock::time_point{};
    CApiLockTiming lock_timing(measure_lock, wait_started, acquired, lock);
    dbt->engine.invalidate_code_translations();
}

void mcrv64_dbt_invalidate_all(mcrv64_dbt* dbt) {
    if (!dbt) return;
    std::unique_lock<std::mutex> lock(dbt->run_mutex, std::defer_lock);
    const bool measure_lock = c_api_timing_enabled();
    const auto wait_started = measure_lock ? std::chrono::steady_clock::now()
            : std::chrono::steady_clock::time_point{};
    lock.lock();
    const auto acquired = measure_lock ? std::chrono::steady_clock::now()
            : std::chrono::steady_clock::time_point{};
    CApiLockTiming lock_timing(measure_lock, wait_started, acquired, lock);
    dbt->engine.invalidate_all();
}

size_t mcrv64_dbt_cached_blocks(const mcrv64_dbt* dbt) {
    if (!dbt) return 0;
    std::unique_lock<std::mutex> lock(dbt->run_mutex, std::defer_lock);
    const bool measure_lock = c_api_timing_enabled();
    const auto wait_started = measure_lock ? std::chrono::steady_clock::now()
            : std::chrono::steady_clock::time_point{};
    lock.lock();
    const auto acquired = measure_lock ? std::chrono::steady_clock::now()
            : std::chrono::steady_clock::time_point{};
    CApiLockTiming lock_timing(measure_lock, wait_started, acquired, lock);
    return dbt->engine.cached_blocks();
}

} // extern "C"
