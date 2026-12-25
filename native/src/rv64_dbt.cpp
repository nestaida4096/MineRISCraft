#include "mineriscraft/rv64_dbt.hpp"

#include <llvm/ExecutionEngine/Orc/LLJIT.h>
#include <llvm/ExecutionEngine/Orc/JITTargetMachineBuilder.h>
#include <llvm/ExecutionEngine/Orc/Core.h>
#include <llvm/ExecutionEngine/Orc/ObjectTransformLayer.h>
#include <llvm/ExecutionEngine/Orc/RTDyldObjectLinkingLayer.h>
#include <llvm/Support/Casting.h>
#include <llvm/ExecutionEngine/Orc/ThreadSafeModule.h>
#include <llvm/IR/Attributes.h>
#include <llvm/IR/BasicBlock.h>
#include <llvm/IR/Constants.h>
#include <llvm/IR/DerivedTypes.h>
#include <llvm/IR/IRBuilder.h>
#include <llvm/IR/Instructions.h>
#include <llvm/IR/LLVMContext.h>
#include <llvm/IR/Module.h>
#include <llvm/Passes/PassBuilder.h>
#include <llvm/Support/Error.h>
#include <llvm/Support/Alignment.h>
#include <llvm/Support/AtomicOrdering.h>
#include <llvm/Support/MemoryBuffer.h>
#include <llvm/Support/raw_ostream.h>
#include <llvm/TargetParser/Host.h>
#include <llvm/TargetParser/Triple.h>
#include <llvm/Support/TargetSelect.h>

#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <array>
#include <cstdio>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <deque>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <functional>
#include <limits>
#include <mutex>
#include <set>
#include <memory>
#include <stdexcept>
#include <string>
#include <system_error>
#include <unordered_map>
#include <unordered_set>
#include <utility>
#include <thread>
#include <vector>

