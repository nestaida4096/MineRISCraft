#include "mineriscraft/rv64_dbt.hpp"
#include <algorithm>
#include <atomic>
#include <chrono>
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
void require(bool v,const char* what){if(!v)throw std::runtime_error(what);}
}
int main() try {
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
    require(dbt.cached_blocks()==1,"translation cache");
    dbt.invalidate_all();require(dbt.cached_blocks()==0,"cache invalidation");

    // A budget may end in the middle of a translated block without overshooting.
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,2)==2&&s.retired==2,"partial block budget count");
    require(s.pc==base+8&&s.x[1]==5&&s.x[2]==7,"partial block architectural state");
    require(dbt.run(s,3)==3&&s.retired==5,"resume partial block");
    require(s.pc==base&&s.x[3]==12&&s.x[4]==5,"partial block resume results");

    // Stop requests are observed before the next guest instruction.
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    s.stop_requested=true;
    require(dbt.run(s,10)==0&&s.retired==0&&s.pc==base,"precise host stop point");
    require(s.exit_reason==static_cast<std::uint32_t>(mineriscraft::dbt::ExitReason::StopRequested),
            "stop exit reason");
    s.stop_requested=false;

    // Range invalidation removes a block when any byte of its instruction span is written.
    dbt.invalidate_all();
    require(dbt.run(s,1)==1&&dbt.cached_blocks()==1,"compile block for range invalidation");
    dbt.invalidate_range(base+2,1);
    require(dbt.cached_blocks()==0,"overlapping code range invalidation");

    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00500093U);  // ADDI x1,x0,5
    emit(ram,4,0x00500113U);  // ADDI x2,x0,5
    emit(ram,8,0x00208463U);  // BEQ x1,x2,+8
    emit(ram,12,0x00100193U); // skipped ADDI x3,x0,1
    emit(ram,16,0x00200193U); // branch target
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,3)==3&&s.retired==3,"conditional branch retired count");
    require(s.pc==base+16&&s.x[3]==0&&s.x[0]==0,"conditional branch target and skipped instruction");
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

    // Illegal instructions are returned as precise guest exception exits.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00100093U);  // ADDI x1,x0,1
    emit(ram,4,0xffffffffU);  // illegal opcode
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=8;s.pc=base;
    require(dbt.run(s,8)==1&&s.retired==1,"illegal instruction precise retired count");
    require(s.pc==base+4&&s.fault_pc==base+4&&s.fault_instruction==0xffffffffU,
            "illegal instruction precise fault PC and bits");
    require(s.exception_cause==2
            &&s.exit_reason==static_cast<std::uint32_t>(mineriscraft::dbt::ExitReason::GuestException),
            "illegal instruction exception cause");

    // Rewriting the faulting instruction must invalidate its cached fault stub.
    emit(ram,4,0x00900113U); // ADDI x2,x0,9
    dbt.invalidate_range(base+4,4);
    s.pc=base+4;
    require(dbt.run(s,1)==1&&s.x[2]==9&&s.pc==base+8,
            "fault-site invalidation and successful retranslation");

    // An instruction fetch beyond RAM is surfaced after the preceding JAL.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x0080006fU); // JAL x0,+8
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=4;s.pc=base;
    require(dbt.run(s,4)==1&&s.retired==1,"instruction access fault retired count");
    require(s.pc==base+8&&s.fault_pc==base+8&&s.exception_cause==1,
            "instruction access fault precise state");

    // IALIGN=32 without C: a two-byte-aligned target is an address-misaligned fault.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x0020006fU); // JAL x0,+2
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=64;s.pc=base;
    require(dbt.run(s,4)==1&&s.retired==1,"misaligned target retired count");
    require(s.pc==base+2&&s.fault_pc==base+2&&s.exception_cause==0,
            "instruction address misaligned precise state");

    // A 16-bit encoding is identified from its first halfword even at RAM end.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    ram[0]=0x01;ram[1]=0x00; // C.NOP encoding; C extension is unavailable.
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=2;s.pc=base;
    require(dbt.run(s,1)==0&&s.retired==0,"compressed instruction not retired");
    require(s.exception_cause==2&&s.fault_instruction==1&&s.fault_pc==base,
            "compressed instruction illegal exception");

    // A stop requested concurrently is observed at an instruction boundary.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,0x00108093U);  // ADDI x1,x1,1
    emit(ram,4,0xffdff06fU); // JAL x0,-4
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    require(dbt.run(s,2)==2,"warm asynchronous stop loop");
    s.pc=base;s.retired=0;s.x[1]=0;s.stop_requested=0;
    std::thread stopper([&dbt,&s] {
        std::this_thread::sleep_for(std::chrono::milliseconds(2));
        dbt.request_stop(s);
    });
    const auto interrupted = dbt.run(s, UINT64_MAX);
    stopper.join();
    require(interrupted>0&&s.retired==interrupted,"asynchronous stop exact retired count");
    require(s.exit_reason==static_cast<std::uint32_t>(mineriscraft::dbt::ExitReason::StopRequested),
            "asynchronous stop exit reason");
    require(s.pc==base||s.pc==base+4,"asynchronous stop instruction boundary");

    std::cout<<"rv64-dbt-tests: PASS\n";return 0;
} catch(const std::exception& e) {
    std::cerr<<"rv64-dbt-tests: FAIL: "<<e.what()<<'\n';return 1;
}
