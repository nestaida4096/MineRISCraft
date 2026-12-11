#include "mineriscraft/rv64_dbt.hpp"
#include <chrono>
#include <cstdint>
#include <iomanip>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>
using mineriscraft::dbt::CpuState;
using mineriscraft::dbt::Rv64Dbt;
namespace {
constexpr std::uint64_t base = 0x80000000ULL;
void put32(std::vector<std::uint8_t>& ram, std::size_t off, std::uint32_t v) {
    for (unsigned i=0;i<4;++i) ram[off+i]=static_cast<std::uint8_t>(v>>(i*8U));
}
void run_exact(Rv64Dbt& dbt,CpuState& s,std::uint64_t count,std::uint64_t batch) {
    const auto start=s.retired;
    while(s.retired-start<count) {
        const auto remain=count-(s.retired-start);
        dbt.run(s,remain<batch?remain:batch);
    }
    if(s.retired-start!=count) throw std::runtime_error("retired count mismatch");
}
}
int main(int argc,char** argv) try {
    const auto warm=argc>1?std::stoull(argv[1]):100'000'000ULL;
    const auto measure=argc>2?std::stoull(argv[2]):1'000'000'000ULL;
    const auto requested_batch=argc>3?std::stoull(argv[3]):250'000ULL;
    const bool trace=argc>4&&std::string(argv[4])=="--trace";
    if(!warm||!measure||!requested_batch) throw std::invalid_argument("counts must be positive");
    const auto batch=trace?262'144ULL:requested_batch;
    std::vector<std::uint8_t> ram(4096);
    if(trace) {
        for(std::size_t i=0;i<255;++i) put32(ram,i*4,0x00108093U);
        put32(ram,255*4,0xc05ff06fU); // JAL x0,-1020
    } else {
        put32(ram,0,0x00108093U); put32(ram,4,0x00110113U);
        put32(ram,8,0x00118193U); put32(ram,12,0xff5ff06fU);
    }
    CpuState state{}; state.ram=ram.data(); state.ram_base=base;
    state.ram_size=ram.size(); state.pc=base;
    Rv64Dbt dbt;
    run_exact(dbt,state,warm,batch);
    const auto start=state.retired;
    const auto t0=std::chrono::steady_clock::now();
    run_exact(dbt,state,measure,batch);
    const auto ns=std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now()-t0).count();
    const auto retired=state.retired-start;
    const double seconds=static_cast<double>(ns)/1.0e9;
    const double mips=static_cast<double>(retired)/seconds/1.0e6;
    const auto loops=(warm+measure)/(trace?256ULL:4ULL);
    const auto ex1=loops*(trace?255ULL:1ULL);
    const auto ex2=trace?0ULL:loops, ex3=trace?0ULL:loops;
    if(retired!=measure||state.x[1]!=ex1||state.x[2]!=ex2||state.x[3]!=ex3
       ||state.pc!=base||state.x[0]!=0) throw std::runtime_error("CPU state validation failed");
    std::cout<<"MineRISCraft RV64 ORC DBT benchmark\n"
      <<"hostTriple="<<dbt.host_triple()<<"\nworkload="<<(trace?"long-trace":"integer-loop")
      <<"\nwarmupInstructions="<<warm<<"\nmeasuredInstructions="<<retired
      <<"\nbatchInstructions="<<batch<<"\nelapsedMs="<<std::fixed<<std::setprecision(3)<<seconds*1000
      <<"\nmips="<<mips<<"\nx1="<<state.x[1]<<" expectedX1="<<ex1
      <<"\nx2="<<state.x[2]<<" expectedX2="<<ex2<<"\nx3="<<state.x[3]
      <<" expectedX3="<<ex3<<"\npc=0x"<<std::hex<<state.pc<<" expectedPc=0x"<<base
      <<std::dec<<"\ncachedBlocks="<<dbt.cached_blocks()<<"\nvalidation=PASS\n";
    return 0;
} catch(const std::exception& e) {
    std::cerr<<"benchmark-error: "<<e.what()<<'\n'; return 1;
}
