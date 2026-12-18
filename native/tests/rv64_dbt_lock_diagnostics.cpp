#include "mineriscraft/rv64_dbt_c.h"

#include <atomic>
#include <cstdint>
#include <functional>
#include <iostream>
#include <stdexcept>
#include <thread>
#include <vector>

namespace {
constexpr std::uint64_t ram_base = 0x80000000ULL;
constexpr std::uint64_t instruction_budget = 100'000'000ULL;

void require(bool condition, const char* message) {
    if (!condition) throw std::runtime_error(message);
}

void write_loop(std::vector<std::uint8_t>& ram) {
    // JAL x0, 0: a tight, deterministic translated loop. CTest enables lock timing.
    constexpr std::uint32_t instruction = 0x0000006fU;
    for (unsigned byte = 0; byte < 4; ++byte) {
        ram[byte] = static_cast<std::uint8_t>(instruction >> (byte * 8));
    }
}

void write_nop(std::vector<std::uint8_t>& ram) {
    constexpr std::uint32_t instruction = 0x00000013U;
    for (unsigned byte = 0; byte < 4; ++byte) {
        ram[byte] = static_cast<std::uint8_t>(instruction >> (byte * 8));
    }
}

void verify_cross_handle_code_invalidation(mcrv64_dbt* writer,
        mcrv64_dbt* reader, mcrv64_cpu_state& reader_state,
        std::vector<std::uint8_t>& ram) {
    // The reader has already translated JAL x0,0. Change it to NOP and notify
    // only the writer handle; the shared code epoch must retire the reader's
    // private stale translation before its next run.
    write_nop(ram);
    mcrv64_dbt_invalidate_range(writer, ram_base, 4);
    reader_state.pc = ram_base;
    std::uint64_t executed = 0;
    char error[256]{};
    const int status = mcrv64_dbt_run(reader, &reader_state, 1, &executed,
            error, sizeof(error));
    require(status == 0 && executed == 1 && reader_state.pc == ram_base + 4,
            "shared code epoch did not invalidate another handle's cached translation");
}

mcrv64_cpu_state make_state(std::vector<std::uint8_t>& ram) {
    mcrv64_cpu_state state{};
    state.ram = ram.data();
    state.ram_base = ram_base;
    state.ram_size = ram.size();
    state.pc = ram_base;
    return state;
}

void run_pair(mcrv64_dbt* first_dbt, mcrv64_cpu_state& first_state,
        mcrv64_dbt* second_dbt, mcrv64_cpu_state& second_state,
        const char* label) {
    std::atomic<unsigned> ready{0};
    std::atomic<bool> start{false};
    int first_status = -99;
    int second_status = -99;
    std::uint64_t first_executed = 0;
    std::uint64_t second_executed = 0;
    char first_error[256]{};
    char second_error[256]{};

    auto run = [&](mcrv64_dbt* dbt, mcrv64_cpu_state& state, int& status,
            std::uint64_t& executed, char* error) {
        ready.fetch_add(1, std::memory_order_release);
        while (!start.load(std::memory_order_acquire)) std::this_thread::yield();
        status = mcrv64_dbt_run(dbt, &state, instruction_budget,
                &executed, error, 256);
    };

    std::thread first(run, first_dbt, std::ref(first_state),
            std::ref(first_status), std::ref(first_executed), first_error);
    std::thread second(run, second_dbt, std::ref(second_state),
            std::ref(second_status), std::ref(second_executed), second_error);
    while (ready.load(std::memory_order_acquire) != 2) std::this_thread::yield();
    start.store(true, std::memory_order_release);
    first.join();
    second.join();

    if (first_status != 0 || second_status != 0
            || first_executed != instruction_budget
            || second_executed != instruction_budget) {
        std::cerr << label << ": first(status=" << first_status
                  << ", executed=" << first_executed << ", error=" << first_error
                  << ") second(status=" << second_status
                  << ", executed=" << second_executed << ", error=" << second_error
                  << ")\n";
        throw std::runtime_error("concurrent lock diagnostic workload failed");
    }
}
}

int main() try {
    std::vector<std::uint8_t> ram(4096);
    write_loop(ram);

    // Two concurrent C API callers on one handle contend on mcrv64_dbt::run_mutex.
    mcrv64_dbt* shared_dbt = mcrv64_dbt_create();
    require(shared_dbt != nullptr, "shared C API DBT construction");
    auto shared_first = make_state(ram);
    auto shared_second = make_state(ram);
    run_pair(shared_dbt, shared_first, shared_dbt, shared_second,
            "same-handle run_mutex contention");
    mcrv64_dbt_destroy(shared_dbt);

    // Separate handles have independent run_mutex instances but share the same RAM
    // allocation, so simultaneous execution contends on RamSync::execution instead.
    mcrv64_dbt* first_dbt = mcrv64_dbt_create();
    mcrv64_dbt* second_dbt = mcrv64_dbt_create();
    require(first_dbt != nullptr && second_dbt != nullptr,
            "shared-RAM C API DBT construction");
    auto first_state = make_state(ram);
    auto second_state = make_state(ram);
    run_pair(first_dbt, first_state, second_dbt, second_state,
            "shared-RAM execution mutex contention");
    verify_cross_handle_code_invalidation(first_dbt, second_dbt, second_state, ram);
    mcrv64_dbt_destroy(first_dbt);
    mcrv64_dbt_destroy(second_dbt);

    std::cout << "rv64-dbt-lock-diagnostics: PASS "
              << "(run_mutex and shared RAM execution mutex contention exercised)\n";
    return 0;
} catch (const std::exception& error) {
    std::cerr << "rv64-dbt-lock-diagnostics: FAIL: " << error.what() << '\n';
    return 1;
}
