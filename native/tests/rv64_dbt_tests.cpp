#include "mineriscraft/rv64_dbt.hpp"
#include <algorithm>
#include <cstdint>
#include <iostream>
#include <stdexcept>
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
    std::cout<<"rv64-dbt-tests: PASS\n";return 0;
} catch(const std::exception& e) {
    std::cerr<<"rv64-dbt-tests: FAIL: "<<e.what()<<'\n';return 1;
}