namespace mineriscraft::dbt {
namespace {
using RegionFn = std::uint64_t (*)(CpuState*, std::uint64_t);

// MineRISCraft's SednaVm maps a 16550A UART at this address. It supports
// byte accesses only and has stateful read/write semantics, so JIT code calls
// back into the existing MemoryMap rather than approximating register values.
constexpr std::uint64_t uart_mmio_base = 0x10000000ULL;
constexpr std::uint64_t uart_mmio_size = 0x100ULL;

std::string error_text(llvm::Error error) {
    return llvm::toString(std::move(error));
}

std::int64_t sext(std::uint64_t value, unsigned bits) {
    const unsigned shift = 64U - bits;
    return static_cast<std::int64_t>(value << shift) >> shift;
}


std::uint32_t enc_i(unsigned op,unsigned rd,unsigned f,unsigned rs1,std::int64_t imm) {
 return ((static_cast<std::uint32_t>(imm)&0xfffU)<<20)|(rs1<<15)|(f<<12)|(rd<<7)|op;
}
std::uint32_t enc_r(unsigned op,unsigned rd,unsigned f,unsigned rs1,unsigned rs2,unsigned f7) {
 return (f7<<25)|(rs2<<20)|(rs1<<15)|(f<<12)|(rd<<7)|op;
}
std::uint32_t enc_s(unsigned f,unsigned rs1,unsigned rs2,std::uint64_t imm) {
 auto v=static_cast<std::uint32_t>(imm)&0xfffU;
 return ((v>>5)<<25)|(rs2<<20)|(rs1<<15)|(f<<12)|((v&31U)<<7)|0x23U;
}
std::uint32_t enc_b(unsigned f,unsigned rs1,unsigned rs2,std::int64_t off) {
 auto v=static_cast<std::uint32_t>(off)&0x1fffU;
 return (((v>>12)&1U)<<31)|(((v>>5)&63U)<<25)|(rs2<<20)|(rs1<<15)|(f<<12)
  |(((v>>1)&15U)<<8)|(((v>>11)&1U)<<7)|0x63U;
}
std::uint32_t enc_u(unsigned op,unsigned rd,std::int64_t imm) {
 return (static_cast<std::uint32_t>(imm)&0xfffff000U)|(rd<<7)|op;
}
std::uint32_t enc_j(unsigned rd,std::int64_t off) {
 auto v=static_cast<std::uint32_t>(off)&0x1fffffU;
 return (((v>>20)&1U)<<31)|(((v>>1)&0x3ffU)<<21)|(((v>>11)&1U)<<20)
  |(((v>>12)&0xffU)<<12)|(rd<<7)|0x6fU;
}
bool decompress_rv64c(std::uint16_t c,std::uint32_t& out) {
 const unsigned q=c&3U, f=c>>13, rd=(c>>7)&31U, rs2=(c>>2)&31U;
 const unsigned rp1=8U+((c>>7)&7U), rp2=8U+((c>>2)&7U);
 const std::int64_t ci=sext((((c>>12)&1U)<<5)|((c>>2)&31U),6);
 auto I=[&](unsigned op,unsigned d,unsigned fn,unsigned s,std::int64_t im){out=enc_i(op,d,fn,s,im);return true;};
 if(c==0) return false;
 if(q==0) switch(f) {
  case 0:{unsigned im=(((c>>7)&15U)<<6)|(((c>>11)&3U)<<4)|(((c>>5)&1U)<<3)|(((c>>6)&1U)<<2); if(!im)return false; return I(0x13, rp2,0,2,im);}
  case 2:{unsigned im=(((c>>10)&7U)<<3)|(((c>>6)&1U)<<2)|(((c>>5)&1U)<<6);return I(3,rp2,2,rp1,im);}
  case 3:{unsigned im=(((c>>10)&7U)<<3)|(((c>>5)&3U)<<6);return I(3,rp2,3,rp1,im);}
  case 6:{unsigned im=(((c>>10)&7U)<<3)|(((c>>6)&1U)<<2)|(((c>>5)&1U)<<6);out=enc_s(2,rp1,rp2,im);return true;}
  case 7:{unsigned im=(((c>>10)&7U)<<3)|(((c>>5)&3U)<<6);out=enc_s(3,rp1,rp2,im);return true;}
  default:return false;
 }
 if(q==1) switch(f) {
  case 0:return I(0x13,rd,0,rd,ci); // ADDI/NOP/HINT
  case 1:if(!rd)return false;return I(0x1b,rd,0,rd,ci); // ADDIW
  case 2:return I(0x13,rd,0,0,ci); // LI/HINT
  case 3:
   if(rd==2){unsigned v=(((c>>12)&1U)<<9)|(((c>>6)&1U)<<4)|(((c>>5)&1U)<<6)|(((c>>3)&3U)<<7)|(((c>>2)&1U)<<5);auto im=sext(v,10);if(!im)return false;return I(0x13,2,0,2,im);}
   if(!ci)return false;
   if(!rd){out=0x00000013U;return true;} // C.LUI rd=x0 with nzimm is a HINT.
   out=enc_u(0x37,rd,ci*4096);return true;
  case 4:{
   unsigned sub=(c>>10)&3U, sh=(((c>>12)&1U)<<5)|((c>>2)&31U);
   if(sub<2)return I(0x13,rp1,5,rp1,sub?(0x400|sh):sh);
   if(sub==2)return I(0x13,rp1,7,rp1,ci);
   unsigned hi=(c>>12)&1U, op=(c>>5)&3U;
   if(!hi){const unsigned fs[4]={0,4,6,7},f7[4]={0x20,0,0,0};out=enc_r(0x33,rp1,fs[op],rp1,rp2,f7[op]);return true;}
   if(op>1)return false;out=enc_r(0x3b,rp1,0,rp1,rp2,op?0:0x20);return true;
  }
  case 5:{unsigned v=(((c>>12)&1U)<<11)|(((c>>11)&1U)<<4)|(((c>>9)&3U)<<8)|(((c>>8)&1U)<<10)|(((c>>7)&1U)<<6)|(((c>>6)&1U)<<7)|(((c>>3)&7U)<<1)|(((c>>2)&1U)<<5);out=enc_j(0,sext(v,12));return true;}
  case 6:case 7:{unsigned v=(((c>>12)&1U)<<8)|(((c>>10)&3U)<<3)|(((c>>5)&3U)<<6)|(((c>>3)&3U)<<1)|(((c>>2)&1U)<<5);out=enc_b(f==6?0:1,rp1,0,sext(v,9));return true;}
 }
 if(q==2) switch(f) {
  case 0:{unsigned sh=(((c>>12)&1U)<<5)|((c>>2)&31U);return I(0x13,rd,1,rd,sh);}
  case 2:{if(!rd)return false;unsigned im=(((c>>12)&1U)<<5)|(((c>>4)&7U)<<2)|(((c>>2)&3U)<<6);return I(3,rd,2,2,im);}
  case 3:{if(!rd)return false;unsigned im=(((c>>12)&1U)<<5)|(((c>>5)&3U)<<3)|(((c>>2)&7U)<<6);return I(3,rd,3,2,im);}
  case 4:{
   bool h=(c&0x1000U)!=0;
   if(!h&&!rs2){if(!rd)return false;return I(0x67,0,0,rd,0);}
   if(!h){out=enc_r(0x33,rd,0,0,rs2,0);return true;}
   if(!rd&&!rs2){out=0x00100073U;return true;}
   if(!rs2){if(!rd)return false;return I(0x67,1,0,rd,0);}
   out=enc_r(0x33,rd,0,rd,rs2,0);return true;
  }
  case 6:{unsigned im=(((c>>9)&15U)<<2)|(((c>>7)&3U)<<6);out=enc_s(2,2,rs2,im);return true;}
  case 7:{unsigned im=(((c>>10)&7U)<<3)|(((c>>7)&7U)<<6);out=enc_s(3,2,rs2,im);return true;}
  default:return false;
 }
 return false;
}

std::uint16_t fetch16(const CpuState& state, std::uint64_t pc) {
    if (pc < state.ram_base || pc - state.ram_base > state.ram_size
            || state.ram_size - (pc - state.ram_base) < 2) {
        throw std::runtime_error("instruction fetch outside RAM");
    }
    const auto offset = static_cast<std::size_t>(pc - state.ram_base);
    return std::uint16_t(state.ram[offset])
            | (std::uint16_t(state.ram[offset + 1]) << 8);
}

enum class FetchFailureReason : std::uint8_t { None, BelowRam, BeyondRam, Truncated };

const char* fetch_failure_name(FetchFailureReason reason) {
    switch (reason) {
        case FetchFailureReason::BelowRam: return "below-ram-base";
        case FetchFailureReason::BeyondRam: return "beyond-ram-end";
        case FetchFailureReason::Truncated: return "instruction-crosses-ram-end";
        default: return "none";
    }
}

FetchFailureReason classify_fetch_failure(const CpuState& state,
        std::uint64_t pc, std::uint64_t width) {
    if (pc < state.ram_base) return FetchFailureReason::BelowRam;
    const auto offset = pc - state.ram_base;
    if (offset > state.ram_size) return FetchFailureReason::BeyondRam;
    if (state.ram_size - offset < width) return FetchFailureReason::Truncated;
    return FetchFailureReason::None;
}

std::uint32_t fetch32(const CpuState& state, std::uint64_t pc) {
    if (pc < state.ram_base || pc - state.ram_base > state.ram_size
            || state.ram_size - (pc - state.ram_base) < 4) {
        throw std::runtime_error("instruction fetch outside RAM");
    }
    const auto offset = static_cast<std::size_t>(pc - state.ram_base);
    return std::uint32_t(state.ram[offset])
            | (std::uint32_t(state.ram[offset + 1]) << 8)
            | (std::uint32_t(state.ram[offset + 2]) << 16)
            | (std::uint32_t(state.ram[offset + 3]) << 24);
}

std::int64_t imm_i(std::uint32_t instruction) {
    return sext(instruction >> 20, 12);
}

std::int64_t imm_b(std::uint32_t instruction) {
    const auto value = (((instruction >> 31) & 1U) << 12)
            | (((instruction >> 7) & 1U) << 11)
            | (((instruction >> 25) & 0x3fU) << 5)
            | (((instruction >> 8) & 0xfU) << 1);
    return sext(value, 13);
}

std::int64_t imm_j(std::uint32_t instruction) {
    const auto value = (((instruction >> 31) & 1U) << 20)
            | (((instruction >> 12) & 0xffU) << 12)
            | (((instruction >> 20) & 1U) << 11)
            | (((instruction >> 21) & 0x3ffU) << 1);
    return sext(value, 21);
}

struct RamSync {
    std::mutex execution;
    // Number of live DBT handles that have attached to this RAM backing.
    // Shared code epochs are required only when another handle may own translations.
    std::atomic<std::uint64_t> attached_handles{0};
    std::atomic<std::uint64_t> reservation_epoch{0};
    // Advances whenever a code range is invalidated on this shared RAM backing.
    // JIT compilation uses it to reject translations built across a code write.
    std::atomic<std::uint64_t> code_epoch{0};
};

struct RamSyncRegistry {
    std::mutex mutex;
    std::unordered_map<const std::uint8_t*, std::shared_ptr<RamSync>> entries;
};

RamSyncRegistry& ram_sync_registry() {
    // Do not construct STL/CRT-backed global objects while Windows is loading
    // the DLL. A JVM may already have loaded a different MSVC runtime with the
    // same DLL basename; defer this registry's construction until Native DBT
    // is actually used, outside the DLL loader's initialization path.
    //
    // Keep the small registry alive until process exit. This avoids running
    // its STL destructor from DLL_PROCESS_DETACH under the Windows loader lock.
    static auto* registry = new RamSyncRegistry();
    return *registry;
}

std::shared_ptr<RamSync> ram_sync_for(const std::uint8_t* ram) {
    auto& registry = ram_sync_registry();
    std::lock_guard<std::mutex> lock(registry.mutex);
    auto& sync = registry.entries[ram];
    if (!sync) sync = std::make_shared<RamSync>();
    return sync;
}

std::uint64_t reservation_epoch(const std::uint8_t* ram) {
    return ram_sync_for(ram)->reservation_epoch.load(std::memory_order_acquire);
}

std::uint64_t read_little_endian(const std::uint8_t* memory, unsigned width) {
    std::uint64_t value = 0;
    for (unsigned i = 0; i < width; ++i) {
        value |= std::uint64_t(memory[i]) << (i * 8U);
    }
    return value;
}

void write_little_endian(std::uint8_t* memory, unsigned width, std::uint64_t value) {
    for (unsigned i = 0; i < width; ++i) {
        memory[i] = static_cast<std::uint8_t>(value >> (i * 8U));
    }
}

bool execute_atomic(CpuState& state) {
    state.memory_write_size = 0;
    const auto instruction = fetch32(state, state.pc);
    const unsigned funct5 = instruction >> 27;
    const unsigned funct3 = (instruction >> 12) & 7U;
    const unsigned rd = (instruction >> 7) & 31U;
    const unsigned rs1 = (instruction >> 15) & 31U;
    const unsigned rs2 = (instruction >> 20) & 31U;
    const unsigned width = funct3 == 2U ? 4U : 8U;
    const auto address = state.x[rs1];

    auto interpreter_required = [&] {
        // The native backend only owns guest RAM. An address outside that range may
        // be MMIO or genuinely unmapped; only Sedna can distinguish those cases and
        // apply the platform's memory map and architectural trap semantics.
        // Likewise, let Sedna report misalignment instead of manufacturing a DBT fault.
        state.fault_pc = state.pc;
        state.fault_value = address;
        state.exception_cause = 0;
        state.fault_instruction = instruction;
        state.exit_reason = static_cast<std::uint32_t>(ExitReason::InterpreterRequired);
        return false;
    };

    if (funct3 != 2U && funct3 != 3U) return interpreter_required();
    if ((address & (width - 1U)) != 0) return interpreter_required();
    if (address < state.ram_base || address - state.ram_base > state.ram_size
            || state.ram_size - (address - state.ram_base) < width) {
        return interpreter_required();
    }

    auto* location = state.ram + static_cast<std::size_t>(address - state.ram_base);
    const auto old_value = read_little_endian(location, width);
    const auto mask = width == 4U ? 0xffffffffULL : UINT64_MAX;
    const auto source = state.x[rs2] & mask;
    const auto current_epoch = reservation_epoch(state.ram);
    std::uint64_t result = old_value;
    bool writes_memory = false;

    switch (funct5) {
        case 0x02U: // LR.W / LR.D
            state.reservation_valid = 1;
            state.reservation_address = address;
            state.reservation_width = width;
            state.reservation_epoch = current_epoch;
            state.reservation_ram = state.ram;
            result = width == 4U
                    ? static_cast<std::uint64_t>(static_cast<std::int64_t>(
                            static_cast<std::int32_t>(old_value)))
                    : old_value;
            break;
        case 0x03U: // SC.W / SC.D
            if (state.reservation_valid && state.reservation_ram == state.ram
                    && state.reservation_address == address
                    && state.reservation_width == width
                    && state.reservation_epoch == current_epoch) {
                write_little_endian(location, width, source);
                writes_memory = true;
                result = 0;
            } else {
                result = 1;
            }
            state.reservation_valid = 0;
            break;
        default: {
            const auto lhs = old_value & mask;
            switch (funct5) {
                case 0x00U: result = lhs + source; break; // AMOADD
                case 0x01U: result = source; break; // AMOSWAP
                case 0x04U: result = lhs ^ source; break; // AMOXOR
                case 0x08U: result = lhs | source; break; // AMOOR
                case 0x0cU: result = lhs & source; break; // AMOAND
                case 0x10U:
                    result = width == 4U
                            ? (static_cast<std::int32_t>(lhs) < static_cast<std::int32_t>(source) ? lhs : source)
                            : (static_cast<std::int64_t>(lhs) < static_cast<std::int64_t>(source) ? lhs : source);
                    break; // AMOMIN
                case 0x14U:
                    result = width == 4U
                            ? (static_cast<std::int32_t>(lhs) > static_cast<std::int32_t>(source) ? lhs : source)
                            : (static_cast<std::int64_t>(lhs) > static_cast<std::int64_t>(source) ? lhs : source);
                    break; // AMOMAX
                case 0x18U: result = lhs < source ? lhs : source; break; // AMOMINU
                case 0x1cU: result = lhs > source ? lhs : source; break; // AMOMAXU
                default: return interpreter_required();
            }
            result &= mask;
            write_little_endian(location, width, result);
            writes_memory = true;
            result = width == 4U
                    ? static_cast<std::uint64_t>(static_cast<std::int64_t>(
                            static_cast<std::int32_t>(old_value)))
                    : old_value;
            break;
        }
    }

    if (writes_memory) {
        ram_sync_for(state.ram)->reservation_epoch.fetch_add(1, std::memory_order_acq_rel);
        state.memory_write_address = address;
        state.memory_write_size = width;
    }
    if (rd != 0) state.x[rd] = result;
    state.x[0] = 0;
    state.pc += 4;
    ++state.retired;
    state.exit_reason = static_cast<std::uint32_t>(ExitReason::None);
    return true;
}

bool valid_encoding(std::uint32_t instruction) {
    const unsigned opcode = instruction & 0x7fU;
    const unsigned funct3 = (instruction >> 12) & 7U;
    const unsigned funct7 = instruction >> 25;
    switch (opcode) {
        case 0x73U: return instruction == 0x00100073U;
        case 0x03U:
            return funct3 <= 6U;
        case 0x23U:
            return funct3 <= 3U;
        case 0x13U:
            switch (funct3) {
                case 0: case 2: case 3: case 4: case 6: case 7: return true;
                case 1: return (instruction >> 26) == 0;
                case 5: return (instruction >> 26) == 0 || (instruction >> 26) == 0x10U;
                default: return false;
            }
        case 0x1bU:
            if (funct3 == 0) return true;
            if (funct3 == 1) return (instruction >> 25) == 0;
            if (funct3 == 5) return (instruction >> 25) == 0 || (instruction >> 25) == 0x20U;
            return false;
        case 0x33U:
            if (funct7 == 1U) return true; // M extension defines all funct3 values.
            switch (funct3) {
                case 0: case 5: return funct7 == 0 || funct7 == 0x20U;
                case 1: case 2: case 3: case 4: case 6: case 7: return funct7 == 0;
                default: return false;
            }
        case 0x3bU:
            if (funct7 == 1U) return funct3 == 0 || funct3 >= 4U;
            if (funct3 == 0 || funct3 == 5) return funct7 == 0 || funct7 == 0x20U;
            if (funct3 == 1) return funct7 == 0;
            return false;
        case 0x2fU: {
            const unsigned funct5 = instruction >> 27;
            const bool supported = funct5 == 0x00U || funct5 == 0x01U
                    || funct5 == 0x02U || funct5 == 0x03U || funct5 == 0x04U
                    || funct5 == 0x08U || funct5 == 0x0cU || funct5 == 0x10U
                    || funct5 == 0x14U || funct5 == 0x18U || funct5 == 0x1cU;
            return (funct3 == 2U || funct3 == 3U) && supported
                    && (funct5 != 0x02U || ((instruction >> 20) & 31U) == 0);
        }
        case 0x0fU:
            // Base FENCE ignores rd/rs1 and treats reserved fm/pred/succ
            // configurations conservatively as a full fence. Zifencei likewise
            // reserves funct12/rs1/rd for future use; base implementations
            // ignore those fields.
            return funct3 == 0 || funct3 == 1;
        case 0x37U: case 0x17U: case 0x6fU: return true;
        case 0x67U: return funct3 == 0;
        case 0x63U:
            return funct3 == 0 || funct3 == 1 || funct3 == 4
                    || funct3 == 5 || funct3 == 6 || funct3 == 7;
        default: return false;
    }
}

llvm::Value* field_ptr(llvm::IRBuilder<>& builder, llvm::Value* state,
        llvm::Type* i8, std::size_t offset) {
    auto* index = llvm::ConstantInt::get(llvm::Type::getInt64Ty(builder.getContext()), offset);
    return builder.CreateInBoundsGEP(i8, state, index);
}

llvm::Value* load_integer(llvm::IRBuilder<>& builder, llvm::Value* state,
        llvm::Type* i8, llvm::Type* type, std::size_t offset) {
    auto* address = field_ptr(builder, state, i8, offset);
    return builder.CreateLoad(type, builder.CreateBitCast(
            address, llvm::PointerType::getUnqual(builder.getContext())));
}

void store_integer(llvm::IRBuilder<>& builder, llvm::Value* state,
        llvm::Type* i8, llvm::Type* type, std::size_t offset, llvm::Value* value) {
    auto* address = field_ptr(builder, state, i8, offset);
    builder.CreateStore(value, builder.CreateBitCast(
            address, llvm::PointerType::getUnqual(builder.getContext())));
}

void increment_state_counter(llvm::IRBuilder<>& builder, llvm::Value* state,
        llvm::Type* i8, std::size_t offset) {
    auto* i64 = llvm::Type::getInt64Ty(builder.getContext());
    auto* count = load_integer(builder, state, i8, i64, offset);
    store_integer(builder, state, i8, i64, offset,
            builder.CreateAdd(count, llvm::ConstantInt::get(i64, 1)));
}

// Opt-in timing diagnostics. Disabled unless MINE_RV64_DBT_TIMING=1.
struct DbtTimingStats {
    std::atomic<std::uint64_t> calls{0};
    std::atomic<std::uint64_t> ram_wait_ns{0};
    std::atomic<std::uint64_t> ram_wait_max_ns{0};
    std::atomic<std::uint64_t> ram_wait_over_1s{0};
    std::atomic<std::uint64_t> ram_wait_over_5s{0};
    std::atomic<std::uint64_t> ram_wait_over_10s{0};
    std::atomic<std::uint64_t> ram_hold_ns{0};
    std::atomic<std::uint64_t> ram_hold_max_ns{0};
    std::atomic<std::uint64_t> ram_hold_over_1s{0};
    std::atomic<std::uint64_t> ram_hold_over_5s{0};
    std::atomic<std::uint64_t> ram_hold_over_10s{0};
    std::atomic<std::uint64_t> rebuild_ns{0};
    std::atomic<std::uint64_t> rebuild_count{0};
    std::atomic<std::uint64_t> ir_build_ns{0};
    std::atomic<std::uint64_t> ir_basic_blocks{0};
    std::atomic<std::uint64_t> ir_instructions{0};
    std::atomic<std::uint64_t> orc_object_bytes{0};
    std::atomic<std::uint64_t> orc_objects{0};
    std::atomic<std::uint64_t> optimize_ns{0};
    std::atomic<std::uint64_t> orc_add_ns{0};
    std::atomic<std::uint64_t> orc_lookup_ns{0};
    std::atomic<std::uint64_t> orc_codegen_ns{0};
    std::atomic<std::uint64_t> orc_link_ns{0};
    std::atomic<std::uint64_t> orc_finalize_ns{0};
    std::atomic<std::uint64_t> invalidation_ns{0};
    std::atomic<std::uint64_t> native_exec_ns{0};
    std::atomic<std::uint64_t> native_exec_count{0};
    std::atomic<std::uint64_t> external_invalidations{0};
    std::atomic<std::uint64_t> invalidated_blocks{0};
    std::atomic<std::uint64_t> invalidated_regions{0};
    std::atomic<std::uint64_t> region_hits{0};
    std::atomic<std::uint64_t> region_misses{0};
    std::atomic<std::uint64_t> region_evictions{0};
    std::atomic<std::uint64_t> region_lookup_ns{0};
    std::atomic<std::uint64_t> region_lookup_max_ns{0};
    std::atomic<std::uint64_t> region_lookup_samples{0};
    std::atomic<std::uint64_t> region_candidates_scanned{0};
    std::atomic<std::uint64_t> native_ram_stores{0};
    std::atomic<std::uint64_t> reservation_epoch_updates{0};
    std::atomic<std::uint64_t> code_envelope_checks{0};
    std::atomic<std::uint64_t> code_range_checks{0};
    std::atomic<std::uint64_t> code_write_exits{0};
    std::atomic<std::uint64_t> run_mutex_wait_ns{0};
    std::atomic<std::uint64_t> run_mutex_wait_max_ns{0};
    std::atomic<std::uint64_t> orc_mutex_wait_ns{0};
    std::atomic<std::uint64_t> orc_mutex_wait_max_ns{0};
    std::atomic<std::uint64_t> tier2_queue_wait_ns{0};
    std::atomic<std::uint64_t> tier2_queue_wait_max_ns{0};
    std::atomic<std::uint64_t> tier2_publish_wait_ns{0};
    std::atomic<std::uint64_t> tier2_publish_wait_max_ns{0};
};

static std::size_t configured_size(const char* name, std::size_t fallback,
        std::size_t minimum, std::size_t maximum) {
    const char* value = std::getenv(name);
    if (!value || !*value) return fallback;
    char* end = nullptr;
    const auto parsed = std::strtoull(value, &end, 10);
    if (!end || *end != '\0' || parsed < minimum || parsed > maximum) {
        throw std::invalid_argument(std::string("Invalid ") + name
                + ": expected " + std::to_string(minimum) + ".." + std::to_string(maximum));
    }
    return static_cast<std::size_t>(parsed);
}

static bool configured_flag(const char* name) {
    const char* value = std::getenv(name);
    return value && *value && std::string(value) != "0";
}

static std::string configured_optimization_level_name() {
    const char* value = std::getenv("MINE_RV64_DBT_OPT_LEVEL");
    const std::string level = value && *value ? value : "O1";
    if (level != "O0" && level != "O1" && level != "O2" && level != "O3") {
        throw std::invalid_argument("MINE_RV64_DBT_OPT_LEVEL must be O0, O1, O2, or O3");
    }
    return level;
}

static llvm::OptimizationLevel optimization_level_for(const std::string& level) {
    if (level == "O0") return llvm::OptimizationLevel::O0;
    if (level == "O1") return llvm::OptimizationLevel::O1;
    if (level == "O2") return llvm::OptimizationLevel::O2;
    return llvm::OptimizationLevel::O3;
}

// Machine-code generation is a separate optimization stage from the IR
// pipeline above. Use LLVM's lower-cost O1 codegen pipeline by default to
// reduce cold ORC materialization time; callers can restore O2 or select
// another level for workload-specific throughput comparisons.
static std::string configured_codegen_optimization_level_name() {
    const char* value = std::getenv("MINE_RV64_DBT_CODEGEN_OPT_LEVEL");
    const std::string level = value && *value ? value : "O1";
    if (level != "O0" && level != "O1" && level != "O2" && level != "O3") {
        throw std::invalid_argument(
                "MINE_RV64_DBT_CODEGEN_OPT_LEVEL must be O0, O1, O2, or O3");
    }
    return level;
}

static llvm::CodeGenOptLevel codegen_optimization_level_for(const std::string& level) {
    if (level == "O0") return llvm::CodeGenOptLevel::None;
    if (level == "O1") return llvm::CodeGenOptLevel::Less;
    if (level == "O2") return llvm::CodeGenOptLevel::Default;
    return llvm::CodeGenOptLevel::Aggressive;
}

static bool dbt_timing_enabled() {
    static const bool enabled = [] {
        const char* value = std::getenv("MINE_RV64_DBT_TIMING");
        return value && value[0] != '\0' && value[0] != '0';
    }();
    return enabled;
}

static std::uint64_t dbt_timing_sample_rate() {
    static const std::uint64_t rate = configured_size(
            "MINE_RV64_DBT_TIMING_SAMPLE_RATE", 1, 1, 65536);
    return rate;
}

static DbtTimingStats& dbt_timing_stats() {
    static DbtTimingStats stats;
    return stats;
}

static void dbt_timing_add(std::atomic<std::uint64_t>& target,
        std::chrono::steady_clock::duration duration) {
    target.fetch_add(static_cast<std::uint64_t>(
            std::chrono::duration_cast<std::chrono::nanoseconds>(duration).count()),
            std::memory_order_relaxed);
}

static void dbt_timing_update_maximum(std::atomic<std::uint64_t>& maximum,
        std::uint64_t value) {
    auto observed = maximum.load(std::memory_order_relaxed);
    while (value > observed && !maximum.compare_exchange_weak(
            observed, value, std::memory_order_relaxed, std::memory_order_relaxed)) {
    }
}

class DbtTimedMutexLock {
public:
    DbtTimedMutexLock(std::mutex& mutex, bool enabled,
            std::atomic<std::uint64_t>& total,
            std::atomic<std::uint64_t>& maximum)
        : enabled_(enabled), started_(enabled ? std::chrono::steady_clock::now()
                : std::chrono::steady_clock::time_point{}),
          total_(total), maximum_(maximum), lock_(mutex, std::defer_lock) {
        lock_.lock();
        if (enabled_) {
            const auto elapsed = std::chrono::steady_clock::now() - started_;
            dbt_timing_add(total_, elapsed);
            dbt_timing_update_maximum(maximum_, static_cast<std::uint64_t>(
                    std::chrono::duration_cast<std::chrono::nanoseconds>(elapsed).count()));
        }
    }
    DbtTimedMutexLock(const DbtTimedMutexLock&) = delete;
    DbtTimedMutexLock& operator=(const DbtTimedMutexLock&) = delete;
private:
    bool enabled_;
    std::chrono::steady_clock::time_point started_;
    std::atomic<std::uint64_t>& total_;
    std::atomic<std::uint64_t>& maximum_;
    std::unique_lock<std::mutex> lock_;
};

static void dbt_timing_record_lock_duration(std::atomic<std::uint64_t>& total,
        std::atomic<std::uint64_t>& maximum,
        std::atomic<std::uint64_t>& over_1s,
        std::atomic<std::uint64_t>& over_5s,
        std::atomic<std::uint64_t>& over_10s,
        std::chrono::steady_clock::duration duration) {
    const auto elapsed = static_cast<std::uint64_t>(
            std::chrono::duration_cast<std::chrono::nanoseconds>(duration).count());
    total.fetch_add(elapsed, std::memory_order_relaxed);
    dbt_timing_update_maximum(maximum, elapsed);
    if (elapsed >= 1'000'000'000ULL) over_1s.fetch_add(1, std::memory_order_relaxed);
    if (elapsed >= 5'000'000'000ULL) over_5s.fetch_add(1, std::memory_order_relaxed);
    if (elapsed >= 10'000'000'000ULL) over_10s.fetch_add(1, std::memory_order_relaxed);
}

class RamExecutionLockTiming {
public:
    RamExecutionLockTiming(bool enabled, std::chrono::steady_clock::time_point acquired,
            std::unique_lock<std::mutex>& lock)
        : enabled_(enabled), acquired_(acquired), lock_(lock) {
    }

    ~RamExecutionLockTiming() {
        finish();
    }

    // Pause accounts only for time actually spent owning the mutex. JIT work
    // between pause()/resume() must not be charged to RAM lock hold duration.
    void pause() {
        if (!lock_.owns_lock()) return;
        if (enabled_ && active_) {
            held_duration_ += std::chrono::steady_clock::now() - acquired_;
            active_ = false;
        }
        lock_.unlock();
    }

    void resume() {
        if (!lock_.owns_lock()) lock_.lock();
        if (enabled_ && !active_) {
            acquired_ = std::chrono::steady_clock::now();
            active_ = true;
        }
    }

    void finish() noexcept {
        if (finished_) return;
        if (lock_.owns_lock()) {
            if (enabled_ && active_) {
                held_duration_ += std::chrono::steady_clock::now() - acquired_;
                active_ = false;
            }
            lock_.unlock();
        }
        if (enabled_) {
            auto& stats = dbt_timing_stats();
            dbt_timing_record_lock_duration(stats.ram_hold_ns, stats.ram_hold_max_ns,
                    stats.ram_hold_over_1s, stats.ram_hold_over_5s,
                    stats.ram_hold_over_10s, held_duration_);
        }
        finished_ = true;
    }

    RamExecutionLockTiming(const RamExecutionLockTiming&) = delete;
    RamExecutionLockTiming& operator=(const RamExecutionLockTiming&) = delete;

private:
    bool enabled_;
    std::chrono::steady_clock::time_point acquired_;
    std::chrono::steady_clock::duration held_duration_{};
    std::unique_lock<std::mutex>& lock_;
    bool active_{true};
    bool finished_{false};
};

static std::uint64_t dbt_timing_report_interval() {
    static const std::uint64_t interval = [] {
        const char* value = std::getenv("MINE_RV64_DBT_TIMING_INTERVAL");
        if (!value || !*value) return std::uint64_t{1};
        char* end = nullptr;
        const auto parsed = std::strtoull(value, &end, 10);
        return end && *end == '\0' && parsed >= 1 && parsed <= 4096
                ? static_cast<std::uint64_t>(parsed) : std::uint64_t{1};
    }();
    return interval;
}

static void dbt_timing_report_if_due() {
    auto& s = dbt_timing_stats();
    const auto call = s.calls.fetch_add(1, std::memory_order_relaxed) + 1;
    const auto interval = dbt_timing_report_interval();
    if ((call % interval) != 0) return;

    const auto invalidations = s.external_invalidations.exchange(0, std::memory_order_relaxed);
    const auto invalidated_blocks = s.invalidated_blocks.exchange(0, std::memory_order_relaxed);
    const auto invalidated_regions = s.invalidated_regions.exchange(0, std::memory_order_relaxed);
    const auto region_hits = s.region_hits.exchange(0, std::memory_order_relaxed);
    const auto region_misses = s.region_misses.exchange(0, std::memory_order_relaxed);
    const auto region_evictions = s.region_evictions.exchange(0, std::memory_order_relaxed);
    const auto region_lookup = s.region_lookup_ns.exchange(0, std::memory_order_relaxed);
    const auto region_lookup_max = s.region_lookup_max_ns.exchange(0, std::memory_order_relaxed);
    const auto region_lookup_samples = s.region_lookup_samples.exchange(0, std::memory_order_relaxed);
    const auto region_lookup_sample_rate = dbt_timing_sample_rate();
    const auto region_scanned = s.region_candidates_scanned.exchange(0, std::memory_order_relaxed);
    const auto native_ram_stores = s.native_ram_stores.exchange(0, std::memory_order_relaxed);
    const auto reservation_epoch_updates = s.reservation_epoch_updates.exchange(0, std::memory_order_relaxed);
    const auto code_envelope_checks = s.code_envelope_checks.exchange(0, std::memory_order_relaxed);
    const auto code_range_checks = s.code_range_checks.exchange(0, std::memory_order_relaxed);
    const auto code_write_exits = s.code_write_exits.exchange(0, std::memory_order_relaxed);
    const auto run_mutex_wait = s.run_mutex_wait_ns.exchange(0, std::memory_order_relaxed);
    const auto run_mutex_wait_max = s.run_mutex_wait_max_ns.exchange(0, std::memory_order_relaxed);
    const auto orc_mutex_wait = s.orc_mutex_wait_ns.exchange(0, std::memory_order_relaxed);
    const auto orc_mutex_wait_max = s.orc_mutex_wait_max_ns.exchange(0, std::memory_order_relaxed);
    const auto tier2_queue_wait = s.tier2_queue_wait_ns.exchange(0, std::memory_order_relaxed);
    const auto tier2_queue_wait_max = s.tier2_queue_wait_max_ns.exchange(0, std::memory_order_relaxed);
    const auto tier2_publish_wait = s.tier2_publish_wait_ns.exchange(0, std::memory_order_relaxed);
    const auto tier2_publish_wait_max = s.tier2_publish_wait_max_ns.exchange(0, std::memory_order_relaxed);
    const auto ram = s.ram_wait_ns.exchange(0, std::memory_order_relaxed);
    const auto ram_wait_max = s.ram_wait_max_ns.exchange(0, std::memory_order_relaxed);
    const auto ram_wait_1s = s.ram_wait_over_1s.exchange(0, std::memory_order_relaxed);
    const auto ram_wait_5s = s.ram_wait_over_5s.exchange(0, std::memory_order_relaxed);
    const auto ram_wait_10s = s.ram_wait_over_10s.exchange(0, std::memory_order_relaxed);
    const auto ram_hold = s.ram_hold_ns.exchange(0, std::memory_order_relaxed);
    const auto ram_hold_max = s.ram_hold_max_ns.exchange(0, std::memory_order_relaxed);
    const auto ram_hold_1s = s.ram_hold_over_1s.exchange(0, std::memory_order_relaxed);
    const auto ram_hold_5s = s.ram_hold_over_5s.exchange(0, std::memory_order_relaxed);
    const auto ram_hold_10s = s.ram_hold_over_10s.exchange(0, std::memory_order_relaxed);
    const auto rebuild = s.rebuild_ns.exchange(0, std::memory_order_relaxed);
    const auto rebuilds = s.rebuild_count.exchange(0, std::memory_order_relaxed);
    const auto ir_build = s.ir_build_ns.exchange(0, std::memory_order_relaxed);
    const auto ir_blocks = s.ir_basic_blocks.exchange(0, std::memory_order_relaxed);
    const auto ir_instructions = s.ir_instructions.exchange(0, std::memory_order_relaxed);
    const auto object_bytes = s.orc_object_bytes.exchange(0, std::memory_order_relaxed);
    const auto objects = s.orc_objects.exchange(0, std::memory_order_relaxed);
    const auto optimize = s.optimize_ns.exchange(0, std::memory_order_relaxed);
    const auto add = s.orc_add_ns.exchange(0, std::memory_order_relaxed);
    const auto lookup = s.orc_lookup_ns.exchange(0, std::memory_order_relaxed);
    const auto codegen = s.orc_codegen_ns.exchange(0, std::memory_order_relaxed);
    const auto link = s.orc_link_ns.exchange(0, std::memory_order_relaxed);
    const auto finalize = s.orc_finalize_ns.exchange(0, std::memory_order_relaxed);
    const auto invalidation = s.invalidation_ns.exchange(0, std::memory_order_relaxed);
    const auto execute = s.native_exec_ns.exchange(0, std::memory_order_relaxed);
    const auto executions = s.native_exec_count.exchange(0, std::memory_order_relaxed);

    std::fprintf(stderr,
            "[rv64-dbt-timing] calls=%llu run-mutex-wait-ms=%.3f run-mutex-wait-max-ms=%.3f "
            "orc-mutex-wait-ms=%.3f orc-mutex-wait-max-ms=%.3f "
            "tier2-queue-wait-ms=%.3f tier2-queue-wait-max-ms=%.3f "
            "tier2-publish-wait-ms=%.3f tier2-publish-wait-max-ms=%.3f "
            "region-lookup-sample-rate=%llu region-lookup-samples=%llu "
            "region-lookup-sampled-ms=%.3f region-lookup-estimated-ms=%.3f "
            "region-lookup-sampled-max-ms=%.3f region-candidates-scanned=%llu "
            "ram-lock-wait-ms=%.3f "
            "ram-lock-wait-max-ms=%.3f ram-lock-wait-over-1s=%llu "
            "ram-lock-wait-over-5s=%llu ram-lock-wait-over-10s=%llu "
            "ram-lock-hold-ms=%.3f ram-lock-hold-max-ms=%.3f "
            "ram-lock-hold-over-1s=%llu ram-lock-hold-over-5s=%llu "
            "ram-lock-hold-over-10s=%llu region-build-ms=%.3f builds=%llu "
            "ir-build-ms=%.3f ir-basic-blocks=%llu ir-instructions=%llu "
            "optimize-ms=%.3f orc-add-ms=%.3f orc-lookup-ms=%.3f "
            "orc-objects=%llu orc-object-bytes=%llu "
            "orc-codegen-ms=%.3f orc-link-ms=%.3f orc-finalize-ms=%.3f "
            "invalidate-ms=%.3f "
            "native-exec-ms=%.3f native-exec-calls=%llu "
            "external-invalidations=%llu invalidated-blocks=%llu invalidated-regions=%llu "
            "region-hits=%llu region-misses=%llu lru-evictions=%llu "
            "native-ram-stores=%llu reservation-epoch-updates=%llu "
            "code-envelope-checks=%llu code-range-checks=%llu code-write-exits=%llu\n",
            static_cast<unsigned long long>(interval),
            run_mutex_wait / 1.0e6, run_mutex_wait_max / 1.0e6,
            orc_mutex_wait / 1.0e6, orc_mutex_wait_max / 1.0e6,
            tier2_queue_wait / 1.0e6, tier2_queue_wait_max / 1.0e6,
            tier2_publish_wait / 1.0e6, tier2_publish_wait_max / 1.0e6,
            static_cast<unsigned long long>(region_lookup_sample_rate),
            static_cast<unsigned long long>(region_lookup_samples),
            region_lookup / 1.0e6,
            (region_lookup * region_lookup_sample_rate) / 1.0e6,
            region_lookup_max / 1.0e6,
            static_cast<unsigned long long>(region_scanned),
            ram / 1.0e6, ram_wait_max / 1.0e6,
            static_cast<unsigned long long>(ram_wait_1s),
            static_cast<unsigned long long>(ram_wait_5s),
            static_cast<unsigned long long>(ram_wait_10s),
            ram_hold / 1.0e6, ram_hold_max / 1.0e6,
            static_cast<unsigned long long>(ram_hold_1s),
            static_cast<unsigned long long>(ram_hold_5s),
            static_cast<unsigned long long>(ram_hold_10s),
            rebuild / 1.0e6, static_cast<unsigned long long>(rebuilds),
            ir_build / 1.0e6, static_cast<unsigned long long>(ir_blocks),
            static_cast<unsigned long long>(ir_instructions), optimize / 1.0e6,
            add / 1.0e6, lookup / 1.0e6,
            static_cast<unsigned long long>(objects), static_cast<unsigned long long>(object_bytes),
            codegen / 1.0e6, link / 1.0e6, finalize / 1.0e6,
            invalidation / 1.0e6, execute / 1.0e6,
            static_cast<unsigned long long>(executions),
            static_cast<unsigned long long>(invalidations),
            static_cast<unsigned long long>(invalidated_blocks),
            static_cast<unsigned long long>(invalidated_regions),
            static_cast<unsigned long long>(region_hits),
            static_cast<unsigned long long>(region_misses),
            static_cast<unsigned long long>(region_evictions),
            static_cast<unsigned long long>(native_ram_stores),
            static_cast<unsigned long long>(reservation_epoch_updates),
            static_cast<unsigned long long>(code_envelope_checks),
            static_cast<unsigned long long>(code_range_checks),
            static_cast<unsigned long long>(code_write_exits));
}
} // namespace

struct Rv64Dbt::Impl {
    struct Block {
        struct DecodedInstruction { std::uint32_t bits{}, raw{}; std::uint8_t length{}; };
        std::vector<DecodedInstruction> instructions;
        std::uint64_t byte_size{};
        bool fault{};
        std::uint64_t fault_pc{};
        std::uint64_t fault_value{};
        std::uint32_t fault_instruction{};
        std::uint32_t exception_cause{};
        bool interpreter_required{};
        bool unsupported_fetch{};
        FetchFailureReason fetch_failure{FetchFailureReason::None};
    };

    struct CompiledRegion {
        std::uint64_t id{};
        std::uint64_t entry_pc{};
        std::uint64_t code_epoch{};
        std::uint64_t generation{};
        bool scheduler_block{};
        std::uint8_t optimization_tier{1};
        bool tier2_requested{};
        bool successor_valid{};
        std::uint64_t successor_pc{};
        CompiledRegion* successor_region{};
        RegionFn function{};
        std::unordered_set<std::uint64_t> block_starts;
        // Contiguous membership list for the optional small-region lookup experiment.
        // The hash set remains authoritative for invalidation and reverse indexing.
        std::vector<std::uint64_t> block_start_list;
        llvm::orc::ResourceTrackerSP tracker;
        std::uint64_t last_used{};
        std::uint64_t invocation_count{};
        std::uint64_t guest_instruction_count{};
    };

    struct RegionCandidates {
        // Keep insertion order for deterministic candidate selection and removal.
        std::vector<CompiledRegion*> ordered;
        // The hot lookup needs only the first candidate for each execution mode.
        CompiledRegion* regular{};
        CompiledRegion* scheduler{};
    };

    // Immutable input to one compilation. It owns all decoded guest instructions
    // needed by LLVM code generation and carries the epoch used for publication
    // validation. It intentionally contains no CpuState or guest-RAM references.
    struct CompileSnapshot {
        std::uint64_t entry_pc{};
        std::uint64_t code_epoch{};
        std::uint64_t generation{};
        bool scheduler_block{};
        std::unordered_set<std::uint64_t> block_starts;
        std::unordered_map<std::uint64_t, Block> blocks;
    };

    struct CompileKey {
        std::uint64_t entry_pc{};
        std::uint64_t code_epoch{};
        std::uint64_t generation{};
        bool scheduler_block{};
        bool operator==(const CompileKey&) const = default;
    };
    struct CompileKeyHash {
        std::size_t operator()(const CompileKey& key) const noexcept {
            auto value = std::hash<std::uint64_t>{}(key.entry_pc);
            value ^= std::hash<std::uint64_t>{}(key.code_epoch) + 0x9e3779b9U
                    + (value << 6U) + (value >> 2U);
            value ^= std::hash<std::uint64_t>{}(key.generation) + 0x9e3779b9U
                    + (value << 6U) + (value >> 2U);
            value ^= std::hash<bool>{}(key.scheduler_block) + 0x9e3779b9U
                    + (value << 6U) + (value >> 2U);
            return value;
        }
    };
    struct CompileJob {
        CompileSnapshot snapshot;
        CompileKey key;
        std::shared_ptr<RamSync> ram_sync;
        std::chrono::steady_clock::time_point queued_at;
    };
    struct CompletedCompile {
        CompileKey key;
        std::shared_ptr<RamSync> ram_sync;
        std::unique_ptr<CompiledRegion> region;
        std::chrono::steady_clock::time_point ready_at;
    };

    std::unique_ptr<llvm::orc::LLJIT> jit;
    std::mutex orc_api_mutex;
    std::mutex run_mutex;
    std::mutex compile_mutex;
    std::condition_variable compile_cv;
    std::deque<CompileJob> compile_queue;
    std::deque<CompletedCompile> completed_queue;
    std::unordered_set<CompileKey, CompileKeyHash> pending_compile_keys;
    std::unordered_set<CompileKey, CompileKeyHash> failed_compile_keys;
    std::thread compile_worker;
    bool compile_stopping{};
    const std::size_t compile_queue_capacity{
            configured_size("MINE_RV64_DBT_COMPILE_QUEUE_CAPACITY", 32, 1, 256)};
    std::unordered_map<std::uint64_t, Block> cache;
    // Ordered address index for bounded overlap queries during range invalidation.
    std::set<std::uint64_t> cache_starts;
    const std::size_t max_region_blocks{
            configured_size("MINE_RV64_DBT_REGION_BLOCKS", 16, 1, 256)};
    // Firmware workloads commonly visit thousands of distinct basic-block regions.
    // A 16-region default causes continuous ORC teardown/recompilation (the EDK2
    // headless trace built 3,185 regions and evicted 3,119 in one run). Retain a
    // bounded working set large enough for that firmware path; callers can still
    // lower this explicitly when host memory is constrained.
    const std::size_t max_cached_regions{
            configured_size("MINE_RV64_DBT_MAX_CACHED_REGIONS", 4096, 1, 4096)};
    const std::string optimization_level_name{configured_optimization_level_name()};
    const llvm::OptimizationLevel optimization_level{
            optimization_level_for(optimization_level_name)};
    const std::string codegen_optimization_level_name{
            configured_codegen_optimization_level_name()};
    const llvm::CodeGenOptLevel codegen_optimization_level{
            codegen_optimization_level_for(codegen_optimization_level_name)};
    const bool linear_region_hint{configured_flag("MINE_RV64_DBT_LINEAR_REGION_HINT")};
    const bool sorted_region_hint{configured_flag("MINE_RV64_DBT_SORTED_REGION_HINT")};
    // Test-only invariant: verify every last-region fast-path hit against the
    // reverse index. This adds an extra lookup and must not be enabled in benchmarks.
    const bool validate_region_hint{configured_flag("MINE_RV64_DBT_VALIDATE_REGION_HINT")};
    const bool successor_hint_enabled{configured_flag("MINE_RV64_DBT_SUCCESSOR_HINT")};
    const bool trace_successor_hints{configured_flag("MINE_RV64_DBT_TRACE_SUCCESSOR_HINT")};
    const bool tiered_jit_enabled{configured_flag("MINE_RV64_DBT_TIERED_JIT")
            && optimization_level_name != "O2" && optimization_level_name != "O3"};
    std::vector<std::unique_ptr<CompiledRegion>> regions;
    // Reverse index from guest block PC to compiled regions containing that block.
    // Keep the ordered candidates for invalidation/reselection, but use cached first
    // candidates for O(1) regular/scheduler lookup. The selected candidate matches
    // the prior linear scan's first-insertion semantics.
    std::unordered_map<std::uint64_t, RegionCandidates> regions_by_block;
    // Most guest control-flow transitions stay inside the same compiled region.
    // Keep the last successful region as a fast path; run_mutex serializes access,
    // and discard_region clears this pointer before releasing the region.
    CompiledRegion* last_region_hint{};
    // Sorted, merged [begin, end) pairs for every decoded block currently in cache.
    // Generated code reads this live table through CpuState, so later cache growth
    // cannot leave older regions with stale self-modifying-code guards.
    std::vector<std::uint64_t> translated_code_ranges;
    bool translated_code_ranges_dirty{true};
    std::mutex orc_phase_mutex;
    using OrcClock = std::chrono::steady_clock;
    std::unordered_map<std::string, OrcClock::time_point> orc_codegen_started;
    std::unordered_map<std::string, OrcClock::time_point> orc_object_ready;
    std::unordered_map<std::string, OrcClock::time_point> orc_object_loaded;
    std::string triple;
    std::string dump_directory;
    std::shared_ptr<RamSync> ram_sync;
    std::atomic<std::uint64_t> cache_generation{0};
    // Last shared code epoch observed while holding the RAM execution mutex.
    std::uint64_t observed_code_epoch{};
    std::atomic<std::uint64_t> region_id{0};
    std::uint64_t region_use_clock{};
    bool trace_regions{};
    const bool hotness_profiling{[] {
        const auto* value = std::getenv("MINE_RV64_DBT_PROFILE_HOT_REGIONS");
        return value && *value && std::string(value) != "0";
    }()};
    const std::uint64_t hot_region_threshold{
            configured_size("MINE_RV64_DBT_HOT_REGION_THRESHOLD", 1000, 1, 1000000000)};
    // Production executes the interpreter trace after a ColdRegion handoff.
    // Avoid paying ORC compilation cost for one-shot firmware paths; repeated
    // loop/function entries become hot and are promoted after four visits.
    // Direct C/JNI users that require eager compilation can set the threshold to 1.
    const std::uint64_t jit_compile_threshold{
            configured_size("MINE_RV64_DBT_JIT_COMPILE_THRESHOLD", 4, 1, 1000000)};
    std::unordered_map<std::uint64_t, std::uint64_t> block_entry_counts;

    Impl() {
        if (const auto* trace = std::getenv("MINE_RV64_DBT_TRACE_REGIONS");
                trace && *trace && std::string(trace) != "0") {
            trace_regions = true;
        }
        if (llvm::InitializeNativeTarget() || llvm::InitializeNativeTargetAsmPrinter()
                || llvm::InitializeNativeTargetAsmParser()) {
            throw std::runtime_error("LLVM host target init failed");
        }
        auto target_machine = llvm::orc::JITTargetMachineBuilder::detectHost();
        if (!target_machine) {
            throw std::runtime_error("LLVM host target-machine detection failed: "
                    + error_text(target_machine.takeError()));
        }
        target_machine->setCodeGenOptLevel(codegen_optimization_level);
        auto created = llvm::orc::LLJITBuilder()
                .setJITTargetMachineBuilder(std::move(*target_machine))
                .create();
        if (!created) {
            throw std::runtime_error("LLJIT creation failed: " + error_text(created.takeError()));
        }
        jit = std::move(*created);
        triple = llvm::sys::getDefaultTargetTriple();
        std::fprintf(stderr,
                "[rv64-dbt-config] opt=%s codegen-opt=%s linear-region-hint=%u sorted-region-hint=%u successor-hint=%u tiered-jit=%u "
                "tier2-opt=O2 queue-capacity=%zu region-blocks=%zu "
                "max-cached-regions=%zu hotness-profile=%u hot-threshold=%llu "
                "jit-compile-threshold=%llu\n",
                optimization_level_name.c_str(), codegen_optimization_level_name.c_str(),
                linear_region_hint ? 1U : 0U, sorted_region_hint ? 1U : 0U,
                successor_hint_enabled ? 1U : 0U, tiered_jit_enabled ? 1U : 0U, compile_queue_capacity,
                max_region_blocks, max_cached_regions, hotness_profiling ? 1U : 0U,
                static_cast<unsigned long long>(hot_region_threshold),
                static_cast<unsigned long long>(jit_compile_threshold));

        if (const auto* directory = std::getenv("MINE_RV64_DBT_DUMP_DIR");
                directory && *directory) {
            dump_directory = directory;
            std::filesystem::create_directories(dump_directory);
        }

        const bool measure_orc_phases = dbt_timing_enabled();
        auto object_id = std::make_shared<std::atomic<std::uint64_t>>(0);
        const auto output_directory = dump_directory;
        if (measure_orc_phases) {
            jit->getIRTransformLayer().setTransform(
                    [this](llvm::orc::ThreadSafeModule module,
                            llvm::orc::MaterializationResponsibility& responsibility)
                            -> llvm::Expected<llvm::orc::ThreadSafeModule> {
                (void)responsibility;
                const auto module_name = module.withModuleDo(
                        [](llvm::Module& value) { return value.getModuleIdentifier(); });
                if (module_name.rfind("rv64_region_", 0) == 0) {
                    std::lock_guard<std::mutex> lock(orc_phase_mutex);
                    orc_codegen_started[module_name] = OrcClock::now();
                }
                return std::move(module);
            });
        }

        if (measure_orc_phases || !output_directory.empty()) {
            jit->getObjTransformLayer().setTransform(
                    [this, measure_orc_phases, object_id, output_directory](
                            std::unique_ptr<llvm::MemoryBuffer> object)
                            -> llvm::Expected<std::unique_ptr<llvm::MemoryBuffer>> {
                if (measure_orc_phases) {
                    dbt_timing_stats().orc_objects.fetch_add(1, std::memory_order_relaxed);
                    dbt_timing_stats().orc_object_bytes.fetch_add(
                            static_cast<std::uint64_t>(object->getBufferSize()),
                            std::memory_order_relaxed);
                    const auto identifier = object->getBufferIdentifier().str();
                    constexpr char suffix[] = "-jitted-objectbuffer";
                    const std::string suffix_text(suffix, sizeof(suffix) - 1U);
                    if (identifier.size() >= suffix_text.size()
                            && identifier.compare(identifier.size() - suffix_text.size(),
                                    suffix_text.size(), suffix_text) == 0) {
                        const auto module_name = identifier.substr(
                                0, identifier.size() - suffix_text.size());
                        const auto now = OrcClock::now();
                        std::lock_guard<std::mutex> lock(orc_phase_mutex);
                        const auto started = orc_codegen_started.find(module_name);
                        if (started != orc_codegen_started.end()) {
                            dbt_timing_add(dbt_timing_stats().orc_codegen_ns,
                                    now - started->second);
                            orc_codegen_started.erase(started);
                        }
                        orc_object_ready[module_name] = now;
                    }
                }

                if (!output_directory.empty()) {
                    const auto path = output_directory + "/jit-"
                            + std::to_string(object_id->fetch_add(1, std::memory_order_relaxed)) + ".o";
                    std::ofstream output(path, std::ios::binary);
                    if (output) {
                        output.write(object->getBufferStart(),
                                static_cast<std::streamsize>(object->getBufferSize()));
                    }
                }
                return std::move(object);
            });
        }

        if (measure_orc_phases) {
            if (auto* linking = llvm::dyn_cast<llvm::orc::RTDyldObjectLinkingLayer>(
                        &jit->getObjLinkingLayer())) {
                auto region_symbol = [](llvm::orc::MaterializationResponsibility& responsibility) {
                    for (const auto& item : responsibility.getSymbols()) {
                        const auto name = (*item.first).str();
                        // Normalize target-specific C symbol prefixes (for example,
                        // a leading underscore on some object formats).
                        const auto marker = name.find("rv64_region_");
                        if (marker != std::string::npos) return name.substr(marker);
                    }
                    return std::string{};
                };
                linking->setNotifyLoaded(
                        [this, region_symbol](llvm::orc::MaterializationResponsibility& responsibility,
                                const llvm::object::ObjectFile&,
                                const llvm::RuntimeDyld::LoadedObjectInfo&) {
                    const auto name = region_symbol(responsibility);
                    if (name.empty()) return;
                    const auto now = OrcClock::now();
                    std::lock_guard<std::mutex> lock(orc_phase_mutex);
                    const auto started = orc_object_ready.find(name);
                    if (started != orc_object_ready.end()) {
                        dbt_timing_add(dbt_timing_stats().orc_link_ns,
                                now - started->second);
                        orc_object_ready.erase(started);
                    }
                    orc_object_loaded[name] = now;
                });
                linking->setNotifyEmitted(
                        [this, region_symbol](llvm::orc::MaterializationResponsibility& responsibility,
                                std::unique_ptr<llvm::MemoryBuffer>) {
                    const auto name = region_symbol(responsibility);
                    if (name.empty()) return;
                    const auto now = OrcClock::now();
                    std::lock_guard<std::mutex> lock(orc_phase_mutex);
                    const auto loaded = orc_object_loaded.find(name);
                    if (loaded != orc_object_loaded.end()) {
                        dbt_timing_add(dbt_timing_stats().orc_finalize_ns,
                                now - loaded->second);
                        orc_object_loaded.erase(loaded);
                    }
                });
            }
        }
        if (tiered_jit_enabled) {
            compile_worker = std::thread([this] { compile_worker_loop(); });
            std::fprintf(stderr,
                    "[rv64-dbt-tiered] worker-start ir-opt=O2 queue-capacity=%zu "
                    "hot-threshold=%llu\n",
                    compile_queue_capacity,
                    static_cast<unsigned long long>(hot_region_threshold));
        }
    }

    void refresh_translated_code_ranges(CpuState& state) {
        if (translated_code_ranges_dirty) {
            std::vector<std::pair<std::uint64_t, std::uint64_t>> ranges;
            ranges.reserve(cache.size());
            for (const auto& item : cache) {
                const auto begin = item.first;
                const auto& block = item.second;
                const auto fault_span = block.fault_pc >= begin
                        ? block.fault_pc - begin : 0U;
                const auto fault_length = fault_span > std::numeric_limits<std::uint64_t>::max() - 4U
                        ? std::numeric_limits<std::uint64_t>::max() : fault_span + 4U;
                const auto length = (block.fault || block.interpreter_required)
                        ? (block.fault_pc >= begin ? fault_length : 0U)
                        : block.byte_size;
                if (!length) continue;
                const auto end = length > std::numeric_limits<std::uint64_t>::max() - begin
                        ? std::numeric_limits<std::uint64_t>::max() : begin + length;
                if (begin < end) ranges.emplace_back(begin, end);
            }
            std::sort(ranges.begin(), ranges.end());
            translated_code_ranges.clear();
            translated_code_ranges.reserve(ranges.size() * 2U);
            for (const auto& range : ranges) {
                if (translated_code_ranges.empty()
                        || range.first > translated_code_ranges.back()) {
                    translated_code_ranges.push_back(range.first);
                    translated_code_ranges.push_back(range.second);
                } else {
                    translated_code_ranges.back() = std::max(
                            translated_code_ranges.back(), range.second);
                }
            }
            translated_code_ranges_dirty = false;
        }

        state.translated_code_ranges = translated_code_ranges.empty()
                ? nullptr : translated_code_ranges.data();
        state.translated_code_range_count = translated_code_ranges.size() / 2U;
        state.translated_code_range_begin = translated_code_ranges.empty()
                ? std::numeric_limits<std::uint64_t>::max() : translated_code_ranges.front();
        state.translated_code_range_end = translated_code_ranges.empty()
                ? 0U : translated_code_ranges.back();
    }

    void clear_successor_hints() {
        for (auto& region : regions) {
            region->successor_valid = false;
            region->successor_pc = 0;
            region->successor_region = nullptr;
        }
    }

    CompiledRegion* find_region(std::uint64_t pc, bool scheduler_block) {
        const bool measure_lookup = dbt_timing_enabled();
        const auto sample_rate = measure_lookup ? dbt_timing_sample_rate() : 1U;
        static thread_local std::uint64_t lookup_sample_sequence = 0;
        const bool sample_lookup = measure_lookup
                && ((lookup_sample_sequence++ % sample_rate) == 0);
        const auto lookup_started = sample_lookup
                ? std::chrono::steady_clock::now()
                : std::chrono::steady_clock::time_point{};
        std::uint64_t scanned = 0;
        const auto record_lookup = [&] {
            if (!measure_lookup) return;
            auto& stats = dbt_timing_stats();
            if (sample_lookup) {
                const auto elapsed = std::chrono::steady_clock::now() - lookup_started;
                dbt_timing_add(stats.region_lookup_ns, elapsed);
                stats.region_lookup_samples.fetch_add(1, std::memory_order_relaxed);
                dbt_timing_update_maximum(stats.region_lookup_max_ns,
                        static_cast<std::uint64_t>(
                                std::chrono::duration_cast<std::chrono::nanoseconds>(elapsed).count()));
            }
            stats.region_candidates_scanned.fetch_add(scanned, std::memory_order_relaxed);
        };
        const auto record_hit = [&](CompiledRegion* candidate) {
            record_lookup();
            candidate->last_used = ++region_use_clock;
            if (measure_lookup) {
                dbt_timing_stats().region_hits.fetch_add(1, std::memory_order_relaxed);
            }
            if (trace_regions) {
                std::fprintf(stderr,
                        "[rv64-dbt] region-hit id=%llu pc=0x%016llx blocks=%zu cached=%zu\n",
                        static_cast<unsigned long long>(candidate->id),
                        static_cast<unsigned long long>(pc),
                        candidate->block_starts.size(), regions.size());
            }
            return candidate;
        };

        // A hot firmware loop usually remains within one compiled region for many calls.
        // Avoid both the region-index lookup and candidate scan on that common path.
        if (last_region_hint && last_region_hint->scheduler_block == scheduler_block) {
            const bool contains = sorted_region_hint
                    ? std::binary_search(last_region_hint->block_start_list.begin(),
                            last_region_hint->block_start_list.end(), pc)
                    : linear_region_hint
                            ? std::find(last_region_hint->block_start_list.begin(),
                                    last_region_hint->block_start_list.end(), pc)
                                    != last_region_hint->block_start_list.end()
                            : last_region_hint->block_starts.contains(pc);
            if (contains) {
                if (validate_region_hint) {
                    const auto indexed = regions_by_block.find(pc);
                    const bool hint_is_indexed_candidate =
                            indexed != regions_by_block.end()
                            && std::find(indexed->second.ordered.begin(),
                                    indexed->second.ordered.end(), last_region_hint)
                                    != indexed->second.ordered.end();
                    if (!hint_is_indexed_candidate) {
                        std::fprintf(stderr,
                                "[rv64-dbt-invariant] last-region hint absent from candidate index "
                                "pc=0x%016llx scheduler=%u hint-id=%llu\\n",
                                static_cast<unsigned long long>(pc),
                                scheduler_block ? 1U : 0U,
                                static_cast<unsigned long long>(last_region_hint->id));
                        std::abort();
                    }
                }
                return record_hit(last_region_hint);
            }
        }

        // Stable inter-region edges may reuse the previous region's resolved target.
        // The cache is invalidated before every region publication or destruction.
        if (successor_hint_enabled && last_region_hint
                && last_region_hint->scheduler_block == scheduler_block
                && last_region_hint->successor_valid
                && last_region_hint->successor_pc == pc
                && last_region_hint->successor_region
                && last_region_hint->successor_region->scheduler_block == scheduler_block) {
            auto* const candidate = last_region_hint->successor_region;
            if (trace_successor_hints) {
                std::fprintf(stderr,
                        "[rv64-dbt] successor-hint-hit source=%llu target=%llu pc=0x%016llx\n",
                        static_cast<unsigned long long>(last_region_hint->id),
                        static_cast<unsigned long long>(candidate->id),
                        static_cast<unsigned long long>(pc));
            }
            last_region_hint = candidate;
            return record_hit(candidate);
        }

        // Indirect JALR targets frequently move between independently compiled
        // regions. Resolve them through the block-PC index without scanning every
        // overlapping candidate; the cached pointer preserves first-insertion order.
        auto* const source_region = successor_hint_enabled && last_region_hint
                && last_region_hint->scheduler_block == scheduler_block
                ? last_region_hint : nullptr;
        const auto indexed = regions_by_block.find(pc);
        if (indexed != regions_by_block.end()) {
            auto* candidate = scheduler_block
                    ? indexed->second.scheduler : indexed->second.regular;
            if (candidate) {
                ++scanned;
                if (source_region && source_region != candidate) {
                    source_region->successor_pc = pc;
                    source_region->successor_region = candidate;
                    source_region->successor_valid = true;
                }
                last_region_hint = candidate;
                return record_hit(candidate);
            }
        }
        record_lookup();
        return nullptr;
    }

    std::vector<std::unique_ptr<CompiledRegion>>::iterator discard_region(
            std::vector<std::unique_ptr<CompiledRegion>>::iterator item,
            const char* reason) {
        auto* const discarded = item->get();
        if (successor_hint_enabled) clear_successor_hints();
        if (last_region_hint == discarded) {
            last_region_hint = nullptr;
        }
        for (const auto block_pc : discarded->block_starts) {
            const auto indexed = regions_by_block.find(block_pc);
            if (indexed == regions_by_block.end()) continue;
            auto& candidates = indexed->second;
            auto& ordered = candidates.ordered;
            ordered.erase(std::remove(ordered.begin(), ordered.end(), discarded), ordered.end());

            if (candidates.regular == discarded) {
                candidates.regular = nullptr;
                for (auto* candidate : ordered) {
                    if (!candidate->scheduler_block) {
                        candidates.regular = candidate;
                        break;
                    }
                }
            }
            if (candidates.scheduler == discarded) {
                candidates.scheduler = nullptr;
                for (auto* candidate : ordered) {
                    if (candidate->scheduler_block) {
                        candidates.scheduler = candidate;
                        break;
                    }
                }
            }
            if (validate_region_hint && !ordered.empty()) {
                for (const bool scheduler : {false, true}) {
                    auto* expected = static_cast<CompiledRegion*>(nullptr);
                    for (auto* candidate : ordered) {
                        if (candidate->scheduler_block == scheduler) {
                            expected = candidate;
                            break;
                        }
                    }
                    auto* selected = scheduler ? candidates.scheduler : candidates.regular;
                    if (selected != expected) {
                        std::fprintf(stderr,
                                "[rv64-dbt-invariant] candidate reselection mismatch "
                                "pc=0x%016llx scheduler=%u\\n",
                                static_cast<unsigned long long>(block_pc),
                                scheduler ? 1U : 0U);
                        std::abort();
                    }
                }
            }
            if (ordered.empty()) regions_by_block.erase(indexed);
        }
        if (dbt_timing_enabled() && std::string(reason) == "lru-eviction") {
            dbt_timing_stats().region_evictions.fetch_add(1, std::memory_order_relaxed);
        }
        if (trace_regions) {
            std::fprintf(stderr,
                    "[rv64-dbt] region-discard id=%llu reason=%s blocks=%zu cached-before=%zu\n",
                    static_cast<unsigned long long>((*item)->id), reason,
                    (*item)->block_starts.size(), regions.size());
        }
        remove_tracker((*item)->tracker);
        return regions.erase(item);
    }

    Block decode_at(const CpuState& state, std::uint64_t start_pc) const {
        Block block;
        auto pc = start_pc;
        while (block.instructions.size() < Rv64Dbt::max_block_instructions) {
            if (pc & 1U) { block.fault=true; block.fault_pc=pc; block.fault_value=pc; block.exception_cause=0; break; }
            std::uint16_t half=0;
            try { half=fetch16(state,pc); } catch(const std::exception&) {
                block.interpreter_required = true;
                block.unsupported_fetch = true;
                block.fetch_failure = classify_fetch_failure(state, pc, 2);
                block.fault_pc = pc;
                std::fprintf(stderr,
                        "[rv64-dbt] interpreter-fallback reason=unsupported-fetch "
                        "detail=%s pc=0x%016llx width=2 stage=fetch16\n",
                        fetch_failure_name(block.fetch_failure),
                        static_cast<unsigned long long>(pc));
                break;
            }
            std::uint32_t ins=0, raw=half; std::uint8_t len=2;
            if((half&3U)!=3U) {
                if(!decompress_rv64c(half,ins)) {
                    block.fault=true; block.fault_pc=pc; block.fault_value=half;
                    block.fault_instruction=half; block.exception_cause=2; break;
                }
            } else {
                len=4;
                try { ins=fetch32(state,pc); raw=ins; } catch(const std::exception&) {
                    block.interpreter_required = true;
                    block.unsupported_fetch = true;
                    block.fetch_failure = classify_fetch_failure(state, pc, 4);
                    block.fault_pc = pc;
                    block.fault_instruction = half;
                    std::fprintf(stderr,
                            "[rv64-dbt] interpreter-fallback reason=unsupported-fetch "
                            "detail=%s pc=0x%016llx width=4 stage=fetch32\n",
                            fetch_failure_name(block.fetch_failure),
                            static_cast<unsigned long long>(pc));
                    break;
                }
            }
            // SYSTEM instructions require Sedna's complete CSR, privilege, trap,
            // and MMU state. Do not misreport a legal-but-unsupported CSR/MRET/SRET/
            // WFI/SFENCE.VMA as an illegal-instruction exception in the DBT.
            // Stop before the instruction so the platform interpreter can decide
            // whether it is legal in the current architectural state.
            if ((ins & 0x7fU) == 0x73U && ins != 0x00100073U) {
                block.interpreter_required = true;
                block.fault_pc = pc;
                block.fault_value = 0;
                block.fault_instruction = ins;
                break;
            }
            if(!valid_encoding(ins)) {
                block.fault=true; block.fault_pc=pc; block.fault_value=raw;
                block.fault_instruction=raw; block.exception_cause=2; break;
            }
            const auto op=ins&0x7fU;
            block.instructions.push_back({ins,raw,len});
            pc+=len;
            if(op==0x2fU||op==0x63U||op==0x6fU||op==0x67U||op==0x73U
                    ||(op==0x0fU&&((((ins>>12)&7U)==0U)||(((ins>>12)&7U)==1U)))) break;
        }
        block.byte_size=pc-start_pc;
        return block;
    }

    bool rebuild_region(const CpuState& guest_state, std::uint64_t entry_pc, bool scheduler_block,
            RamExecutionLockTiming& ram_lock_timing) {
        const auto code_epoch_before = ram_sync->code_epoch.load(std::memory_order_acquire);
        // Build a bounded reachable region. Large guest programs are split into
        // native regions instead of recompiling the entire cache.
        std::unordered_set<std::uint64_t> selected_blocks;
        std::deque<std::uint64_t> pending{entry_pc};
        std::size_t jalr_blocks_seen = 0;
        while (!pending.empty() && selected_blocks.size()
                < (scheduler_block ? std::size_t{1} : max_region_blocks)) {
            const auto guest_pc = pending.front();
            pending.pop_front();
            if (!selected_blocks.insert(guest_pc).second) {
                continue;
            }
            auto found = cache.find(guest_pc);
            if (found == cache.end()) {
                // Decode reachable successors during region construction so ordinary
                // control flow does not require a separate LLVM compilation per block.
                // Scheduler mode still selects only its current block (limit = 1).
                found = cache.emplace(guest_pc, decode_at(guest_state, guest_pc)).first;
                cache_starts.insert(guest_pc);
                translated_code_ranges_dirty = true;
            }
            const auto& decoded = found->second;
            if (decoded.fault || decoded.instructions.empty()) {
                continue;
            }
            const auto& last_decoded = decoded.instructions.back();
            const auto last = last_decoded.bits;
            const auto opcode = last & 0x7fU;
            // Branch immediates are relative to the PC of the control-flow
            // instruction, which is the final instruction in this block.
            const auto control_pc = guest_pc + decoded.byte_size - last_decoded.length;
            if (opcode == 0x63U) {
                pending.push_back(control_pc + imm_b(last));
                pending.push_back(guest_pc + decoded.byte_size);
            } else if (opcode == 0x6fU) {
                pending.push_back(control_pc + imm_j(last));
                // JAL with a link register is a call. Its return address is the
                // fallthrough block, which a callee's JALR must be able to reach
                // through the generated region dispatcher without another JIT build.
                if (((last >> 7U) & 31U) != 0U) {
                    pending.push_back(guest_pc + decoded.byte_size);
                }
            } else if (opcode == 0x67U) {
                // JALR targets are runtime values and cannot be predicted from
                // the decoded-block cache. Do not enqueue every cached block:
                // unordered_map iteration selects an arbitrary subset when the
                // region block limit is reached, compiling unrelated code and
                // making region composition dependent on hash iteration order.
                // An rd!=x0 JALR is an indirect call, however, so its return
                // continuation is still statically known and must be included.
                if (((last >> 7U) & 31U) != 0U) {
                    pending.push_back(guest_pc + decoded.byte_size);
                }
                // The generated JALR switch dispatches to blocks selected through
                // static control flow. Other targets are resolved at runtime.
                ++jalr_blocks_seen;
            } else {
                pending.push_back(guest_pc + decoded.byte_size);
            }
        }
        if (trace_regions) {
            std::vector<std::uint64_t> ordered(selected_blocks.begin(), selected_blocks.end());
            std::sort(ordered.begin(), ordered.end());
            std::fprintf(stderr,
                    "[rv64-dbt] region-build id=%llu entry=0x%016llx cache=%zu blocks=%zu "
                    "jalr-blocks-seen=%zu selected-blocks=%zu\n",
                    static_cast<unsigned long long>(
                            region_id.load(std::memory_order_relaxed)),
                    static_cast<unsigned long long>(entry_pc), cache.size(), ordered.size(),
                    jalr_blocks_seen, ordered.size());
            for (const auto guest_pc : ordered) {
                std::fprintf(stderr, "[rv64-dbt]   block=0x%016llx\n",
                        static_cast<unsigned long long>(guest_pc));
            }
        }
        // Freeze the selected decoded blocks before releasing the shared-RAM
        // execution lock. LLVM construction below must consume only this immutable
        // per-build snapshot, never the mutable decode cache. This is the ownership
        // boundary required before compilation can safely move to a worker thread.
        CompileSnapshot snapshot;
        snapshot.entry_pc = entry_pc;
        snapshot.code_epoch = code_epoch_before;
        snapshot.generation = cache_generation.load(std::memory_order_acquire);
        snapshot.scheduler_block = scheduler_block;
        snapshot.block_starts = selected_blocks;
        snapshot.blocks.reserve(snapshot.block_starts.size());
        for (const auto guest_pc : snapshot.block_starts) {
            const auto found = cache.find(guest_pc);
            if (found == cache.end()) {
                throw std::logic_error("selected DBT block disappeared before snapshot");
            }
            snapshot.blocks.emplace(guest_pc, found->second);
        }

        struct RelockOnExit {
            RamExecutionLockTiming& timing;
            ~RelockOnExit() { timing.resume(); }
        } relock_on_exit{ram_lock_timing};
        ram_lock_timing.pause();
        auto compiled = compile_snapshot(snapshot, optimization_level, 1);
        ram_lock_timing.resume();

        const auto current_epoch = ram_sync->code_epoch.load(std::memory_order_acquire);
        const auto current_generation = cache_generation.load(std::memory_order_acquire);
        if (!compiled || current_epoch != snapshot.code_epoch
                || current_generation != snapshot.generation) {
            if (compiled) remove_tracker(compiled->tracker);
            if (current_epoch != snapshot.code_epoch) {
                cache.clear();
                cache_starts.clear();
                block_entry_counts.clear();
                translated_code_ranges_dirty = true;
                clear_region("jit-code-epoch-changed");
                observed_code_epoch = current_epoch;
                cache_generation.fetch_add(1, std::memory_order_acq_rel);
            }
            if (trace_regions) {
                std::fprintf(stderr,
                        "[rv64-dbt] jit-retry reason=stale-snapshot entry=0x%016llx "
                        "epoch=%llu/%llu generation=%llu/%llu\n",
                        static_cast<unsigned long long>(entry_pc),
                        static_cast<unsigned long long>(current_epoch),
                        static_cast<unsigned long long>(snapshot.code_epoch),
                        static_cast<unsigned long long>(current_generation),
                        static_cast<unsigned long long>(snapshot.generation));
            }
            return false;
        }
        return publish_compiled_region(std::move(compiled));
    }

    std::unique_ptr<CompiledRegion> compile_snapshot(
            const CompileSnapshot& snapshot,
            llvm::OptimizationLevel compile_optimization_level,
            std::uint8_t tier) {
        const auto ir_build_started = std::chrono::steady_clock::now();
        auto context_owner = std::make_unique<llvm::LLVMContext>();
        auto& context = *context_owner;
        auto module = std::make_unique<llvm::Module>("rv64_region", context);
        module->setDataLayout(jit->getDataLayout());
        module->setTargetTriple(llvm::Triple(triple));

        auto* i8 = llvm::Type::getInt8Ty(context);
        auto* i32 = llvm::Type::getInt32Ty(context);
        auto* i64 = llvm::Type::getInt64Ty(context);
        auto* pointer = llvm::PointerType::getUnqual(context);
        auto* function_type = llvm::FunctionType::get(i64, {pointer, i64}, false);
        const auto built_region_id = region_id.fetch_add(1, std::memory_order_relaxed);
        const auto function_name = "rv64_region_" + std::to_string(built_region_id);
        module->setModuleIdentifier(function_name);
        auto* function = llvm::Function::Create(
                function_type, llvm::Function::ExternalLinkage, function_name, module.get());
        auto argument = function->arg_begin();
        llvm::Value* state = &*argument++;
        llvm::Value* budget = &*argument;

        auto* entry = llvm::BasicBlock::Create(context, "entry", function);
        auto* exit = llvm::BasicBlock::Create(context, "commit.exit", function);
        llvm::IRBuilder<> builder(entry);

        std::array<llvm::AllocaInst*, 32> registers{};
        registers[0] = nullptr;
        for (unsigned index = 1; index < 32; ++index) {
            registers[index] = builder.CreateAlloca(i64, nullptr, "x" + std::to_string(index));
            auto* initial = load_integer(builder, state, i8, i64,
                    offsetof(CpuState, x) + index * sizeof(std::uint64_t));
            builder.CreateStore(initial, registers[index]);
        }
        auto* pc_slot = builder.CreateAlloca(i64, nullptr, "guest.pc");
        auto* retired_slot = builder.CreateAlloca(i64, nullptr, "guest.retired");
        auto* initial_retired = load_integer(builder, state, i8, i64, offsetof(CpuState, retired));
        auto* executed_slot = builder.CreateAlloca(i64, nullptr, "region.executed");
        auto* exit_reason_slot = builder.CreateAlloca(i32, nullptr, "region.exit.reason");
        auto* initial_pc = load_integer(builder, state, i8, i64, offsetof(CpuState, pc));
        builder.CreateStore(initial_pc, pc_slot);
        builder.CreateStore(initial_retired, retired_slot);
        builder.CreateStore(llvm::ConstantInt::get(i64, 0), executed_slot);
        builder.CreateStore(llvm::ConstantInt::get(i32,
                static_cast<std::uint32_t>(ExitReason::UntranslatedTarget)), exit_reason_slot);

        std::unordered_map<std::uint64_t, llvm::BasicBlock*> guest_blocks;
        for (const auto guest_pc : snapshot.block_starts) {
            guest_blocks.emplace(guest_pc, llvm::BasicBlock::Create(
                    context, "guest." + std::to_string(guest_pc), function));
        }

        auto* initial_switch = builder.CreateSwitch(initial_pc, exit,
                static_cast<unsigned>(guest_blocks.size()));
        for (const auto& item : guest_blocks) {
            initial_switch->addCase(llvm::ConstantInt::get(i64, item.first), item.second);
        }

        auto constant = [i64](llvm::IRBuilder<>& b, std::uint64_t value) -> llvm::ConstantInt* {
            return llvm::ConstantInt::get(i64, value);
        };

        // Ranges are a sorted, merged flat array: begin0,end0,begin1,end1,...
        // Find the first interval whose end is greater than write_begin and test
        // whether its begin is before write_end. This remains correct as the cache
        // grows because the table pointer/count are refreshed before each region call.
        auto* range_check_type = llvm::FunctionType::get(
                llvm::Type::getInt1Ty(context), {pointer, i64, i64, i64}, false);
        auto* range_check = llvm::Function::Create(range_check_type,
                llvm::GlobalValue::InternalLinkage, "rv64_code_range_overlaps", module.get());
        range_check->addFnAttr(llvm::Attribute::NoInline);
        auto range_argument = range_check->arg_begin();
        llvm::Value* range_data = &*range_argument++;
        llvm::Value* range_count = &*range_argument++;
        llvm::Value* write_begin = &*range_argument++;
        llvm::Value* write_end = &*range_argument++;
        range_data->setName("ranges");
        range_count->setName("range.count");
        write_begin->setName("write.begin");
        write_end->setName("write.end");
        {
            auto* range_entry = llvm::BasicBlock::Create(context, "range.entry", range_check);
            auto* range_search = llvm::BasicBlock::Create(context, "range.search", range_check);
            auto* range_probe = llvm::BasicBlock::Create(context, "range.probe", range_check);
            auto* range_advance = llvm::BasicBlock::Create(context, "range.advance", range_check);
            auto* range_narrow = llvm::BasicBlock::Create(context, "range.narrow", range_check);
            auto* range_candidate = llvm::BasicBlock::Create(context, "range.candidate", range_check);
            auto* range_inspect = llvm::BasicBlock::Create(context, "range.inspect", range_check);
            auto* range_missing = llvm::BasicBlock::Create(context, "range.missing", range_check);
            llvm::IRBuilder<> range_builder(context);
            range_builder.SetInsertPoint(range_entry);
            range_builder.CreateBr(range_search);

            range_builder.SetInsertPoint(range_search);
            auto* low = range_builder.CreatePHI(i64, 3, "low");
            auto* high = range_builder.CreatePHI(i64, 3, "high");
            low->addIncoming(llvm::ConstantInt::get(i64, 0), range_entry);
            high->addIncoming(range_count, range_entry);
            auto* has_candidate = range_builder.CreateICmpULT(low, high);
            range_builder.CreateCondBr(has_candidate, range_probe, range_candidate);

            range_builder.SetInsertPoint(range_probe);
            auto* distance = range_builder.CreateSub(high, low);
            auto* midpoint = range_builder.CreateAdd(low,
                    range_builder.CreateLShr(distance, llvm::ConstantInt::get(i64, 1)));
            auto* end_index = range_builder.CreateAdd(
                    range_builder.CreateMul(midpoint, llvm::ConstantInt::get(i64, 2)),
                    llvm::ConstantInt::get(i64, 1));
            auto* end_address = range_builder.CreateInBoundsGEP(i64, range_data, end_index);
            auto* candidate_end = range_builder.CreateLoad(i64, end_address);
            auto* range_before_write = range_builder.CreateICmpULE(candidate_end, write_begin);
            range_builder.CreateCondBr(range_before_write, range_advance, range_narrow);

            range_builder.SetInsertPoint(range_advance);
            auto* next_low = range_builder.CreateAdd(midpoint, llvm::ConstantInt::get(i64, 1));
            range_builder.CreateBr(range_search);
            low->addIncoming(next_low, range_advance);
            high->addIncoming(high, range_advance);

            range_builder.SetInsertPoint(range_narrow);
            range_builder.CreateBr(range_search);
            low->addIncoming(low, range_narrow);
            high->addIncoming(midpoint, range_narrow);

            range_builder.SetInsertPoint(range_candidate);
            auto* found_candidate = range_builder.CreateICmpULT(low, range_count);
            range_builder.CreateCondBr(found_candidate, range_inspect, range_missing);

            range_builder.SetInsertPoint(range_inspect);
            auto* begin_index = range_builder.CreateMul(low, llvm::ConstantInt::get(i64, 2));
            auto* begin_address = range_builder.CreateInBoundsGEP(i64, range_data, begin_index);
            auto* candidate_begin = range_builder.CreateLoad(i64, begin_address);
            range_builder.CreateRet(range_builder.CreateICmpULT(candidate_begin, write_end));

            range_builder.SetInsertPoint(range_missing);
            range_builder.CreateRet(llvm::ConstantInt::getFalse(context));
        }

        auto load_register = [&](llvm::IRBuilder<>& b, unsigned index) -> llvm::Value* {
            if (index == 0) return static_cast<llvm::Value*>(llvm::ConstantInt::get(i64, 0));
            return static_cast<llvm::Value*>(b.CreateLoad(i64, registers[index]));
        };
        auto store_register = [&](llvm::IRBuilder<>& b, unsigned index, llvm::Value* value) {
            if (index != 0) {
                b.CreateStore(value, registers[index]);
            }
        };
        auto increment_executed = [&](llvm::IRBuilder<>& b) {
            auto* current = b.CreateLoad(i64, executed_slot);
            b.CreateStore(b.CreateAdd(current, llvm::ConstantInt::get(i64, 1)), executed_slot);
        };
        auto emit_memory_fallback = [&](llvm::IRBuilder<>& b, llvm::Value* address,
                std::uint64_t guest_pc, std::uint32_t instruction) {
            // This backend only has a contiguous guest-RAM view. A non-RAM address
            // may be mapped MMIO or genuinely unmapped, and misaligned accesses may
            // be supported by the platform. Defer both decisions to Sedna instead
            // of manufacturing a guest access-fault exception here.
            store_integer(b, state, i8, i64, offsetof(CpuState, fault_pc), constant(b, guest_pc));
            store_integer(b, state, i8, i64, offsetof(CpuState, fault_value), address);
            store_integer(b, state, i8, i32, offsetof(CpuState, exception_cause),
                    llvm::ConstantInt::get(i32, 0U));
            store_integer(b, state, i8, i32, offsetof(CpuState, fault_instruction),
                    llvm::ConstantInt::get(i32, instruction));
            b.CreateStore(llvm::ConstantInt::get(i32,
                    static_cast<std::uint32_t>(ExitReason::InterpreterRequired)), exit_reason_slot);
            b.CreateBr(exit);
        };

        for (const auto guest_start : snapshot.block_starts) {
            const auto& block = snapshot.blocks.at(guest_start);
            builder.SetInsertPoint(guest_blocks.at(guest_start));
            std::uint64_t guest_pc = guest_start;
            bool terminated = false;

            for (const auto& decoded_instruction : block.instructions) {
                const auto instruction = decoded_instruction.bits;
                const auto raw_instruction = decoded_instruction.raw;
                const auto instruction_length = static_cast<std::uint64_t>(decoded_instruction.length);
                // A guard before every guest instruction makes budget stops and
                // host stop requests precise at the architectural instruction boundary.
                builder.CreateStore(constant(builder, guest_pc), pc_slot);
                auto* executed = builder.CreateLoad(i64, executed_slot);
                auto* within_budget = builder.CreateICmpULT(executed, budget);
                auto* stop_address = builder.CreateBitCast(
                        field_ptr(builder, state, i8, offsetof(CpuState, stop_requested)),
                        llvm::PointerType::getUnqual(context));
                auto* stop_load = builder.CreateLoad(i8, stop_address);
                stop_load->setAtomic(llvm::AtomicOrdering::Acquire);
                stop_load->setAlignment(llvm::Align(1));
                auto* no_stop = builder.CreateICmpEQ(
                        stop_load, llvm::ConstantInt::get(i8, 0));
                auto* may_execute = builder.CreateAnd(within_budget, no_stop);
                auto* execute = llvm::BasicBlock::Create(context,
                        "execute." + std::to_string(guest_pc), function);
                builder.CreateCondBr(may_execute, execute, exit);
                builder.SetInsertPoint(execute);

                const unsigned opcode = instruction & 0x7fU;
                const unsigned rd = (instruction >> 7) & 31U;
                const unsigned funct3 = (instruction >> 12) & 7U;
                const unsigned rs1 = (instruction >> 15) & 31U;
                const unsigned rs2 = (instruction >> 20) & 31U;
                const unsigned funct7 = instruction >> 25;
                auto* lhs = load_register(builder, rs1);
                auto* rhs = load_register(builder, rs2);
                auto ci = [&](std::uint64_t value) -> llvm::ConstantInt* {
                    return constant(builder, value);
                };

                if (opcode == 0x73U) {
                    store_integer(builder,state,i8,i64,offsetof(CpuState,fault_pc),constant(builder,guest_pc));
                    store_integer(builder,state,i8,i64,offsetof(CpuState,fault_value),ci(0));
                    store_integer(builder,state,i8,i32,offsetof(CpuState,exception_cause),llvm::ConstantInt::get(i32,3U));
                    store_integer(builder,state,i8,i32,offsetof(CpuState,fault_instruction),llvm::ConstantInt::get(i32,raw_instruction));
                    builder.CreateStore(llvm::ConstantInt::get(i32,static_cast<std::uint32_t>(ExitReason::GuestException)),exit_reason_slot);
                    builder.CreateBr(exit);
                    terminated=true;
                } else if (opcode == 0x2fU) {
                    // Atomic instructions execute at a precise host safe point.
                    builder.CreateStore(llvm::ConstantInt::get(i32,
                            static_cast<std::uint32_t>(ExitReason::Atomic)), exit_reason_slot);
                    builder.CreateBr(exit);
                    terminated = true;
                } else if (opcode == 0x03U || opcode == 0x23U) {
                    const bool is_load = opcode == 0x03U;
                    unsigned width = 0;
                    bool sign_extend = false;
                    if (is_load) {
                        switch (funct3) {
                            case 0: width = 1; sign_extend = true; break;  // LB
                            case 1: width = 2; sign_extend = true; break;  // LH
                            case 2: width = 4; sign_extend = true; break;  // LW
                            case 3: width = 8; break;                      // LD
                            case 4: width = 1; break;                      // LBU
                            case 5: width = 2; break;                      // LHU
                            case 6: width = 4; break;                      // LWU
                            default: throw std::runtime_error("invalid LOAD funct3");
                        }
                    } else {
                        switch (funct3) {
                            case 0: width = 1; break; // SB
                            case 1: width = 2; break; // SH
                            case 2: width = 4; break; // SW
                            case 3: width = 8; break; // SD
                            default: throw std::runtime_error("invalid STORE funct3");
                        }
                    }
                    const auto immediate = is_load ? imm_i(instruction)
                            : sext((((instruction >> 25) & 0x7fU) << 5)
                                    | ((instruction >> 7) & 0x1fU), 12);
                    auto* address = builder.CreateAdd(lhs, ci(static_cast<std::uint64_t>(immediate)));
                    // Misaligned accesses are delegated to Sedna. The EEI may support them,
                    // so the native engine must not impose its byte-wise implementation as
                    // an architectural policy.
                    auto* alignment_bits = builder.CreateAnd(address, ci(width - 1U));
                    auto* aligned = builder.CreateICmpEQ(alignment_bits, ci(0));
                    auto* aligned_access = llvm::BasicBlock::Create(context,
                            "memory.aligned." + std::to_string(guest_pc), function);
                    auto* alignment_fault = llvm::BasicBlock::Create(context,
                            "memory.misaligned." + std::to_string(guest_pc), function);
                    builder.CreateCondBr(aligned, aligned_access, alignment_fault);
                    builder.SetInsertPoint(alignment_fault);
                    emit_memory_fallback(builder, address, guest_pc, raw_instruction);
                    builder.SetInsertPoint(aligned_access);
                    auto* ram_base = load_integer(builder, state, i8, i64, offsetof(CpuState, ram_base));
                    auto* ram_size = load_integer(builder, state, i8, i64, offsetof(CpuState, ram_size));
                    auto* ram_pointer = load_integer(builder, state, i8, pointer, offsetof(CpuState, ram));
                    auto* at_or_above_base = builder.CreateICmpUGE(address, ram_base);
                    auto* offset = builder.CreateSub(address, ram_base);
                    auto* enough_ram = builder.CreateICmpUGE(ram_size, ci(width));
                    auto* last_valid_offset = builder.CreateSub(ram_size, ci(width));
                    auto* within_ram = builder.CreateICmpULE(offset, last_valid_offset);
                    auto* pointer_valid = builder.CreateICmpNE(
                            ram_pointer, llvm::ConstantPointerNull::get(pointer));
                    auto* valid_ram_address = builder.CreateAnd(at_or_above_base,
                            builder.CreateAnd(enough_ram,
                                builder.CreateAnd(within_ram, pointer_valid)));
                    // Only byte-wide accesses wholly inside MineRISCraft's mapped
                    // 16550A UART window may use the host callback. The callback calls
                    // the same MemoryMap.load/store implementation as Sedna, preserving
                    // FIFO, LSR clear-on-read, interrupt, and transmit semantics.
                    llvm::Value* mmio_context = llvm::ConstantPointerNull::get(pointer);
                    llvm::Value* mmio_callback = llvm::ConstantPointerNull::get(pointer);
                    llvm::Value* valid_uart_mmio = llvm::ConstantInt::getFalse(context);
                    if (width == 1U) {
                        auto* uart_at_or_above_base = builder.CreateICmpUGE(
                                address, llvm::ConstantInt::get(i64, uart_mmio_base));
                        auto* uart_offset = builder.CreateSub(
                                address, llvm::ConstantInt::get(i64, uart_mmio_base));
                        auto* uart_access_fits = builder.CreateICmpULE(
                                uart_offset, llvm::ConstantInt::get(i64, uart_mmio_size - width));
                        mmio_context = load_integer(builder, state, i8, pointer,
                                offsetof(CpuState, mmio_context));
                        mmio_callback = load_integer(builder, state, i8, pointer,
                                is_load ? offsetof(CpuState, mmio_load)
                                        : offsetof(CpuState, mmio_store));
                        auto* callback_valid = builder.CreateICmpNE(
                                mmio_callback, llvm::ConstantPointerNull::get(pointer));
                        valid_uart_mmio = builder.CreateAnd(
                                callback_valid, builder.CreateAnd(
                                        uart_at_or_above_base, uart_access_fits));
                    }
                    auto* valid_address = builder.CreateOr(valid_ram_address, valid_uart_mmio);
                    auto* access = llvm::BasicBlock::Create(context,
                            "memory.access." + std::to_string(guest_pc), function);
                    auto* fault = llvm::BasicBlock::Create(context,
                            "memory.fault." + std::to_string(guest_pc), function);
                    builder.CreateCondBr(valid_address, access, fault);
                    builder.SetInsertPoint(fault);
                    emit_memory_fallback(builder, address, guest_pc, raw_instruction);
                    builder.SetInsertPoint(access);

                    const unsigned bits = width * 8U;
                    auto* memory_type = llvm::IntegerType::get(context, bits);
                    if (is_load) {
                        auto* mmio_read = llvm::BasicBlock::Create(context,
                                "memory.uart_mmio_read." + std::to_string(guest_pc), function);
                        auto* ram_read = llvm::BasicBlock::Create(context,
                                "memory.ram_read." + std::to_string(guest_pc), function);
                        auto* mmio_success = llvm::BasicBlock::Create(context,
                                "memory.uart_mmio_success." + std::to_string(guest_pc), function);
                        auto* mmio_fallback = llvm::BasicBlock::Create(context,
                                "memory.uart_mmio_fallback." + std::to_string(guest_pc), function);
                        auto* memory_continue = llvm::BasicBlock::Create(context,
                                "memory.load_continue." + std::to_string(guest_pc), function);
                        builder.CreateCondBr(valid_ram_address, ram_read, mmio_read);

                        builder.SetInsertPoint(mmio_read);
                        auto* mmio_result = builder.CreateAlloca(i64, nullptr, "uart.mmio.value");
                        auto* mmio_type = llvm::FunctionType::get(i32, {pointer, i64, i32, pointer}, false);
                        auto* typed_callback = builder.CreateBitCast(
                                mmio_callback, llvm::PointerType::getUnqual(mmio_type));
                        auto* callback_result = builder.CreateCall(mmio_type, typed_callback,
                                {mmio_context, address, llvm::ConstantInt::get(i32, 0), mmio_result});
                        builder.CreateCondBr(
                                builder.CreateICmpNE(callback_result, llvm::ConstantInt::get(i32, 0)),
                                mmio_success, mmio_fallback);

                        builder.SetInsertPoint(mmio_fallback);
                        emit_memory_fallback(builder, address, guest_pc, raw_instruction);

                        builder.SetInsertPoint(mmio_success);
                        auto* callback_value = builder.CreateLoad(i64, mmio_result);
                        auto* narrow_value = builder.CreateTrunc(callback_value, memory_type);
                        llvm::Value* extended_value = sign_extend
                                ? static_cast<llvm::Value*>(builder.CreateSExt(narrow_value, i64))
                                : static_cast<llvm::Value*>(builder.CreateZExt(narrow_value, i64));
                        store_register(builder, rd, extended_value);
                        builder.CreateBr(memory_continue);

                        builder.SetInsertPoint(ram_read);
                        auto* memory_address = builder.CreateInBoundsGEP(i8, ram_pointer, offset);
                        auto* loaded = builder.CreateLoad(memory_type, memory_address);
                        loaded->setAlignment(llvm::Align(1));
                        llvm::Value* value = loaded;
                        if (sign_extend && bits < 64U) {
                            value = builder.CreateSExt(loaded, i64);
                        } else if (bits < 64U) {
                            value = builder.CreateZExt(loaded, i64);
                        }
                        store_register(builder, rd, value);
                        builder.CreateBr(memory_continue);
                        builder.SetInsertPoint(memory_continue);
                    } else {
                        auto* mmio_write = llvm::BasicBlock::Create(context,
                                "memory.uart_mmio_write." + std::to_string(guest_pc), function);
                        auto* ram_write = llvm::BasicBlock::Create(context,
                                "memory.ram_write." + std::to_string(guest_pc), function);
                        auto* store_continue = llvm::BasicBlock::Create(context,
                                "memory.store_continue." + std::to_string(guest_pc), function);
                        builder.CreateCondBr(valid_ram_address, ram_write, mmio_write);

                        builder.SetInsertPoint(mmio_write);
                        auto* mmio_type = llvm::FunctionType::get(i32, {pointer, i64, i64, i32}, false);
                        auto* typed_callback = builder.CreateBitCast(
                                mmio_callback, llvm::PointerType::getUnqual(mmio_type));
                        auto* callback_result = builder.CreateCall(mmio_type, typed_callback,
                                {mmio_context, address, rhs, llvm::ConstantInt::get(i32, 0)});
                        auto* mmio_success = llvm::BasicBlock::Create(context,
                                "memory.uart_mmio_store_success." + std::to_string(guest_pc), function);
                        auto* mmio_fallback = llvm::BasicBlock::Create(context,
                                "memory.uart_mmio_store_fallback." + std::to_string(guest_pc), function);
                        builder.CreateCondBr(
                                builder.CreateICmpNE(callback_result, llvm::ConstantInt::get(i32, 0)),
                                mmio_success, mmio_fallback);
                        builder.SetInsertPoint(mmio_fallback);
                        emit_memory_fallback(builder, address, guest_pc, raw_instruction);
                        builder.SetInsertPoint(mmio_success);
                        store_integer(builder, state, i8, i8,
                                offsetof(CpuState, reservation_valid), llvm::ConstantInt::get(i8, 0));
                        builder.CreateBr(store_continue);

                        builder.SetInsertPoint(ram_write);
                        auto* memory_address = builder.CreateInBoundsGEP(i8, ram_pointer, offset);
                        llvm::Value* stored = rhs;
                        if (bits < 64U) stored = builder.CreateTrunc(rhs, memory_type);
                        auto* destination = builder.CreateStore(stored, memory_address);
                        destination->setAlignment(llvm::Align(1));
                        if (dbt_timing_enabled()) {
                            increment_state_counter(builder, state, i8,
                                    offsetof(CpuState, native_ram_stores));
                            increment_state_counter(builder, state, i8,
                                    offsetof(CpuState, reservation_epoch_updates));
                        }
                        // Every guest store invalidates LR/SC reservations through
                        // the shared epoch, but ordinary data stores stay inside JIT.
                        auto* epoch_pointer = load_integer(builder, state, i8, pointer,
                                offsetof(CpuState, reservation_epoch_source));
                        auto* epoch_address = builder.CreateBitCast(epoch_pointer,
                                llvm::PointerType::getUnqual(i64));
                        builder.CreateAtomicRMW(llvm::AtomicRMWInst::Add, epoch_address,
                                ci(1), llvm::MaybeAlign(alignof(std::uint64_t)),
                                llvm::AtomicOrdering::AcquireRelease);

                        // First reject stores outside the overall code envelope cheaply.
                        // Inside the envelope, use the current exact decoded-code intervals;
                        // this avoids leaving JIT for writes into gaps between code segments.
                        if (dbt_timing_enabled()) {
                            increment_state_counter(builder, state, i8,
                                    offsetof(CpuState, code_envelope_checks));
                        }
                        auto* store_end = builder.CreateAdd(address, ci(width));
                        auto* code_begin = load_integer(builder, state, i8, i64,
                                offsetof(CpuState, translated_code_range_begin));
                        auto* code_end = load_integer(builder, state, i8, i64,
                                offsetof(CpuState, translated_code_range_end));
                        auto* starts_before_code_end = builder.CreateICmpULT(address, code_end);
                        auto* ends_after_code_start = builder.CreateICmpUGT(store_end, code_begin);
                        auto* may_overlap_envelope = builder.CreateAnd(
                                starts_before_code_end, ends_after_code_start);
                        auto* range_check_block = llvm::BasicBlock::Create(context,
                                "memory.code_range_check." + std::to_string(guest_pc), function);
                        auto* code_write = llvm::BasicBlock::Create(context,
                                "memory.code_write." + std::to_string(guest_pc), function);
                        auto* ordinary_store = store_continue;
                        builder.CreateCondBr(may_overlap_envelope,
                                range_check_block, ordinary_store);

                        builder.SetInsertPoint(range_check_block);
                        if (dbt_timing_enabled()) {
                            increment_state_counter(builder, state, i8,
                                    offsetof(CpuState, code_range_checks));
                        }
                        auto* code_ranges = load_integer(builder, state, i8, pointer,
                                offsetof(CpuState, translated_code_ranges));
                        auto* code_range_count = load_integer(builder, state, i8, i64,
                                offsetof(CpuState, translated_code_range_count));
                        auto* may_modify_code = builder.CreateCall(range_check,
                                {code_ranges, code_range_count, address, store_end});
                        builder.CreateCondBr(may_modify_code, code_write, ordinary_store);

                        builder.SetInsertPoint(code_write);
                        if (dbt_timing_enabled()) {
                            increment_state_counter(builder, state, i8,
                                    offsetof(CpuState, code_write_exits));
                        }
                        store_integer(builder, state, i8, i64,
                                offsetof(CpuState, memory_write_address), address);
                        store_integer(builder, state, i8, i64,
                                offsetof(CpuState, memory_write_size), ci(width));
                        increment_executed(builder);
                        builder.CreateStore(ci(guest_pc + instruction_length), pc_slot);
                        builder.CreateStore(llvm::ConstantInt::get(i32,
                                static_cast<std::uint32_t>(ExitReason::CodeWrite)),
                                exit_reason_slot);
                        builder.CreateBr(exit);

                        builder.SetInsertPoint(ordinary_store);
                    }
                } else if (opcode == 0x13U) {
                    const auto immediate = static_cast<std::uint64_t>(imm_i(instruction));
                    llvm::Value* value = nullptr;
                    switch (funct3) {
                        case 0: value = builder.CreateAdd(lhs, ci(immediate)); break;
                        case 2: value = builder.CreateZExt(builder.CreateICmpSLT(lhs, ci(immediate)), i64); break;
                        case 3: value = builder.CreateZExt(builder.CreateICmpULT(lhs, ci(immediate)), i64); break;
                        case 4: value = builder.CreateXor(lhs, ci(immediate)); break;
                        case 6: value = builder.CreateOr(lhs, ci(immediate)); break;
                        case 7: value = builder.CreateAnd(lhs, ci(immediate)); break;
                        case 1: value = builder.CreateShl(lhs, ci((instruction >> 20) & 63U)); break;
                        case 5:
                            value = ((instruction >> 26) == 0x10U)
                                    ? builder.CreateAShr(lhs, ci((instruction >> 20) & 63U))
                                    : builder.CreateLShr(lhs, ci((instruction >> 20) & 63U));
                            break;
                    }
                    store_register(builder, rd, value);
                } else if (opcode == 0x1bU) {
                    auto* word = builder.CreateTrunc(lhs, llvm::Type::getInt32Ty(context));
                    llvm::Value* result = nullptr;
                    if (funct3 == 0) {
                        result = builder.CreateAdd(word, llvm::ConstantInt::get(i32, static_cast<std::uint32_t>(imm_i(instruction))));
                    } else if (funct3 == 1) {
                        result = builder.CreateShl(word, llvm::ConstantInt::get(i32, (instruction >> 20) & 31U));
                    } else if (funct3 == 5) {
                        auto* amount = llvm::ConstantInt::get(i32, (instruction >> 20) & 31U);
                        result = (funct7 == 0x20U) ? builder.CreateAShr(word, amount) : builder.CreateLShr(word, amount);
                    }
                    store_register(builder, rd, builder.CreateSExt(result, i64));
                } else if (opcode == 0x33U) {
                    llvm::Value* value = nullptr;
                    auto* shift = builder.CreateAnd(rhs, ci(63));
                    switch (funct3) {
                        case 0:
                            if (funct7 == 0) value = builder.CreateAdd(lhs, rhs);
                            else if (funct7 == 0x20U) value = builder.CreateSub(lhs, rhs);
                            else if (funct7 == 1U) value = builder.CreateMul(lhs, rhs);
                            break;
                        case 1:
                            if (funct7 == 0) value = builder.CreateShl(lhs, shift);
                            else if (funct7 == 1U) {
                                auto* wide = builder.CreateMul(builder.CreateSExt(lhs, llvm::Type::getInt128Ty(context)),
                                        builder.CreateSExt(rhs, llvm::Type::getInt128Ty(context)));
                                value = builder.CreateTrunc(builder.CreateLShr(wide, llvm::ConstantInt::get(llvm::Type::getInt128Ty(context), 64)), i64);
                            }
                            break;
                        case 2:
                            if (funct7 == 0) value = builder.CreateZExt(builder.CreateICmpSLT(lhs, rhs), i64);
                            else if (funct7 == 1U) {
                                auto* wide = builder.CreateMul(builder.CreateSExt(lhs, llvm::Type::getInt128Ty(context)),
                                        builder.CreateZExt(rhs, llvm::Type::getInt128Ty(context)));
                                value = builder.CreateTrunc(builder.CreateLShr(wide, llvm::ConstantInt::get(llvm::Type::getInt128Ty(context), 64)), i64);
                            }
                            break;
                        case 3:
                            if (funct7 == 0) value = builder.CreateZExt(builder.CreateICmpULT(lhs, rhs), i64);
                            else if (funct7 == 1U) {
                                auto* wide = builder.CreateMul(builder.CreateZExt(lhs, llvm::Type::getInt128Ty(context)),
                                        builder.CreateZExt(rhs, llvm::Type::getInt128Ty(context)));
                                value = builder.CreateTrunc(builder.CreateLShr(wide, llvm::ConstantInt::get(llvm::Type::getInt128Ty(context), 64)), i64);
                            }
                            break;
                        case 4:
                            if (funct7 == 0) value = builder.CreateXor(lhs, rhs);
                            else if (funct7 == 1U) {
                                auto* zero = builder.CreateICmpEQ(rhs, ci(0));
                                auto* min = ci(0x8000000000000000ULL);
                                auto* neg_one = ci(UINT64_MAX);
                                auto* overflow = builder.CreateAnd(builder.CreateICmpEQ(lhs, min), builder.CreateICmpEQ(rhs, neg_one));
                                auto* safe_rhs = builder.CreateSelect(builder.CreateOr(zero, overflow), ci(1), rhs);
                                value = builder.CreateSelect(zero, ci(UINT64_MAX),
                                        builder.CreateSelect(overflow, min, builder.CreateSDiv(lhs, safe_rhs)));
                            }
                            break;
                        case 5:
                            if (funct7 == 0) value = builder.CreateLShr(lhs, shift);
                            else if (funct7 == 0x20U) value = builder.CreateAShr(lhs, shift);
                            else if (funct7 == 1U) {
                                auto* zero = builder.CreateICmpEQ(rhs, ci(0));
                                auto* safe_rhs = builder.CreateSelect(zero, ci(1), rhs);
                                value = builder.CreateSelect(zero, ci(UINT64_MAX), builder.CreateUDiv(lhs, safe_rhs));
                            }
                            break;
                        case 6:
                            if (funct7 == 0) value = builder.CreateOr(lhs, rhs);
                            else if (funct7 == 1U) {
                                auto* zero = builder.CreateICmpEQ(rhs, ci(0));
                                auto* min = ci(0x8000000000000000ULL);
                                auto* neg_one = ci(UINT64_MAX);
                                auto* overflow = builder.CreateAnd(builder.CreateICmpEQ(lhs, min), builder.CreateICmpEQ(rhs, neg_one));
                                auto* safe_rhs = builder.CreateSelect(builder.CreateOr(zero, overflow), ci(1), rhs);
                                auto* rem = builder.CreateSRem(lhs, safe_rhs);
                                value = builder.CreateSelect(zero, lhs, builder.CreateSelect(overflow, ci(0), rem));
                            }
                            break;
                        case 7:
                            if (funct7 == 0) value = builder.CreateAnd(lhs, rhs);
                            else if (funct7 == 1U) {
                                auto* zero = builder.CreateICmpEQ(rhs, ci(0));
                                value = builder.CreateSelect(zero, lhs, builder.CreateURem(lhs, builder.CreateSelect(zero, ci(1), rhs)));
                            }
                            break;
                    }
                    if (!value) throw std::runtime_error("unsupported OP encoding");
                    store_register(builder, rd, value);
                } else if (opcode == 0x3bU) {
                    auto* a = builder.CreateTrunc(lhs, i32);
                    auto* b = builder.CreateTrunc(rhs, i32);
                    llvm::Value* result = nullptr;
                    auto* shamt = builder.CreateAnd(b, llvm::ConstantInt::get(i32, 31));
                    if (funct7 == 1U) {
                        auto* zero = builder.CreateICmpEQ(b, llvm::ConstantInt::get(i32, 0));
                        auto* safe_b = builder.CreateSelect(zero, llvm::ConstantInt::get(i32, 1), b);
                        switch (funct3) {
                            case 0: result = builder.CreateMul(a,b); break; // MULW
                            case 4: {
                                auto* min = llvm::ConstantInt::get(i32, 0x80000000U);
                                auto* neg1 = llvm::ConstantInt::get(i32, 0xffffffffU);
                                auto* ov = builder.CreateAnd(builder.CreateICmpEQ(a,min),builder.CreateICmpEQ(b,neg1));
                                auto* safe = builder.CreateSelect(builder.CreateOr(zero,ov),llvm::ConstantInt::get(i32,1),b);
                                result = builder.CreateSelect(zero,llvm::ConstantInt::get(i32,0xffffffffU),
                                        builder.CreateSelect(ov,min,builder.CreateSDiv(a,safe)));
                                break;
                            }
                            case 5: result = builder.CreateSelect(zero,llvm::ConstantInt::get(i32,0xffffffffU),builder.CreateUDiv(a,safe_b)); break;
                            case 6: {
                                auto* min=llvm::ConstantInt::get(i32,0x80000000U);
                                auto* neg1=llvm::ConstantInt::get(i32,0xffffffffU);
                                auto* ov=builder.CreateAnd(builder.CreateICmpEQ(a,min),builder.CreateICmpEQ(b,neg1));
                                auto* safe=builder.CreateSelect(builder.CreateOr(zero,ov),llvm::ConstantInt::get(i32,1),b);
                                result=builder.CreateSelect(zero,a,builder.CreateSelect(ov,llvm::ConstantInt::get(i32,0),builder.CreateSRem(a,safe)));
                                break;
                            }
                            case 7: result=builder.CreateSelect(zero,a,builder.CreateURem(a,safe_b)); break;
                            default: break;
                        }
                    } else {
                        switch (funct3) {
                            case 0: result = (funct7 == 0x20U) ? builder.CreateSub(a,b) : builder.CreateAdd(a,b); break;
                            case 1: result = builder.CreateShl(a,shamt); break;
                            case 5: result = (funct7 == 0x20U) ? builder.CreateAShr(a,shamt) : builder.CreateLShr(a,shamt); break;
                        }
                    }
                    if (!result) throw std::runtime_error("unsupported OP-32 encoding");
                    store_register(builder, rd, builder.CreateSExt(result, i64));
                } else if (opcode == 0x0fU) {
                    const unsigned fence_kind = (instruction >> 12) & 7U;
                    if (fence_kind == 0U) {
                        // Return to the host for a sequentially consistent
                        // memory-ordering point between generated regions.
                        increment_executed(builder);
                        builder.CreateStore(ci(guest_pc + instruction_length), pc_slot);
                        builder.CreateStore(llvm::ConstantInt::get(i32,
                                static_cast<std::uint32_t>(ExitReason::Fence)),
                                exit_reason_slot);
                        builder.CreateBr(exit);
                        terminated = true;
                    } else if (fence_kind == 1U) {
                        // Leave the JIT region before releasing translations.
                        increment_executed(builder);
                        builder.CreateStore(ci(guest_pc + instruction_length), pc_slot);
                        builder.CreateStore(llvm::ConstantInt::get(i32,
                                static_cast<std::uint32_t>(ExitReason::FenceI)),
                                exit_reason_slot);
                        builder.CreateBr(exit);
                        terminated = true;
                    } else {
                        throw std::runtime_error("unsupported FENCE encoding");
                    }
                } else if (opcode == 0x37U) {
                    const auto upper = static_cast<std::int32_t>(instruction & 0xfffff000U);
                    store_register(builder, rd, ci(static_cast<std::uint64_t>(static_cast<std::int64_t>(upper))));
                } else if (opcode == 0x17U) {
                    const auto upper = static_cast<std::int32_t>(instruction & 0xfffff000U);
                    store_register(builder, rd, ci(guest_pc + static_cast<std::int64_t>(upper)));
                } else if (opcode == 0x6fU) {
                    store_register(builder, rd, ci(guest_pc + instruction_length));
                    increment_executed(builder);
                    const auto target = guest_pc + imm_j(instruction);
                    builder.CreateStore(ci(target), pc_slot);
                    const auto found = guest_blocks.find(target);
                    if (snapshot.scheduler_block) {
                        builder.CreateStore(llvm::ConstantInt::get(i32,
                                static_cast<std::uint32_t>(ExitReason::SchedulerYield)), exit_reason_slot);
                    }
                    builder.CreateBr(snapshot.scheduler_block || found == guest_blocks.end()
                            ? exit : found->second);
                    terminated = true;
                } else if (opcode == 0x67U) {
                    if (funct3 != 0) throw std::runtime_error("unsupported JALR funct3");
                    store_register(builder, rd, ci(guest_pc + instruction_length));
                    increment_executed(builder);
                    auto* target = builder.CreateAnd(
                            builder.CreateAdd(lhs, ci(static_cast<std::uint64_t>(imm_i(instruction)))),
                            ci(~std::uint64_t{1}));
                    builder.CreateStore(target, pc_slot);
                    if (!snapshot.scheduler_block) {
                        auto* dispatch = builder.CreateSwitch(target, exit,
                                static_cast<unsigned>(guest_blocks.size()));
                        for (const auto& known : guest_blocks) {
                            dispatch->addCase(ci(known.first), known.second);
                        }
                    } else {
                        builder.CreateStore(llvm::ConstantInt::get(i32,
                                static_cast<std::uint32_t>(ExitReason::SchedulerYield)), exit_reason_slot);
                        builder.CreateBr(exit);
                    }
                    terminated = true;
                } else if (opcode == 0x63U) {
                    llvm::Value* condition = nullptr;
                    switch (funct3) {
                        case 0: condition = builder.CreateICmpEQ(lhs, rhs); break;
                        case 1: condition = builder.CreateICmpNE(lhs, rhs); break;
                        case 4: condition = builder.CreateICmpSLT(lhs, rhs); break;
                        case 5: condition = builder.CreateICmpSGE(lhs, rhs); break;
                        case 6: condition = builder.CreateICmpULT(lhs, rhs); break;
                        case 7: condition = builder.CreateICmpUGE(lhs, rhs); break;
                        default: throw std::runtime_error("unsupported branch funct3");
                    }
                    increment_executed(builder);
                    const auto target = guest_pc + imm_b(instruction);
                    const auto fallthrough = guest_pc + instruction_length;
                    auto* selected_pc = builder.CreateSelect(condition, ci(target), ci(fallthrough));
                    builder.CreateStore(selected_pc, pc_slot);
                    const auto taken = guest_blocks.find(target);
                    const auto not_taken = guest_blocks.find(fallthrough);
                    if (snapshot.scheduler_block) {
                        builder.CreateStore(llvm::ConstantInt::get(i32,
                                static_cast<std::uint32_t>(ExitReason::SchedulerYield)), exit_reason_slot);
                        builder.CreateBr(exit);
                    } else {
                        builder.CreateCondBr(condition,
                                taken == guest_blocks.end() ? exit : taken->second,
                                not_taken == guest_blocks.end() ? exit : not_taken->second);
                    }
                    terminated = true;
                } else {
                    throw std::runtime_error("internal decoder/translator opcode mismatch");
                }

                if (terminated) break;
                increment_executed(builder);
                guest_pc += instruction_length;
                builder.CreateStore(ci(guest_pc), pc_slot);
            }

            if (!terminated && block.interpreter_required) {
                builder.CreateStore(constant(builder, block.fault_pc), pc_slot);
                builder.CreateStore(llvm::ConstantInt::get(i32,
                        static_cast<std::uint32_t>(block.unsupported_fetch
                                ? ExitReason::UnsupportedFetch : ExitReason::InterpreterRequired)),
                        exit_reason_slot);
                builder.CreateBr(exit);
            } else if (!terminated && block.fault) {
                builder.CreateStore(constant(builder, block.fault_pc), pc_slot);
                auto* executed_at_fault = builder.CreateLoad(i64, executed_slot);
                auto* within_budget = builder.CreateICmpULT(executed_at_fault, budget);
                auto* stop_address = builder.CreateBitCast(
                        field_ptr(builder, state, i8, offsetof(CpuState, stop_requested)),
                        llvm::PointerType::getUnqual(context));
                auto* stop_load = builder.CreateLoad(i8, stop_address);
                stop_load->setAtomic(llvm::AtomicOrdering::Acquire);
                stop_load->setAlignment(llvm::Align(1));
                auto* no_stop = builder.CreateICmpEQ(stop_load, llvm::ConstantInt::get(i8, 0));
                auto* may_raise = builder.CreateAnd(within_budget, no_stop);
                auto* fault_block = llvm::BasicBlock::Create(context,
                        "guest.fault." + std::to_string(block.fault_pc), function);
                builder.CreateCondBr(may_raise, fault_block, exit);
                builder.SetInsertPoint(fault_block);
                store_integer(builder, state, i8, i64, offsetof(CpuState, fault_pc),
                        constant(builder, block.fault_pc));
                store_integer(builder, state, i8, i64, offsetof(CpuState, fault_value),
                        constant(builder, block.fault_value));
                store_integer(builder, state, i8, i32, offsetof(CpuState, exception_cause),
                        llvm::ConstantInt::get(i32, block.exception_cause));
                store_integer(builder, state, i8, i32, offsetof(CpuState, fault_instruction),
                        llvm::ConstantInt::get(i32, block.fault_instruction));
                builder.CreateStore(llvm::ConstantInt::get(i32,
                        static_cast<std::uint32_t>(ExitReason::GuestException)), exit_reason_slot);
                builder.CreateBr(exit);
            } else if (!terminated) {
                const auto successor = guest_start + block.byte_size;
                builder.CreateStore(constant(builder, successor), pc_slot);
                const auto found = guest_blocks.find(successor);
                if (snapshot.scheduler_block) {
                    builder.CreateStore(llvm::ConstantInt::get(i32,
                            static_cast<std::uint32_t>(ExitReason::SchedulerYield)), exit_reason_slot);
                }
                builder.CreateBr(snapshot.scheduler_block || found == guest_blocks.end()
                        ? exit : found->second);
            }
        }

        builder.SetInsertPoint(exit);
        for (unsigned index = 1; index < 32; ++index) {
            const auto offset = offsetof(CpuState, x) + index * sizeof(std::uint64_t);
            store_integer(builder, state, i8, i64, offset, builder.CreateLoad(i64, registers[index]));
        }
        store_integer(builder, state, i8, i64, offsetof(CpuState, x), llvm::ConstantInt::get(i64, 0));
        auto* final_pc = builder.CreateLoad(i64, pc_slot);
        store_integer(builder, state, i8, i64, offsetof(CpuState, pc), final_pc);
        auto* retired_base = builder.CreateLoad(i64, retired_slot);
        auto* executed_total = builder.CreateLoad(i64, executed_slot);
        store_integer(builder, state, i8, i64, offsetof(CpuState, retired),
                builder.CreateAdd(retired_base, executed_total));

        auto* stop_address_at_exit = builder.CreateBitCast(
                field_ptr(builder, state, i8, offsetof(CpuState, stop_requested)),
                llvm::PointerType::getUnqual(context));
        auto* stop_load_at_exit = builder.CreateLoad(i8, stop_address_at_exit);
        stop_load_at_exit->setAtomic(llvm::AtomicOrdering::Acquire);
        stop_load_at_exit->setAlignment(llvm::Align(1));
        auto* stop_at_exit = builder.CreateICmpNE(
                stop_load_at_exit, llvm::ConstantInt::get(i8, 0));
        auto* budget_at_exit = builder.CreateICmpUGE(executed_total, budget);
        auto* default_reason = builder.CreateLoad(i32, exit_reason_slot);
        // Preserve explicit safe-point and exception reasons even when the
        // instruction budget is exhausted on the same guest instruction.
        auto* ordinary_exit = builder.CreateICmpEQ(default_reason,
                llvm::ConstantInt::get(i32,
                        static_cast<std::uint32_t>(ExitReason::UntranslatedTarget)));
        auto* budget_reason = builder.CreateSelect(budget_at_exit,
                llvm::ConstantInt::get(i32,
                        static_cast<std::uint32_t>(ExitReason::BudgetExhausted)),
                default_reason);
        auto* reason = builder.CreateSelect(stop_at_exit,
                llvm::ConstantInt::get(i32,
                        static_cast<std::uint32_t>(ExitReason::StopRequested)),
                builder.CreateSelect(ordinary_exit, budget_reason, default_reason));
        store_integer(builder, state, i8, i32, offsetof(CpuState, exit_reason), reason);
        builder.CreateRet(executed_total);

        if (dbt_timing_enabled()) {
            std::uint64_t basic_blocks = 0;
            std::uint64_t instructions = 0;
            for (const auto& ir_function : *module) {
                for (const auto& ir_block : ir_function) {
                    ++basic_blocks;
                    instructions += static_cast<std::uint64_t>(ir_block.size());
                }
            }
            dbt_timing_add(dbt_timing_stats().ir_build_ns,
                    std::chrono::steady_clock::now() - ir_build_started);
            dbt_timing_stats().ir_basic_blocks.fetch_add(basic_blocks, std::memory_order_relaxed);
            dbt_timing_stats().ir_instructions.fetch_add(instructions, std::memory_order_relaxed);
            if (trace_regions) {
                std::fprintf(stderr,
                        "[rv64-dbt] ir-region id=%llu guest-blocks=%zu ir-basic-blocks=%llu "
                        "ir-instructions=%llu\n",
                        static_cast<unsigned long long>(built_region_id), snapshot.block_starts.size(),
                        static_cast<unsigned long long>(basic_blocks),
                        static_cast<unsigned long long>(instructions));
            }
        }

        llvm::LoopAnalysisManager loop_analyses;
        llvm::FunctionAnalysisManager function_analyses;
        llvm::CGSCCAnalysisManager cgscc_analyses;
        llvm::ModuleAnalysisManager module_analyses;
        llvm::PassBuilder pass_builder;
        pass_builder.registerModuleAnalyses(module_analyses);
        pass_builder.registerCGSCCAnalyses(cgscc_analyses);
        pass_builder.registerFunctionAnalyses(function_analyses);
        pass_builder.registerLoopAnalyses(loop_analyses);
        pass_builder.crossRegisterProxies(loop_analyses, function_analyses,
                cgscc_analyses, module_analyses);

        if (!dump_directory.empty()) {
            std::error_code error;
            llvm::raw_fd_ostream output(dump_directory + "/" + function_name + ".pre.ll", error);
            if (!error) {
                module->print(output, nullptr);
                output.flush();
            }
        }
        auto pipeline = pass_builder.buildPerModuleDefaultPipeline(compile_optimization_level);
        if (dbt_timing_enabled()) {
            const auto timing_start = std::chrono::steady_clock::now();
            pipeline.run(*module, module_analyses);
            dbt_timing_add(dbt_timing_stats().optimize_ns,
                    std::chrono::steady_clock::now() - timing_start);
        } else {
            pipeline.run(*module, module_analyses);
        }
        if (!dump_directory.empty()) {
            std::error_code error;
            llvm::raw_fd_ostream output(dump_directory + "/" + function_name + ".opt.ll", error);
            if (!error) {
                module->print(output, nullptr);
                output.flush();
            }
        }

        llvm::orc::ThreadSafeContext thread_safe_context(std::move(context_owner));
        auto tracker = [&] {
            DbtTimedMutexLock lock(orc_api_mutex, dbt_timing_enabled(),
                    dbt_timing_stats().orc_mutex_wait_ns,
                    dbt_timing_stats().orc_mutex_wait_max_ns);
            return jit->getMainJITDylib().createResourceTracker();
        }();
        const auto orc_add_start = std::chrono::steady_clock::now();
        llvm::Error add_error = llvm::Error::success();
        {
            DbtTimedMutexLock lock(orc_api_mutex, dbt_timing_enabled(),
                    dbt_timing_stats().orc_mutex_wait_ns,
                    dbt_timing_stats().orc_mutex_wait_max_ns);
            add_error = jit->addIRModule(tracker,
                    llvm::orc::ThreadSafeModule(std::move(module), std::move(thread_safe_context)));
        }
        if (dbt_timing_enabled()) {
            dbt_timing_add(dbt_timing_stats().orc_add_ns,
                    std::chrono::steady_clock::now() - orc_add_start);
        }
        if (add_error) {
            remove_tracker(tracker);
            throw std::runtime_error("ORC add region module failed: "
                    + error_text(std::move(add_error)));
        }
        const auto orc_add_elapsed = std::chrono::steady_clock::now() - orc_add_start;
        const auto orc_lookup_start = std::chrono::steady_clock::now();
        auto symbol = [&] {
            DbtTimedMutexLock lock(orc_api_mutex, dbt_timing_enabled(),
                    dbt_timing_stats().orc_mutex_wait_ns,
                    dbt_timing_stats().orc_mutex_wait_max_ns);
            return jit->lookup(function_name);
        }();
        const auto orc_lookup_elapsed = std::chrono::steady_clock::now() - orc_lookup_start;
        if (dbt_timing_enabled()) {
            dbt_timing_add(dbt_timing_stats().orc_lookup_ns, orc_lookup_elapsed);
        }
        if (trace_regions) {
            std::fprintf(stderr,
                    "[rv64-dbt] orc-region id=%llu symbol=%s add-ms=%.3f lookup-ms=%.3f "
                    "lookup-may-materialize=1 blocks=%zu\n",
                    static_cast<unsigned long long>(built_region_id), function_name.c_str(),
                    std::chrono::duration<double, std::milli>(orc_add_elapsed).count(),
                    std::chrono::duration<double, std::milli>(orc_lookup_elapsed).count(),
                    snapshot.block_starts.size());
        }
        if (!symbol) {
            remove_tracker(tracker);
            throw std::runtime_error("ORC region lookup failed: " + error_text(symbol.takeError()));
        }
        auto compiled = std::make_unique<CompiledRegion>();
        compiled->id = built_region_id;
        compiled->entry_pc = snapshot.entry_pc;
        compiled->code_epoch = snapshot.code_epoch;
        compiled->generation = snapshot.generation;
        compiled->scheduler_block = snapshot.scheduler_block;
        compiled->optimization_tier = tier;
        compiled->function = symbol->toPtr<RegionFn>();
        compiled->block_starts = snapshot.block_starts;
        if (linear_region_hint || sorted_region_hint) {
            compiled->block_start_list.assign(
                    snapshot.block_starts.begin(), snapshot.block_starts.end());
            if (sorted_region_hint) {
                std::sort(compiled->block_start_list.begin(),
                        compiled->block_start_list.end());
            }
        }
        compiled->tracker = std::move(tracker);
        return compiled;
    }


    void remove_tracker(const llvm::orc::ResourceTrackerSP& tracker) noexcept {
        if (!tracker) return;
        DbtTimedMutexLock lock(orc_api_mutex, dbt_timing_enabled(),
                dbt_timing_stats().orc_mutex_wait_ns,
                dbt_timing_stats().orc_mutex_wait_max_ns);
        if (auto error = tracker->remove()) llvm::consumeError(std::move(error));
    }

    bool publish_compiled_region(std::unique_ptr<CompiledRegion> compiled) {
        if (!compiled) return false;
        if (!ram_sync
                || ram_sync->code_epoch.load(std::memory_order_acquire) != compiled->code_epoch
                || cache_generation.load(std::memory_order_acquire) != compiled->generation) {
            remove_tracker(compiled->tracker);
            return false;
        }
        for (auto iterator = regions.begin(); iterator != regions.end();) {
            const bool same_region = (*iterator)->entry_pc == compiled->entry_pc
                    && (*iterator)->scheduler_block == compiled->scheduler_block
                    && (*iterator)->code_epoch == compiled->code_epoch
                    && (*iterator)->generation == compiled->generation;
            if (!same_region) {
                ++iterator;
                continue;
            }
            if ((*iterator)->optimization_tier >= compiled->optimization_tier) {
                remove_tracker(compiled->tracker);
                return false;
            }
            // Publication is on the serialized run thread, between generated
            // function invocations; tier-1 code is therefore no longer active.
            iterator = discard_region(iterator, "tier-promotion");
        }
        if (regions.size() >= max_cached_regions) {
            auto oldest = std::min_element(regions.begin(), regions.end(),
                    [](const auto& left, const auto& right) {
                        return left->last_used < right->last_used;
                    });
            discard_region(oldest, "lru-eviction");
        }
        compiled->last_used = ++region_use_clock;
        auto* const published_region = compiled.get();
        if (successor_hint_enabled) clear_successor_hints();
        regions.push_back(std::move(compiled));
        for (const auto block_pc : published_region->block_starts) {
            auto& candidates = regions_by_block[block_pc];
            candidates.ordered.push_back(published_region);
            auto*& first = published_region->scheduler_block
                    ? candidates.scheduler : candidates.regular;
            if (!first) first = published_region;
        }
        if (validate_region_hint) {
            for (const auto block_pc : published_region->block_starts) {
                const auto indexed = regions_by_block.find(block_pc);
                if (indexed == regions_by_block.end()) std::abort();
                const auto& candidates = indexed->second;
                auto* expected = static_cast<CompiledRegion*>(nullptr);
                for (auto* candidate : candidates.ordered) {
                    if (candidate->scheduler_block == published_region->scheduler_block) {
                        expected = candidate;
                        break;
                    }
                }
                const auto* selected = published_region->scheduler_block
                        ? candidates.scheduler : candidates.regular;
                if (!expected || selected != expected) {
                    std::fprintf(stderr,
                            "[rv64-dbt-invariant] published region index mismatch "
                            "pc=0x%016llx scheduler=%u\\n",
                            static_cast<unsigned long long>(block_pc),
                            published_region->scheduler_block ? 1U : 0U);
                    std::abort();
                }
            }
        }
        if (trace_regions || published_region->optimization_tier > 1) {
            std::fprintf(stderr,
                    "[rv64-dbt-tiered] publish tier=%u id=%llu entry=0x%016llx blocks=%zu\n",
                    static_cast<unsigned>(published_region->optimization_tier),
                    static_cast<unsigned long long>(published_region->id),
                    static_cast<unsigned long long>(published_region->entry_pc),
                    published_region->block_starts.size());
        }
        return true;
    }

    void finish_compile_key(const CompileKey& key) {
        std::lock_guard<std::mutex> lock(compile_mutex);
        pending_compile_keys.erase(key);
    }

    void mark_compile_failed(const CompileKey& key) {
        std::lock_guard<std::mutex> lock(compile_mutex);
        pending_compile_keys.erase(key);
        failed_compile_keys.insert(key);
    }

    bool schedule_tier2(CompiledRegion& source) {
        if (!tiered_jit_enabled || source.optimization_tier >= 2
                || source.tier2_requested || !ram_sync) return false;
        const auto epoch = ram_sync->code_epoch.load(std::memory_order_acquire);
        const auto generation = cache_generation.load(std::memory_order_acquire);
        if (source.code_epoch != epoch || source.generation != generation) return false;

        CompileSnapshot snapshot;
        snapshot.entry_pc = source.entry_pc;
        snapshot.code_epoch = epoch;
        snapshot.generation = generation;
        snapshot.scheduler_block = source.scheduler_block;
        snapshot.block_starts = source.block_starts;
        snapshot.blocks.reserve(snapshot.block_starts.size());
        for (const auto start : snapshot.block_starts) {
            const auto found = cache.find(start);
            if (found == cache.end()) return false;
            snapshot.blocks.emplace(start, found->second);
        }
        CompileKey key{snapshot.entry_pc, snapshot.code_epoch,
                snapshot.generation, snapshot.scheduler_block};
        {
            std::lock_guard<std::mutex> lock(compile_mutex);
            std::erase_if(failed_compile_keys, [&](const CompileKey& failed) {
                return failed.code_epoch != epoch || failed.generation != generation;
            });
            if (compile_stopping) return false;
            if (compile_queue.size() >= compile_queue_capacity) {
                std::fprintf(stderr,
                        "[rv64-dbt-tiered] queue-full stage=pending entry=0x%016llx "
                        "queued=%zu capacity=%zu epoch=%llu generation=%llu\\n",
                        static_cast<unsigned long long>(key.entry_pc),
                        compile_queue.size(), compile_queue_capacity,
                        static_cast<unsigned long long>(key.code_epoch),
                        static_cast<unsigned long long>(key.generation));
                return false;
            }
            if (pending_compile_keys.contains(key) || failed_compile_keys.contains(key)) {
                return false;
            }
            pending_compile_keys.insert(key);
            compile_queue.push_back(CompileJob{std::move(snapshot), key, ram_sync,
                    std::chrono::steady_clock::now()});
            source.tier2_requested = true;
        }
        compile_cv.notify_one();
        std::fprintf(stderr,
                "[rv64-dbt-tiered] compile-queued entry=0x%016llx epoch=%llu generation=%llu\n",
                static_cast<unsigned long long>(key.entry_pc),
                static_cast<unsigned long long>(key.code_epoch),
                static_cast<unsigned long long>(key.generation));
        return true;
    }

    void drain_completed_compiles() {
        std::deque<CompletedCompile> ready;
        {
            std::lock_guard<std::mutex> lock(compile_mutex);
            ready.swap(completed_queue);
            for (const auto& item : ready) pending_compile_keys.erase(item.key);
        }
        for (auto& item : ready) {
            if (dbt_timing_enabled()) {
                const auto elapsed = std::chrono::steady_clock::now() - item.ready_at;
                dbt_timing_add(dbt_timing_stats().tier2_publish_wait_ns, elapsed);
                dbt_timing_update_maximum(dbt_timing_stats().tier2_publish_wait_max_ns,
                        static_cast<std::uint64_t>(
                                std::chrono::duration_cast<std::chrono::nanoseconds>(elapsed).count()));
            }
            if (!item.region) continue;
            const bool current = item.ram_sync == ram_sync
                    && item.ram_sync->code_epoch.load(std::memory_order_acquire)
                            == item.key.code_epoch
                    && cache_generation.load(std::memory_order_acquire)
                            == item.key.generation;
            if (!current) {
                remove_tracker(item.region->tracker);
                continue;
            }
            publish_compiled_region(std::move(item.region));
        }
    }

    void compile_worker_loop() noexcept {
        for (;;) {
            CompileJob job;
            {
                std::unique_lock<std::mutex> lock(compile_mutex);
                compile_cv.wait(lock, [this] {
                    return compile_stopping || !compile_queue.empty();
                });
                if (compile_stopping && compile_queue.empty()) return;
                job = std::move(compile_queue.front());
                compile_queue.pop_front();
            }
            if (dbt_timing_enabled()) {
                const auto elapsed = std::chrono::steady_clock::now() - job.queued_at;
                dbt_timing_add(dbt_timing_stats().tier2_queue_wait_ns, elapsed);
                dbt_timing_update_maximum(dbt_timing_stats().tier2_queue_wait_max_ns,
                        static_cast<std::uint64_t>(
                                std::chrono::duration_cast<std::chrono::nanoseconds>(elapsed).count()));
            }
            if (job.ram_sync->code_epoch.load(std::memory_order_acquire)
                            != job.key.code_epoch
                    || cache_generation.load(std::memory_order_acquire)
                            != job.key.generation) {
                finish_compile_key(job.key);
                continue;
            }

            std::unique_ptr<CompiledRegion> compiled;
            try {
                // Only the owned immutable snapshot crosses the worker boundary.
                compiled = compile_snapshot(job.snapshot, optimization_level_for("O2"), 2);
            } catch (const std::exception& error) {
                std::fprintf(stderr,
                        "[rv64-dbt-tiered] compile-failed entry=0x%016llx error=%s\n",
                        static_cast<unsigned long long>(job.key.entry_pc), error.what());
                mark_compile_failed(job.key);
                continue;
            } catch (...) {
                std::fprintf(stderr,
                        "[rv64-dbt-tiered] compile-failed entry=0x%016llx error=unknown\n",
                        static_cast<unsigned long long>(job.key.entry_pc));
                mark_compile_failed(job.key);
                continue;
            }

            const bool current = job.ram_sync->code_epoch.load(std::memory_order_acquire)
                            == job.key.code_epoch
                    && cache_generation.load(std::memory_order_acquire) == job.key.generation;
            if (!compiled || !current) {
                if (compiled) remove_tracker(compiled->tracker);
                finish_compile_key(job.key);
                continue;
            }

            std::fprintf(stderr,
                    "[rv64-dbt-tiered] compile-complete entry=0x%016llx tier=2 current=%u\n",
                    static_cast<unsigned long long>(job.key.entry_pc), current ? 1U : 0U);
            bool queued = false;
            {
                std::lock_guard<std::mutex> lock(compile_mutex);
                if (!compile_stopping && completed_queue.size() < compile_queue_capacity) {
                    completed_queue.push_back(
                            CompletedCompile{job.key, job.ram_sync, std::move(compiled),
                                    std::chrono::steady_clock::now()});
                    queued = true;
                } else {
                    pending_compile_keys.erase(job.key);
                    failed_compile_keys.insert(job.key);
                    std::fprintf(stderr,
                            "[rv64-dbt-tiered] queue-full stage=completed entry=0x%016llx "
                            "queued=%zu capacity=%zu stopping=%u\\n",
                            static_cast<unsigned long long>(job.key.entry_pc),
                            completed_queue.size(), compile_queue_capacity,
                            compile_stopping ? 1U : 0U);
                }
            }
            if (queued) {
                std::fprintf(stderr,
                        "[rv64-dbt-tiered] compile-ready entry=0x%016llx\n",
                        static_cast<unsigned long long>(job.key.entry_pc));
            } else if (compiled) {
                remove_tracker(compiled->tracker);
            }
        }
    }

    void shutdown_worker() noexcept {
        {
            std::lock_guard<std::mutex> lock(compile_mutex);
            compile_stopping = true;
            compile_queue.clear();
            pending_compile_keys.clear();
        }
        compile_cv.notify_all();
        if (compile_worker.joinable()) compile_worker.join();

        std::deque<CompletedCompile> abandoned;
        {
            std::lock_guard<std::mutex> lock(compile_mutex);
            abandoned.swap(completed_queue);
            pending_compile_keys.clear();
            failed_compile_keys.clear();
        }
        for (auto& item : abandoned) {
            if (item.region) remove_tracker(item.region->tracker);
        }
    }

    ~Impl() {
        shutdown_worker();
        clear_region("shutdown");
        if (ram_sync) {
            ram_sync->attached_handles.fetch_sub(1, std::memory_order_acq_rel);
        }
    }


    void clear_region(const char* reason) {
        while (!regions.empty()) {
            discard_region(regions.begin(), reason);
        }
    }
};

Rv64Dbt::Rv64Dbt() : impl_(std::make_unique<Impl>()) {}
Rv64Dbt::~Rv64Dbt() = default;
Rv64Dbt::Rv64Dbt(Rv64Dbt&&) noexcept = default;
Rv64Dbt& Rv64Dbt::operator=(Rv64Dbt&&) noexcept = default;

std::uint64_t Rv64Dbt::run(CpuState& state, std::uint64_t instruction_count) {
    return run_internal(state, instruction_count, false);
}

std::uint64_t Rv64Dbt::run_scheduler_block(CpuState& state, std::uint64_t instruction_count) {
    return run_internal(state, instruction_count, true);
}

std::uint64_t Rv64Dbt::run_internal(CpuState& state, std::uint64_t instruction_count,
        bool scheduler_block) {
    if (!instruction_count || state.halted) return 0;
    if (!state.ram || !state.ram_size) throw std::invalid_argument("guest RAM is not configured");
    const bool measure_run_mutex = dbt_timing_enabled();
    const auto run_mutex_wait_started = measure_run_mutex
            ? std::chrono::steady_clock::now()
            : std::chrono::steady_clock::time_point{};
    std::unique_lock<std::mutex> instance_lock(impl_->run_mutex, std::defer_lock);
    instance_lock.lock();
    if (measure_run_mutex) {
        state.native_ram_stores = 0;
        state.reservation_epoch_updates = 0;
        state.code_envelope_checks = 0;
        state.code_range_checks = 0;
        state.code_write_exits = 0;
    }
    if (measure_run_mutex) {
        const auto elapsed = std::chrono::steady_clock::now() - run_mutex_wait_started;
        auto& stats = dbt_timing_stats();
        dbt_timing_add(stats.run_mutex_wait_ns, elapsed);
        dbt_timing_update_maximum(stats.run_mutex_wait_max_ns,
                static_cast<std::uint64_t>(
                        std::chrono::duration_cast<std::chrono::nanoseconds>(elapsed).count()));
    }
    auto selected_ram_sync = ram_sync_for(state.ram);
    if (impl_->ram_sync != selected_ram_sync) {
        impl_->cache_generation.fetch_add(1, std::memory_order_acq_rel);
        impl_->cache.clear();
        impl_->cache_starts.clear();
        impl_->block_entry_counts.clear();
        impl_->translated_code_ranges_dirty = true;
        impl_->clear_region("ram-backing-changed");
        if (impl_->ram_sync) {
            impl_->ram_sync->attached_handles.fetch_sub(1, std::memory_order_acq_rel);
        }
        impl_->ram_sync = std::move(selected_ram_sync);
        impl_->ram_sync->attached_handles.fetch_add(1, std::memory_order_acq_rel);
        impl_->observed_code_epoch =
                impl_->ram_sync->code_epoch.load(std::memory_order_acquire);
    }
    state.reservation_epoch_source = &impl_->ram_sync->reservation_epoch;
    // Coarse-grained serialization is stronger than aq/rl and prevents races
    // between ordinary RAM accesses and atomic instructions on this backing.
    std::uint64_t total = 0;
    std::unique_lock<std::mutex> ram_execution_lock(
            impl_->ram_sync->execution, std::defer_lock);
    const bool measure_ram_lock = dbt_timing_enabled();
    const auto wait_started = measure_ram_lock
            ? std::chrono::steady_clock::now()
            : std::chrono::steady_clock::time_point{};
    ram_execution_lock.lock();
    const auto acquired = measure_ram_lock
            ? std::chrono::steady_clock::now()
            : std::chrono::steady_clock::time_point{};
    if (measure_ram_lock) {
        auto& stats = dbt_timing_stats();
        dbt_timing_record_lock_duration(stats.ram_wait_ns, stats.ram_wait_max_ns,
                stats.ram_wait_over_1s, stats.ram_wait_over_5s,
                stats.ram_wait_over_10s, acquired - wait_started);
    }
    RamExecutionLockTiming ram_lock_timing(measure_ram_lock, acquired, ram_execution_lock);
    const auto current_code_epoch = impl_->ram_sync->code_epoch.load(std::memory_order_acquire);
    if (impl_->observed_code_epoch != current_code_epoch) {
        // Another DBT handle may have modified guest code since this handle last
        // ran. Its local decoded blocks and ORC regions are not shared, so retire
        // them before executing or reusing any translation.
        impl_->cache_generation.fetch_add(1, std::memory_order_acq_rel);
        impl_->cache.clear();
        impl_->cache_starts.clear();
        impl_->block_entry_counts.clear();
        impl_->translated_code_ranges_dirty = true;
        impl_->clear_region("shared-code-epoch-changed");
        impl_->observed_code_epoch = current_code_epoch;
    }
    // Completed tier-2 compilations can only exist when the tiered JIT worker
    // was started. The production default keeps tiered JIT disabled, so avoid
    // taking compile_mutex and swapping an always-empty queue on every run.
    if (impl_->tiered_jit_enabled) {
        impl_->drain_completed_compiles();
    }
    if (instruction_count > std::numeric_limits<std::uint64_t>::max() - state.retired) {
        throw std::overflow_error("retired counter overflow");
    }

    while (total < instruction_count && !state.halted) {
        // Consume each stop request exactly once. A request racing with this
        // exchange is either consumed here or remains set for the generated
        // region's acquire load / the next loop iteration.
        if (std::atomic_ref<std::uint8_t>(state.stop_requested)
                    .exchange(0, std::memory_order_acq_rel) != 0) {
            state.exit_reason = static_cast<std::uint32_t>(ExitReason::StopRequested);
            break;
        }
        // Collect completed tier-2 code at instruction-safe boundaries. The
        // generated function from the previous iteration has already returned.
        // With tiered JIT disabled there is no worker and no completed queue.
        if (impl_->tiered_jit_enabled) {
            impl_->drain_completed_compiles();
        }
        auto* selected_region = impl_->find_region(state.pc, scheduler_block);
        if (!selected_region) {
            if (dbt_timing_enabled()) {
                dbt_timing_stats().region_misses.fetch_add(1, std::memory_order_relaxed);
            }
            auto found = impl_->cache.find(state.pc);
            if (found == impl_->cache.end()) {
                auto decoded = impl_->decode_at(state, state.pc);
                impl_->cache.emplace(state.pc, std::move(decoded));
                impl_->cache_starts.insert(state.pc);
                impl_->translated_code_ranges_dirty = true;
            }
            auto& entry_count = impl_->block_entry_counts[state.pc];
            if (entry_count != std::numeric_limits<std::uint64_t>::max()) ++entry_count;
            if (entry_count < impl_->jit_compile_threshold) {
                // No LLVM work on cold, mostly one-shot firmware paths. Preserve
                // the decoded block and retry after Sedna advances the guest PC.
                state.exit_reason = static_cast<std::uint32_t>(ExitReason::ColdRegion);
                break;
            }
            if (impl_->trace_regions) {
                std::fprintf(stderr,
                        "[rv64-dbt] region-miss pc=0x%016llx cached=%zu scheduler=%u\n",
                        static_cast<unsigned long long>(state.pc), impl_->regions.size(),
                        scheduler_block ? 1U : 0U);
            }
            if (dbt_timing_enabled()) {
                const auto timing_start = std::chrono::steady_clock::now();
                const bool rebuilt = impl_->rebuild_region(
                        state, state.pc, scheduler_block, ram_lock_timing);
                dbt_timing_add(dbt_timing_stats().rebuild_ns,
                        std::chrono::steady_clock::now() - timing_start);
                dbt_timing_stats().rebuild_count.fetch_add(1, std::memory_order_relaxed);
                if (!rebuilt) continue;
            } else {
                if (!impl_->rebuild_region(
                        state, state.pc, scheduler_block, ram_lock_timing)) continue;
            }
            selected_region = impl_->find_region(state.pc, scheduler_block);
        }
        if (!selected_region) throw std::runtime_error("native region is not available");
        impl_->refresh_translated_code_ranges(state);

        const auto input_pc = state.pc;
        if (impl_->hotness_profiling || impl_->tiered_jit_enabled) {
            auto& entry_count = impl_->block_entry_counts[input_pc];
            if (entry_count != std::numeric_limits<std::uint64_t>::max()) ++entry_count;
            if (selected_region->invocation_count != std::numeric_limits<std::uint64_t>::max()) {
                ++selected_region->invocation_count;
            }
            if (impl_->hotness_profiling && entry_count == impl_->hot_region_threshold) {
                std::fprintf(stderr,
                        "[rv64-dbt-hotness] event=hot-region entry=0x%016llx "
                        "entries=%llu region=%llu region-blocks=%zu\n",
                        static_cast<unsigned long long>(input_pc),
                        static_cast<unsigned long long>(entry_count),
                        static_cast<unsigned long long>(selected_region->id),
                        selected_region->block_starts.size());
            }
            if (impl_->tiered_jit_enabled && entry_count >= impl_->hot_region_threshold
                    && selected_region->optimization_tier == 1) {
                impl_->schedule_tier2(*selected_region);
            }
        }
        const auto executed = [&] {
            if (!dbt_timing_enabled()) {
                return selected_region->function(&state, instruction_count - total);
            }
            const auto timing_start = std::chrono::steady_clock::now();
            const auto result = selected_region->function(&state, instruction_count - total);
            dbt_timing_add(dbt_timing_stats().native_exec_ns,
                    std::chrono::steady_clock::now() - timing_start);
            dbt_timing_stats().native_exec_count.fetch_add(1, std::memory_order_relaxed);
            return result;
        }();
        // Account guest work before emitting the exit trace so the diagnostic
        // reports the completed invocation rather than the previous one.
        if (impl_->hotness_profiling) {
            const auto remaining = std::numeric_limits<std::uint64_t>::max()
                    - selected_region->guest_instruction_count;
            selected_region->guest_instruction_count += std::min(executed, remaining);
        }
        if (impl_->trace_regions) {
            const auto reason = static_cast<ExitReason>(state.exit_reason);
            const char* reason_name = "unknown";
            switch (reason) {
                case ExitReason::None: reason_name = "none"; break;
                case ExitReason::BudgetExhausted: reason_name = "budget"; break;
                case ExitReason::StopRequested: reason_name = "stop"; break;
                case ExitReason::UntranslatedTarget: reason_name = "untranslated"; break;
                case ExitReason::GuestException: reason_name = "guest-exception"; break;
                case ExitReason::CodeWrite: reason_name = "code-write"; break;
                case ExitReason::FenceI: reason_name = "fence-i"; break;
                case ExitReason::Fence: reason_name = "fence"; break;
                case ExitReason::Atomic: reason_name = "atomic"; break;
                case ExitReason::SchedulerYield: reason_name = "scheduler-yield"; break;
                case ExitReason::InterpreterRequired: reason_name = "interpreter-required"; break;
                case ExitReason::UnsupportedFetch: reason_name = "unsupported-fetch"; break;
            }
            std::fprintf(stderr,
                    "[rv64-dbt] region-exit id=%llu entry=0x%016llx exit=0x%016llx "
                    "executed=%llu blocks=%zu hot-invocations=%llu hot-instructions=%llu "
                    "reason=%s target-cached=%u target-region=%llu\n",
                    static_cast<unsigned long long>(selected_region->id),
                    static_cast<unsigned long long>(input_pc),
                    static_cast<unsigned long long>(state.pc),
                    static_cast<unsigned long long>(executed),
                    selected_region->block_starts.size(),
                    static_cast<unsigned long long>(selected_region->invocation_count),
                    static_cast<unsigned long long>(selected_region->guest_instruction_count),
                    reason_name,
                    impl_->cache.find(state.pc) != impl_->cache.end() ? 1U : 0U,
                    [&] {
                        for (const auto& region : impl_->regions) {
                            if (region->scheduler_block == scheduler_block
                                    && region->block_starts.contains(state.pc)) return region->id;
                        }
                        return std::uint64_t{0};
                    }());
        }
        if (state.x[0] != 0) throw std::runtime_error("translation region corrupted x0");
        if (executed > instruction_count - total) {
            throw std::runtime_error("translation region exceeded instruction budget");
        }
        total += executed;
        if (state.exit_reason == static_cast<std::uint32_t>(ExitReason::UnsupportedFetch)) {
            // Keep the fetch handoff PC in the same diagnostic field used by
            // architectural faults. The generated dispatcher has already
            // restored state.pc to the exact unsupported fetch address.
            state.fault_pc = state.pc;
            state.exception_cause = 0;
            break;
        }
        if (state.exit_reason == static_cast<std::uint32_t>(ExitReason::GuestException)
                || state.exit_reason == static_cast<std::uint32_t>(ExitReason::InterpreterRequired)) {
            break;
        }
        if (state.exit_reason == static_cast<std::uint32_t>(ExitReason::Atomic)) {
            if (!execute_atomic(state)) break;
            ++total;
            if (state.memory_write_size) {
                invalidate_range_internal(state.memory_write_address,
                        state.memory_write_size, false);
                state.memory_write_size = 0;
            }
            if (scheduler_block) break;
            continue;
        }
        if (state.exit_reason == static_cast<std::uint32_t>(ExitReason::CodeWrite)) {
            // The generated function has returned, so clearing its ORC resources
            // is safe. Data-only stores leave the current region intact.
            invalidate_range_internal(state.memory_write_address,
                    state.memory_write_size, false);
            state.exit_reason = static_cast<std::uint32_t>(ExitReason::None);
            if (scheduler_block) break;
            continue;
        }
        if (state.exit_reason == static_cast<std::uint32_t>(ExitReason::FenceI)) {
            // FENCE.I invalidates instruction translations, not data reservations.
            impl_->cache_generation.fetch_add(1, std::memory_order_acq_rel);
            impl_->cache.clear();
            impl_->cache_starts.clear();
            impl_->block_entry_counts.clear();
            impl_->translated_code_ranges_dirty = true;
            impl_->clear_region("fence-i");
            state.exit_reason = static_cast<std::uint32_t>(ExitReason::None);
            if (scheduler_block) break;
            continue;
        }
        if (state.exit_reason == static_cast<std::uint32_t>(ExitReason::Fence)) {
            std::atomic_thread_fence(std::memory_order_seq_cst);
            state.exit_reason = static_cast<std::uint32_t>(ExitReason::None);
            if (scheduler_block) break;
            continue;
        }
        if (scheduler_block && executed) break;
        if (!executed) {
            if (std::atomic_ref<std::uint8_t>(state.stop_requested)
                    .load(std::memory_order_acquire) != 0 || state.halted) break;
            if (impl_->cache.find(state.pc) == impl_->cache.end()) continue;
            throw std::runtime_error("native region made no progress");
        }
    }
    ram_lock_timing.finish();
    if (dbt_timing_enabled()) {
        auto& stats = dbt_timing_stats();
        stats.native_ram_stores.fetch_add(state.native_ram_stores, std::memory_order_relaxed);
        stats.reservation_epoch_updates.fetch_add(
                state.reservation_epoch_updates, std::memory_order_relaxed);
        stats.code_envelope_checks.fetch_add(
                state.code_envelope_checks, std::memory_order_relaxed);
        stats.code_range_checks.fetch_add(
                state.code_range_checks, std::memory_order_relaxed);
        stats.code_write_exits.fetch_add(
                state.code_write_exits, std::memory_order_relaxed);
        dbt_timing_report_if_due();
    }
    return total;
}

void Rv64Dbt::request_stop(CpuState& state) noexcept {
    std::atomic_ref<std::uint8_t>(state.stop_requested).store(1, std::memory_order_release);
}

void Rv64Dbt::clear_stop(CpuState& state) noexcept {
    std::atomic_ref<std::uint8_t>(state.stop_requested).store(0, std::memory_order_release);
}

void Rv64Dbt::invalidate_range(std::uint64_t address, std::uint64_t size) {
    std::lock_guard<std::mutex> lock(impl_->run_mutex);
    invalidate_range_internal(address, size, true);
}

void Rv64Dbt::invalidate_range_internal(std::uint64_t address, std::uint64_t size,
        bool invalidate_reservations) {
    if (!size) {
        // A zero-byte range is a reservation-only notification (for example an
        // interpreter-side MMIO store). Advance the shared LR/SC epoch without
        // discarding any translated RAM code.
        if (invalidate_reservations && impl_->ram_sync) {
            impl_->ram_sync->reservation_epoch.fetch_add(1, std::memory_order_acq_rel);
        }
        return;
    }
    // A different DBT handle may already have invalidated shared guest code.
    // Such an epoch change cannot be range-attributed locally, so conservatively
    // retire this handle's translations before considering the new write.
    if (impl_->ram_sync) {
        const auto current_epoch =
                impl_->ram_sync->code_epoch.load(std::memory_order_acquire);
        if (impl_->observed_code_epoch != current_epoch) {
            impl_->cache_generation.fetch_add(1, std::memory_order_acq_rel);
            impl_->cache.clear();
            impl_->cache_starts.clear();
            impl_->block_entry_counts.clear();
            impl_->translated_code_ranges_dirty = true;
            impl_->clear_region("shared-code-epoch-changed-before-invalidation");
            impl_->observed_code_epoch = current_epoch;
        }
    }
    const bool measure_invalidation = dbt_timing_enabled();
    const auto invalidation_start = measure_invalidation
            ? std::chrono::steady_clock::now() : std::chrono::steady_clock::time_point{};
    if (invalidate_reservations && dbt_timing_enabled()) {
        dbt_timing_stats().external_invalidations.fetch_add(1, std::memory_order_relaxed);
    }
    if (invalidate_reservations && impl_->ram_sync) {
        impl_->ram_sync->reservation_epoch.fetch_add(1, std::memory_order_acq_rel);
    }
    const auto end = size > std::numeric_limits<std::uint64_t>::max() - address
            ? std::numeric_limits<std::uint64_t>::max() : address + size;
    const auto cached_blocks_before = impl_->cache.size();
    const auto cached_regions_before = impl_->regions.size();
    std::unordered_set<std::uint64_t> invalidated_starts;
    // A decoded block contains at most max_block_instructions * 4 bytes. Start
    // the ordered lookup one maximum block span before the write so no overlapping
    // block can be skipped, then inspect only starts before the write's end.
    constexpr std::uint64_t max_block_span =
            static_cast<std::uint64_t>(Rv64Dbt::max_block_instructions) * 4U;
    const auto first_possible_start = address > max_block_span
            ? address - max_block_span : 0U;
    for (auto start = impl_->cache_starts.lower_bound(first_possible_start);
            start != impl_->cache_starts.end() && *start < end;) {
        const auto block_start = *start;
        const auto cached = impl_->cache.find(block_start);
        if (cached == impl_->cache.end()) {
            start = impl_->cache_starts.erase(start);
            continue;
        }
        const auto& block = cached->second;
        const auto block_size = block.byte_size;
        const auto block_end = block_size > std::numeric_limits<std::uint64_t>::max() - block_start
                ? std::numeric_limits<std::uint64_t>::max() : block_start + block_size;
        const bool overlaps_translated_bytes = address < block_end && block_start < end;
        const auto fault_pc = block.fault_pc;
        const auto fault_end = fault_pc > std::numeric_limits<std::uint64_t>::max() - 4U
                ? std::numeric_limits<std::uint64_t>::max() : fault_pc + 4U;
        // Fault blocks retain up to four bytes at the fault site for decode retry.
        // Match that complete protected range, not only its first byte.
        const bool overlaps_fault_site = (block.fault || block.interpreter_required)
                && address < fault_end && fault_pc < end;
        if (overlaps_translated_bytes || overlaps_fault_site) {
            invalidated_starts.insert(block_start);
            impl_->cache.erase(cached);
            impl_->block_entry_counts.erase(block_start);
            start = impl_->cache_starts.erase(start);
            impl_->translated_code_ranges_dirty = true;
            if (dbt_timing_enabled()) {
                dbt_timing_stats().invalidated_blocks.fetch_add(1, std::memory_order_relaxed);
            }
        } else {
            ++start;
        }
    }

    // Data-only writes are overwhelmingly common during firmware execution.
    // They still invalidate LR/SC reservations, but must not churn the JIT cache,
    // advance the shared code epoch, or rebase every compiled region.
    if (invalidated_starts.empty()) {
        // With a single DBT handle, this is a data-only write and no code epoch
        // needs to change. If another handle shares the RAM, advance the shared
        // epoch so that handle conservatively retires any translations we cannot
        // inspect from this instance.
        if (impl_->ram_sync
                && impl_->ram_sync->attached_handles.load(std::memory_order_acquire) > 1) {
            const auto previous_epoch =
                    impl_->ram_sync->code_epoch.fetch_add(1, std::memory_order_acq_rel);
            if (impl_->observed_code_epoch != previous_epoch) {
                impl_->cache_generation.fetch_add(1, std::memory_order_acq_rel);
                impl_->cache.clear();
                impl_->cache_starts.clear();
                impl_->block_entry_counts.clear();
                impl_->translated_code_ranges_dirty = true;
                impl_->clear_region("shared-code-epoch-changed-during-invalidation");
            }
            impl_->observed_code_epoch = previous_epoch + 1;
        }
        if (measure_invalidation) {
            dbt_timing_add(dbt_timing_stats().invalidation_ns,
                    std::chrono::steady_clock::now() - invalidation_start);
        }
        return;
    }
    impl_->cache_generation.fetch_add(1, std::memory_order_acq_rel);
    if (impl_->ram_sync) {
        const auto previous_epoch =
                impl_->ram_sync->code_epoch.fetch_add(1, std::memory_order_acq_rel);
        if (impl_->observed_code_epoch != previous_epoch) {
            // Another handle changed shared code while this range was being
            // examined. The local overlap set is no longer sufficient.
            impl_->cache.clear();
            impl_->cache_starts.clear();
            impl_->block_entry_counts.clear();
            impl_->translated_code_ranges_dirty = true;
            impl_->clear_region("shared-code-epoch-changed-during-invalidation");
        }
        impl_->observed_code_epoch = previous_epoch + 1;
    }

    // A compiled ORC region owns code for every block in block_starts.
    // Retire only regions that contain a block affected by this write.
    const auto invalidated_block_count = invalidated_starts.size();
    std::size_t discarded_regions = 0;
    if (!invalidated_starts.empty()) {
        for (auto iterator = impl_->regions.begin(); iterator != impl_->regions.end();) {
            const auto& starts = (*iterator)->block_starts;
            const bool affected = std::any_of(starts.begin(), starts.end(),
                    [&](std::uint64_t start) { return invalidated_starts.contains(start); });
            if (affected) {
                if (dbt_timing_enabled()) {
                    dbt_timing_stats().invalidated_regions.fetch_add(1, std::memory_order_relaxed);
                }
                iterator = impl_->discard_region(iterator, "range-invalidation");
                ++discarded_regions;
            } else {
                ++iterator;
            }
        }
    }

    // Unaffected regions remain valid; rebase them to this generation so
    // pending old-generation jobs are rejected without permanently disabling
    // future Tier-2 scheduling for these regions.
    const auto surviving_epoch = impl_->ram_sync
            ? impl_->ram_sync->code_epoch.load(std::memory_order_acquire)
            : impl_->observed_code_epoch;
    const auto surviving_generation =
            impl_->cache_generation.load(std::memory_order_acquire);
    for (auto& region : impl_->regions) {
        region->code_epoch = surviving_epoch;
        region->generation = surviving_generation;
        region->tier2_requested = false;
    }

    if (impl_->trace_regions) {
        std::fprintf(stderr,
                "[rv64-dbt] invalidate-range source=%s begin=0x%016llx end=0x%016llx size=%llu "
                "blocks-before=%zu blocks-hit=%zu regions-before=%zu regions-discarded=%zu\n",
                invalidate_reservations ? "external" : "internal",
                static_cast<unsigned long long>(address),
                static_cast<unsigned long long>(end),
                static_cast<unsigned long long>(size), cached_blocks_before,
                invalidated_block_count, cached_regions_before, discarded_regions);
    }
    if (measure_invalidation) {
        dbt_timing_add(dbt_timing_stats().invalidation_ns,
                std::chrono::steady_clock::now() - invalidation_start);
    }
}

void Rv64Dbt::invalidate_code_translations() {
    std::lock_guard<std::mutex> lock(impl_->run_mutex);
    // Scheduler/cache maintenance is not a guest memory write and must not
    // spuriously invalidate a reservation established by LR.D/LR.W.
    impl_->cache_generation.fetch_add(1, std::memory_order_acq_rel);
    impl_->cache.clear();
    impl_->cache_starts.clear();
    impl_->block_entry_counts.clear();
    impl_->translated_code_ranges_dirty = true;
    impl_->clear_region("translation-invalidation");
}

void Rv64Dbt::invalidate_all() {
    std::lock_guard<std::mutex> lock(impl_->run_mutex);
    if (impl_->ram_sync) {
        impl_->ram_sync->reservation_epoch.fetch_add(1, std::memory_order_acq_rel);
        impl_->observed_code_epoch =
                impl_->ram_sync->code_epoch.fetch_add(1, std::memory_order_acq_rel) + 1;
    }
    impl_->cache_generation.fetch_add(1, std::memory_order_acq_rel);
    impl_->cache.clear();
    impl_->cache_starts.clear();
    impl_->block_entry_counts.clear();
    impl_->translated_code_ranges_dirty = true;
    impl_->clear_region("translation-invalidation");
}

std::size_t Rv64Dbt::cached_blocks() const noexcept {
    return impl_->cache.size();
}

std::size_t Rv64Dbt::cached_region_count() const noexcept {
    return impl_->regions.size();
}

std::uint64_t Rv64Dbt::region_build_count() const noexcept {
    return impl_->region_id.load(std::memory_order_relaxed);
}

const std::string& Rv64Dbt::host_triple() const noexcept {
    return impl_->triple;
}

} // namespace mineriscraft::dbt
