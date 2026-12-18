#include "mineriscraft/rv64_dbt.hpp"
#include <chrono>
#include <cstdint>
#include <cstdlib>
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
    for (unsigned i = 0; i < 4; ++i) ram[off + i] = static_cast<std::uint8_t>(v >> (i * 8U));
}

void put16(std::vector<std::uint8_t>& ram, std::size_t off, std::uint16_t v) {
    ram[off] = static_cast<std::uint8_t>(v);
    ram[off + 1] = static_cast<std::uint8_t>(v >> 8U);
}

std::uint32_t enc_i(unsigned imm, unsigned rs1, unsigned funct3, unsigned rd, unsigned opcode = 0x13) {
    return ((imm & 0xfffU) << 20U) | (rs1 << 15U) | (funct3 << 12U) | (rd << 7U) | opcode;
}
std::uint32_t enc_r(unsigned funct7, unsigned rs2, unsigned rs1, unsigned funct3, unsigned rd) {
    return (funct7 << 25U) | (rs2 << 20U) | (rs1 << 15U) | (funct3 << 12U) | (rd << 7U) | 0x33U;
}
std::uint32_t enc_s(int imm, unsigned rs1, unsigned rs2, unsigned funct3) {
    const auto u = static_cast<std::uint32_t>(imm) & 0xfffU;
    return (((u >> 5U) & 0x7fU) << 25U) | (rs2 << 20U) | (rs1 << 15U)
            | (funct3 << 12U) | ((u & 0x1fU) << 7U) | 0x23U;
}

std::uint32_t enc_b(int imm, unsigned rs2, unsigned rs1, unsigned funct3) {
    const auto u = static_cast<std::uint32_t>(imm) & 0x1fffU;
    return (((u >> 12U) & 1U) << 31U) | (((u >> 5U) & 0x3fU) << 25U) |
           (rs2 << 20U) | (rs1 << 15U) | (funct3 << 12U) |
           (((u >> 1U) & 0xfU) << 8U) | (((u >> 11U) & 1U) << 7U) | 0x63U;
}

std::uint32_t enc_j(int imm, unsigned rd = 0) {
    const auto u = static_cast<std::uint32_t>(imm) & 0x1fffffU;
    return (((u >> 20U) & 1U) << 31U) | (((u >> 1U) & 0x3ffU) << 21U)
            | (((u >> 11U) & 1U) << 20U) | (((u >> 12U) & 0xffU) << 12U)
            | (rd << 7U) | 0x6fU;
}

void run_exact(Rv64Dbt& dbt, CpuState& s, std::uint64_t count, std::uint64_t batch) {
    const auto start = s.retired;
    while (s.retired - start < count) {
        const auto remain = count - (s.retired - start);
        const auto request = remain < batch ? remain : batch;
        const auto executed = dbt.run(s, request);
        if (!executed && !s.halted) {
            throw std::runtime_error("DBT returned zero instructions during benchmark");
        }
    }
    if (s.retired - start != count) throw std::runtime_error("retired count mismatch");
}

void build_compressed(std::vector<std::uint8_t>& ram) {
    // Three RV64C ADDI instructions and a compressed backward jump.
    put16(ram, 0, 0x0085U); // C.ADDI x1,1
    put16(ram, 2, 0x0105U); // C.ADDI x2,1
    put16(ram, 4, 0x0185U); // C.ADDI x3,1
    put16(ram, 6, 0xbfedU); // C.J -6
}

void build_mixed(std::vector<std::uint8_t>& ram) {
    const std::uint32_t code[] = {
        enc_i(1, 1, 0, 1),                         // addi x1,x1,1
        enc_i(3, 1, 0, 2),                         // addi x2,x1,3
        enc_r(0, 1, 2, 4, 3),                     // xor x3,x2,x1
        enc_i(2, 3, 1, 4),                         // slli x4,x3,2
        enc_r(0, 2, 4, 0, 5),                     // add x5,x4,x2
        enc_i(1, 5, 5, 6),                         // srli x6,x5,1
        enc_r(0, 3, 6, 7, 7),                     // and x7,x6,x3
        enc_r(0, 1, 7, 6, 8),                     // or x8,x7,x1
        enc_r(0x20, 2, 8, 0, 9),                  // sub x9,x8,x2
        enc_i(7, 9, 0, 10),                        // addi x10,x9,7
        enc_r(0, 5, 10, 4, 11),                   // xor x11,x10,x5
        enc_i(1, 11, 1, 12),                       // slli x12,x11,1
        enc_r(0, 6, 12, 0, 13),                   // add x13,x12,x6
        enc_i(0xfff, 31, 0, 31),                   // addi x31,x31,-1
        enc_i(5, 13, 0, 14),                       // addi x14,x13,5
        enc_b(-60, 0, 31, 1)                       // bne x31,x0,-60
    };
    for (std::size_t i = 0; i < sizeof(code) / sizeof(code[0]); ++i) put32(ram, i * 4, code[i]);
}

