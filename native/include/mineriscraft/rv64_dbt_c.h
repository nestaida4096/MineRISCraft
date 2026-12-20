#pragma once
#include <stddef.h>
#include <stdint.h>

#if defined(_WIN32)
  #if defined(MINERISCRAFT_DBT_C_EXPORTS)
    #define MCRV64_API __declspec(dllexport)
  #else
    #define MCRV64_API __declspec(dllimport)
  #endif
#else
  #define MCRV64_API __attribute__((visibility("default")))
#endif

#ifdef __cplusplus
extern "C" {
#endif

typedef struct mcrv64_dbt mcrv64_dbt;

/* exit_reason: 0 none, 1 budget, 2 host stop, 3 untranslated PC, 4 guest exception,
 * 5 internal code-write safe point, 6 FENCE.I, 7 FENCE safe point, 8 atomic safe point,
 * 9 Sedna scheduler basic-block yield, 10 interpreter-required instruction
 * (PC remains at the unsupported SYSTEM instruction; no guest exception is asserted),
 * 11 unsupported instruction fetch (PC is outside the DBT RAM window or the
 * instruction bytes cross its end; the platform interpreter must handle the fetch),
 * 12 cold-region handoff (entry has not reached the configured hotness threshold;
 * execute the current interpreter trace and retry at the next instruction boundary).
 * exception_cause uses RISC-V synchronous exception codes when exit_reason == 4:
 * 0 instruction-address-misaligned, 1 instruction-access-fault, 2 illegal-instruction,
 * 5 load-access-fault, 6 store/AMO-address-misaligned, 7 store/AMO-access-fault. */

typedef int (*mcrv64_mmio_load_callback)(void* context, uint64_t address,
        uint32_t size_log2, uint64_t* value);
typedef int (*mcrv64_mmio_store_callback)(void* context, uint64_t address,
        uint64_t value, uint32_t size_log2);

typedef struct mcrv64_mmio_callbacks {
    void* context;
    mcrv64_mmio_load_callback load;
    mcrv64_mmio_store_callback store;
} mcrv64_mmio_callbacks;

typedef struct mcrv64_cpu_state {
    uint64_t x[32];
    uint8_t* ram;
    uint64_t ram_base;
    uint64_t ram_size;
    uint64_t pc;
    uint64_t retired;
    uint8_t halted;
    uint8_t stop_requested; /* output; use mcrv64_dbt_request_stop to request */
    uint32_t exit_reason;
    uint64_t fault_pc;
    uint64_t fault_value;
    uint32_t exception_cause;
    uint32_t fault_instruction;
    uint64_t memory_write_address;
    uint64_t memory_write_size;
    uint8_t reservation_valid;
    uint32_t reservation_width;
    uint64_t reservation_address;
    uint64_t reservation_epoch;
    uint8_t* reservation_ram;
} mcrv64_cpu_state;

MCRV64_API mcrv64_dbt* mcrv64_dbt_create(void);
MCRV64_API void mcrv64_dbt_destroy(mcrv64_dbt* dbt);

/* Returns 0 on success (including guest exception and interpreter-required exits), -1 on host/API error.
 * executed receives the exact retired count; inspect exit_reason and fault fields. */
MCRV64_API int mcrv64_dbt_run(mcrv64_dbt* dbt, mcrv64_cpu_state* state,
        uint64_t instruction_budget, uint64_t* executed,
        char* error_message, size_t error_capacity);

/* Sedna scheduler contract: stop after the current decoded guest basic block. */
MCRV64_API int mcrv64_dbt_run_scheduler_block(mcrv64_dbt* dbt, mcrv64_cpu_state* state,
        uint64_t instruction_budget, uint64_t* executed,
        char* error_message, size_t error_capacity);

/* Optional per-run MMIO callbacks. A callback returns non-zero when it handled
 * the access; zero asks the DBT to return to the architectural interpreter. */
MCRV64_API int mcrv64_dbt_run_with_mmio(mcrv64_dbt* dbt, mcrv64_cpu_state* state,
        uint64_t instruction_budget, const mcrv64_mmio_callbacks* callbacks,
        int scheduler_block, uint64_t* executed,
        char* error_message, size_t error_capacity);

MCRV64_API void mcrv64_dbt_request_stop(mcrv64_dbt* dbt);
MCRV64_API void mcrv64_dbt_clear_stop(mcrv64_dbt* dbt);
MCRV64_API void mcrv64_dbt_invalidate_range(mcrv64_dbt* dbt,
        uint64_t address, uint64_t size);
MCRV64_API void mcrv64_dbt_invalidate_code_translations(mcrv64_dbt* dbt);
/* Call after external RAM writes: invalidates code and outstanding LR/SC reservations. */
MCRV64_API void mcrv64_dbt_invalidate_all(mcrv64_dbt* dbt);
MCRV64_API size_t mcrv64_dbt_cached_blocks(const mcrv64_dbt* dbt);

#ifdef __cplusplus
}
#endif
