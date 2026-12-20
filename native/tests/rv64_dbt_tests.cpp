#include "mineriscraft/rv64_dbt.hpp"
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdlib>
#include <cstdint>
#include <iostream>
#include <stdexcept>
#include <thread>
#include <vector>
using mineriscraft::dbt::CpuState;
using mineriscraft::dbt::Rv64Dbt;
namespace {
constexpr std::uint64_t base=0x80000000ULL;
void emit(std::vector<std::uint8_t>& ram,std::size_t off,std::uint32_t v) {
    for(unsigned i=0;i<4;++i) ram[off+i]=static_cast<std::uint8_t>(v>>(8U*i));
}
void emit16(std::vector<std::uint8_t>& ram,std::size_t off,std::uint16_t v) {
    ram[off]=static_cast<std::uint8_t>(v); ram[off+1]=static_cast<std::uint8_t>(v>>8);
}
std::uint16_t encode_cj(std::int32_t offset) {
    const auto v=static_cast<std::uint32_t>(offset)&0xfffU;
    return static_cast<std::uint16_t>(0xa001U
            | (((v>>11)&1U)<<12) | (((v>>4)&1U)<<11)
            | (((v>>8)&3U)<<9) | (((v>>10)&1U)<<8)
            | (((v>>6)&1U)<<7) | (((v>>7)&1U)<<6)
            | (((v>>1)&7U)<<3) | (((v>>5)&1U)<<2));
}
std::uint16_t encode_cb(bool nonzero, std::int32_t offset) {
    const auto v=static_cast<std::uint32_t>(offset)&0x1ffU;
    return static_cast<std::uint16_t>((nonzero?0xe001U:0xc001U)
            | (((v>>8)&1U)<<12) | (((v>>3)&3U)<<10)
            | (((v>>6)&3U)<<5) | (((v>>1)&3U)<<3)
            | (((v>>5)&1U)<<2));
}
void require(bool v,const char* what){if(!v)throw std::runtime_error(what);}
void set_environment(const char* name, const char* value) {
#ifdef _WIN32
    if (_putenv_s(name, value) != 0) throw std::runtime_error("could not set test environment");
#else
    if (setenv(name, value, 1) != 0) throw std::runtime_error("could not set test environment");
#endif
}
std::uint32_t enc_b(std::int32_t offset,unsigned rs2,unsigned rs1,unsigned funct3) {
    const auto value=static_cast<std::uint32_t>(offset)&0x1fffU;
    return (((value>>12U)&1U)<<31U) | (((value>>5U)&0x3fU)<<25U)
            | (rs2<<20U) | (rs1<<15U) | (funct3<<12U)
            | (((value>>1U)&0xfU)<<8U) | (((value>>11U)&1U)<<7U) | 0x63U;
}
std::uint32_t enc_jal(unsigned rd, std::int32_t offset) {
    const auto value = static_cast<std::uint32_t>(offset) & 0x1fffffU;
    return (((value >> 20U) & 1U) << 31U)
            | (((value >> 1U) & 0x3ffU) << 21U)
            | (((value >> 11U) & 1U) << 20U)
            | (((value >> 12U) & 0xffU) << 12U)
            | (rd << 7U) | 0x6fU;
}
}
int main() try {
    // Existing architectural tests exercise eager compilation; production defaults
    // to hot-region compilation after repeated entry.
    set_environment("MINE_RV64_DBT_JIT_COMPILE_THRESHOLD", "1");
    std::vector<std::uint8_t> ram(4096);
    emit(ram,0,0x00500093U);  // ADDI x1,x0,5
    emit(ram,4,0x00700113U);  // ADDI x2,x0,7
    emit(ram,8,0x002081b3U);  // ADD x3,x1,x2
    emit(ram,12,0x40218233U); // SUB x4,x3,x2
    emit(ram,16,0xff1ff06fU);// JAL x0,-16
    CpuState s{};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    Rv64Dbt dbt;
    require(dbt.run(s,5)==5&&s.retired==5,"retired count");
    require(s.x[1]==5&&s.x[2]==7&&s.x[3]==12&&s.x[4]==5,"integer register results");
    require(s.x[0]==0&&s.pc==base,"x0 and JAL target");

    // A direct JAL call must keep its return continuation in the same JIT region.
    // The callee returns through JALR ra; without the call fallthrough edge this
    // requires a second region build for the caller continuation.
    {
        std::vector<std::uint8_t> call_ram(4096);
        emit(call_ram, 0, 0x010000efU);  // JAL x1, +16
        emit(call_ram, 4, 0x00118193U);   // ADDI x3, x3, 1 (return continuation)
        emit(call_ram, 8, 0x00100073U);   // EBREAK (must remain beyond test budget)
        emit(call_ram, 16, 0x00110113U);  // ADDI x2, x2, 1 (callee)
        emit(call_ram, 20, 0x00008067U);  // JALR x0, 0(x1)
        Rv64Dbt call_dbt;
        CpuState call_state{};
        call_state.ram = call_ram.data();
        call_state.ram_base = base;
        call_state.ram_size = call_ram.size();
        call_state.pc = base;
        require(call_dbt.run(call_state, 4) == 4,
                "direct JAL call and return retire the complete four-instruction path");
        require(call_state.pc == base + 8 && call_state.x[2] == 1 && call_state.x[3] == 1,
                "direct JAL call returns to and executes the caller continuation");
        require(call_dbt.cached_region_count() == 1,
                "direct JAL call and JALR return reuse one compiled region");
    }

    // An indirect JALR call cannot predict its callee, but its return PC is
    // statically known. The callee therefore needs one region, not an additional
    // third region just to resume the caller after JALR returns.
    {
        std::vector<std::uint8_t> call_ram(4096);
        emit(call_ram, 0, 0x000280e7U);   // JALR x1, 0(x5)
        emit(call_ram, 4, 0x00118193U);   // ADDI x3, x3, 1 (return continuation)
        emit(call_ram, 8, 0x00100073U);   // EBREAK (must remain beyond test budget)
        emit(call_ram, 16, 0x00110113U);  // ADDI x2, x2, 1 (callee)
        emit(call_ram, 20, 0x00008067U);  // JALR x0, 0(x1)
        Rv64Dbt call_dbt;
        CpuState call_state{};
        call_state.ram = call_ram.data();
        call_state.ram_base = base;
        call_state.ram_size = call_ram.size();
        call_state.pc = base;
        call_state.x[5] = base + 16;
        require(call_dbt.run(call_state, 4) == 4,
                "indirect JALR call and return retire the complete four-instruction path");
        require(call_state.pc == base + 8 && call_state.x[2] == 1 && call_state.x[3] == 1,
                "indirect JALR call returns to and executes the caller continuation");
        require(call_dbt.cached_region_count() == 2,
                "indirect JALR call compiles caller and callee regions without a third return region");
    }

    // Production cold-code policy: hand off first-seen blocks to Sedna's
    // interpreter trace, then compile a block only after repeated hot entry.
    {
        set_environment("MINE_RV64_DBT_JIT_COMPILE_THRESHOLD", "4");
        std::vector<std::uint8_t> hot_ram(64);
        emit(hot_ram, 0, 0x0000006fU); // JAL x0, 0: repeatedly entered hot loop
        Rv64Dbt hot_dbt;
        CpuState hot_state{};
        hot_state.ram = hot_ram.data();
        hot_state.ram_base = base;
        hot_state.ram_size = hot_ram.size();
        hot_state.pc = base;
        for (unsigned visit = 1; visit < 4; ++visit) {
            require(hot_dbt.run(hot_state, 1) == 0
                    && hot_state.exit_reason == static_cast<std::uint32_t>(
                            mineriscraft::dbt::ExitReason::ColdRegion)
                    && hot_dbt.cached_region_count() == 0,
                    "cold loop entries yield without compiling before hot threshold");
        }
        require(hot_dbt.run(hot_state, 1) == 1
                && hot_dbt.cached_region_count() == 1
                && hot_state.exit_reason == static_cast<std::uint32_t>(
                        mineriscraft::dbt::ExitReason::BudgetExhausted),
                "repeated loop entry promotes the region to Native execution");
        set_environment("MINE_RV64_DBT_JIT_COMPILE_THRESHOLD", "1");
    }
    require(dbt.cached_blocks()==1,"translation cache");
    require(dbt.cached_region_count()==1,"compiled translation region cache");
    const auto data_write_cached_blocks = dbt.cached_blocks();
    const auto data_write_cached_regions = dbt.cached_region_count();
    dbt.invalidate_range(base + 128, 4);
    require(dbt.cached_blocks() == data_write_cached_blocks
            && dbt.cached_region_count() == data_write_cached_regions,
            "data-only external write preserves decoded blocks and compiled regions");
    dbt.invalidate_all();
    require(dbt.cached_blocks()==0&&dbt.cached_region_count()==0,
            "full invalidation clears decoded blocks and every compiled region");

    // Legal-but-unsupported SYSTEM instructions must yield to the platform
    // interpreter without being mislabeled as illegal-instruction traps.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00500093U); // ADDI x1,x0,5
    emit(ram,4,0x30009073U); // CSRW mstatus,x1
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,8)==1&&s.retired==1&&s.pc==base+4,
            "SYSTEM instruction handoff preserves the exact faulting PC");
    require(s.exit_reason==static_cast<std::uint32_t>(
                    mineriscraft::dbt::ExitReason::InterpreterRequired)
            &&s.exception_cause==0,
            "CSR handoff is distinct from an architectural illegal-instruction exception");
    require(dbt.run(s,8)==0&&s.pc==base+4
            &&s.exit_reason==static_cast<std::uint32_t>(
                    mineriscraft::dbt::ExitReason::InterpreterRequired),
            "an entry-point CSR instruction yields without retiring");

    // A fetch outside the DBT RAM window is an interpreter handoff, not a
    // guest illegal-instruction exception. Re-entering with a RAM-backed PC
    // on the same DBT handle must then execute normally.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00500093U); // ADDI x1,x0,5
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base-4;
    require(dbt.run(s,1)==0&&s.retired==0&&s.pc==base-4
            &&s.exit_reason==static_cast<std::uint32_t>(
                    mineriscraft::dbt::ExitReason::UnsupportedFetch)
            &&s.exception_cause==0,
            "RAM-external instruction fetch yields distinctly without a guest exception");
    s.pc=base;
    require(dbt.run(s,1)==1&&s.retired==1&&s.x[1]==5&&s.pc==base+4,
            "native execution resumes when PC enters the supported RAM window");

    s.pc=base+ram.size()+2;
    require(dbt.run(s,1)==0&&s.pc==base+ram.size()+2
            &&s.exit_reason==static_cast<std::uint32_t>(
                    mineriscraft::dbt::ExitReason::UnsupportedFetch),
            "instruction fetch beyond RAM end yields as unsupported fetch");

    // The first halfword is in RAM and identifies a 32-bit instruction, but
    // the remaining two bytes cross the end of the DBT RAM window.
    ram[ram.size()-2]=0x93;ram[ram.size()-1]=0x00;
    s.pc=base+ram.size()-2;
    require(dbt.run(s,1)==0&&s.pc==base+ram.size()-2
            &&s.exit_reason==static_cast<std::uint32_t>(
                    mineriscraft::dbt::ExitReason::UnsupportedFetch),
            "32-bit instruction crossing RAM end yields as unsupported fetch");

    // EBREAK is different: it is a real architectural breakpoint exception.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00100073U);
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,1)==0&&s.retired==0
            &&s.exit_reason==static_cast<std::uint32_t>(
                    mineriscraft::dbt::ExitReason::GuestException)
            &&s.exception_cause==3&&s.fault_pc==base,
            "EBREAK remains a precise breakpoint exception");


    // A scheduler/cache-only invalidation must not discard an LR/SC reservation.
    // LR.D and SC.D are separate scheduler blocks, just as they are in Sedna.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    auto enc_atomic = [](unsigned funct5, unsigned rs2, unsigned rs1,
            unsigned funct3, unsigned rd) {
        return (funct5 << 27) | (rs2 << 20) | (rs1 << 15)
                | (funct3 << 12) | (rd << 7) | 0x2fU;
    };
    emit(ram,0,enc_atomic(0x02,0,1,3,3)); // LR.D x3,(x1)
    emit(ram,4,enc_atomic(0x03,2,1,3,4)); // SC.D x4,x2,(x1)
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    s.x[1]=base+128;s.x[2]=0x123456789abcdef0ULL;
    require(dbt.run_scheduler_block(s,256)==1&&s.pc==base+4&&s.reservation_valid,
            "LR.D establishes reservation at scheduler boundary");
    const auto reservation_only_regions = dbt.cached_region_count();
    dbt.invalidate_range(0, 0);
    require(dbt.cached_region_count() == reservation_only_regions,
            "zero-byte invalidation preserves every translated code region");
    require(dbt.run_scheduler_block(s,256)==1&&s.pc==base+8&&s.x[4]==1,
            "zero-byte invalidation clears LR/SC reservation without flushing code");

    s.pc = base;
    require(dbt.run_scheduler_block(s,256)==1&&s.pc==base+4&&s.reservation_valid,
            "a new LR.D establishes reservation after reservation-only invalidation");
    dbt.invalidate_code_translations();
    require(dbt.cached_region_count()==0,
            "translation-only invalidation clears every scheduler-mode region");
    require(dbt.run_scheduler_block(s,256)==1&&s.pc==base+8&&s.x[4]==0,
            "code-only invalidation preserves LR/SC reservation across scheduler blocks");
    require(ram[128]==0xf0&&ram[135]==0x12,
            "SC.D after code-only invalidation commits the stored value");

    // Restore the arithmetic program after the LR/SC fixture overwrote RAM.
    // This is an external guest-memory update, so invalidate translations as well.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00500093U);  // ADDI x1,x0,5
    emit(ram,4,0x00700113U);  // ADDI x2,x0,7
    emit(ram,8,0x002081b3U);  // ADD x3,x1,x2
    emit(ram,12,0x40218233U); // SUB x4,x3,x2
    emit(ram,16,0xff1ff06fU); // JAL x0,-16

    // A budget may end in the middle of a translated block without overshooting.
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,2)==2&&s.retired==2,"partial block budget count");
    require(s.pc==base+8&&s.x[1]==5&&s.x[2]==7,"partial block architectural state");
    require(dbt.run(s,3)==3&&s.retired==5,"resume partial block");
    require(s.pc==base&&s.x[3]==12&&s.x[4]==5,"partial block resume results");

    // Sedna scheduler mode yields after one decoded guest block, not one instruction.
    // A basic block containing an operation and a taken branch must retire both.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00700093U);  // ADDI x1,x0,7
    emit(ram,4,0x00108463U);  // BEQ x1,x1,+8
    emit(ram,8,0x00100113U);  // skipped ADDI x2,x0,1
    emit(ram,12,0x00200113U); // branch target
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run_scheduler_block(s,256)==2&&s.retired==2,
            "scheduler mode retires operation and terminating branch as one block");
    require(dbt.cached_blocks()==1,
            "scheduler mode does not predecode successor blocks");
    require(s.pc==base+12&&s.x[1]==7&&s.x[2]==0,
            "scheduler mode yields at taken branch target");
    require(s.exit_reason==static_cast<std::uint32_t>(mineriscraft::dbt::ExitReason::SchedulerYield),
            "scheduler mode reports a distinct yield reason");
    // The ordinary DBT API still chains blocks and consumes the caller budget.
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,3)==3&&s.retired==3&&s.x[2]==2,
            "ordinary run retains multi-block region execution");

    // A self-looping JAL must yield after one control-flow block for Sedna.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x0000006fU); // JAL x0,0
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run_scheduler_block(s,256)==1&&s.retired==1&&s.pc==base,
            "scheduler mode yields from a self-loop after one JAL");

    // Restore the original program for the following stop/invalidation tests.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00500093U);  // ADDI x1,x0,5
    emit(ram,4,0x00700113U);  // ADDI x2,x0,7
    emit(ram,8,0x002081b3U);  // ADD x3,x1,x2
    emit(ram,12,0x40218233U); // SUB x4,x3,x2
    emit(ram,16,0xff1ff06fU); // JAL x0,-16

    // Stop requests are observed before the next guest instruction.
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    dbt.request_stop(s);
    require(dbt.run(s,10)==0&&s.retired==0&&s.pc==base,"precise host stop point");
    require(s.exit_reason==static_cast<std::uint32_t>(mineriscraft::dbt::ExitReason::StopRequested),
            "stop exit reason");
    require(s.stop_requested==0,"stop request consumed exactly once");
    require(dbt.run(s,1)==1&&s.retired==1&&s.pc==base+4,
            "execution resumes without an external clear after consumed stop");

    // Repeated run-boundary requests must each be consumed once and must not
    // poison the following native run.
    for (unsigned iteration = 0; iteration < 64; ++iteration) {
        s.pc = base;
        const auto retired_before_stop = s.retired;
        dbt.request_stop(s);
        require(dbt.run(s,1)==0&&s.retired==retired_before_stop&&s.pc==base,
                "repeated run-boundary stop is precise");
        require(s.exit_reason==static_cast<std::uint32_t>(mineriscraft::dbt::ExitReason::StopRequested),
                "repeated run-boundary stop reason");
        require(s.stop_requested==0,"repeated run-boundary stop is consumed once");
        require(dbt.run(s,1)==1&&s.retired==retired_before_stop+1&&s.pc==base+4,
                "native run resumes after each consumed boundary stop");
    }

    // Race a host stop request against an already-warmed, continuously executing
    // multi-block region. The large budget ensures the guest is still running when
    // the delayed requester fires; the request must stop at an instruction boundary.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00108093U);  // ADDI x1,x1,1
    emit(ram,4,0xffdff06fU); // JAL x0,-4
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,2)==2&&s.pc==base,
            "warm looping region before concurrent stop");
    for (unsigned iteration = 0; iteration < 8; ++iteration) {
        s.pc=base;
        s.retired=0;
        s.x[1]=0;
        s.stop_requested=0;
        std::atomic<bool> run_call_started{false};
        std::thread stopper([&] {
            while (!run_call_started.load(std::memory_order_acquire)) {
                std::this_thread::yield();
            }
            // The region is already compiled. The run has a billion-instruction
            // budget, so this delay places the request inside its execution window.
            std::this_thread::sleep_for(std::chrono::milliseconds(20));
            dbt.request_stop(s);
        });
        run_call_started.store(true,std::memory_order_release);
        constexpr std::uint64_t large_budget=1'000'000'000ULL;
        const auto executed= dbt.run(s,large_budget);
        stopper.join();
        if (!(executed>0&&executed<large_budget)) {
            std::cerr << "concurrent-stop diagnostics: executed=" << executed
                      << " budget=" << large_budget
                      << " exit_reason=" << s.exit_reason
                      << " stop_requested=" << static_cast<unsigned>(s.stop_requested) << '\n';
        }
        require(executed>0&&executed<large_budget,
                "concurrent stop interrupts an active native run");
        require(s.exit_reason==static_cast<std::uint32_t>(mineriscraft::dbt::ExitReason::StopRequested),
                "concurrent stop reports its stop exit reason");
        require((executed&1U)==0 ? (s.pc==base&&s.x[1]==executed/2)
                : (s.pc==base+4&&s.x[1]==(executed+1)/2),
                "concurrent stop preserves exact instruction-boundary state");
        // A request racing with the final return check may legitimately remain
        // pending for the next run. If so, that next run must consume it without
        // changing PC/registers/counters; it must never be silently cleared.
        if (s.stop_requested != 0) {
            const auto stopped_pc=s.pc;
            const auto stopped_retired=s.retired;
            const auto stopped_x1=s.x[1];
            require(dbt.run(s,1)==0&&s.pc==stopped_pc
                    &&s.retired==stopped_retired&&s.x[1]==stopped_x1,
                    "return-boundary stop is preserved for the next run");
            require(s.stop_requested==0,
                    "return-boundary stop is consumed exactly once");
        }
        const auto before_resume=s.retired;
        require(dbt.run(s,1)==1&&s.retired==before_resume+1,
                "native execution resumes after concurrent stop");
    }

    // Range invalidation is tested with synchronous compilation. The enclosing
    // lifecycle CTest enables tiered JIT globally; asynchronous promotion can
    // otherwise race this cache-preservation assertion before the second region
    // has finished compiling, making region_build_count timing-dependent.
    set_environment("MINE_RV64_DBT_TIERED_JIT", "0");
    {
        Rv64Dbt range_dbt;
        std::vector<std::uint8_t> range_ram(4096);
        emit(range_ram,0,0x0000006fU);       // JAL x0,0
        emit(range_ram,128,0x0000006fU);     // JAL x0,0
        CpuState range_state{};
        range_state.ram=range_ram.data();
        range_state.ram_base=base;
        range_state.ram_size=range_ram.size();
        range_state.pc=base;
        require(range_dbt.run(range_state,1)==1&&range_dbt.cached_blocks()==1
                &&range_dbt.cached_region_count()==1,
                "compile first independent region for range invalidation");
        range_state.pc=base+128;
        require(range_dbt.run(range_state,1)==1&&range_dbt.cached_blocks()==2
                &&range_dbt.cached_region_count()==2,
                "compile second independent region for range invalidation");
        const auto builds_before_unrelated_run=range_dbt.region_build_count();
        range_dbt.invalidate_range(base+2,1);
        require(range_dbt.cached_blocks()==1&&range_dbt.cached_region_count()==1,
                "overlapping code write removes only its decoded block and compiled region");
        range_state.pc=base+128;
        require(range_dbt.run(range_state,1)==1&&range_dbt.cached_region_count()==1
                &&range_dbt.region_build_count()==builds_before_unrelated_run,
                "unrelated compiled region remains executable without rebuilding");

        // Removing several affected regions in one pass must advance with the
        // iterator returned by vector::erase rather than reuse an invalid iterator.
        emit(range_ram,256,0x0000006fU);
        range_state.pc=base;
        require(range_dbt.run(range_state,1)==1,
                "rebuild first region before multi-region invalidation");
        range_state.pc=base+256;
        require(range_dbt.run(range_state,1)==1&&range_dbt.cached_region_count()==3,
                "compile third independent region before multi-region invalidation");
        range_dbt.invalidate_range(base,260);
        require(range_dbt.cached_blocks()==0&&range_dbt.cached_region_count()==0,
                "one range invalidation safely removes multiple affected regions");

        // The most recently used region above was discarded by range invalidation.
        // A later lookup must not dereference the cached hint after its owner is freed.
        emit(range_ram,512,0x0000006fU); // JAL x0,0
        range_state.pc=base+512;
        const auto builds_before_hint_rebuild=range_dbt.region_build_count();
        require(range_dbt.run(range_state,1)==1
                &&range_dbt.cached_region_count()==1
                &&range_dbt.region_build_count()==builds_before_hint_rebuild+1,
                "range invalidation clears the last-region hint before a new region is compiled");

        // Two compiled regions can contain the same guest block PC. The reverse
        // index must preserve vector order and remove only the discarded candidate.
        emit(range_ram,1024,0xe01ff06fU); // JAL x0,-512 -> base+512
        range_state.pc=base+1024;
        const auto builds_before_overlap=range_dbt.region_build_count();
        require(range_dbt.run(range_state,1)==1
                &&range_dbt.cached_region_count()==2
                &&range_dbt.region_build_count()==builds_before_overlap+1,
                "compile a second region which overlaps the surviving block");
        range_state.pc=base+512;
        require(range_dbt.run(range_state,1)==1&&range_dbt.cached_region_count()==2,
                "indexed lookup resolves a block shared by two compiled regions");
        range_dbt.invalidate_range(base+1024,4);
        require(range_dbt.cached_region_count()==1&&range_dbt.cached_blocks()==1,
                "range invalidation removes only the overlapping region candidate");
        range_state.pc=base+512;
        require(range_dbt.run(range_state,1)==1
                &&range_dbt.cached_region_count()==1
                &&range_dbt.region_build_count()==builds_before_overlap+1,
                "indexed lookup retains and reuses the non-overlapping region");
    }

    // The PC index keeps the first candidate for each execution mode. When that
    // region is invalidated, the next overlapping region must be promoted into
    // the cached slot; the surviving candidate must remain executable without
    // rebuilding. This also ensures the cached raw pointer never outlives a region.
    {
        std::vector<std::uint8_t> overlap_ram(4096);
        emit(overlap_ram, 512, 0x0000006fU);   // shared block: JAL x0,0
        emit(overlap_ram, 1024, 0xe01ff06fU);  // region A: JAL x0,-512 -> shared block
        emit(overlap_ram, 1536, enc_jal(0, -1024)); // region B: JAL x0,-1024 -> shared block
        emit(overlap_ram, 2048, 0x0000006fU);  // unrelated region changes the hint
        Rv64Dbt overlap_dbt;
        CpuState overlap_state{};
        overlap_state.ram = overlap_ram.data();
        overlap_state.ram_base = base;
        overlap_state.ram_size = overlap_ram.size();
        overlap_state.pc = base + 1024;
        require(overlap_dbt.run(overlap_state, 1) == 1,
                "compile first overlapping region candidate");
        overlap_state.pc = base + 1536;
        require(overlap_dbt.run(overlap_state, 1) == 1,
                "compile second overlapping region candidate");
        overlap_state.pc = base + 2048;
        require(overlap_dbt.run(overlap_state, 1) == 1,
                "move last-region hint away from the shared block");

        const auto builds_before_first_candidate_discard = overlap_dbt.region_build_count();
        overlap_dbt.invalidate_range(base + 1024, 4);
        require(overlap_dbt.cached_region_count() == 2,
                "discard only the first candidate while retaining the overlapping candidate");
        overlap_state.pc = base + 512;
        require(overlap_dbt.run(overlap_state, 1) == 1
                && overlap_dbt.region_build_count() == builds_before_first_candidate_discard
                && overlap_dbt.cached_region_count() == 2,
                "promote the next indexed candidate without rebuilding the shared block");

        overlap_dbt.invalidate_range(base + 1536, 4);
        const auto builds_before_empty_index_rebuild = overlap_dbt.region_build_count();
        overlap_state.pc = base + 512;
        require(overlap_dbt.run(overlap_state, 1) == 1
                && overlap_dbt.region_build_count() == builds_before_empty_index_rebuild + 1,
                "remove the final indexed candidate before rebuilding the shared block");
    }

    set_environment("MINE_RV64_DBT_TIERED_JIT", "1");

    // The RAM contents are being replaced at the same guest addresses. Drop the
    // original DBT instance's translations before executing the new program;
    // changing the backing vector alone does not invalidate compiled code.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00500093U);  // ADDI x1,x0,5
    emit(ram,4,0x00500113U);  // ADDI x2,x0,5
    emit(ram,8,0x00208463U);  // BEQ x1,x2,+8
    emit(ram,12,0x00100193U); // skipped ADDI x3,x0,1
    emit(ram,16,0x00200193U); // branch target
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,3)==3&&s.retired==3,"conditional branch retired count");
    require(s.pc==base+16&&s.x[3]==0&&s.x[0]==0,"conditional branch target and skipped instruction");

    // Region construction decodes both conditional successors and direct JAL targets.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,enc_b(8,2,1,0));       // BEQ x1,x2,+8 -> base+8
    emit(ram,4,0x00c0006fU);          // JAL x0,+12 -> base+16
    emit(ram,8,0x0080006fU);          // JAL x0,+8 -> base+16
    emit(ram,16,0xff1ff06fU);         // JAL x0,-16 -> base
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    s.x[1]=1;s.x[2]=1;
    require(dbt.run(s,1)==1&&s.pc==base+8,
            "decode-ahead branch taken path executes");
    require(dbt.cached_blocks()==4,
            "decode-ahead caches branch, fallthrough, and direct jump target blocks");
    const auto predecoded_region_builds=dbt.region_build_count();
    s.pc=base;s.retired=0;s.x[1]=0;s.x[2]=1;
    require(dbt.run(s,1)==1&&s.pc==base+4,
            "decode-ahead branch not-taken path executes");
    require(dbt.run(s,1)==1&&s.pc==base+16,
            "decode-ahead fallthrough direct JAL executes");
    require(dbt.run(s,1)==1&&s.pc==base,
            "decode-ahead direct JAL target returns to entry");
    require(dbt.region_build_count()==predecoded_region_builds,
            "predecoded branch and direct JAL paths reuse the compiled region");
    // Replacing guest code requires invalidating translated blocks at the same PCs.
    dbt.invalidate_all();
    // Compile both sides of a branch, then exercise the cached native dispatcher.
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00100093U);  // ADDI x1,x0,1
    emit(ram,4,0x00108463U);  // BEQ x1,x1,+8 -> base+12
    emit(ram,12,0x00208113U); // ADDI x2,x1,2
    emit(ram,16,0xffdff06fU); // JAL x0,-4 -> base+12
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,2)==2&&s.pc==base+12,"compile first chained block");
    require(dbt.run(s,2)==2&&s.pc==base+12,"compile second chained block");
    s.pc=base;s.retired=0;s.x[1]=0;s.x[2]=0;
    require(dbt.run(s,10)==10&&s.retired==10,"direct chained dispatch retired count");
    require(s.pc==base+12&&s.x[1]==1&&s.x[2]==3,"direct chained dispatch state");
    // Warm all three blocks, then execute a cached branch diamond as one
    // LLVM region. The loop carries x1/x31 across blocks and merges x2 at entry.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00108093U);
    emit(ram,4,0xffff8f93U);
    emit(ram,8,0x000f9663U);
    emit(ram,12,0x00308113U);
    emit(ram,16,0xff1ff06fU);
    emit(ram,20,0x00508113U);
    emit(ram,24,0xfe9ff06fU);
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[31]=3;
    require(dbt.run(s,15)==15&&s.pc==base&&s.x[1]==3&&s.x[2]==6&&s.x[31]==0,
            "warm multi-block branch diamond");
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[31]=3;
    require(dbt.cached_blocks()==3,"all branch successors cached");
    require(dbt.run(s,15)==15&&s.retired==15&&s.pc==base,
            "single-region multi-block retired count");
    require(s.x[1]==3&&s.x[2]==6&&s.x[31]==0&&s.x[0]==0,
            "cross-block SSA values and PHI merge");

    // Invalidate only the taken arm, rewrite it, and ensure the next
    // translation observes new guest bytes while retaining unrelated blocks.
    dbt.invalidate_range(base+20,4);
    require(dbt.cached_blocks()==2,"range invalidation preserves non-overlapping blocks");
    emit(ram,20,0x00908113U); // changed taken arm: ADDI x2,x1,9
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[31]=2;
    require(dbt.run(s,10)==10&&s.retired==10,"execute rewritten branch arm");
    require(s.x[1]==2&&s.x[2]==5&&s.x[31]==0,
            "rewritten code observed and original fallthrough retained");
    require(dbt.cached_blocks()==3,"rewritten block retranslated");

    // RV64I integer loads/stores: signed and unsigned widths, little-endian
    // assembly, and byte-accurate store effects.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    auto enc_i = [](int immediate, unsigned rs1, unsigned funct3, unsigned rd,
            unsigned opcode) {
        return (static_cast<std::uint32_t>(immediate) & 0xfffU) << 20
                | (rs1 << 15) | (funct3 << 12) | (rd << 7) | opcode;
    };
    auto enc_s = [](int immediate, unsigned rs1, unsigned rs2, unsigned funct3) {
        const auto imm = static_cast<std::uint32_t>(immediate) & 0xfffU;
        return ((imm >> 5) << 25) | (rs2 << 20) | (rs1 << 15)
                | (funct3 << 12) | ((imm & 0x1fU) << 7) | 0x23U;
    };
    emit(ram,0,enc_i(0,1,0,2,0x03));  // LB x2,0(x1)
    emit(ram,4,enc_i(1,1,4,3,0x03));  // LBU x3,1(x1)
    emit(ram,8,enc_i(2,1,1,4,0x03)); // LH x4,2(x1)
    emit(ram,12,enc_i(2,1,5,5,0x03)); // LHU x5,2(x1)
    emit(ram,16,enc_i(4,1,2,6,0x03)); // LW x6,4(x1)
    emit(ram,20,enc_i(4,1,6,7,0x03)); // LWU x7,4(x1)
    emit(ram,24,enc_i(8,1,3,8,0x03)); // LD x8,8(x1)
    emit(ram,28,enc_i(0x123,0,0,9,0x13)); // ADDI x9,x0,0x123
    emit(ram,32,enc_s(16,1,9,0)); // SB x9,16(x1)
    emit(ram,36,enc_s(18,1,9,1)); // SH x9,18(x1)
    emit(ram,40,enc_s(20,1,9,2)); // SW x9,20(x1)
    emit(ram,44,enc_s(24,1,9,3)); // SD x9,24(x1)
    ram[128]=0x80; ram[129]=0xff; ram[130]=0x00; ram[131]=0x80;
    ram[132]=0x01; ram[133]=0x00; ram[134]=0x00; ram[135]=0x80;
    for(unsigned i=0;i<8;++i) ram[136+i]=static_cast<std::uint8_t>(
            0x11U + i * 0x11U);
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[1]=base+128;
    require(dbt.run(s,12)==12&&s.retired==12,"RV64I load/store retired count");
    require(s.x[2]==static_cast<std::uint64_t>(-128LL)
            &&s.x[3]==255&&s.x[4]==static_cast<std::uint64_t>(-32768LL)
            &&s.x[5]==32768,"LB/LBU/LH/LHU sign extension");
    require(s.x[6]==static_cast<std::uint64_t>(-2147483647LL)
            &&s.x[7]==0x80000001ULL&&s.x[8]==0x8877665544332211ULL,
            "LW/LWU/LD little-endian results");
    require(ram[144]==0x23&&ram[145]==0
            &&ram[146]==0x23&&ram[147]==0x01
            &&ram[148]==0x23&&ram[149]==0x01&&ram[150]==0&&ram[151]==0
            &&ram[152]==0x23&&ram[153]==0x01&&ram[154]==0&&ram[155]==0
            &&ram[156]==0&&ram[157]==0&&ram[158]==0&&ram[159]==0,
            "SB/SH/SW/SD little-endian memory effects");

    // Non-RAM accesses may be MMIO or unmapped. Delegate to Sedna without
    // retiring the faulting instruction or changing its destination register.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x0000b103U); // LD x2,0(x1)
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[1]=base+4096;s.x[2]=0x55;
    require(dbt.run(s,4)==0&&s.retired==0,"load interpreter handoff retired count");
    require(s.pc==base&&s.x[2]==0x55&&s.fault_pc==base
            &&s.fault_value==base+4096&&s.exception_cause==0
            &&s.exit_reason==static_cast<std::uint32_t>(mineriscraft::dbt::ExitReason::InterpreterRequired)
            &&s.fault_instruction==0x0000b103U,
            "load outside contiguous RAM is delegated to Sedna");

    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00100113U); // ADDI x2,x0,1
    emit(ram,4,0x0020b023U); // SD x2,0(x1)
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[1]=base+4096;
    require(dbt.run(s,5)==1&&s.retired==1,"store interpreter handoff retired count");
    require(s.pc==base+4&&s.fault_pc==base+4&&s.fault_value==base+4096
            &&s.exception_cause==0
            &&s.exit_reason==static_cast<std::uint32_t>(mineriscraft::dbt::ExitReason::InterpreterRequired)
            &&s.fault_instruction==0x0020b023U,
            "store outside contiguous RAM is delegated to Sedna");

    // Misaligned loads/stores are also delegated because the EEI decides whether
    // such accesses are supported and Sedna owns their architectural semantics.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x0000b103U); // LD x2,0(x1)
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[1]=base+129;
    require(dbt.run(s,1)==0&&s.retired==0&&s.pc==base
            &&s.exception_cause==0&&s.fault_pc==base&&s.fault_value==base+129
            &&s.exit_reason==static_cast<std::uint32_t>(mineriscraft::dbt::ExitReason::InterpreterRequired),
            "misaligned load is delegated to the platform interpreter");

    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x0020b023U); // SD x2,0(x1)
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    s.x[1]=base+129;s.x[2]=0x1122334455667788ULL;
    require(dbt.run(s,1)==0&&s.retired==0&&s.pc==base
            &&s.exception_cause==0&&s.fault_pc==base&&s.fault_value==base+129
            &&s.exit_reason==static_cast<std::uint32_t>(mineriscraft::dbt::ExitReason::InterpreterRequired),
            "misaligned store is delegated to the platform interpreter");

    // RV64I comparison/word instructions and the complete RV64M arithmetic family.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    auto enc_r = [](unsigned funct7, unsigned rs2, unsigned rs1,
            unsigned funct3, unsigned rd) {
        return (funct7 << 25) | (rs2 << 20) | (rs1 << 15)
                | (funct3 << 12) | (rd << 7) | 0x33U;
    };
    auto enc_r_word = [](unsigned funct7, unsigned rs2, unsigned rs1,
            unsigned funct3, unsigned rd) {
        return (funct7 << 25) | (rs2 << 20) | (rs1 << 15)
                | (funct3 << 12) | (rd << 7) | 0x3bU;
    };
    auto enc_i_word = [](unsigned immediate, unsigned rs1, unsigned funct3, unsigned rd) {
        return ((immediate & 0xfffU) << 20) | (rs1 << 15)
                | (funct3 << 12) | (rd << 7) | 0x1bU;
    };
    std::vector<std::uint32_t> arithmetic = {
        enc_i(-7,0,0,1,0x13), enc_i(3,0,0,2,0x13),
        enc_r(1,2,1,0,3),   // MUL x3,x1,x2
        enc_r(1,2,1,1,4),   // MULH
        enc_r(1,2,1,2,5),   // MULHSU
        enc_r(1,2,1,3,6),   // MULHU
        enc_r(1,2,1,4,7),   // DIV
        enc_r(1,2,1,5,8),   // DIVU
        enc_r(1,2,1,6,9),   // REM
        enc_r(1,2,1,7,10),  // REMU
        enc_i(-6,1,2,11,0x13), // SLTI
        enc_i(1,1,3,12,0x13),  // SLTIU
        enc_r(0,2,1,2,13),  // SLT
        enc_r(0,2,1,3,14),  // SLTU
        enc_i_word(1,1,0,15), // ADDIW
        enc_i_word(2,2,1,16), // SLLIW x16,x2,2
        enc_r_word(0,2,1,0,17), // ADDW
        enc_r_word(1,2,1,0,18), // MULW
        enc_r_word(1,2,1,4,19), // DIVW
        enc_r_word(1,2,1,6,20), // REMW
        enc_r_word(1,2,1,5,21), // DIVUW
        enc_r_word(1,2,1,7,22), // REMUW
        enc_i(0,0,0,23,0x13),
        enc_r(1,23,1,4,24), // DIV by zero
        enc_r(1,23,1,6,25), // REM by zero
        enc_i(0x401,1,5,26,0x13), // SRAI x26,x1,1
        enc_i_word(0x401,1,5,27), // SRAIW x27,x1,1
        0x80000e37U, // LUI x28,0x80000 => sign-extended INT32_MIN
        enc_i(-1,0,0,30,0x13), // ADDI x30,x0,-1
        enc_r_word(1,30,28,4,29), // DIVW overflow INT32_MIN / -1
        enc_r_word(1,30,28,6,31)  // REMW overflow => 0
    };
    for (std::size_t i=0;i<arithmetic.size();++i) emit(ram,i*4,arithmetic[i]);
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,arithmetic.size())==arithmetic.size()
            &&s.retired==arithmetic.size(),"RV64I/M arithmetic retired count");
    require(s.x[3]==static_cast<std::uint64_t>(-21LL)
            &&s.x[4]==UINT64_MAX&&s.x[5]==UINT64_MAX&&s.x[6]==2,
            "MUL/MULH/MULHSU/MULHU results");
    require(s.x[7]==static_cast<std::uint64_t>(-2LL)
            &&s.x[8]==6148914691236517203ULL
            &&s.x[9]==static_cast<std::uint64_t>(-1LL)&&s.x[10]==0,
            "DIV/DIVU/REM/REMU results");
    require(s.x[11]==1&&s.x[12]==0&&s.x[13]==1&&s.x[14]==0,
            "SLTI/SLTIU/SLT/SLTU results");
    require(s.x[15]==static_cast<std::uint64_t>(-6LL)&&s.x[16]==12
            &&s.x[17]==static_cast<std::uint64_t>(-4LL)
            &&s.x[18]==static_cast<std::uint64_t>(-21LL),
            "RV64I word add/shift and MULW sign extension");
    require(s.x[19]==static_cast<std::uint64_t>(-2LL)
            &&s.x[20]==static_cast<std::uint64_t>(-1LL)
            &&s.x[21]==1431655763ULL&&s.x[22]==0,
            "DIVW/REMW/DIVUW/REMUW results");
    require(s.x[24]==UINT64_MAX&&s.x[25]==static_cast<std::uint64_t>(-7LL),
            "DIV/REM by zero architectural results");
    require(s.x[26]==static_cast<std::uint64_t>(-4LL)
            &&s.x[27]==static_cast<std::uint64_t>(-4LL),
            "SRAI/SRAIW arithmetic right shifts");
    require(s.x[28]==static_cast<std::uint64_t>(-2147483648LL),
            "LUI sign-extended INT32_MIN operand");
    require(s.x[29]==static_cast<std::uint64_t>(-2147483648LL)&&s.x[31]==0,
            "DIVW/REMW signed overflow corner cases");

    // Paired RV64M DIV/REM edge cases. Each quotient/remainder pair uses
    // identical source registers so the optimizer sees the same pairing as
    // the paired benchmark, including architectural exceptional operands.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    std::vector<std::uint32_t> m_edges = {
        enc_i(-1,0,0,1,0x13),          // ADDI x1,x0,-1
        enc_i(63,1,1,2,0x13),          // SLLI x2,x1,63 => INT64_MIN
        enc_r(1,1,2,4,3),             // DIV x3,x2,x1 => INT64_MIN
        enc_r(1,1,2,6,4),             // REM x4,x2,x1 => 0
        enc_r(1,23,2,4,5),            // DIV x5,x2,x23(0) => -1
        enc_r(1,23,2,6,6),            // REM x6,x2,x23(0) => INT64_MIN
        enc_r(1,23,2,5,7),            // DIVU x7,x2,x23(0) => UINT64_MAX
        enc_r(1,23,2,7,8),            // REMU x8,x2,x23(0) => INT64_MIN
        enc_r(1,1,2,5,11),            // DIVU x11,INT64_MIN,UINT64_MAX => 0
        enc_r(1,1,2,7,12),            // REMU x12,INT64_MIN,UINT64_MAX => INT64_MIN
        enc_r_word(1,1,28,4,13),      // DIVW x13,INT32_MIN,-1 => INT32_MIN
        enc_r_word(1,1,28,6,14),      // REMW x14,INT32_MIN,-1 => 0
        enc_r_word(1,23,28,4,15),     // DIVW x15,INT32_MIN,0 => -1
        enc_r_word(1,23,28,6,16),     // REMW x16,INT32_MIN,0 => sign-extended INT32_MIN
        enc_r_word(1,1,28,5,17),      // DIVUW x17,0x80000000,UINT32_MAX => 0
        enc_r_word(1,1,28,7,18),      // REMUW x18,0x80000000,UINT32_MAX => sign-extended 0x80000000
        enc_r_word(1,23,28,5,19),     // DIVUW x19,INT32_MIN,0 => -1
        enc_r_word(1,23,28,7,20)      // REMUW x20,INT32_MIN,0 => sign-extended INT32_MIN
    };
    for (std::size_t i=0;i<m_edges.size();++i) emit(ram,i*4,m_edges[i]);
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    s.x[23]=0;
    s.x[28]=static_cast<std::uint64_t>(-2147483648LL);
    require(dbt.run(s,m_edges.size())==m_edges.size()
            &&s.retired==m_edges.size(),"RV64M paired division edge retired count");
    require(s.x[3]==static_cast<std::uint64_t>(-9223372036854775807LL-1)
            &&s.x[4]==0,"DIV/REM signed 64-bit overflow");
    require(s.x[5]==UINT64_MAX&&s.x[6]==static_cast<std::uint64_t>(-9223372036854775807LL-1)
            &&s.x[7]==UINT64_MAX&&s.x[8]==static_cast<std::uint64_t>(-9223372036854775807LL-1),
            "DIV/REM/DIVU/REMU by zero");
    require(s.x[11]==0
            &&s.x[12]==static_cast<std::uint64_t>(-9223372036854775807LL-1),
            "DIVU/REMU nonzero paired operands");
    require(s.x[13]==static_cast<std::uint64_t>(-2147483648LL)&&s.x[14]==0,
            "DIVW/REMW signed overflow pair");
    require(s.x[15]==UINT64_MAX
            &&s.x[16]==static_cast<std::uint64_t>(-2147483648LL),
            "DIVW/REMW by zero pair");
    require(s.x[17]==0
            &&s.x[18]==static_cast<std::uint64_t>(-2147483648LL),
            "DIVUW/REMUW nonzero paired operands");
    require(s.x[19]==UINT64_MAX
            &&s.x[20]==static_cast<std::uint64_t>(-2147483648LL),
            "DIVUW/REMUW by zero pair");


    const char* tiered_jit_env=std::getenv("MINE_RV64_DBT_TIERED_JIT");
    const bool tiered_jit_enabled=tiered_jit_env!=nullptr
            &&tiered_jit_env[0]=='1'&&tiered_jit_env[1]=='\0';
    // The default retained working set must cover ordinary firmware-sized code
    // footprints; a small explicit capacity is exercised by the configuration sweep.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    for (unsigned index=0; index<20; ++index) {
        const auto offset=static_cast<std::size_t>(index)*16U;
        emit(ram,offset,0x00100093U + (index<<20U)); // ADDI x1,x0,index+1
        emit(ram,offset+4U,0x0000006fU);             // JAL x0,0
    }
    for (unsigned index=0; index<20; ++index) {
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();
        s.pc=base+static_cast<std::uint64_t>(index)*16U;
        require(dbt.run(s,1)==1,"compile independent LRU region");
    }
    if (!tiered_jit_enabled) {
        require(dbt.cached_region_count()==20,
                "default region cache retains the complete 20-region working set");
    }
    const auto lru_builds=dbt.region_build_count();
    s.pc=base+19U*16U;
    if (tiered_jit_enabled) {
        require(dbt.run(s,1)==1,
                "most recently used region remains executable with tiered compilation");
    } else {
        require(dbt.run(s,1)==1&&dbt.region_build_count()==lru_builds,
                "recently used region remains cached without recompilation");
    }
    s.pc=base;
    if (tiered_jit_enabled) {
        // Background Tier-2 compilation may rebuild a region independently;
        // require successful re-entry without asserting a synchronous build count.
        require(dbt.run(s,1)==1,
                "oldest region remains executable with tiered compilation");
    } else {
        require(dbt.run(s,1)==1&&dbt.region_build_count()==lru_builds,
                "oldest region remains cached without recompilation");
    }

    // A guest store that overwrites translated instructions must stop at the
    // store boundary, invalidate the overlapping block, and execute new bytes.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00100193U); // ADDI x3,x0,1
    emit(ram,4,0x00152023U); // SW x1,0(x10)
    emit(ram,8,0x00100113U); // old ADDI x2,x0,1
    emit(ram,12,0x00200213U);
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    s.x[1]=0x00700113U; // replacement: ADDI x2,x0,7
    s.x[10]=base+8;
    require(dbt.run(s,3)==3&&s.retired==3,
            "self-modifying code exact retired count");
    require(s.x[3]==1&&s.x[2]==7&&s.pc==base+12,
            "self-modifying code executes replacement instruction");
    require(ram[8]==0x13&&ram[9]==0x01&&ram[10]==0x70&&ram[11]==0x00,
            "self-modifying code updated guest RAM bytes");


    // Stores into gaps between decoded code ranges must not leave the JIT region.
    // The direct jump makes both ends of the envelope known while the target data
    // address remains between the two translated blocks.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00152023U);     // SW x1,0(x10)
    emit(ram,4,0x3fc0006fU);     // JAL x0,+1020 -> base+1024
    emit(ram,1024,0x00700113U);  // ADDI x2,x0,7
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    s.x[1]=0x12345678U;
    s.x[10]=base+512;
    require(dbt.run(s,1)==1
            &&s.exit_reason==static_cast<std::uint32_t>(
                    mineriscraft::dbt::ExitReason::BudgetExhausted),
            "store into a gap between translated ranges stays in the generated region");
    require(dbt.cached_blocks()==2,
            "gap-store regression retains both decoded code blocks");

    // Existing regions must observe blocks decoded later. First compile a region
    // at a distant PC so the subsequent JALR block has a wide address envelope.
    // Then compile a store/JALR region, translate its dynamic target, and rewrite
    // that target. The old region must consult the refreshed range table and retire
    // the stale target translation.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00152023U);      // SW x1,0(x10)
    emit(ram,4,0x00010067U);      // JALR x0,x2,0
    emit(ram,2048,0x00500293U);   // ADDI x5,x0,5
    emit(ram,2052,0x0000006fU);   // JAL x0,0
    emit(ram,3072,0x00700193U);   // ADDI x3,x0,7 (dynamic JALR target)
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base+2048;
    require(dbt.run(s,1)==1,"prewarm distant translated range");
    s.pc=base;
    s.x[1]=0x00700193U;           // ADDI x3,x0,7
    s.x[10]=base+3072;
    s.x[2]=base+3072;
    require(dbt.run(s,1)==1
            &&s.exit_reason==static_cast<std::uint32_t>(
                    mineriscraft::dbt::ExitReason::BudgetExhausted),
            "initial dynamic-target store does not require invalidation");
    s.pc=base+3072;
    require(dbt.run(s,1)==1&&s.x[3]==7,
            "dynamic JALR target is decoded and translated after the old region");
    const auto blocks_with_dynamic_target=dbt.cached_blocks();
    s.x[1]=0x00900193U;           // Replace target with ADDI x3,x0,9.
    s.pc=base;
    require(dbt.run(s,1)==1,"older store region executes after target translation");
    require(dbt.cached_blocks()+1U==blocks_with_dynamic_target,
            "older region observes and invalidates a dynamically added code range");
    s.pc=base+3072;
    require(dbt.run(s,1)==1&&s.x[3]==9,
            "rewritten dynamic target is retranslated with the new instruction");

    // Writes to any byte of a cached faulting instruction must retire the
    // decoded fault block. Checking only fault_pc leaves stale faults when a
    // writer changes a later byte of the same 32-bit instruction.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00100093U); // ADDI x1,x0,1
    emit(ram,4,0xffffffffU); // Invalid 32-bit instruction
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,1)==1&&dbt.cached_blocks()==1,
            "faulting instruction is decoded and cached after its prefix");
    ram[5]=0xfe;
    dbt.invalidate_range(base+5,1);
    require(dbt.cached_blocks()==0&&dbt.cached_region_count()==0,
            "write to a non-leading byte invalidates the cached fault site");

    // Rewriting an interpreter-required instruction must retire the cached
    // handoff marker, even when the write touches a non-leading instruction byte.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00500093U); // ADDI x1,x0,5
    emit(ram,4,0x30009073U); // CSRW mstatus,x1 -> interpreter required
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,8)==1&&s.pc==base+4
            &&s.exit_reason==static_cast<std::uint32_t>(
                    mineriscraft::dbt::ExitReason::InterpreterRequired),
            "unsupported SYSTEM instruction is cached as an interpreter handoff");
    emit(ram,4,0x00700113U); // Replace CSR with ADDI x2,x0,7.
    dbt.invalidate_range(base+5,1);
    require(dbt.cached_blocks()==0&&dbt.cached_region_count()==0,
            "write to an interpreter-required instruction invalidates its handoff cache");
    require(dbt.run(s,1)==1&&s.pc==base+8&&s.x[2]==7
            &&s.exit_reason!=static_cast<std::uint32_t>(
                    mineriscraft::dbt::ExitReason::InterpreterRequired),
            "rewritten instruction executes natively instead of stale interpreter handoff");

    // Ordinary RAM stores remain in the generated region while each store
    // still advances the shared LR/SC reservation epoch.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00108093U); // ADDI x1,x1,1
    emit(ram,4,0x00153023U); // SD x1,0(x10)
    emit(ram,8,0xffff8f93U); // ADDI x31,x31,-1
    auto encode_bne = [](unsigned rs1, unsigned rs2, int offset) {
        const auto value=static_cast<std::uint32_t>(offset)&0x1fffU;
        return (((value>>12U)&1U)<<31U) | (((value>>5U)&0x3fU)<<25U)
                | (rs2<<20U) | (rs1<<15U) | (1U<<12U)
                | (((value>>1U)&0xfU)<<8U) | (((value>>11U)&1U)<<7U) | 0x63U;
    };
    emit(ram,12,encode_bne(31,0,-12)); // BNE x31,x0,-12
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    s.x[10]=base+256;s.x[31]=1000;
    require(dbt.run(s,4000)==4000&&s.retired==4000,
            "ordinary data-store loop retires exact instruction budget");
    require(s.x[1]==1000&&s.x[31]==0&&s.pc==base+16,
            "ordinary data-store loop architectural register state");
    require(ram[256]==0xe8&&ram[257]==0x03
            &&s.memory_write_size==0
            &&s.exit_reason==static_cast<std::uint32_t>(
                    mineriscraft::dbt::ExitReason::BudgetExhausted),
            "ordinary data stores stay in JIT and commit final RAM value");

    // A native budget can expire at any instruction in a guest basic block.
    // Repeatedly resume all possible loop phases with a deliberately non-aligned
    // 16,384-instruction budget. Each phase must reuse its compiled ORC region
    // rather than rebuilding it on every subsequent call.
    auto run_budget_phase_regression = [&](const std::vector<std::uint32_t>& program,
            std::uint64_t expected_phases, unsigned workload_kind) {
        dbt.invalidate_all();
        std::fill(ram.begin(),ram.end(),0);
        for (std::size_t index=0; index<program.size(); ++index)
            emit(ram,index*4U,program[index]);
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
        if (workload_kind==1U) {
            s.x[2]=base+0x800U;
        } else if (workload_kind==2U) {
            s.x[1]=0xf123456789abcdefULL;
            s.x[2]=0x0123456789abcdefULL;
        }

        constexpr std::uint64_t native_budget=16'384U;
        constexpr std::uint64_t scheduler_budget=250'000U;
        constexpr unsigned phase_discovery_intervals=45U;
        constexpr unsigned reuse_intervals=45U;
        constexpr std::uint64_t total_intervals=phase_discovery_intervals+reuse_intervals;
        auto run_scheduler_interval = [&]() {
            std::uint64_t remaining=scheduler_budget;
            while (remaining) {
                const auto slice=std::min(native_budget,remaining);
                require(dbt.run(s,slice)==slice,
                        "scheduler/native budget slice retires exact count");
                remaining-=slice;
            }
        };
        const auto builds_before=dbt.region_build_count();
        for (unsigned interval=0;interval<phase_discovery_intervals;++interval)
            run_scheduler_interval();
        const auto builds_after_discovery=dbt.region_build_count();
        if (!tiered_jit_enabled) {
            require(builds_after_discovery-builds_before==expected_phases,
                    "each reachable scheduler/native budget phase compiles one reusable region");
            require(dbt.cached_region_count()==expected_phases,
                    "resident region count matches the distinct scheduler/native budget phases");
            require(dbt.cached_blocks()==expected_phases+1U,
                    "decoded block cache stops growing after all budget phases are discovered");
        }
        for (unsigned interval=0;interval<reuse_intervals;++interval) {
            run_scheduler_interval();
            if (!tiered_jit_enabled) {
                require(dbt.region_build_count()==builds_after_discovery,
                        "revisiting known scheduler/native budget phases does not rebuild ORC regions");
            }
        }
        const auto retired=scheduler_budget*total_intervals;
        require(s.retired==retired&&s.pc==base,
                "budget-phase loop preserves exact retired count and final PC");
        const auto loops=retired/program.size();
        if (workload_kind==0U) {
            require(s.x[1]==loops&&s.x[2]==loops&&s.x[3]==loops&&s.x[4]==loops,
                    "five-instruction budget-phase loop register state");
        } else if (workload_kind==1U) {
            require(s.x[1]==loops&&s.x[3]==loops&&s.x[4]==loops+1U
                    &&s.x[5]==loops,
                    "six-instruction RAM budget-phase loop register state");
            std::uint64_t word=0;
            for(unsigned byte=0;byte<8;++byte)
                word|=std::uint64_t(ram[0x800U+byte])<<(byte*8U);
            require(word==loops,
                    "six-instruction RAM budget-phase loop memory state");
        } else {
            require(s.x[10]==loops,
                    "nine-instruction RV64M budget-phase loop register state");
        }
    };

    run_budget_phase_regression({
            enc_i(1,1,0,1,0x13), enc_i(1,2,0,2,0x13), enc_i(1,3,0,3,0x13),
            enc_i(1,4,0,4,0x13), enc_b(-16,0,0,0)}, 5U, 0U);
    run_budget_phase_regression({
            enc_i(1,1,0,1,0x13), enc_s(0,2,1,3), enc_i(0,2,3,3,0x03),
            enc_i(1,3,0,4,0x13), enc_i(1,5,0,5,0x13), enc_b(-20,0,0,0)}, 3U, 1U);
    run_budget_phase_regression({
            enc_r(1,2,1,1,3), enc_r(1,2,1,0,4),
            enc_r(1,2,1,2,5), enc_r(1,2,1,0,6),
            enc_r(1,2,1,3,7), enc_r(1,2,1,0,8),
            enc_r_word(1,2,1,0,9), enc_i(1,10,0,10,0x13),
            enc_b(-32,0,0,0)}, 9U, 2U);

    // A native data store invalidates an LR/SC reservation even when it does
    // not overlap the reserved word or translated instruction bytes.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,enc_atomic(0x02,0,1,3,3)); // LR.D x3,(x1)
    emit(ram,4,0x00253023U);             // SD x2,0(x10)
    emit(ram,8,enc_atomic(0x03,4,1,3,5)); // SC.D x5,x4,(x1)
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    s.x[1]=base+128;s.x[2]=0x55;s.x[4]=0x1234;s.x[10]=base+256;
    require(dbt.run(s,3)==3&&s.x[5]==1&&s.reservation_valid==0,
            "native ordinary store invalidates an outstanding LR/SC reservation");
    require(ram[256]==0x55&&ram[128]==0,
            "non-overlapping native store commits while SC fails");

    // FENCE is accepted as an ordering point for the coherent RAM-only backend.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x0ff1108fU); // FENCE; reserved rd/rs1 fields are ignored
    emit(ram,4,0x00100093U); // ADDI x1,x0,1
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,2)==2&&s.x[1]==1&&s.pc==base+8,
            "FENCE retires without changing architectural state");

    // FENCE.I discards stale translations after an external code write.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,4,0xabc1108fU); // FENCE.I with nonzero reserved funct12/rs1/rd
    emit(ram,16,0x00100113U); // old ADDI x2,x0,1
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base+16;
    require(dbt.run(s,1)==1&&s.x[2]==1,"cache old instruction before FENCE.I");
    emit(ram,16,0x00700113U); // host modifies instruction: ADDI x2,x0,7
    s.pc=base+4;
    require(dbt.run(s,1)==1&&s.pc==base+8,
            "FENCE.I precise retirement and next PC");
    require(s.exit_reason==static_cast<std::uint32_t>(mineriscraft::dbt::ExitReason::None),
            "FENCE.I safe point is consumed internally");
    s.pc=base+16;
    require(dbt.run(s,1)==1&&s.x[2]==7,
            "FENCE.I invalidates stale instruction translation");

    // RV64A LR/SC and AMO operations. Atomic instructions are host safe points;
    // runs sharing a RAM backing store are serialized.
    auto enc_amo = [](unsigned funct5, unsigned aq, unsigned rl,
            unsigned rs2, unsigned rs1, unsigned funct3, unsigned rd) {
        return (funct5 << 27) | (aq << 26) | (rl << 25) | (rs2 << 20)
                | (rs1 << 15) | (funct3 << 12) | (rd << 7) | 0x2fU;
    };
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    ram[128]=0x80;ram[129]=0xff;ram[130]=0xff;ram[131]=0xff;
    emit(ram,0,enc_amo(0x02,0,0,0,1,2,5)); // LR.W x5,(x1)
    emit(ram,4,0x02a00313U);                // ADDI x6,x0,42
    emit(ram,8,enc_amo(0x03,1,1,6,1,2,7)); // SC.W.aq.rl x7,x6,(x1)
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[1]=base+128;
    require(dbt.run(s,3)==3&&s.retired==3,"LR.W/SC.W retired count");
    require(s.x[5]==0xffffffffffffff80ULL&&s.x[7]==0
            &&ram[128]==42&&ram[129]==0&&ram[130]==0&&ram[131]==0,
            "LR.W sign extension and successful SC.W");

    // A store by another hart invalidates the reservation, so SC must fail.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,enc_amo(0x02,0,0,0,1,2,5)); // LR.W x5,(x1)
    emit(ram,4,enc_amo(0x03,0,0,6,1,2,7));  // SC.W x7,x6,(x1)
    emit(ram,16,0x0020a023U);               // SW x2,0(x1)
    CpuState lr{};lr.ram=ram.data();lr.ram_base=base;lr.ram_size=ram.size();
    lr.pc=base;lr.x[1]=base+128;lr.x[6]=99;
    require(dbt.run(lr,1)==1&&lr.reservation_valid,"LR.W establishes reservation");
    CpuState writer{};writer.ram=ram.data();writer.ram_base=base;writer.ram_size=ram.size();
    writer.pc=base+16;writer.x[1]=base+128;writer.x[2]=7;
    Rv64Dbt other_hart;
    require(other_hart.run(writer,1)==1&&ram[128]==7,"other hart store executes");
    lr.pc=base+4;
    require(dbt.run(lr,1)==1&&lr.x[7]==1&&ram[128]==7,
            "SC.W fails after another hart store");

    // A handle that has no local translation must still notify another handle
    // when it reports a write to code cached by that other handle.
    dbt.invalidate_all();
    other_hart.invalidate_all();
    std::fill(ram.begin(), ram.end(), 0);
    emit(ram, 256, 0x00100093U); // ADDI x1,x0,1
    CpuState shared_reader{};
    shared_reader.ram=ram.data();shared_reader.ram_base=base;
    shared_reader.ram_size=ram.size();shared_reader.pc=base+256;
    require(other_hart.run(shared_reader,1)==1 && shared_reader.x[1]==1,
            "second DBT handle caches shared guest code");
    emit(ram, 256, 0x00200093U); // ADDI x1,x0,2
    dbt.invalidate_range(base+256,4); // this handle has no local block at this address
    shared_reader.pc=base+256;
    require(other_hart.run(shared_reader,1)==1 && shared_reader.x[1]==2,
            "shared code epoch invalidates translations owned by another DBT handle");

    // AMO arithmetic and sign extension for word operations.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,enc_amo(0x00,1,0,2,1,2,4)); // AMOADD.W.aq x4,x2,(x1)
    emit(ram,4,enc_amo(0x10,0,1,3,1,2,5)); // AMOMIN.W.rl x5,x3,(x1)
    ram[128]=0xfe;ram[129]=0xff;ram[130]=0xff;ram[131]=0xff; // -2
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    s.x[1]=base+128;s.x[2]=5;s.x[3]=static_cast<std::uint64_t>(-4LL);
    require(dbt.run(s,2)==2&&s.x[4]==0xfffffffffffffffeULL
            &&s.x[5]==3&&ram[128]==0xfc&&ram[129]==0xff
            &&ram[130]==0xff&&ram[131]==0xff,
            "AMOADD.W and AMOMIN.W semantics");

    // AMOADD.D returns the previous 64-bit value and writes the sum.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,enc_amo(0x00,0,0,2,1,3,4));
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    s.x[1]=base+128;s.x[2]=5;
    ram[128]=10;
    require(dbt.run(s,1)==1&&s.x[4]==10&&ram[128]==15,
            "AMOADD.D semantics");

    // Misaligned and non-RAM atomics must return to Sedna. The DBT cannot
    // distinguish MMIO from an unmapped physical address using its RAM-only view.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,enc_amo(0x02,0,0,0,1,2,5)); // LR.W
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[1]=base+129;
    require(dbt.run(s,1)==0&&s.retired==0
            &&s.exit_reason==static_cast<std::uint32_t>(mineriscraft::dbt::ExitReason::InterpreterRequired)
            &&s.pc==base&&s.fault_pc==base&&s.fault_value==base+129,
            "LR.W alignment is delegated to the architectural interpreter");
    dbt.invalidate_all();
    emit(ram,0,enc_amo(0x02,0,0,0,1,3,5)); // LR.D
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[1]=base+4096;
    require(dbt.run(s,1)==0&&s.retired==0
            &&s.exit_reason==static_cast<std::uint32_t>(mineriscraft::dbt::ExitReason::InterpreterRequired)
            &&s.pc==base&&s.fault_pc==base&&s.fault_value==base+4096,
            "LR.D non-RAM access is delegated to Sedna for MMIO/fault resolution");

    // Two independent DBT handles sharing one RAM must not lose AMO updates.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,enc_amo(0x00,0,0,2,3,2,4)); // AMOADD.W x4,x2,(x3)
    emit(ram,4,0xffdff06fU);               // JAL x0,-4
    CpuState hart_a{};hart_a.ram=ram.data();hart_a.ram_base=base;
    hart_a.ram_size=ram.size();hart_a.pc=base;hart_a.x[2]=1;hart_a.x[3]=base+128;
    CpuState hart_b=hart_a;
    Rv64Dbt dbt_b;
    std::atomic<bool> hart_a_ok{true},hart_b_ok{true};
    std::thread thread_a([&] { for(unsigned i=0;i<200;++i)
        if(dbt.run(hart_a,2)!=2) hart_a_ok.store(false); });
    std::thread thread_b([&] { for(unsigned i=0;i<200;++i)
        if(dbt_b.run(hart_b,2)!=2) hart_b_ok.store(false); });
    thread_a.join();thread_b.join();
    require(hart_a_ok.load()&&hart_b_ok.load(),"concurrent hart execution");
    require(ram[128]==0x90&&ram[129]==0x01&&ram[130]==0&&ram[131]==0,
            "concurrent harts preserve all AMO increments");

    // Unsupported and reserved encodings are rejected as precise illegal
    // instructions. Each fault must preserve the faulting PC/bits and must not
    // retire the faulting instruction.
    const std::vector<std::uint32_t> invalid_encodings = {
        0xffffffffU, // unassigned opcode
        0x00007003U, // LOAD with reserved funct3=7
        0x00004023U, // STORE with reserved funct3=4
        0x40001013U, // SLLI with invalid upper immediate bits
        0x80001013U, // SLLI with another invalid funct6
        0x80005013U, // SRLI/SRAI with invalid funct6
        0x0200101bU, // SLLIW with reserved shamt[5]
        0x0200501bU, // SRLIW with reserved shamt[5]
        0x4200501bU, // SRAIW with reserved shamt[5]
        0x04000033U, // OP with unsupported funct7
        0x0000203bU, // OP-32 with unsupported funct3
        0x0200103bU, // OP-32 M-extension encoding with unsupported funct3
        0x00002063U, // BRANCH with reserved funct3=2
        0x00001067U, // JALR with reserved funct3=1
        0x0000200fU, // MISC-MEM with unsupported funct3=2
        0x0000102fU, // AMO with unsupported funct3=1
        0x3000202fU, // AMO with reserved funct5=6
        0x1010a2afU  // LR.W with nonzero rs2
    };
    for (const auto instruction : invalid_encodings) {
        dbt.invalidate_all();
        std::fill(ram.begin(),ram.end(),0);
        emit(ram,0,instruction);
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=4;s.pc=base;
        s.x[1]=0x123456789abcdef0ULL;
        require(dbt.run(s,8)==0&&s.retired==0,
                "illegal encoding must not retire");
        require(s.pc==base&&s.fault_pc==base
                &&s.fault_value==instruction&&s.fault_instruction==instruction,
                "illegal encoding precise fault PC and instruction value");
        require(s.exception_cause==2
                &&s.exit_reason==static_cast<std::uint32_t>(mineriscraft::dbt::ExitReason::GuestException),
                "illegal encoding exception cause and exit reason");
        require(s.x[1]==0x123456789abcdef0ULL,
                "illegal encoding leaves architectural registers unchanged");
    }

    // Rewriting a cached fault site must invalidate its fault stub.
    emit(ram,0,0x00900113U); // ADDI x2,x0,9
    dbt.invalidate_range(base,4);
    s.pc=base;
    require(dbt.run(s,1)==1&&s.x[2]==9&&s.pc==base+4,
            "fault-site invalidation and successful retranslation");

    // An instruction fetch beyond RAM is surfaced after the preceding JAL.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x0080006fU); // JAL x0,+8
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=4;s.pc=base;
    require(dbt.run(s,4)==1&&s.retired==1,"instruction access fault retired count");
    require(s.pc==base+8&&s.fault_pc==base+8&&s.exception_cause==0
            &&s.exit_reason==static_cast<std::uint32_t>(
                    mineriscraft::dbt::ExitReason::UnsupportedFetch),
            "instruction fetch outside RAM yields a precise interpreter handoff");

    // RV64I immediate arithmetic boundaries and sign extension.
    for (const int immediate : {0, 1, 2047, -2048, -1}) {
        dbt.invalidate_all();
        std::fill(ram.begin(),ram.end(),0);
        emit(ram,0,enc_i(immediate,1,0,2,0x13)); // ADDI x2,x1,imm
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
        s.x[1]=0x100000000ULL;
        const auto expected=static_cast<std::uint64_t>(
                static_cast<std::int64_t>(0x100000000ULL)+immediate);
        require(dbt.run(s,1)==1&&s.x[2]==expected,
                "RV64I ADDI signed immediate boundary");
    }

    // Exhaust all legal RV64 six-bit and RV64W five-bit immediate shift amounts.
    auto arithmetic_shift64 = [](std::uint64_t value, unsigned amount) {
        if (!amount) return value;
        return (value >> amount) | ((value >> 63U)
                ? (~std::uint64_t{0} << (64U-amount)) : std::uint64_t{0});
    };
    auto arithmetic_shift32 = [](std::uint32_t value, unsigned amount) {
        if (!amount) return value;
        return (value >> amount) | ((value >> 31U)
                ? (~std::uint32_t{0} << (32U-amount)) : 0U);
    };
    auto sign_extend_word = [](std::uint32_t value) {
        return (value & 0x80000000U)
                ? (0xffffffff00000000ULL | value) : std::uint64_t(value);
    };
    constexpr std::uint64_t shift_source64=0x8123456789abcdefULL;
    constexpr std::uint32_t shift_source32=0x81234567U;
    for (unsigned amount=0;amount<64;++amount) {
        dbt.invalidate_all();
        std::fill(ram.begin(),ram.end(),0);
        emit(ram,0,enc_i(amount,1,1,2,0x13));       // SLLI
        emit(ram,4,enc_i(amount,1,5,3,0x13));       // SRLI
        emit(ram,8,enc_i(0x400|amount,1,5,4,0x13)); // SRAI
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
        s.x[1]=shift_source64;
        require(dbt.run(s,3)==3
                &&s.x[2]==(shift_source64<<amount)
                &&s.x[3]==(shift_source64>>amount)
                &&s.x[4]==arithmetic_shift64(shift_source64,amount),
                "RV64 SLLI/SRLI/SRAI exhaustive shift amount");
    }
    for (unsigned amount=0;amount<32;++amount) {
        dbt.invalidate_all();
        std::fill(ram.begin(),ram.end(),0);
        emit(ram,0,enc_i(amount,1,1,2,0x1b));       // SLLIW
        emit(ram,4,enc_i(amount,1,5,3,0x1b));       // SRLIW
        emit(ram,8,enc_i(0x400|amount,1,5,4,0x1b)); // SRAIW
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
        s.x[1]=shift_source32;
        require(dbt.run(s,3)==3
                &&s.x[2]==sign_extend_word(shift_source32<<amount)
                &&s.x[3]==sign_extend_word(shift_source32>>amount)
                &&s.x[4]==sign_extend_word(arithmetic_shift32(shift_source32,amount)),
                "RV64W SLLIW/SRLIW/SRAIW exhaustive shift amount");
    }

    // W-immediate shifts with shamt[5]=1 are reserved, not legal 32-bit shifts.
    for (const unsigned funct3 : {1U,5U}) {
        for (const unsigned upper : {0U,0x400U}) {
            dbt.invalidate_all();
            std::fill(ram.begin(),ram.end(),0);
            emit(ram,0,enc_i(static_cast<int>(upper|0x20U),1,funct3,2,0x1b));
            s={};s.ram=ram.data();s.ram_base=base;s.ram_size=4;s.pc=base;
            require(dbt.run(s,1)==0&&s.retired==0&&s.exception_cause==2
                    &&s.fault_pc==base,
                    "reserved RV64W shift immediate must not execute");
        }
    }

    // Store-immediate split fields: exercise both signed endpoints and zero.
    for (const int immediate : {-2048,-1,0,1,2047}) {
        dbt.invalidate_all();
        std::fill(ram.begin(),ram.end(),0);
        emit(ram,0,enc_s(immediate,1,2,0)); // SB x2,imm(x1)
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
        s.x[1]=base+2048;s.x[2]=0xa5;
        const auto target=static_cast<std::size_t>(2048+immediate);
        require(dbt.run(s,1)==1&&ram[target]==0xa5,
                "RV64I S-type signed immediate boundary");
    }

    // B-type immediate bit placement and signed range endpoints.
    auto encode_b_test = [](unsigned funct3, unsigned rs1, unsigned rs2, int offset) {
        const auto value=static_cast<std::uint32_t>(offset)&0x1fffU;
        return (((value>>12U)&1U)<<31U) | (((value>>5U)&0x3fU)<<25U)
                | (rs2<<20U) | (rs1<<15U) | (funct3<<12U)
                | (((value>>1U)&0xfU)<<8U) | (((value>>11U)&1U)<<7U) | 0x63U;
    };
    for (unsigned bit=1;bit<=12;++bit) {
        const int offset=bit==12 ? -(1<<12) : (1<<bit);
        dbt.invalidate_all();
        std::fill(ram.begin(),ram.end(),0);
        emit(ram,0,encode_b_test(0,0,0,offset)); // BEQ x0,x0,offset
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
        require(dbt.run(s,1)==1&&s.pc==base+offset,
                "RV64I B-type immediate individual bit");
    }
    for (const int offset : {-4096,-2,2,4094}) {
        dbt.invalidate_all();
        std::fill(ram.begin(),ram.end(),0);
        emit(ram,0,encode_b_test(0,0,0,offset));
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
        require(dbt.run(s,1)==1&&s.pc==base+offset,
                "RV64I B-type signed immediate endpoint");
    }

    // J-type immediate bit placement and signed range endpoints.
    auto encode_j_test = [](unsigned rd, int offset) {
        const auto value=static_cast<std::uint32_t>(offset)&0x1fffffU;
        return (((value>>20U)&1U)<<31U) | (((value>>1U)&0x3ffU)<<21U)
                | (((value>>11U)&1U)<<20U) | (((value>>12U)&0xffU)<<12U)
                | (rd<<7U) | 0x6fU;
    };
    for (unsigned bit=1;bit<=20;++bit) {
        const int offset=bit==20 ? -(1<<20) : (1<<bit);
        dbt.invalidate_all();
        std::fill(ram.begin(),ram.end(),0);
        emit(ram,0,encode_j_test(1,offset)); // JAL x1,offset
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
        require(dbt.run(s,1)==1&&s.pc==base+offset&&s.x[1]==base+4,
                "RV64I J-type immediate individual bit and link");
    }
    for (const int offset : {-1048576,-2,2,1048574}) {
        dbt.invalidate_all();
        std::fill(ram.begin(),ram.end(),0);
        emit(ram,0,encode_j_test(0,offset));
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
        require(dbt.run(s,1)==1&&s.pc==base+offset,
                "RV64I J-type signed immediate endpoint");
    }

    // U-type immediate sign extension and AUIPC PC-relative addition.
    for (const std::uint32_t upper : {0x7ffff000U,0x80000000U,0xfffff000U}) {
        dbt.invalidate_all();
        std::fill(ram.begin(),ram.end(),0);
        emit(ram,0,(upper&0xfffff000U)|(2U<<7U)|0x37U); // LUI x2,upper
        emit(ram,4,(upper&0xfffff000U)|(3U<<7U)|0x17U); // AUIPC x3,upper
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
        const auto signed_upper=(upper&0x80000000U)
                ? (0xffffffff00000000ULL|upper) : std::uint64_t(upper);
        require(dbt.run(s,2)==2&&s.x[2]==signed_upper
                &&s.x[3]==base+4+signed_upper,
                "RV64I U-type immediate sign extension and AUIPC");
    }

    // Register shifts use rs2[5:0] for XLEN and rs2[4:0] for word operations.
    for (unsigned amount=0;amount<64;++amount) {
        dbt.invalidate_all();
        std::fill(ram.begin(),ram.end(),0);
        emit(ram,0,enc_r(0,2,1,1,3));       // SLL x3,x1,x2
        emit(ram,4,enc_r(0,2,1,5,4));       // SRL x4,x1,x2
        emit(ram,8,enc_r(0x20,2,1,5,5));    // SRA x5,x1,x2
        emit(ram,12,enc_r_word(0,2,1,1,6)); // SLLW x6,x1,x2
        emit(ram,16,enc_r_word(0,2,1,5,7)); // SRLW x7,x1,x2
        emit(ram,20,enc_r_word(0x20,2,1,5,8)); // SRAW x8,x1,x2
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
        s.x[1]=shift_source64;
        s.x[2]=std::uint64_t(amount)|(0x123456789abcdef0ULL<<6U);
        const auto word_amount=amount&31U;
        const auto word_source=static_cast<std::uint32_t>(shift_source64);
        require(dbt.run(s,6)==6
                &&s.x[3]==(shift_source64<<amount)
                &&s.x[4]==(shift_source64>>amount)
                &&s.x[5]==arithmetic_shift64(shift_source64,amount)
                &&s.x[6]==sign_extend_word(word_source<<word_amount)
                &&s.x[7]==sign_extend_word(word_source>>word_amount)
                &&s.x[8]==sign_extend_word(arithmetic_shift32(word_source,word_amount)),
                "RV64/RV64W register shift amount masking");
    }

    // RV64C mixes 16-bit and 32-bit instructions at any halfword boundary.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0x0095U);       // C.ADDI x1,5
    emit(ram,2,0x00308113U);     // ADDI x2,x1,3 (starts at PC+2)
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,2)==2&&s.retired==2,"mixed 16/32-bit instruction count");
    require(s.x[1]==5&&s.x[2]==8&&s.pc==base+6,"mixed-width decode and PC advancement");

    // The reverse width order must also preserve the 32-bit and 16-bit lengths.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00700093U);     // ADDI x1,x0,7
    emit16(ram,4,0x0085U);       // C.ADDI x1,1
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,2)==2&&s.x[1]==8&&s.pc==base+6,
            "mixed-width 32-bit then 16-bit execution");

    // A compressed direct jump may target a 32-bit instruction at PC+2.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0xa009U);       // C.J +2
    emit(ram,2,0x00900193U);     // ADDI x3,x0,9 (halfword-aligned start)
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,2)==2&&s.x[3]==9&&s.pc==base+6,
            "C.J to 32-bit instruction at halfword boundary");

    // A compressed conditional branch may likewise target a 32-bit instruction.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0xc011U);       // C.BEQZ x8,+4
    emit16(ram,2,0x0085U);       // C.ADDI x1,1 (not taken path)
    emit(ram,4,0x00700113U);     // ADDI x2,x0,7 (taken target)
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[8]=0;
    require(dbt.run(s,2)==2&&s.x[1]==0&&s.x[2]==7&&s.pc==base+8,
            "C.BEQZ to 32-bit instruction at halfword boundary");

    // C.NOP and C.ADDI preserve precise budget boundaries and 2-byte fallthrough.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0x0001U); // C.NOP
    emit16(ram,2,0x0085U); // C.ADDI x1,1
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,1)==1&&s.pc==base+2&&s.x[1]==0,"compressed partial budget");
    require(dbt.run(s,1)==1&&s.pc==base+4&&s.x[1]==1,"compressed resume and retirement");

    // C.ADDI4SPN, C.ADDIW and RV64C integer arithmetic decode.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0x0040U); // C.ADDI4SPN x8,sp,4
    emit16(ram,2,0x2405U); // C.ADDIW x8,1
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[2]=base+128;
    require(dbt.run(s,2)==2&&s.x[8]==0xffffffff80000085ULL
            &&s.pc==base+4,"C.ADDI4SPN and C.ADDIW");

    // C.SW/C.LW and C.SD/C.LD use compact-register and scaled-offset layouts.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0xc004U); // C.SW x9,0(x8)
    emit16(ram,2,0x4008U); // C.LW x10,0(x8)
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    s.x[8]=base+128;s.x[9]=0x87654321U;
    require(dbt.run(s,2)==2&&s.x[10]==0xffffffff87654321ULL
            &&ram[128]==0x21&&ram[131]==0x87,"C.SW/C.LW semantics");

    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0xe404U); // C.SD x9,8(x8)
    emit16(ram,2,0x6408U); // C.LD x10,8(x8)
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    s.x[8]=base+128;s.x[9]=0x123456789abcdef0ULL;
    require(dbt.run(s,2)==2&&s.x[10]==s.x[9]
            &&ram[136]==0xf0&&ram[143]==0x12,"C.SD/C.LD semantics");

    // Stack-relative compressed word and doubleword load/store forms.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0xc026U); // C.SWSP x9,0(sp)
    emit16(ram,2,0x4502U); // C.LWSP x10,0(sp)
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    s.x[2]=base+128;s.x[9]=0x76543210U;
    require(dbt.run(s,2)==2&&s.x[10]==0x76543210U
            &&ram[128]==0x10&&ram[131]==0x76,"C.SWSP/C.LWSP semantics");

    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0xe426U); // C.SDSP x9,8(sp)
    emit16(ram,2,0x6522U); // C.LDSP x10,8(sp)
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    s.x[2]=base+128;s.x[9]=0xfedcba9876543210ULL;
    require(dbt.run(s,2)==2&&s.x[10]==s.x[9]
            &&ram[136]==0x10&&ram[143]==0xfe,"C.SDSP/C.LDSP semantics");

    // Every scattered C.LDSP immediate bit selects the specified byte offset.
    for (const std::uint64_t offset : {8ULL,16ULL,32ULL,64ULL,128ULL,256ULL}) {
        dbt.invalidate_all();
        std::fill(ram.begin(),ram.end(),0);
        const auto compressed_ld = static_cast<std::uint16_t>(0x6002U | (10U<<7U)
                | (((offset>>5U)&1U)<<12U) | (((offset>>3U)&3U)<<5U)
                | (((offset>>6U)&7U)<<2U));
        emit16(ram,0,compressed_ld);
        const std::uint64_t value = 0x8f7e6d5c4b3a2910ULL ^ offset;
        for (unsigned byte=0;byte<8;++byte)
            ram[128+offset+byte]=static_cast<std::uint8_t>(value>>(byte*8U));
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[2]=base+128;
        require(dbt.run(s,1)==1&&s.x[10]==value,
                "C.LDSP immediate bit mapping");
    }


    // Exhaustively sweep every scaled offset of compact-register C.LW/C.SW
    // and C.LD/C.SD, including all scattered immediate fields.
    for (unsigned offset=0;offset<=124;offset+=4) {
        const auto imm=static_cast<std::uint16_t>(
                (((offset>>3U)&7U)<<10U) | (((offset>>2U)&1U)<<6U)
                | (((offset>>6U)&1U)<<5U));
        const auto load=static_cast<std::uint16_t>(0x4000U | imm
                | (2U<<2U)); // C.LW x10,offset(x8)
        const auto store=static_cast<std::uint16_t>(0xc000U | imm
                | (1U<<2U)); // C.SW x9,offset(x8)
        dbt.invalidate_all();std::fill(ram.begin(),ram.end(),0);
        emit16(ram,0,store);emit16(ram,2,load);
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
        s.x[8]=base+1024;s.x[9]=0x87654321U;
        require(dbt.run(s,2)==2&&s.x[10]==0xffffffff87654321ULL
                &&ram[1024+offset]==0x21&&ram[1027+offset]==0x87,
                "C.SW/C.LW compact offset sweep");
    }
    for (unsigned offset=0;offset<=248;offset+=8) {
        const auto imm=static_cast<std::uint16_t>(
                (((offset>>3U)&7U)<<10U) | (((offset>>6U)&3U)<<5U));
        const auto load=static_cast<std::uint16_t>(0x6000U | imm
                | (2U<<2U)); // C.LD x10,offset(x8)
        const auto store=static_cast<std::uint16_t>(0xe000U | imm
                | (1U<<2U)); // C.SD x9,offset(x8)
        dbt.invalidate_all();std::fill(ram.begin(),ram.end(),0);
        emit16(ram,0,store);emit16(ram,2,load);
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
        s.x[8]=base+1024;s.x[9]=0x123456789abcdef0ULL;
        require(dbt.run(s,2)==2&&s.x[10]==s.x[9]
                &&ram[1024+offset]==0xf0&&ram[1031+offset]==0x12,
                "C.SD/C.LD compact offset sweep");
    }

    // Sweep the stack-relative C.LWSP/C.SWSP and C.LDSP/C.SDSP layouts.
    for (unsigned offset=0;offset<=252;offset+=4) {
        const auto load=static_cast<std::uint16_t>(0x4002U | (10U<<7U)
                | (((offset>>5U)&1U)<<12U) | (((offset>>2U)&7U)<<4U)
                | (((offset>>6U)&3U)<<2U)); // C.LWSP x10,offset(sp)
        const auto store=static_cast<std::uint16_t>(0xc002U | (9U<<2U)
                | (((offset>>2U)&15U)<<9U) | (((offset>>6U)&3U)<<7U));
        dbt.invalidate_all();std::fill(ram.begin(),ram.end(),0);
        emit16(ram,0,store);emit16(ram,2,load);
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
        s.x[2]=base+1024;s.x[9]=0x76543210U;
        require(dbt.run(s,2)==2&&s.x[10]==0x76543210U
                &&ram[1024+offset]==0x10&&ram[1027+offset]==0x76,
                "C.SWSP/C.LWSP stack offset sweep");
    }
    for (unsigned offset=0;offset<=504;offset+=8) {
        const auto load=static_cast<std::uint16_t>(0x6002U | (10U<<7U)
                | (((offset>>5U)&1U)<<12U) | (((offset>>3U)&3U)<<5U)
                | (((offset>>6U)&7U)<<2U)); // C.LDSP x10,offset(sp)
        const auto store=static_cast<std::uint16_t>(0xe002U | (9U<<2U)
                | (((offset>>3U)&7U)<<10U) | (((offset>>6U)&7U)<<7U));
        dbt.invalidate_all();std::fill(ram.begin(),ram.end(),0);
        emit16(ram,0,store);emit16(ram,2,load);
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
        s.x[2]=base+1024;s.x[9]=0xfedcba9876543210ULL;
        require(dbt.run(s,2)==2&&s.x[10]==s.x[9]
                &&ram[1024+offset]==0x10&&ram[1031+offset]==0xfe,
                "C.SDSP/C.LDSP stack offset sweep");
    }

    // All RV64 six-bit shift amounts are checked for C.SLLI, C.SRLI and
    // C.SRAI, including shamt[5] and the zero-shift HINT encodings.
    for (unsigned shamt=0;shamt<64;++shamt) {
        dbt.invalidate_all();std::fill(ram.begin(),ram.end(),0);
        emit16(ram,0,static_cast<std::uint16_t>(0x0002U | (8U<<7U)
                | ((shamt&0x20U)<<7U) | ((shamt&0x1fU)<<2U)));
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[8]=1;
        require(dbt.run(s,1)==1&&s.x[8]==(std::uint64_t{1}<<shamt),
                "C.SLLI six-bit shift sweep");
        dbt.invalidate_all();std::fill(ram.begin(),ram.end(),0);
        emit16(ram,0,static_cast<std::uint16_t>(0x8001U | (shamt&0x20U ? 0x1000U:0U)
                | (shamt&0x1fU)<<2U));
        // Compact rd' is x8; the upper immediate bit is c[12].
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[8]=0x8000000000000001ULL;
        require(dbt.run(s,1)==1&&s.x[8]==(0x8000000000000001ULL>>shamt),
                "C.SRLI six-bit shift sweep");
        dbt.invalidate_all();std::fill(ram.begin(),ram.end(),0);
        emit16(ram,0,static_cast<std::uint16_t>(0x8401U | (shamt&0x20U ? 0x1000U:0U)
                | (shamt&0x1fU)<<2U));
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[8]=0x8000000000000001ULL;
        const auto signed_value=static_cast<std::int64_t>(s.x[8]);
        const auto srai_steps=dbt.run(s,1);
        const auto srai_expected=static_cast<std::uint64_t>(signed_value>>shamt);
        if(srai_steps!=1||s.x[8]!=srai_expected) {
            throw std::runtime_error("C.SRAI six-bit shift sweep: shamt="
                    +std::to_string(shamt)+" steps="+std::to_string(srai_steps)
                    +" actual="+std::to_string(s.x[8])
                    +" expected="+std::to_string(srai_expected));
        }
    }

    // C.ADDI16SP and C.LUI expand to their RV64I operations.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0x6141U); // C.ADDI16SP sp,16
    emit16(ram,2,0x6185U); // C.LUI x3,1
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[2]=base+128;
    require(dbt.run(s,2)==2&&s.x[2]==base+144&&s.x[3]==0x1000,
            "C.ADDI16SP and C.LUI semantics");

    // Exhaustively exercise the signed immediate domains of C.ADDI, C.LUI,
    // and C.ADDI16SP, plus every nonzero C.ADDI4SPN offset. These tests check
    // the scattered immediate bit positions independently of example vectors.
    auto encode_ci_test = [](int immediate) {
        const auto value=static_cast<unsigned>(immediate)&0x3fU;
        return static_cast<std::uint16_t>(((value&0x20U)<<7U)|((value&0x1fU)<<2U));
    };
    for (int immediate=-32;immediate<32;++immediate) {
        dbt.invalidate_all();
        std::fill(ram.begin(),ram.end(),0);
        emit16(ram,0,static_cast<std::uint16_t>(
                0x0001U|(1U<<7U)|encode_ci_test(immediate))); // C.ADDI x1,imm
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[1]=100;
        require(dbt.run(s,1)==1&&s.x[1]==static_cast<std::uint64_t>(100+immediate),
                "C.ADDI signed immediate sweep");
    }
    for (int immediate=-32;immediate<32;++immediate) {
        if (!immediate) continue; // C.LUI zero immediate is reserved.
        dbt.invalidate_all();
        std::fill(ram.begin(),ram.end(),0);
        emit16(ram,0,static_cast<std::uint16_t>(
                0x6001U|(3U<<7U)|encode_ci_test(immediate))); // C.LUI x3,imm
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
        const auto expected=static_cast<std::uint64_t>(
                static_cast<std::int64_t>(immediate)*4096LL);
        require(dbt.run(s,1)==1&&s.x[3]==expected,
                "C.LUI signed immediate sweep");
    }
    for (int immediate=-512;immediate<=496;immediate+=16) {
        if (!immediate) continue; // C.ADDI16SP zero immediate is reserved.
        const auto value=static_cast<unsigned>(immediate)&0x3ffU;
        const auto encoded=static_cast<std::uint16_t>(0x6101U
                | (((value>>9U)&1U)<<12U) | (((value>>4U)&1U)<<6U)
                | (((value>>6U)&1U)<<5U) | (((value>>7U)&3U)<<3U)
                | (((value>>5U)&1U)<<2U));
        dbt.invalidate_all();
        std::fill(ram.begin(),ram.end(),0);
        emit16(ram,0,encoded);
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[2]=base+1024;
        require(dbt.run(s,1)==1&&s.x[2]==base+1024+immediate,
                "C.ADDI16SP signed immediate sweep");
    }
    for (unsigned immediate=4;immediate<=1020;immediate+=4) {
        const auto encoded=static_cast<std::uint16_t>(
                (((immediate>>4U)&3U)<<11U) | (((immediate>>6U)&15U)<<7U)
                | (((immediate>>3U)&1U)<<5U) | (((immediate>>2U)&1U)<<6U)
                | 0U); // C.ADDI4SPN x8,sp,imm (rd' field zero)
        dbt.invalidate_all();
        std::fill(ram.begin(),ram.end(),0);
        emit16(ram,0,encoded);
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[2]=base+1024;
        require(dbt.run(s,1)==1&&s.x[8]==base+1024+immediate,
                "C.ADDI4SPN immediate sweep");
    }

    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0x71fdU); // C.LUI x3,-1
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,1)==1&&s.x[3]==0xfffffffffffff000ULL,
            "C.LUI negative immediate sign extension");

    // C.LUI rd=x0 with a non-zero immediate is a legal HINT, not reserved.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0x6005U); // C.LUI x0,1 (HINT)
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,1)==1&&s.retired==1&&s.pc==base+2
            &&s.x[0]==0&&s.exception_cause==0,
            "C.LUI x0 HINT must not trap");

    // Other standard RV64C HINT encodings execute without architectural changes.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    const std::uint16_t hints[] = {0x0081U, 0x4005U, 0x8006U, 0x9006U,
            0x0006U, 0x8001U, 0x8401U};
    for (std::size_t i=0;i<sizeof(hints)/sizeof(hints[0]);++i) emit16(ram,i*2,hints[i]);
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    s.x[1]=0x123456789abcdef0ULL;s.x[8]=0xfedcba9876543210ULL;
    require(dbt.run(s,7)==7&&s.retired==7&&s.pc==base+14
            &&s.x[0]==0&&s.x[1]==0x123456789abcdef0ULL
            &&s.x[8]==0xfedcba9876543210ULL,
            "RV64C HINT encodings preserve architectural state");

    // Exercise the RV64C HINT-related encoding classes listed by the
    // ratified C specification: 295 standard HINT code points, four C.ADD
    // encodings assigned to Zihintntl, and 95 C.SLLI custom-use code points.
    // This implementation treats all of these unsupported hint classes as
    // no-ops; the custom-use subset is not being claimed as standard HINT space.
    std::vector<std::uint16_t> all_rv64c_hints;
    auto ci_imm = [](int imm) {
        const auto value = static_cast<unsigned>(imm) & 0x3fU;
        return static_cast<std::uint16_t>(((value & 0x20U) << 7U)
                | ((value & 0x1fU) << 2U));
    };
    // C.NOP encodings with non-zero immediate.
    for (int imm=1;imm<64;++imm)
        all_rv64c_hints.push_back(static_cast<std::uint16_t>(0x0001U | ci_imm(imm)));
    // C.ADDI rd!=x0, imm=0.
    for (unsigned rd=1;rd<32;++rd)
        all_rv64c_hints.push_back(static_cast<std::uint16_t>(0x0001U | (rd<<7U)));
    // C.LI rd=x0, all 64 immediate values.
    for (int imm=-32;imm<32;++imm)
        all_rv64c_hints.push_back(static_cast<std::uint16_t>(0x4001U | ci_imm(imm)));
    // C.LUI rd=x0, non-zero immediate values.
    for (int imm=-32;imm<32;++imm) if (imm)
        all_rv64c_hints.push_back(static_cast<std::uint16_t>(0x6001U | ci_imm(imm)));
    // C.MV/C.ADD rd=x0, rs2!=x0 (including Zihintntl code points).
    for (unsigned rs2=1;rs2<32;++rs2) {
        all_rv64c_hints.push_back(static_cast<std::uint16_t>(0x8002U | (rs2<<2U)));
        all_rv64c_hints.push_back(static_cast<std::uint16_t>(0x9002U | (rs2<<2U)));
    }
    // RV64 C.SLLI: rd=x0 for every six-bit shift amount, plus
    // rd!=x0 with shift amount zero.
    for (unsigned shamt=0;shamt<64;++shamt)
        all_rv64c_hints.push_back(static_cast<std::uint16_t>(0x0002U
                | ((shamt & 0x20U)<<7U) | ((shamt & 0x1fU)<<2U)));
    for (unsigned rd=1;rd<32;++rd)
        all_rv64c_hints.push_back(static_cast<std::uint16_t>(0x0002U | (rd<<7U)));
    // C.SRLI/C.SRAI with zero shift amount.
    for (unsigned rd=8;rd<16;++rd) {
        all_rv64c_hints.push_back(static_cast<std::uint16_t>(0x8001U | ((rd-8U)<<7U)));
        all_rv64c_hints.push_back(static_cast<std::uint16_t>(0x8401U | ((rd-8U)<<7U)));
    }
    require(all_rv64c_hints.size()==394,"RV64C standard HINT table enumeration");
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    for (std::size_t i=0;i<all_rv64c_hints.size();++i)
        emit16(ram,i*2,all_rv64c_hints[i]);
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    for (unsigned reg=1;reg<32;++reg)
        s.x[reg]=0x9e3779b97f4a7c15ULL * reg;
    const auto original_registers=s.x;
    require(dbt.run(s,all_rv64c_hints.size())==all_rv64c_hints.size()
            &&s.retired==all_rv64c_hints.size()
            &&s.pc==base+all_rv64c_hints.size()*2,
            "all RV64C HINTs retire with two-byte PC advancement");
    require(s.x==original_registers,
            "all RV64C HINT code points preserve integer register state");

    // Compressed jump targets and link values use the original 2-byte length.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0x9282U); // C.JALR x5
    emit16(ram,8,0x0109U); // C.ADDI x2,2
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[5]=base+9;
    require(dbt.run(s,1)==1&&s.pc==base+8&&s.x[1]==base+2,
            "C.JALR target alignment and link address");
    require(dbt.run(s,1)==1&&s.x[2]==2&&s.pc==base+10,
            "compressed jump target execution");

    // Compressed shifts, register-register ALU operations, and RV64 word forms.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0x8005U); // C.SRLI x8,1
    emit16(ram,2,0x8c05U); // C.SUB x8,x9
    emit16(ram,4,0x8c25U); // C.XOR x8,x9
    emit16(ram,6,0x8c45U); // C.OR x8,x9
    emit16(ram,8,0x8c65U); // C.AND x8,x9
    emit16(ram,10,0x9c05U); // C.SUBW x8,x9
    emit16(ram,12,0x9c25U); // C.ADDW x8,x9
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[8]=20;s.x[9]=3;
    require(dbt.run(s,7)==7&&s.x[8]==3&&s.pc==base+14,
            "compressed shifts, ALU and word arithmetic");

    // C.SLLI, C.SRAI and C.ANDI preserve six-bit RV64 shift amounts and signed immediates.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0x0406U); // C.SLLI x8,1
    emit16(ram,2,0x8405U); // C.SRAI x8,1
    emit16(ram,4,0x987dU); // C.ANDI x8,-1
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[8]=static_cast<std::uint64_t>(-8LL);
    require(dbt.run(s,3)==3&&s.x[8]==0xfffffffffffffff8ULL,
            "C.SLLI/C.SRAI/C.ANDI semantics");

    // C.MV and C.ADD retain their distinct source-register semantics.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0x8526U); // C.MV x10,x9
    emit16(ram,2,0x9526U); // C.ADD x10,x10,x9
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[9]=7;
    require(dbt.run(s,2)==2&&s.x[10]==14,"C.MV and C.ADD semantics");

    // C.BEQZ uses its own scattered immediate and keeps both paths halfword aligned.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0xc011U); // C.BEQZ x8,+4
    emit16(ram,2,0x0085U); // C.ADDI x1,1 (fallthrough)
    emit16(ram,4,0x0109U); // C.ADDI x2,2 (taken target)
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[8]=0;
    require(dbt.run(s,2)==2&&s.x[1]==0&&s.x[2]==2&&s.pc==base+6,
            "C.BEQZ taken path");
    dbt.invalidate_all();
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[8]=1;
    require(dbt.run(s,2)==2&&s.x[1]==1&&s.x[2]==0&&s.pc==base+4,
            "C.BEQZ not-taken path");

    // Negative compressed branch offsets are sign-extended from bit 8.
    // The target is PC-2, not PC; the branch is relative to its own address.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0xdc7dU); // C.BEQZ x8,-2
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[8]=0;
    require(dbt.run(s,1)==1&&s.pc==base-2&&s.retired==1,
            "C.BEQZ negative immediate sign extension");

    // C.JR transfers without writing a link register.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0x8282U); // C.JR x5
    emit16(ram,8,0x0001U); // C.NOP
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;s.x[5]=base+8;s.x[1]=0x1234;
    require(dbt.run(s,1)==1&&s.pc==base+8&&s.x[1]==0x1234,
            "C.JR target and no-link semantics");

    // C.J to a halfword-aligned target is legal with IALIGN=16.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0xa009U); // C.J +2
    emit16(ram,2,0x0001U); // C.NOP
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,2)==2&&s.pc==base+4,"C.J halfword target and fallthrough");

    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0xbffdU); // C.J -2
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,1)==1&&s.pc==base-2&&s.retired==1,
            "C.J negative immediate sign extension");

    // Audit every scattered C.J immediate bit and both signed range endpoints.
    for (unsigned bit=1;bit<=11;++bit) {
        const std::int32_t offset=bit==11 ? -(1<<11) : (1<<bit);
        dbt.invalidate_all();
        std::fill(ram.begin(),ram.end(),0);
        emit16(ram,0,encode_cj(offset));
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
        require(dbt.run(s,1)==1&&s.pc==base+offset,
                "C.J immediate individual bit mapping");
    }
    for (const std::int32_t offset : {-2048, -2, 2, 2046}) {
        dbt.invalidate_all();
        std::fill(ram.begin(),ram.end(),0);
        emit16(ram,0,encode_cj(offset));
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
        require(dbt.run(s,1)==1&&s.pc==base+offset,
                "C.J signed immediate range");
    }

    // Audit every scattered C.BEQZ/C.BNEZ immediate bit, including sign bit 8.
    for (unsigned bit=1;bit<=8;++bit) {
        const std::int32_t offset=bit==8 ? -(1<<8) : (1<<bit);
        for (const bool nonzero : {false,true}) {
            dbt.invalidate_all();
            std::fill(ram.begin(),ram.end(),0);
            emit16(ram,0,encode_cb(nonzero,offset));
            s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
            s.x[8]=nonzero?1:0;
            require(dbt.run(s,1)==1&&s.pc==base+offset,
                    "C.BEQZ/C.BNEZ immediate individual bit mapping");
        }
    }
    for (const std::int32_t offset : {-256, -2, 2, 254}) {
        for (const bool nonzero : {false,true}) {
            dbt.invalidate_all();
            std::fill(ram.begin(),ram.end(),0);
            emit16(ram,0,encode_cb(nonzero,offset));
            s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
            s.x[8]=nonzero?1:0;
            require(dbt.run(s,1)==1&&s.pc==base+offset,
                    "C.BEQZ/C.BNEZ signed immediate range");
        }
    }

    // C.EBREAK preserves the original 16-bit instruction in exception metadata.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0x9002U);
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,1)==0&&s.retired==0&&s.exception_cause==3
            &&s.fault_pc==base&&s.fault_instruction==0x9002U,
            "C.EBREAK precise breakpoint exception");

    // Reserved compressed encodings remain illegal and report their raw bits.
    for(const std::uint16_t compressed : {std::uint16_t(0x0000U),
            std::uint16_t(0x2001U),std::uint16_t(0x6001U),std::uint16_t(0x6101U),
            std::uint16_t(0x4002U),std::uint16_t(0x6002U),std::uint16_t(0x8002U)}) {
        dbt.invalidate_all();
        std::fill(ram.begin(),ram.end(),0);
        emit16(ram,0,compressed);
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
        require(dbt.run(s,1)==0&&s.retired==0&&s.exception_cause==2
                &&s.fault_pc==base&&s.fault_instruction==compressed
                &&s.fault_value==compressed,"reserved compressed instruction fault");
    }

    // Sweep reserved RV64C operand combinations, rather than relying only
    // on a few representative encodings. These must trap as illegal instructions.
    std::vector<std::uint16_t> reserved_compressed;
    auto compressed_ci_imm = [](unsigned imm) {
        return static_cast<std::uint16_t>(((imm & 0x20U)<<7U)|((imm & 0x1fU)<<2U));
    };
    // C.ADDIW rd=x0 is reserved for every immediate.
    for (unsigned imm=0;imm<64;++imm)
        reserved_compressed.push_back(static_cast<std::uint16_t>(
                0x2001U | compressed_ci_imm(imm)));
    // C.LUI/ C.ADDI16SP with a zero immediate is reserved for every rd field.
    for (unsigned rd=0;rd<32;++rd)
        reserved_compressed.push_back(static_cast<std::uint16_t>(0x6001U | (rd<<7U)));
    // C.ADDI4SPN with a zero immediate is reserved for all compact rd values.
    for (unsigned rd=0;rd<8;++rd)
        reserved_compressed.push_back(static_cast<std::uint16_t>(rd<<2U));
    // C.LWSP and C.LDSP with rd=x0 are reserved for every encoded offset.
    for (unsigned imm=0;imm<64;++imm) {
        const auto lwsp = static_cast<std::uint16_t>(0x4002U
                | ((imm&0x20U)<<7U) | ((imm&0x1cU)<<2U) | ((imm&3U)<<2U));
        const auto ldsp = static_cast<std::uint16_t>(0x6002U
                | ((imm&0x20U)<<7U) | ((imm&0x18U)<<2U) | ((imm&7U)<<2U));
        reserved_compressed.push_back(lwsp);
        reserved_compressed.push_back(ldsp);
    }
    // In RV64C MISC-ALU, SUBW/ADDW funct2 values 2 and 3 are reserved.
    for (unsigned rd=0;rd<8;++rd)
        for (unsigned rs2=0;rs2<8;++rs2)
            for (unsigned op=2;op<4;++op)
                reserved_compressed.push_back(static_cast<std::uint16_t>(
                        0x9c01U | (rd<<7U) | (op<<5U) | (rs2<<2U)));
    require(reserved_compressed.size()==360,
            "RV64C reserved encoding sweep size");
    for (const auto compressed : reserved_compressed) {
        dbt.invalidate_all();
        std::fill(ram.begin(),ram.end(),0);
        emit16(ram,0,compressed);
        s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
        require(dbt.run(s,1)==0&&s.retired==0&&s.exception_cause==2
                &&s.fault_pc==base&&s.fault_instruction==compressed
                &&s.fault_value==compressed,
                "reserved RV64C operand encoding must trap precisely");
    }

    // Translation invalidation covers the actual two-byte code span.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0x0001U);
    emit16(ram,2,0x0001U);
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,2)==2&&dbt.cached_blocks()==1,"cache compressed block");
    dbt.invalidate_range(base+1,1);
    require(dbt.cached_blocks()==0,"compressed instruction range invalidation");

    // A 32-bit instruction may begin at PC+2 and fault precisely at RAM end.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0x0001U);
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=2;s.pc=base;
    require(dbt.run(s,4)==1&&s.retired==1&&s.pc==base+2
            &&s.exception_cause==0&&s.fault_pc==base+2
            &&s.exit_reason==static_cast<std::uint32_t>(
                    mineriscraft::dbt::ExitReason::UnsupportedFetch),
            "instruction fetch outside RAM after compressed instruction yields to interpreter");

    // A 32-bit instruction beginning at PC+2 faults if its upper halfword is absent.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit16(ram,0,0x0001U);
    ram[2]=0x93U;ram[3]=0x00U; // low halfword identifies a 32-bit instruction
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=4;s.pc=base;
    require(dbt.run(s,4)==1&&s.retired==1&&s.pc==base+2
            &&s.exception_cause==0&&s.fault_pc==base+2
            &&s.exit_reason==static_cast<std::uint32_t>(
                    mineriscraft::dbt::ExitReason::UnsupportedFetch),
            "cross-boundary 32-bit instruction fetch yields to interpreter");

    // IALIGN=16 permits a JAL target at PC+2; an odd PC remains misaligned.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x0020006fU); // JAL x0,+2
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=64;s.pc=base;
    require(dbt.run(s,1)==1&&s.pc==base+2,"IALIGN=16 JAL target");
    dbt.invalidate_all();
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=64;s.pc=base+1;
    require(dbt.run(s,1)==0&&s.exception_cause==0&&s.fault_pc==base+1,
            "odd instruction PC misalignment");

    // A stop requested concurrently is observed at an instruction boundary.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00108093U);  // ADDI x1,x1,1
    emit(ram,4,0xffdff06fU); // JAL x0,-4
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,2)==2,"warm asynchronous stop loop");
    s.pc=base;s.retired=0;s.x[1]=0;s.stop_requested=0;
    std::thread stopper([&dbt,&s] {
        std::this_thread::sleep_for(std::chrono::milliseconds(20));
        dbt.request_stop(s);
    });
    const auto interrupted = dbt.run(s, UINT64_MAX);
    stopper.join();
    require(interrupted>0&&s.retired==interrupted,"asynchronous stop exact retired count");
    require(s.exit_reason==static_cast<std::uint32_t>(mineriscraft::dbt::ExitReason::StopRequested),
            "asynchronous stop exit reason");
    require(s.pc==base||s.pc==base+4,"asynchronous stop instruction boundary");

    // Cold firmware entry points should not pay LLVM/ORC materialization cost
    // until the same entry PC is revisited. Simulate Sedna interpreting one
    // instruction after each cold-region handoff, then let the hot loop promote.
    set_environment("MINE_RV64_DBT_JIT_COMPILE_THRESHOLD", "3");
    Rv64Dbt cold_dbt;
    std::fill(ram.begin(), ram.end(), 0);
    emit(ram, 0, 0x00108093U); // ADDI x1,x1,1
    emit(ram, 4, 0xffdff06fU); // JAL x0,-4
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    const auto cold_exit = static_cast<std::uint32_t>(
            mineriscraft::dbt::ExitReason::ColdRegion);
    require(cold_dbt.run(s, 10) == 0 && s.exit_reason == cold_exit
            && cold_dbt.cached_region_count() == 0,
            "first cold entry yields to interpreter without compiling");
    s.x[1]++; s.pc=base+4; ++s.retired; // interpreter ADDI
    require(cold_dbt.run(s, 10) == 0 && s.exit_reason == cold_exit
            && cold_dbt.cached_region_count() == 0,
            "first cold branch entry yields without compiling");
    s.pc=base; ++s.retired; // interpreter JAL
    require(cold_dbt.run(s, 10) == 0 && s.exit_reason == cold_exit
            && cold_dbt.cached_region_count() == 0,
            "second visit remains below hot compilation threshold");
    s.x[1]++; s.pc=base+4; ++s.retired;
    require(cold_dbt.run(s, 10) == 0 && s.exit_reason == cold_exit,
            "second branch visit remains interpreted");
    s.pc=base; ++s.retired;
    require(cold_dbt.run(s, 10) == 10 && cold_dbt.cached_region_count() == 1,
            "hot loop is compiled after reaching configured entry threshold");

    std::cout<<"rv64-dbt-tests: PASS\n";return 0;
} catch(const std::exception& e) {
    std::cerr<<"rv64-dbt-tests: FAIL: "<<e.what()<<'\n';return 1;
}