void build_memory(std::vector<std::uint8_t>& ram) {
    const std::uint32_t code[] = {
        enc_i(1, 1, 0, 1),             // ADDI x1,x1,1
        enc_s(0, 10, 1, 3),            // SD x1,0(x10)
        enc_i(0, 10, 3, 2, 0x03),      // LD x2,0(x10)
        enc_i(1, 3, 0, 3),             // ADDI x3,x3,1
        enc_i(0xfff, 31, 0, 31),       // ADDI x31,x31,-1
        enc_b(-20, 0, 31, 1)           // BNE x31,x0,loop
    };
    for (std::size_t i = 0; i < sizeof(code) / sizeof(code[0]); ++i)
        put32(ram, i * 4U, code[i]);
}

void build_region(std::vector<std::uint8_t>& ram) {
    // Three cached guest blocks form a loop with a conditional diamond.
    // Both branch successors jump back to the entry, forcing cross-block
    // register PHIs in the generated native region.
    put32(ram, 0, enc_i(1, 1, 0, 1));       // addi x1,x1,1
    put32(ram, 4, enc_i(0xfff, 31, 0, 31)); // addi x31,x31,-1
    put32(ram, 8, enc_b(12, 0, 31, 1));    // bne x31,x0,+12
    put32(ram, 12, enc_i(3, 1, 0, 2));     // fallthrough: addi x2,x1,3
    put32(ram, 16, enc_j(-16));            // jal x0,entry
    put32(ram, 20, enc_i(5, 1, 0, 2));     // taken: addi x2,x1,5
    put32(ram, 24, enc_j(-24));            // jal x0,entry
}


void build_m(std::vector<std::uint8_t>& ram) {
    const std::uint32_t code[] = {
        enc_r(1, 2, 1, 0, 19),  // MUL
        enc_r(1, 4, 3, 1, 20),  // MULH
        enc_r(1, 6, 5, 2, 21),  // MULHSU
        enc_r(1, 8, 7, 3, 22),  // MULHU
        enc_r(1, 10, 9, 4, 23), // DIV
        enc_r(1, 12, 11, 5, 24),// DIVU
        enc_r(1, 14, 13, 6, 25),// REM
        enc_r(1, 16, 15, 7, 26),// REMU
        enc_r(1, 2, 1, 0, 27) | 0x08U, // MULW (opcode 0x3b)
        enc_r(1, 4, 3, 4, 28) | 0x08U, // DIVW
        enc_r(1, 6, 5, 5, 29) | 0x08U, // DIVUW
        enc_r(1, 8, 7, 6, 30) | 0x08U, // REMW
        enc_r(1, 10, 9, 7, 31) | 0x08U,// REMUW
        enc_i(0xfff, 18, 0, 18),             // ADDI x18,x18,-1
        enc_b(-56, 0, 18, 1)                 // BNE x18,x0,entry
    };
    for (std::size_t i = 0; i < sizeof(code) / sizeof(code[0]); ++i)
        put32(ram, i * 4, code[i]);
}

void build_m_multiply(std::vector<std::uint8_t>& ram) {
    const std::uint32_t code[] = {
        enc_r(1, 2, 1, 0, 19),  // MUL
        enc_r(1, 4, 3, 1, 20),  // MULH
        enc_r(1, 6, 5, 2, 21),  // MULHSU
        enc_r(1, 8, 7, 3, 22),  // MULHU
        enc_r(1, 2, 1, 0, 27) | 0x08U, // MULW
        enc_i(0xfff, 18, 0, 18),
        enc_b(-24, 0, 18, 1)
    };
    for (std::size_t i = 0; i < sizeof(code) / sizeof(code[0]); ++i)
        put32(ram, i * 4, code[i]);
}

void build_m_multiply_paired(std::vector<std::uint8_t>& ram) {
    const std::uint32_t code[] = {
        enc_r(1, 2, 1, 1, 19),  // MULH x19,x1,x2
        enc_r(1, 2, 1, 0, 20),  // MUL  x20,x1,x2
        enc_r(1, 4, 3, 2, 21),  // MULHSU x21,x3,x4
        enc_r(1, 4, 3, 0, 22),  // MUL    x22,x3,x4
        enc_r(1, 6, 5, 3, 23),  // MULHU  x23,x5,x6
        enc_r(1, 6, 5, 0, 24),  // MUL    x24,x5,x6
        enc_i(0xfff, 18, 0, 18),
        enc_b(-28, 0, 18, 1)
    };
    for (std::size_t i = 0; i < sizeof(code) / sizeof(code[0]); ++i)
        put32(ram, i * 4, code[i]);
}

