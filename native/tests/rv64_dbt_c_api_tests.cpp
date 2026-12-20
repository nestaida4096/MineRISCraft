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

struct MmioState {
    unsigned loads{};
    unsigned stores{};
    std::uint64_t last_address{};
    std::uint64_t last_store_value{};
};

int mmio_load(void* opaque, std::uint64_t address, std::uint32_t size_log2,
        std::uint64_t* value) {
    auto& state = *static_cast<MmioState*>(opaque);
    if (address < 0x10000000ULL || address >= 0x10000100ULL || size_log2 != 0) return 0;
    ++state.loads;
    state.last_address = address;
    *value = 0x80; // Model the UART LSR's dynamic byte value for this test.
    return 1;
}

int mmio_store(void* opaque, std::uint64_t address, std::uint64_t value,
        std::uint32_t size_log2) {
    auto& state = *static_cast<MmioState*>(opaque);
    if (address < 0x10000000ULL || address >= 0x10000100ULL || size_log2 != 0) return 0;
    ++state.stores;
    state.last_address = address;
    state.last_store_value = value & 0xffU;
    return 1;
}

int mmio_unhandled(void*, std::uint64_t, std::uint32_t, std::uint64_t*) { return 0; }
int mmio_unhandled_store(void*, std::uint64_t, std::uint64_t, std::uint32_t) { return 0; }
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

    // The optional callback handles the real UART MMIO window in-JIT while
    // preserving dynamic load values and the store callback's side effects.
    {
        const std::uint32_t mmio_code[] = {
            0x00008103U, // LB x2,0(x1)
            0x00308023U, // SB x3,0(x1)
            0x00100213U  // ADDI x4,x0,1
        };
        for (unsigned n=0;n<3;++n) {
            for (unsigned i=0;i<4;++i) ram[n*4+i]=static_cast<std::uint8_t>(mmio_code[n]>>(i*8));
        }
        state.pc=base;state.retired=0;state.x[1]=0x10000005ULL;state.x[3]=0x5a;
        state.reservation_valid=1;state.reservation_width=8;
        state.reservation_address=base+32;state.reservation_ram=ram.data();
        mcrv64_dbt_invalidate_all(dbt);
        MmioState mmio_state{};
        const mcrv64_mmio_callbacks callbacks{&mmio_state, mmio_load, mmio_store};
        status=mcrv64_dbt_run_with_mmio(dbt,&state,3,&callbacks,0,&executed,error,sizeof(error));
        require(status==0&&executed==3&&state.retired==3&&state.pc==base+12,
                "UART MMIO callback executes within one native run");
        require(state.x[2]==UINT64_C(0xffffffffffffff80)&&state.x[4]==1,
                "UART MMIO callback result uses the guest LB sign-extension semantics");
        require(mmio_state.loads==1&&mmio_state.stores==1
                &&mmio_state.last_address==0x10000005ULL
                &&mmio_state.last_store_value==0x5a,
                "UART callbacks preserve the addressed load and write values");
        require(state.reservation_valid==0,
                "successful MMIO store invalidates the outstanding LR/SC reservation");
    }

    // If a callback declines the access after native progress, the C ABI must
    // preserve the retired prefix and return the exact pending instruction PC.
    {
        const std::uint32_t fallback_code[] = {
            0x00100393U, // ADDI x7,x0,1
            0x00008103U  // LB x2,0(x1)
        };
        for (unsigned n=0;n<2;++n) {
            for (unsigned i=0;i<4;++i) {
                ram[n*4+i]=static_cast<std::uint8_t>(fallback_code[n]>>(i*8));
            }
        }
        state.pc=base;state.retired=0;state.x[1]=0x10000005ULL;state.x[7]=0;
        mcrv64_dbt_invalidate_all(dbt);
        const mcrv64_mmio_callbacks callbacks{nullptr,mmio_unhandled,mmio_unhandled_store};
        status=mcrv64_dbt_run_with_mmio(dbt,&state,2,&callbacks,0,&executed,error,sizeof(error));
        require(status==0&&executed==1&&state.retired==1&&state.pc==base+4
                &&state.x[7]==1&&state.exit_reason==10&&state.fault_pc==base+4
                &&state.fault_value==0x10000005ULL,
                "declined MMIO callback hands off after preserving the already-retired native prefix");
    }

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
