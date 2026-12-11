#include "mineriscraft/rv64_dbt.hpp"
#include <llvm/ExecutionEngine/Orc/LLJIT.h>
#include <llvm/ExecutionEngine/Orc/ObjectTransformLayer.h>
#include <llvm/ExecutionEngine/Orc/ThreadSafeModule.h>
#include <llvm/IR/BasicBlock.h>
#include <llvm/IR/Constants.h>
#include <llvm/IR/DerivedTypes.h>
#include <llvm/IR/IRBuilder.h>
#include <llvm/IR/LLVMContext.h>
#include <llvm/IR/Module.h>
#include <llvm/Passes/PassBuilder.h>
#include <llvm/Support/Error.h>
#include <llvm/Support/MemoryBuffer.h>
#include <llvm/Support/raw_ostream.h>
#include <llvm/TargetParser/Host.h>
#include <llvm/Support/TargetSelect.h>
#include <array>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <stdexcept>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>
namespace mineriscraft::dbt {
namespace {
using BlockFn=std::uint64_t(*)(CpuState*);
using DispatcherFn=void(*)(CpuState*,std::uint64_t);
std::string error_text(llvm::Error e){return llvm::toString(std::move(e));}
std::int64_t sext(std::uint64_t v,unsigned bits){const unsigned n=64U-bits;return static_cast<std::int64_t>(v<<n)>>n;}
std::uint32_t fetch32(const CpuState& s,std::uint64_t pc){
 if(pc<s.ram_base||pc-s.ram_base>s.ram_size||s.ram_size-(pc-s.ram_base)<4)throw std::runtime_error("instruction fetch outside RAM");
 const auto o=static_cast<std::size_t>(pc-s.ram_base);
 return std::uint32_t(s.ram[o])|(std::uint32_t(s.ram[o+1])<<8)|(std::uint32_t(s.ram[o+2])<<16)|(std::uint32_t(s.ram[o+3])<<24);
}
std::int64_t imm_i(std::uint32_t x){return sext(x>>20,12);}
std::int64_t imm_b(std::uint32_t x){return sext((((x>>31)&1U)<<12)|(((x>>7)&1U)<<11)|(((x>>25)&0x3fU)<<5)|(((x>>8)&0xfU)<<1),13);}
std::int64_t imm_j(std::uint32_t x){return sext((((x>>31)&1U)<<20)|(((x>>12)&0xffU)<<12)|(((x>>20)&1U)<<11)|(((x>>21)&0x3ffU)<<1),21);}
llvm::Value* field_ptr(llvm::IRBuilder<>& b,llvm::Value* s,llvm::Type* i8,std::size_t off){
 return b.CreateInBoundsGEP(i8,s,llvm::ConstantInt::get(llvm::Type::getInt64Ty(b.getContext()),off));
}
llvm::Value* load64(llvm::IRBuilder<>& b,llvm::Value* s,llvm::Type* i8,llvm::Type* i64,std::size_t off){
 return b.CreateLoad(i64,b.CreateBitCast(field_ptr(b,s,i8,off),llvm::PointerType::getUnqual(b.getContext())));
}
void store64(llvm::IRBuilder<>& b,llvm::Value* s,llvm::Type* i8,llvm::Type* i64,std::size_t off,llvm::Value* v){
 b.CreateStore(v,b.CreateBitCast(field_ptr(b,s,i8,off),llvm::PointerType::getUnqual(b.getContext())));
}
}
struct Rv64Dbt::Impl {
 struct Block{BlockFn fn{};std::uint64_t count{};std::string symbol;};
 std::unique_ptr<llvm::orc::LLJIT> jit;
 std::unordered_map<std::uint64_t,Block> cache;
 std::string triple;
 std::string dump_directory;
 std::uint64_t symbol_id{};
 std::uint64_t dispatcher_id{};
 DispatcherFn dispatcher{};
 Impl(){
  if(llvm::InitializeNativeTarget()||llvm::InitializeNativeTargetAsmPrinter()||llvm::InitializeNativeTargetAsmParser())throw std::runtime_error("LLVM host target init failed");
  auto j=llvm::orc::LLJITBuilder().create();if(!j)throw std::runtime_error("LLJIT creation failed: "+error_text(j.takeError()));
  jit=std::move(*j);triple=llvm::sys::getDefaultTargetTriple();
  if(const auto* dir=std::getenv("MINE_RV64_DBT_DUMP_DIR");dir&&*dir){
   dump_directory=dir;std::filesystem::create_directories(dump_directory);
   auto object_id=std::make_shared<std::uint64_t>(0);const auto output_dir=dump_directory;
   jit->getObjTransformLayer().setTransform([object_id,output_dir](std::unique_ptr<llvm::MemoryBuffer> object){
    const auto path=output_dir+"/jit-"+std::to_string((*object_id)++)+".o";
    std::ofstream out(path,std::ios::binary);
    if(out)out.write(object->getBufferStart(),static_cast<std::streamsize>(object->getBufferSize()));
    return std::move(object);
   });
  }
 }
 Block compile(const CpuState& s){
  const auto start=s.pc;std::vector<std::uint32_t> insns;insns.reserve(Rv64Dbt::max_block_instructions);auto scan=start;
  while(insns.size()<Rv64Dbt::max_block_instructions){
   const auto x=fetch32(s,scan);if((x&3U)!=3U)throw std::runtime_error("RV64C is not implemented");
   const auto op=x&0x7fU;if(op!=0x13U&&op!=0x33U&&op!=0x37U&&op!=0x17U&&op!=0x63U&&op!=0x6fU&&op!=0x67U)throw std::runtime_error("unsupported RV64 instruction "+std::to_string(x));
   insns.push_back(x);scan+=4;if(op==0x63U||op==0x6fU||op==0x67U)break;
  }
  auto owner=std::make_unique<llvm::LLVMContext>();auto& c=*owner;
  auto m=std::make_unique<llvm::Module>("rv64_tb",c);m->setDataLayout(jit->getDataLayout());m->setTargetTriple(triple);
  auto* i8=llvm::Type::getInt8Ty(c);auto* i64=llvm::Type::getInt64Ty(c);auto* ptr=llvm::PointerType::getUnqual(c);
  auto* ft=llvm::FunctionType::get(i64,{ptr},false);const auto name="rv64_tb_"+std::to_string(symbol_id++);
  auto* f=llvm::Function::Create(ft,llvm::Function::ExternalLinkage,name,m.get());auto* arg=f->getArg(0);
  auto* entry=llvm::BasicBlock::Create(c,"entry",f);llvm::IRBuilder<> b(entry);
  std::array<llvm::Value*,32> r{};r[0]=llvm::ConstantInt::get(i64,0);
  for(unsigned n=1;n<32;++n)r[n]=load64(b,arg,i8,i64,offsetof(CpuState,x)+n*8);
  auto ci=[&](std::uint64_t v)->llvm::Constant*{return llvm::ConstantInt::get(i64,v);};
  std::uint64_t pc=start;llvm::Value* next=nullptr;
  for(auto x:insns){
   const unsigned op=x&0x7fU,rd=(x>>7)&31U,f3=(x>>12)&7U,a=(x>>15)&31U,z=(x>>20)&31U,f7=x>>25;
   auto* lhs=r[a];auto* rhs=r[z];
   if(op==0x13U){
    const auto imm=static_cast<std::uint64_t>(imm_i(x));llvm::Value* v=nullptr;
    switch(f3){case 0:v=b.CreateAdd(lhs,ci(imm));break;case 4:v=b.CreateXor(lhs,ci(imm));break;case 6:v=b.CreateOr(lhs,ci(imm));break;case 7:v=b.CreateAnd(lhs,ci(imm));break;
     case 1:if(f7)throw std::runtime_error("invalid SLLI");v=b.CreateShl(lhs,ci(imm&63));break;
     case 5:if(f7==0)v=b.CreateLShr(lhs,ci(imm&63));else if(f7==0x20)v=b.CreateAShr(lhs,ci(imm&63));else throw std::runtime_error("invalid right shift immediate");break;
     default:throw std::runtime_error("unsupported OP-IMM");}
    if(rd)r[rd]=v;
   }else if(op==0x33U){
    llvm::Value* v=nullptr;switch(f3){case 0:if(f7==0)v=b.CreateAdd(lhs,rhs);else if(f7==0x20)v=b.CreateSub(lhs,rhs);break;
     case 4:if(f7==0)v=b.CreateXor(lhs,rhs);break;case 6:if(f7==0)v=b.CreateOr(lhs,rhs);break;case 7:if(f7==0)v=b.CreateAnd(lhs,rhs);break;
     case 1:if(f7==0)v=b.CreateShl(lhs,b.CreateAnd(rhs,ci(63)));break;
     case 5:if(f7==0)v=b.CreateLShr(lhs,b.CreateAnd(rhs,ci(63)));else if(f7==0x20)v=b.CreateAShr(lhs,b.CreateAnd(rhs,ci(63)));break;default:break;}
    if(!v)throw std::runtime_error("unsupported OP encoding");if(rd)r[rd]=v;
   }else if(op==0x37U){const auto u=static_cast<std::int32_t>(x&0xfffff000U);if(rd)r[rd]=ci(static_cast<std::uint64_t>(static_cast<std::int64_t>(u)));
   }else if(op==0x17U){const auto u=static_cast<std::int32_t>(x&0xfffff000U);if(rd)r[rd]=ci(pc+static_cast<std::int64_t>(u));
   }else if(op==0x6fU){if(rd)r[rd]=ci(pc+4);next=ci(pc+imm_j(x));pc+=4;break;
   }else if(op==0x67U){if(f3)throw std::runtime_error("unsupported JALR funct3");if(rd)r[rd]=ci(pc+4);next=b.CreateAnd(b.CreateAdd(lhs,ci(static_cast<std::uint64_t>(imm_i(x)))),ci(~std::uint64_t{1}));pc+=4;break;
   }else if(op==0x63U){
    llvm::Value* cond=nullptr;switch(f3){case 0:cond=b.CreateICmpEQ(lhs,rhs);break;case 1:cond=b.CreateICmpNE(lhs,rhs);break;case 4:cond=b.CreateICmpSLT(lhs,rhs);break;case 5:cond=b.CreateICmpSGE(lhs,rhs);break;case 6:cond=b.CreateICmpULT(lhs,rhs);break;case 7:cond=b.CreateICmpUGE(lhs,rhs);break;default:throw std::runtime_error("unsupported branch funct3");}
    next=b.CreateSelect(cond,ci(pc+imm_b(x)),ci(pc+4));pc+=4;break;
   }
   pc+=4;
  }
  if(!next)next=ci(pc);
  for(unsigned n=1;n<32;++n)store64(b,arg,i8,i64,offsetof(CpuState,x)+n*8,r[n]);
  store64(b,arg,i8,i64,offsetof(CpuState,x),ci(0));store64(b,arg,i8,i64,offsetof(CpuState,pc),next);
  store64(b,arg,i8,i64,offsetof(CpuState,retired),b.CreateAdd(load64(b,arg,i8,i64,offsetof(CpuState,retired)),ci(insns.size())));
  b.CreateRet(ci(insns.size()));
  llvm::LoopAnalysisManager lam;llvm::FunctionAnalysisManager fam;llvm::CGSCCAnalysisManager cgam;llvm::ModuleAnalysisManager mam;
  llvm::PassBuilder pb;pb.registerModuleAnalyses(mam);pb.registerCGSCCAnalyses(cgam);pb.registerFunctionAnalyses(fam);pb.registerLoopAnalyses(lam);pb.crossRegisterProxies(lam,fam,cgam,mam);
  if(!dump_directory.empty()){
   std::error_code ec;llvm::raw_fd_ostream ir(dump_directory+"/"+name+".pre.ll",ec);
   if(!ec){m->print(ir,nullptr);ir.flush();}
  }
  auto pipeline=pb.buildPerModuleDefaultPipeline(llvm::OptimizationLevel::O2);pipeline.run(*m,mam);
  if(!dump_directory.empty()){
   std::error_code ec;llvm::raw_fd_ostream ir(dump_directory+"/"+name+".opt.ll",ec);
   if(!ec){m->print(ir,nullptr);ir.flush();}
  }
  llvm::orc::ThreadSafeContext tsc(std::move(owner));
  if(auto e=jit->addIRModule(llvm::orc::ThreadSafeModule(std::move(m),std::move(tsc))))throw std::runtime_error("ORC add module failed: "+error_text(std::move(e)));
  auto sym=jit->lookup(name);if(!sym)throw std::runtime_error("ORC lookup failed: "+error_text(sym.takeError()));
  return {sym->toPtr<BlockFn>(),static_cast<std::uint64_t>(insns.size()),name};
 }
 void rebuild_dispatcher(){
  auto owner=std::make_unique<llvm::LLVMContext>();auto& c=*owner;
  auto m=std::make_unique<llvm::Module>("rv64_dispatch",c);m->setDataLayout(jit->getDataLayout());m->setTargetTriple(triple);
  auto* i64=llvm::Type::getInt64Ty(c);auto* ptr=llvm::PointerType::getUnqual(c);
  auto* dispatcher_type=llvm::FunctionType::get(llvm::Type::getVoidTy(c),{ptr,i64},false);
  const auto name="rv64_dispatch_"+std::to_string(dispatcher_id++);
  auto* fn=llvm::Function::Create(dispatcher_type,llvm::Function::ExternalLinkage,name,m.get());
  auto arg=fn->arg_begin();llvm::Value* state=&*arg++;llvm::Value* target=&*arg;
  auto* entry=llvm::BasicBlock::Create(c,"entry",fn);
  auto* loop=llvm::BasicBlock::Create(c,"dispatch.loop",fn);
  auto* select=llvm::BasicBlock::Create(c,"dispatch.select",fn);
  auto* done=llvm::BasicBlock::Create(c,"dispatch.done",fn);
  llvm::IRBuilder<> b(entry);b.CreateBr(loop);
  b.SetInsertPoint(loop);
  auto* retired=load64(b,state,llvm::Type::getInt8Ty(c),i64,offsetof(CpuState,retired));
  b.CreateCondBr(b.CreateICmpUGE(retired,target),done,select);
  b.SetInsertPoint(select);
  auto* pc=load64(b,state,llvm::Type::getInt8Ty(c),i64,offsetof(CpuState,pc));
  auto* sw=b.CreateSwitch(pc,done,static_cast<unsigned>(cache.size()));
  auto* block_type=llvm::FunctionType::get(i64,{ptr},false);
  for(const auto& item:cache){
   const auto guest_pc=item.first;const auto& block=item.second;
   auto* body=llvm::BasicBlock::Create(c,"block."+std::to_string(guest_pc),fn);
   sw->addCase(llvm::ConstantInt::get(i64,guest_pc),body);
   b.SetInsertPoint(body);
   auto* current_retired=load64(b,state,llvm::Type::getInt8Ty(c),i64,offsetof(CpuState,retired));
   auto* remaining=b.CreateSub(target,current_retired);
   auto* enough=b.CreateICmpUGE(remaining,llvm::ConstantInt::get(i64,block.count));
   auto* execute=llvm::BasicBlock::Create(c,"execute."+std::to_string(guest_pc),fn);
   b.CreateCondBr(enough,execute,done);
   b.SetInsertPoint(execute);
   auto* callee=llvm::Function::Create(block_type,llvm::Function::ExternalLinkage,block.symbol,m.get());
   b.CreateCall(callee,{state});
   b.CreateBr(loop);
  }
  b.SetInsertPoint(done);b.CreateRetVoid();
  llvm::orc::ThreadSafeContext tsc(std::move(owner));
  if(auto e=jit->addIRModule(llvm::orc::ThreadSafeModule(std::move(m),std::move(tsc))))
   throw std::runtime_error("ORC dispatcher add module failed: "+error_text(std::move(e)));
  auto sym=jit->lookup(name);if(!sym)throw std::runtime_error("ORC dispatcher lookup failed: "+error_text(sym.takeError()));
  dispatcher=sym->toPtr<DispatcherFn>();
 }
};
Rv64Dbt::Rv64Dbt():impl_(std::make_unique<Impl>()){} Rv64Dbt::~Rv64Dbt()=default;
Rv64Dbt::Rv64Dbt(Rv64Dbt&&) noexcept=default;Rv64Dbt& Rv64Dbt::operator=(Rv64Dbt&&) noexcept=default;
std::uint64_t Rv64Dbt::run(CpuState& s,std::uint64_t count){
 if(!count)return 0;if(!s.ram||!s.ram_size)throw std::invalid_argument("guest RAM is not configured");
 if(count>UINT64_MAX-s.retired)throw std::overflow_error("retired counter overflow");const auto target=s.retired+count;
 while(s.retired<target){
  auto it=impl_->cache.find(s.pc);
  if(it==impl_->cache.end()){
   auto block=impl_->compile(s);impl_->cache.emplace(s.pc,std::move(block));impl_->rebuild_dispatcher();
   it=impl_->cache.find(s.pc);
  }
  if(it->second.count>target-s.retired)throw std::invalid_argument("budget ends inside translation block");
  const auto before=s.retired;
  impl_->dispatcher(&s,target);
  if(s.x[0]!=0)throw std::runtime_error("translation block corrupted x0");
  if(s.retired==before)throw std::runtime_error("native dispatcher made no progress");
 }
 return count;
}
void Rv64Dbt::invalidate_all(){impl_->cache.clear();impl_->dispatcher=nullptr;}
std::size_t Rv64Dbt::cached_blocks()const noexcept{return impl_->cache.size();}
const std::string& Rv64Dbt::host_triple()const noexcept{return impl_->triple;}
} // namespace mineriscraft::dbt