void build_m_multiply_separate(std::vector<std::uint8_t>& ram) {
    const std::uint32_t code[] = {
        enc_r(1, 2, 1, 1, 19),  // MULH x19,x1,x2
        enc_r(1, 4, 3, 0, 20),  // MUL  x20,x3,x4 (different operands)
        enc_r(1, 4, 3, 2, 21),  // MULHSU x21,x3,x4
        enc_r(1, 6, 5, 0, 22),  // MUL    x22,x5,x6 (different operands)
        enc_r(1, 6, 5, 3, 23),  // MULHU x23,x5,x6
        enc_r(1, 8, 7, 0, 24),  // MUL   x24,x7,x8 (different operands)
        enc_i(0xfff, 18, 0, 18),
        enc_b(-28, 0, 18, 1)
    };
    for (std::size_t i = 0; i < sizeof(code) / sizeof(code[0]); ++i)
        put32(ram, i * 4, code[i]);
}

void build_m_divrem(std::vector<std::uint8_t>& ram) {
    const std::uint32_t code[] = {
        enc_r(1, 10, 9, 4, 23), // DIV
        enc_r(1, 12, 11, 5, 24),// DIVU
        enc_r(1, 14, 13, 6, 25),// REM
        enc_r(1, 16, 15, 7, 26),// REMU
        enc_r(1, 4, 3, 4, 28) | 0x08U, // DIVW
        enc_r(1, 6, 5, 5, 29) | 0x08U, // DIVUW
        enc_r(1, 8, 7, 6, 30) | 0x08U, // REMW
        enc_r(1, 10, 9, 7, 31) | 0x08U,// REMUW
        enc_i(0xfff, 18, 0, 18),
        enc_b(-36, 0, 18, 1)
    };
    for (std::size_t i = 0; i < sizeof(code) / sizeof(code[0]); ++i)
        put32(ram, i * 4, code[i]);
}


void build_m_divrem_paired(std::vector<std::uint8_t>& ram) {
    const std::uint32_t code[] = {
        enc_r(1, 10, 9, 4, 23), // DIV x23,x9,x10
        enc_r(1, 10, 9, 6, 24), // REM x24,x9,x10
        enc_r(1, 12, 11, 5, 25),// DIVU x25,x11,x12
        enc_r(1, 12, 11, 7, 26),// REMU x26,x11,x12
        enc_r(1, 4, 3, 4, 28) | 0x08U, // DIVW x28,x3,x4
        enc_r(1, 4, 3, 6, 30) | 0x08U, // REMW x30,x3,x4
        enc_r(1, 6, 5, 5, 29) | 0x08U, // DIVUW x29,x5,x6
        enc_r(1, 6, 5, 7, 31) | 0x08U, // REMUW x31,x5,x6
        enc_i(0xfff, 18, 0, 18),
        enc_b(-36, 0, 18, 1)
    };
    for (std::size_t i = 0; i < sizeof(code) / sizeof(code[0]); ++i)
        put32(ram, i * 4, code[i]);
}

void build_m_div(std::vector<std::uint8_t>& ram) {
    const std::uint32_t code[] = {
        enc_r(1, 10, 9, 4, 23), // DIV
        enc_r(1, 12, 11, 5, 24),// DIVU
        enc_r(1, 4, 3, 4, 28) | 0x08U, // DIVW
        enc_r(1, 6, 5, 5, 29) | 0x08U, // DIVUW
        enc_i(0xfff, 18, 0, 18),
        enc_b(-20, 0, 18, 1)
    };
    for (std::size_t i = 0; i < sizeof(code) / sizeof(code[0]); ++i)
        put32(ram, i * 4, code[i]);
}

void build_m_rem(std::vector<std::uint8_t>& ram) {
    const std::uint32_t code[] = {
        enc_r(1, 14, 13, 6, 25), // REM
        enc_r(1, 16, 15, 7, 26), // REMU
        enc_r(1, 8, 7, 6, 30) | 0x08U, // REMW
        enc_r(1, 10, 9, 7, 31) | 0x08U,// REMUW
        enc_i(0xfff, 18, 0, 18),
        enc_b(-20, 0, 18, 1)
    };
    for (std::size_t i = 0; i < sizeof(code) / sizeof(code[0]); ++i)
        put32(ram, i * 4, code[i]);
}

