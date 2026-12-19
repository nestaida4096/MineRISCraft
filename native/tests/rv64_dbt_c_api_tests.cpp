#include "mineriscraft/rv64_dbt_c.h"

#include <cstdint>
#include <chrono>
#include <iostream>
#include <stdexcept>
#include <thread>
#include <vector>

namespace {
void require(bool condition, const char* message) {
    if (!condition) throw std::runtime_error(message);
}
}

int main() try {
    constexpr std::uint64_t base = 0x80000000ULL;
    std::vector<std::uint8_t> ram(64);
    const std::uint32_t code[] = {0x00700093U, 0xffdff06fU}; // ADDI x1,x0,7; JAL x0,-4
    for (unsigned n = 0; n < 2; ++n) {
        for (unsigned byte = 0; byte < 4; ++byte) {
            ram[n * 4 + byte] = static_cast<std::uint8_t>(code[n] >> (byte * 8));
        }
    }

    mcrv64_dbt* dbt = mcrv64_dbt_create();
    require(dbt != nullptr, "C ABI DBT construction");
    mcrv64_cpu_state state{};
    state.ram = ram.data();
    state.ram_base = base;
    state.ram_size = ram.size();
    state.pc = base;

    std::uint64_t executed = 0;
    char error[256]{};
    mcrv64_dbt_request_stop(dbt);
    int status = mcrv64_dbt_run(dbt, &state, 2, &executed, error, sizeof(error));
    require(status == 0 && executed == 0
            && state.exit_reason == 2 && state.stop_requested == 0,
            "C ABI precise stop request is consumed at the run boundary");
    status = mcrv64_dbt_run(dbt, &state, 2, &executed, error, sizeof(error));
    if (status != 0) {
        mcrv64_dbt_destroy(dbt);
        throw std::runtime_error(error);
    }
    // The general C entry point above retains its budgeted multi-block run.
    require(executed == 2 && state.retired == 2, "C ABI exact retired count");
    require(state.x[1] == 7 && state.pc == base, "C ABI architectural state");

    // The scheduler-specific C entry point yields after a single JAL block.
    state.pc = base + 4;
    state.retired = 0;
    status = mcrv64_dbt_run_scheduler_block(dbt, &state, 256, &executed, error, sizeof(error));
    require(status == 0 && executed == 1 && state.retired == 1
            && state.pc == base
            && state.exit_reason == 9, "C ABI scheduler block yield reason");
    require(mcrv64_dbt_cached_blocks(dbt) == 2, "C ABI caches both decoded block entries");
    mcrv64_dbt_invalidate_range(dbt, base + 1, 1);
    require(mcrv64_dbt_cached_blocks(dbt) == 1, "C ABI range invalidation preserves non-overlapping translation");

    // External RAM writers must notify the DBT before executing changed code.
    state.pc = base;
    state.retired = 0;
    state.x[1] = 0;
    status = mcrv64_dbt_run(dbt, &state, 1, &executed, error, sizeof(error));
    require(status == 0 && executed == 1 && state.x[1] == 7,
            "C ABI cache original instruction before host rewrite");
    ram[0] = 0x93; ram[1] = 0x00; ram[2] = 0x90; ram[3] = 0x00; // ADDI x1,x0,9
    mcrv64_dbt_invalidate_range(dbt, base, 4);
    require(mcrv64_dbt_cached_blocks(dbt) == 1,
            "C ABI external write preserves non-overlapping translation");
    state.pc = base;
    status = mcrv64_dbt_run(dbt, &state, 1, &executed, error, sizeof(error));
    require(status == 0 && executed == 1 && state.x[1] == 9,
            "C ABI external write executes retranslated bytes");

    ram[0]=0xff;ram[1]=0xff;ram[2]=0xff;ram[3]=0xff;
    state.pc=base;state.retired=0;
    mcrv64_dbt_invalidate_all(dbt);
    status = mcrv64_dbt_run(dbt, &state, 1, &executed, error, sizeof(error));
    require(status==0&&executed==0&&state.exit_reason==4
            &&state.exception_cause==2&&state.fault_pc==base
            &&state.fault_instruction==0xffffffffU,
            "C ABI precise guest exception metadata");
    // A RAM-external fetch is reported separately from an architectural trap.
    state.pc=base-4;state.retired=0;state.exception_cause=0;
    mcrv64_dbt_invalidate_all(dbt);
    status=mcrv64_dbt_run(dbt,&state,1,&executed,error,sizeof(error));
    require(status==0&&executed==0&&state.retired==0&&state.pc==base-4
            &&state.exit_reason==11&&state.exception_cause==0,
            "C ABI exposes unsupported RAM fetch as a non-guest-exception exit");

    // A legal CSR encoding is not an architectural trap merely because the
    // native engine does not model privileged state. The C ABI must expose the
    // dedicated interpreter-required exit and leave PC/retired unchanged.
    const std::uint32_t csrw_mstatus = 0x30009073U;
    for (unsigned i=0;i<4;++i) {
        ram[i] = static_cast<std::uint8_t>(csrw_mstatus >> (i*8));
    }
    state.pc=base;state.retired=0;state.exception_cause=0;
    mcrv64_dbt_invalidate_all(dbt);
    status=mcrv64_dbt_run(dbt,&state,1,&executed,error,sizeof(error));
    require(status==0&&executed==0&&state.retired==0&&state.pc==base
            &&state.exit_reason==10&&state.exception_cause==0,
            "C ABI legal SYSTEM instruction yields to interpreter without false trap");

    // LR/SC reservation state survives the C ABI copy-in/copy-out boundary.
    const std::uint32_t lr_word = 0x1000a12fU; // LR.W x2,(x1)
    const std::uint32_t sc_word = 0x1840a1afU; // SC.W x3,x4,(x1)
    for (unsigned i=0;i<4;++i) {
        ram[i] = static_cast<std::uint8_t>(lr_word >> (i*8));
        ram[4+i] = static_cast<std::uint8_t>(sc_word >> (i*8));
    }
    ram[32]=11;ram[33]=0;ram[34]=0;ram[35]=0;
    state.pc=base;state.retired=0;state.x[1]=base+32;state.x[4]=19;
    state.reservation_valid=0;state.reservation_ram=nullptr;
    mcrv64_dbt_invalidate_all(dbt);
    status=mcrv64_dbt_run(dbt,&state,1,&executed,error,sizeof(error));
    require(status==0&&executed==1&&state.reservation_valid==1,
            "C ABI LR.W reservation persists");
    status=mcrv64_dbt_run(dbt,&state,1,&executed,error,sizeof(error));
    require(status==0&&executed==1&&state.x[2]==11&&state.x[3]==0
            &&ram[32]==19,"C ABI SC.W succeeds across calls");
    // A stop request delivered during an active run must not remain latched
    // and unexpectedly stop the following run.
    const std::uint32_t loop = 0x0000006fU; // JAL x0, 0
    for (unsigned i = 0; i < 4; ++i) {
        ram[i] = static_cast<std::uint8_t>(loop >> (i * 8));
    }
    state.pc = base;
    state.retired = 0;
    state.reservation_valid = 0;
    mcrv64_dbt_invalidate_all(dbt);
    std::thread stopper([&] {
        // Allow the calling thread to publish active_state before delivering
        // the asynchronous request. This avoids a scheduler-dependent 2 ms race
        // on slower Windows CI runners while keeping the request inside the run.
        std::this_thread::sleep_for(std::chrono::milliseconds(20));
        mcrv64_dbt_request_stop(dbt);
    });
    status = mcrv64_dbt_run(dbt, &state, 1000000000, &executed, error, sizeof(error));
    stopper.join();
    // Depending on whether the request is observed inside generated code
    // or at the next region boundary, the engine may leave the byte set or
    // consume it before returning. The architectural stop reason is stable;
    // the following call verifies that no request leaks into a later run.
    if (!(status == 0 && executed < 1000000000 && state.exit_reason == 2)) {
        std::cerr << "C ABI active-stop diagnostics: status=" << status
                  << " executed=" << executed
                  << " exit_reason=" << state.exit_reason
                  << " stop_requested=" << static_cast<unsigned>(state.stop_requested)
                  << " error=" << error << '\n';
    }
    require(status == 0 && executed < 1000000000
            && state.exit_reason == 2,
            "C ABI stop request interrupts an active run");
    status = mcrv64_dbt_run(dbt, &state, 1, &executed, error, sizeof(error));
    require(status == 0 && executed == 1 && state.exit_reason == 1,
            "C ABI active-run stop does not leak into the next run");

    mcrv64_dbt_destroy(dbt);
    std::cout << "rv64-dbt-c-api-tests: PASS\n";
    return 0;
} catch (const std::exception& exception) {
    std::cerr << "rv64-dbt-c-api-tests: FAIL: " << exception.what() << '\n';
    return 1;
}