void initialize_m_inputs(CpuState& s) {
    s.x[1] = 0x0123456789abcdefULL;
    s.x[2] = 0x0fedcba987654321ULL;
    s.x[3] = 0xfedcba9876543210ULL;
    s.x[4] = 0x123456789abcdef0ULL;
    s.x[5] = 0x8000000000001234ULL;
    s.x[6] = 0x123456789abcdef0ULL;
    s.x[7] = 0xdeadbeefcafebabeULL;
    s.x[8] = 0x0123456789abcdefULL;
    s.x[9] = 0xf123456789abcdefULL;
    s.x[10] = 7;
    s.x[11] = 0xfedcba9876543210ULL;
    s.x[12] = 13;
    s.x[13] = 0x8123456789abcdefULL;
    s.x[14] = 11;
    s.x[15] = 0x7fffffffffffffffULL;
    s.x[16] = 17;
}

std::uint64_t mul_high_unsigned(std::uint64_t a, std::uint64_t b) {
    const std::uint64_t a0 = static_cast<std::uint32_t>(a), a1 = a >> 32U;
    const std::uint64_t b0 = static_cast<std::uint32_t>(b), b1 = b >> 32U;
    const std::uint64_t w0 = a0 * b0;
    const std::uint64_t t = a1 * b0 + (w0 >> 32U);
    const std::uint64_t u = a0 * b1 + static_cast<std::uint32_t>(t);
    return a1 * b1 + (t >> 32U) + (u >> 32U);
}
std::uint64_t mul_high_signed(std::uint64_t a, std::uint64_t b) {
    return mul_high_unsigned(a, b) - ((a >> 63U) ? b : 0U) - ((b >> 63U) ? a : 0U);
}
std::uint64_t mul_high_signed_unsigned(std::uint64_t a, std::uint64_t b) {
    return mul_high_unsigned(a, b) - ((a >> 63U) ? b : 0U);
}

std::uint64_t sign_extend_word(std::uint32_t value) {
    return static_cast<std::uint64_t>(static_cast<std::int64_t>(
            static_cast<std::int32_t>(value)));
}

void reference_m(CpuState& s, std::uint64_t iterations) {
    const auto mulh = mul_high_signed(s.x[3], s.x[4]);
    const auto mulhsu = mul_high_signed_unsigned(s.x[5], s.x[6]);
    const auto mulhu = mul_high_unsigned(s.x[7], s.x[8]);
    const auto divw = static_cast<std::int32_t>(s.x[3])
            / static_cast<std::int32_t>(s.x[4]);
    const auto divuw = static_cast<std::uint32_t>(s.x[5])
            / static_cast<std::uint32_t>(s.x[6]);
    const auto remw = static_cast<std::int32_t>(s.x[7])
            % static_cast<std::int32_t>(s.x[8]);
    const auto remuw = static_cast<std::uint32_t>(s.x[9])
            % static_cast<std::uint32_t>(s.x[10]);
    for (std::uint64_t i = 0; i < iterations; ++i) {
        s.x[19] = s.x[1] * s.x[2];
        s.x[20] = static_cast<std::uint64_t>(mulh);
        s.x[21] = static_cast<std::uint64_t>(mulhsu);
        s.x[22] = static_cast<std::uint64_t>(mulhu);
        s.x[23] = static_cast<std::uint64_t>(
                static_cast<std::int64_t>(s.x[9]) / static_cast<std::int64_t>(s.x[10]));
        s.x[24] = s.x[11] / s.x[12];
        s.x[25] = static_cast<std::uint64_t>(
                static_cast<std::int64_t>(s.x[13]) % static_cast<std::int64_t>(s.x[14]));
        s.x[26] = s.x[15] % s.x[16];
        s.x[27] = sign_extend_word(static_cast<std::uint32_t>(s.x[1])
                * static_cast<std::uint32_t>(s.x[2]));
        s.x[28] = sign_extend_word(static_cast<std::uint32_t>(divw));
        s.x[29] = sign_extend_word(divuw);
        s.x[30] = sign_extend_word(static_cast<std::uint32_t>(remw));
        s.x[31] = sign_extend_word(remuw);
    }
    s.x[18] -= iterations;
    s.pc = base + 60;
    s.x[0] = 0;
}

void reference_m_multiply(CpuState& s, std::uint64_t iterations) {
    const auto mulh = mul_high_signed(s.x[3], s.x[4]);
    const auto mulhsu = mul_high_signed_unsigned(s.x[5], s.x[6]);
    const auto mulhu = mul_high_unsigned(s.x[7], s.x[8]);
    for (std::uint64_t i = 0; i < iterations; ++i) {
        s.x[19] = s.x[1] * s.x[2];
        s.x[20] = static_cast<std::uint64_t>(mulh);
        s.x[21] = static_cast<std::uint64_t>(mulhsu);
        s.x[22] = static_cast<std::uint64_t>(mulhu);
        s.x[27] = sign_extend_word(static_cast<std::uint32_t>(s.x[1])
                * static_cast<std::uint32_t>(s.x[2]));
    }
    s.x[18] -= iterations;
    s.pc = base + 28;
    s.x[0] = 0;
}

void reference_m_multiply_paired(CpuState& s, std::uint64_t iterations) {
    const auto product_ss_high = mul_high_signed(s.x[1], s.x[2]);
    const auto product_ss_low = s.x[1] * s.x[2];
    const auto product_su_high = mul_high_signed_unsigned(s.x[3], s.x[4]);
    const auto product_su_low = s.x[3] * s.x[4];
    const auto product_uu_high = mul_high_unsigned(s.x[5], s.x[6]);
    const auto product_uu_low = s.x[5] * s.x[6];
    for (std::uint64_t i = 0; i < iterations; ++i) {
        s.x[19] = product_ss_high;
        s.x[20] = product_ss_low;
        s.x[21] = product_su_high;
        s.x[22] = product_su_low;
        s.x[23] = product_uu_high;
        s.x[24] = product_uu_low;
    }
    s.x[18] -= iterations;
    s.pc = base + 32;
    s.x[0] = 0;
}

void reference_m_multiply_separate(CpuState& s, std::uint64_t iterations) {
    const auto high_ss = mul_high_signed(s.x[1], s.x[2]);
    const auto high_su = mul_high_signed_unsigned(s.x[3], s.x[4]);
    const auto high_uu = mul_high_unsigned(s.x[5], s.x[6]);
    for (std::uint64_t i = 0; i < iterations; ++i) {
        s.x[19] = high_ss;
        s.x[20] = s.x[3] * s.x[4];
        s.x[21] = high_su;
        s.x[22] = s.x[5] * s.x[6];
        s.x[23] = high_uu;
        s.x[24] = s.x[7] * s.x[8];
    }
    s.x[18] -= iterations;
    s.pc = base + 32;
    s.x[0] = 0;
}

void reference_m_divrem(CpuState& s, std::uint64_t iterations) {
    const auto divw = static_cast<std::int32_t>(s.x[3])
            / static_cast<std::int32_t>(s.x[4]);
    const auto divuw = static_cast<std::uint32_t>(s.x[5])
            / static_cast<std::uint32_t>(s.x[6]);
    const auto remw = static_cast<std::int32_t>(s.x[7])
            % static_cast<std::int32_t>(s.x[8]);
    const auto remuw = static_cast<std::uint32_t>(s.x[9])
            % static_cast<std::uint32_t>(s.x[10]);
    for (std::uint64_t i = 0; i < iterations; ++i) {
        s.x[23] = static_cast<std::uint64_t>(
                static_cast<std::int64_t>(s.x[9]) / static_cast<std::int64_t>(s.x[10]));
        s.x[24] = s.x[11] / s.x[12];
        s.x[25] = static_cast<std::uint64_t>(
                static_cast<std::int64_t>(s.x[13]) % static_cast<std::int64_t>(s.x[14]));
        s.x[26] = s.x[15] % s.x[16];
        s.x[28] = sign_extend_word(static_cast<std::uint32_t>(divw));
        s.x[29] = sign_extend_word(divuw);
        s.x[30] = sign_extend_word(static_cast<std::uint32_t>(remw));
        s.x[31] = sign_extend_word(remuw);
    }
    s.x[18] -= iterations;
    s.pc = base + 40;
    s.x[0] = 0;
}


void reference_m_divrem_paired(CpuState& s, std::uint64_t iterations) {
    const auto divw = static_cast<std::int32_t>(s.x[3])
            / static_cast<std::int32_t>(s.x[4]);
    const auto remw = static_cast<std::int32_t>(s.x[3])
            % static_cast<std::int32_t>(s.x[4]);
    const auto divuw = static_cast<std::uint32_t>(s.x[5])
            / static_cast<std::uint32_t>(s.x[6]);
    const auto remuw = static_cast<std::uint32_t>(s.x[5])
            % static_cast<std::uint32_t>(s.x[6]);
    for (std::uint64_t i = 0; i < iterations; ++i) {
        s.x[23] = static_cast<std::uint64_t>(static_cast<std::int64_t>(s.x[9]) / static_cast<std::int64_t>(s.x[10]));
        s.x[24] = static_cast<std::uint64_t>(static_cast<std::int64_t>(s.x[9]) % static_cast<std::int64_t>(s.x[10]));
        s.x[25] = s.x[11] / s.x[12];
        s.x[26] = s.x[11] % s.x[12];
        s.x[28] = sign_extend_word(static_cast<std::uint32_t>(divw));
        s.x[30] = sign_extend_word(static_cast<std::uint32_t>(remw));
        s.x[29] = sign_extend_word(divuw);
        s.x[31] = sign_extend_word(remuw);
    }
    s.x[18] -= iterations;
    s.pc = base + 40;
    s.x[0] = 0;
}

void reference_m_div(CpuState& s, std::uint64_t iterations) {
    const auto divw = static_cast<std::int32_t>(s.x[3])
            / static_cast<std::int32_t>(s.x[4]);
    const auto divuw = static_cast<std::uint32_t>(s.x[5])
            / static_cast<std::uint32_t>(s.x[6]);
    for (std::uint64_t i = 0; i < iterations; ++i) {
        s.x[23] = static_cast<std::uint64_t>(
                static_cast<std::int64_t>(s.x[9]) / static_cast<std::int64_t>(s.x[10]));
        s.x[24] = s.x[11] / s.x[12];
        s.x[28] = sign_extend_word(static_cast<std::uint32_t>(divw));
        s.x[29] = sign_extend_word(divuw);
    }
    s.x[18] -= iterations;
    s.pc = base + 24;
    s.x[0] = 0;
}

void reference_m_rem(CpuState& s, std::uint64_t iterations) {
    const auto remw = static_cast<std::int32_t>(s.x[7])
            % static_cast<std::int32_t>(s.x[8]);
    const auto remuw = static_cast<std::uint32_t>(s.x[9])
            % static_cast<std::uint32_t>(s.x[10]);
    for (std::uint64_t i = 0; i < iterations; ++i) {
        s.x[25] = static_cast<std::uint64_t>(
                static_cast<std::int64_t>(s.x[13]) % static_cast<std::int64_t>(s.x[14]));
        s.x[26] = s.x[15] % s.x[16];
        s.x[30] = sign_extend_word(static_cast<std::uint32_t>(remw));
        s.x[31] = sign_extend_word(remuw);
    }
    s.x[18] -= iterations;
    s.pc = base + 24;
    s.x[0] = 0;
}

void reference_compressed(CpuState& s, std::uint64_t iterations) {
    s.x[1] = iterations;
    s.x[2] = iterations;
    s.x[3] = iterations;
    s.pc = base;
    s.x[0] = 0;
}

void reference_region(CpuState& s, std::uint64_t iterations) {
    for (std::uint64_t i = 0; i < iterations; ++i) {
        ++s.x[1];
        --s.x[31];
        s.x[2] = s.x[31] == 0 ? s.x[1] + 3 : s.x[1] + 5;
    }
    s.pc = base;
    s.x[0] = 0;
}

void reference_mixed(CpuState& s, std::uint64_t iterations) {
    for (std::uint64_t i = 0; i < iterations; ++i) {
        s.x[1] += 1;
        s.x[2] = s.x[1] + 3;
        s.x[3] = s.x[2] ^ s.x[1];
        s.x[4] = s.x[3] << 2U;
        s.x[5] = s.x[4] + s.x[2];
        s.x[6] = s.x[5] >> 1U;
        s.x[7] = s.x[6] & s.x[3];
        s.x[8] = s.x[7] | s.x[1];
        s.x[9] = s.x[8] - s.x[2];
        s.x[10] = s.x[9] + 7;
        s.x[11] = s.x[10] ^ s.x[5];
        s.x[12] = s.x[11] << 1U;
        s.x[13] = s.x[12] + s.x[6];
        --s.x[31];
        s.x[14] = s.x[13] + 5;
    }
    s.pc = base + 64;
    s.x[0] = 0;
}
}

int main(int argc, char** argv) try {
    const auto warm = argc > 1 ? std::stoull(argv[1]) : 100'000'000ULL;
    const auto measure = argc > 2 ? std::stoull(argv[2]) : 1'000'000'000ULL;
    const auto requested_batch = argc > 3 ? std::stoull(argv[3]) : 250'000ULL;
    const std::string mode = argc > 4 ? argv[4] : "--integer";
    const bool mixed = mode == "--mixed";
    const bool compressed = mode == "--compressed";
    const bool trace = mode == "--trace";
    const bool region = mode == "--region";
    const bool memory = mode == "--memory";
    const bool m_extension = mode == "--m";
    const bool m_multiply = mode == "--m-mul";
    const bool m_multiply_paired = mode == "--m-mul-paired";
    const bool m_multiply_separate = mode == "--m-mul-separate";
    const bool m_divrem = mode == "--m-divrem";
    const bool m_divrem_paired = mode == "--m-divrem-paired";
    const bool m_div = mode == "--m-div";
    const bool m_rem = mode == "--m-rem";
    const bool any_m = m_extension || m_multiply || m_multiply_paired || m_multiply_separate || m_divrem || m_divrem_paired || m_div || m_rem;
    if (mode != "--integer" && !mixed && !compressed && !trace && !region && !memory && !any_m)
        throw std::invalid_argument("mode must be --integer, --compressed, --mixed, --trace, --region, --memory, --m, --m-mul, --m-mul-paired, --m-mul-separate, --m-divrem, --m-divrem-paired, --m-div, or --m-rem");
    if (!warm || !measure || !requested_batch) throw std::invalid_argument("counts must be positive");
    std::uint64_t block_size = 4;
    if (region) block_size = 5;
    if (memory) block_size = 6;
    if (trace) block_size = 256;
    if (mixed) block_size = 16;
    if (m_div || m_rem) block_size = 6;
    if (m_multiply) block_size = 7;
    if (m_multiply_paired || m_multiply_separate) block_size = 8;
    if (m_divrem || m_divrem_paired) block_size = 10;
    if (m_extension) block_size = 15;
    const auto batch = requested_batch - requested_batch % block_size;
    if (!batch) throw std::invalid_argument("batch is smaller than one translation block");
    if (warm % block_size || measure % block_size || batch % block_size)
        throw std::invalid_argument("warmup, measured and batch counts must be multiples of the workload block size");

    std::vector<std::uint8_t> ram(4096);
    if (m_extension) {
        build_m(ram);
    } else if (m_multiply) {
        build_m_multiply(ram);
    } else if (m_multiply_paired) {
        build_m_multiply_paired(ram);
    } else if (m_multiply_separate) {
        build_m_multiply_separate(ram);
    } else if (m_divrem_paired) {
        build_m_divrem_paired(ram);
    } else if (m_divrem) {
        build_m_divrem(ram);
    } else if (m_div) {
        build_m_div(ram);
    } else if (m_rem) {
        build_m_rem(ram);
    } else if (compressed) {
        build_compressed(ram);
    } else if (mixed) {
        build_mixed(ram);
    } else if (region) {
        build_region(ram);
    } else if (memory) {
        build_memory(ram);
    } else if (trace) {
        for (std::size_t i = 0; i < 255; ++i) put32(ram, i * 4, 0x00108093U);
        put32(ram, 255 * 4, 0xc05ff06fU); // JAL x0,-1020
    } else {
        put32(ram, 0, 0x00108093U);
        put32(ram, 4, 0x00110113U);
        put32(ram, 8, 0x00118193U);
        put32(ram, 12, 0xff5ff06fU); // JAL x0,-12
    }

    CpuState state{};
    state.ram = ram.data();
    state.ram_base = base;
    state.ram_size = ram.size();
    state.pc = base;
    if (any_m) {
        initialize_m_inputs(state);
        state.x[18] = (warm + measure) / block_size;
    } else if (memory) {
        state.x[10] = base + 256;
        state.x[31] = (warm + measure) / block_size;
    } else if (mixed) state.x[31] = (warm + measure) / block_size;
    else if (region) state.x[31] = warm / block_size;

    Rv64Dbt dbt;
    run_exact(dbt, state, warm, batch);
    const auto start = state.retired;
    const auto t0 = std::chrono::steady_clock::now();
    run_exact(dbt, state, measure, batch);
    const auto ns = std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now() - t0).count();
    const auto retired = state.retired - start;
    const double seconds = static_cast<double>(ns) / 1.0e9;
    const double mips = static_cast<double>(retired) / seconds / 1.0e6;

    CpuState expected{};
    const auto total = warm + measure;
    if (m_extension) {
        initialize_m_inputs(expected);
        expected.x[18] = total / block_size;
        reference_m(expected, total / block_size);
    } else if (m_multiply) {
        initialize_m_inputs(expected);
        expected.x[18] = total / block_size;
        reference_m_multiply(expected, total / block_size);
    } else if (m_multiply_paired) {
        initialize_m_inputs(expected);
        expected.x[18] = total / block_size;
        reference_m_multiply_paired(expected, total / block_size);
    } else if (m_multiply_separate) {
        initialize_m_inputs(expected);
        expected.x[18] = total / block_size;
        reference_m_multiply_separate(expected, total / block_size);
    } else if (m_divrem_paired) {
        initialize_m_inputs(expected);
        expected.x[18] = total / block_size;
        reference_m_divrem_paired(expected, total / block_size);
    } else if (m_divrem) {
        initialize_m_inputs(expected);
        expected.x[18] = total / block_size;
        reference_m_divrem(expected, total / block_size);
    } else if (m_div) {
        initialize_m_inputs(expected);
        expected.x[18] = total / block_size;
        reference_m_div(expected, total / block_size);
    } else if (m_rem) {
        initialize_m_inputs(expected);
        expected.x[18] = total / block_size;
        reference_m_rem(expected, total / block_size);
    } else if (compressed) {
        reference_compressed(expected, total / block_size);
    } else if (mixed) {
        expected.x[31] = total / block_size;
        reference_mixed(expected, total / block_size);
    } else if (region) {
        expected.x[31] = warm / block_size;
        reference_region(expected, total / block_size);
    } else if (memory) {
        const auto loops = total / block_size;
        expected.x[1] = loops;
        expected.x[2] = loops;
        expected.x[3] = loops;
        expected.x[10] = base + 256;
        expected.x[31] = 0;
        // The final BNE is not taken after x31 reaches zero.
        expected.pc = base + 24;
    } else {
        const auto loops = total / block_size;
        expected.x[1] = loops * (trace ? 255ULL : 1ULL);
        if (!trace) expected.x[2] = expected.x[3] = loops;
        expected.pc = base;
    }

    bool state_ok = retired == measure && state.pc == expected.pc && state.x[0] == 0;
    for (unsigned i = 1; i < 32; ++i) state_ok = state_ok && state.x[i] == expected.x[i];
    if (memory) {
        std::uint64_t stored = 0;
        for (unsigned byte = 0; byte < 8; ++byte)
            stored |= std::uint64_t(ram[256 + byte]) << (byte * 8U);
        state_ok = state_ok && stored == (total / block_size);
    }
    if (!state_ok) {
        std::cerr << "state-mismatch: pc=0x" << std::hex << state.pc
                  << " expectedPc=0x" << expected.pc << std::dec << '\\n';
        for (unsigned i = 1; i < 32; ++i) {
            if (state.x[i] != expected.x[i]) {
                std::cerr << "state-mismatch: x" << i << "=" << state.x[i]
                          << " expected=" << expected.x[i] << '\\n';
            }
        }
        if (memory) {
            std::uint64_t stored = 0;
            for (unsigned byte = 0; byte < 8; ++byte)
                stored |= std::uint64_t(ram[256 + byte]) << (byte * 8U);
            std::cerr << "state-mismatch: memory[0x100]=" << stored
                      << " expected=" << (total / block_size) << '\\n';
        }
        throw std::runtime_error("CPU state validation failed against independent reference");
    }

    std::cout << "MineRISCraft RV64 ORC DBT benchmark\n"
              << "hostTriple=" << dbt.host_triple()
              << "\nworkload=" << (m_extension ? "rv64m-multiply-divide-remainder" : (m_multiply_paired ? "rv64m-paired-multiply-high-low" : (m_multiply_separate ? "rv64m-separate-multiply-high-low" : (m_multiply ? "rv64m-multiply" : (m_divrem_paired ? "rv64m-paired-divide-remainder" : (m_divrem ? "rv64m-divide-remainder" : (m_div ? "rv64m-division" : (m_rem ? "rv64m-remainder" : (compressed ? "rv64c-compressed-integer-loop" : (mixed ? "mixed-dependent-alu-branch" : (region ? "multi-block-ssa-diamond-loop" : (memory ? "load-store-memory-loop" : (trace ? "linear-alu-trace" : "integer-loop")))))))))))))
              << "\nwarmupInstructions=" << warm << "\nmeasuredInstructions=" << retired
              << "\nbatchInstructions=" << batch << "\nblockInstructions=" << block_size
              << "\nelapsedMs=" << std::fixed << std::setprecision(3) << seconds * 1000
              << "\nmips=" << mips << "\npc=0x" << std::hex << state.pc
              << " expectedPc=0x" << expected.pc << std::dec
              << "\ncachedBlocks=" << dbt.cached_blocks()
              << "\ncachedRegions=" << dbt.cached_region_count()
              << "\nregionBuilds=" << dbt.region_build_count()
              << "\noptimizationLevel=" << (std::getenv("MINE_RV64_DBT_OPT_LEVEL")
                      ? std::getenv("MINE_RV64_DBT_OPT_LEVEL") : "O1")
              << "\nregionBlockLimit=" << (std::getenv("MINE_RV64_DBT_REGION_BLOCKS")
                      ? std::getenv("MINE_RV64_DBT_REGION_BLOCKS") : "16")
              << "\nmaxCachedRegions=" << (std::getenv("MINE_RV64_DBT_MAX_CACHED_REGIONS")
                      ? std::getenv("MINE_RV64_DBT_MAX_CACHED_REGIONS") : "16")
              << "\nvalidation=PASS\n";
    for (unsigned i = 1; i < 32; ++i) {
        if (state.x[i] != 0 || expected.x[i] != 0)
            std::cout << "x" << i << "=" << state.x[i] << " expectedX" << i << "=" << expected.x[i] << "\n";
    }
    return 0;
} catch (const std::exception& e) {
    std::cerr << "benchmark-error: " << e.what() << '\n';
    return 1;
}
