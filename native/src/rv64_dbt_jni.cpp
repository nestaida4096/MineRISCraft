#include "mineriscraft/rv64_dbt_c.h"

#include <jni.h>

#include <cstddef>
#include <cstdint>
#include <limits>

namespace {
constexpr jsize kRegisterCount = 32;
constexpr jsize kStateLength = 46;
constexpr jsize kPc = 32;
constexpr jsize kRetired = 33;
constexpr jsize kHalted = 34;
constexpr jsize kExitReason = 35;
constexpr jsize kFaultPc = 36;
constexpr jsize kFaultValue = 37;
constexpr jsize kExceptionCause = 38;
constexpr jsize kFaultInstruction = 39;
constexpr jsize kMemoryWriteAddress = 40;
constexpr jsize kMemoryWriteSize = 41;
constexpr jsize kReservationValid = 42;
constexpr jsize kReservationWidth = 43;
constexpr jsize kReservationAddress = 44;
constexpr jsize kReservationEpoch = 45;

void throw_java(JNIEnv* env, const char* type, const char* message) {
    jclass exception = env->FindClass(type);
    if (exception) env->ThrowNew(exception, message);
}

bool valid_host_range(const void* pointer, std::uint64_t size) {
    if (!pointer || size == 0 || size > std::numeric_limits<std::size_t>::max()) {
        return false;
    }
    const auto start = reinterpret_cast<std::uintptr_t>(pointer);
    return size <= std::numeric_limits<std::uintptr_t>::max() - start;
}

bool read_state(JNIEnv* env, jlongArray values, mcrv64_cpu_state& state) {
    if (!values || env->GetArrayLength(values) < kStateLength) {
        throw_java(env, "java/lang/IllegalArgumentException", "CPU state array must contain at least 46 longs");
        return false;
    }
    jboolean copied = JNI_FALSE;
    jlong* data = env->GetLongArrayElements(values, &copied);
    if (!data) return false;
    for (jsize i = 0; i < kRegisterCount; ++i) state.x[i] = static_cast<std::uint64_t>(data[i]);
    state.x[0] = 0;
    state.pc = static_cast<std::uint64_t>(data[kPc]);
    state.retired = static_cast<std::uint64_t>(data[kRetired]);
    state.halted = data[kHalted] != 0;
    state.exit_reason = static_cast<std::uint32_t>(data[kExitReason]);
    state.fault_pc = static_cast<std::uint64_t>(data[kFaultPc]);
    state.fault_value = static_cast<std::uint64_t>(data[kFaultValue]);
    state.exception_cause = static_cast<std::uint32_t>(data[kExceptionCause]);
    state.fault_instruction = static_cast<std::uint32_t>(data[kFaultInstruction]);
    state.memory_write_address = static_cast<std::uint64_t>(data[kMemoryWriteAddress]);
    state.memory_write_size = static_cast<std::uint64_t>(data[kMemoryWriteSize]);
    state.reservation_valid = data[kReservationValid] != 0;
    state.reservation_width = static_cast<std::uint32_t>(data[kReservationWidth]);
    state.reservation_address = static_cast<std::uint64_t>(data[kReservationAddress]);
    state.reservation_epoch = static_cast<std::uint64_t>(data[kReservationEpoch]);
    env->ReleaseLongArrayElements(values, data, JNI_ABORT);
    return true;
}

bool write_state(JNIEnv* env, jlongArray values, const mcrv64_cpu_state& state) {
    jlong* data = env->GetLongArrayElements(values, nullptr);
    if (!data) return false;
    for (jsize i = 0; i < kRegisterCount; ++i) data[i] = static_cast<jlong>(state.x[i]);
    data[0] = 0;
    data[kPc] = static_cast<jlong>(state.pc);
    data[kRetired] = static_cast<jlong>(state.retired);
    data[kHalted] = state.halted ? 1 : 0;
    data[kExitReason] = state.exit_reason;
    data[kFaultPc] = static_cast<jlong>(state.fault_pc);
    data[kFaultValue] = static_cast<jlong>(state.fault_value);
    data[kExceptionCause] = state.exception_cause;
    data[kFaultInstruction] = state.fault_instruction;
    data[kMemoryWriteAddress] = static_cast<jlong>(state.memory_write_address);
    data[kMemoryWriteSize] = static_cast<jlong>(state.memory_write_size);
    data[kReservationValid] = state.reservation_valid;
    data[kReservationWidth] = state.reservation_width;
    data[kReservationAddress] = static_cast<jlong>(state.reservation_address);
    data[kReservationEpoch] = static_cast<jlong>(state.reservation_epoch);
    env->ReleaseLongArrayElements(values, data, 0);
    return true;
}
} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_net_nestaida_mineriscraft_vm_NativeRv64Dbt_nativeCreate(JNIEnv*, jclass) {
    return reinterpret_cast<jlong>(mcrv64_dbt_create());
}

JNIEXPORT void JNICALL
Java_net_nestaida_mineriscraft_vm_NativeRv64Dbt_nativeDestroy(JNIEnv*, jclass, jlong handle) {
    mcrv64_dbt_destroy(reinterpret_cast<mcrv64_dbt*>(handle));
}

JNIEXPORT jlong JNICALL
Java_net_nestaida_mineriscraft_vm_NativeRv64Dbt_nativeRun(
        JNIEnv* env, jclass, jlong handle, jlongArray values, jobject ram_buffer,
        jlong ram_base, jlong instruction_budget, jboolean scheduler_block) {
    if (!handle || !ram_buffer || instruction_budget < 0) {
        throw_java(env, "java/lang/IllegalArgumentException", "invalid DBT handle, RAM buffer, or instruction budget");
        return 0;
    }
    auto* ram = static_cast<std::uint8_t*>(env->GetDirectBufferAddress(ram_buffer));
    const jlong capacity = env->GetDirectBufferCapacity(ram_buffer);
    if (capacity <= 0 || ram_base < 0
            || static_cast<std::uint64_t>(capacity)
                    > static_cast<std::uint64_t>(std::numeric_limits<jlong>::max() - ram_base)
            || !valid_host_range(ram, static_cast<std::uint64_t>(capacity))) {
        throw_java(env, "java/lang/IllegalArgumentException", "RAM must be a non-empty direct ByteBuffer with a valid address range");
        return 0;
    }

    mcrv64_cpu_state state{};
    if (!read_state(env, values, state)) return 0;
    state.ram = ram;
    state.ram_base = static_cast<std::uint64_t>(ram_base);
    state.ram_size = static_cast<std::uint64_t>(capacity);
    state.reservation_ram = state.reservation_valid ? ram : nullptr;

    std::uint64_t executed = 0;
    char error[256]{};
    const int result = scheduler_block
            ? mcrv64_dbt_run_scheduler_block(reinterpret_cast<mcrv64_dbt*>(handle), &state,
                    static_cast<std::uint64_t>(instruction_budget), &executed, error, sizeof(error))
            : mcrv64_dbt_run(reinterpret_cast<mcrv64_dbt*>(handle), &state,
                    static_cast<std::uint64_t>(instruction_budget), &executed, error, sizeof(error));
    if (result != 0) {
        throw_java(env, "java/lang/IllegalStateException",
                error[0] ? error : "native RV64 DBT execution failed");
        return 0;
    }
    if (!write_state(env, values, state)) return 0;
    return static_cast<jlong>(executed);
}

JNIEXPORT jlong JNICALL
Java_net_nestaida_mineriscraft_vm_NativeRv64Dbt_nativeRunAddress(
        JNIEnv* env, jclass, jlong handle, jlongArray values, jlong ram_address,
        jlong ram_size, jlong ram_base, jlong instruction_budget, jboolean scheduler_block) {
    if (!handle || ram_address == 0 || ram_size <= 0 || instruction_budget < 0) {
        throw_java(env, "java/lang/IllegalArgumentException",
                "invalid DBT handle, native RAM address, RAM size, or instruction budget");
        return 0;
    }

    if (ram_base < 0
            || static_cast<std::uint64_t>(ram_size)
                    > static_cast<std::uint64_t>(std::numeric_limits<jlong>::max() - ram_base)) {
        throw_java(env, "java/lang/IllegalArgumentException",
                "RAM guest address range is outside the supported signed-long range");
        return 0;
    }
    const auto address = static_cast<std::uint64_t>(ram_address);
    const auto capacity = static_cast<std::uint64_t>(ram_size);
    const auto base = static_cast<std::uint64_t>(ram_base);
    if (address > std::numeric_limits<std::uintptr_t>::max()
            || capacity > std::numeric_limits<std::size_t>::max()
            || capacity > std::numeric_limits<std::uintptr_t>::max()
                    - static_cast<std::uintptr_t>(address)) {
        throw_java(env, "java/lang/IllegalArgumentException", "native RAM host address range overflows");
        return 0;
    }
    auto* ram = reinterpret_cast<std::uint8_t*>(static_cast<std::uintptr_t>(address));

    mcrv64_cpu_state state{};
    if (!read_state(env, values, state)) return 0;
    state.ram = ram;
    state.ram_base = base;
    state.ram_size = capacity;
    state.reservation_ram = state.reservation_valid ? ram : nullptr;

    std::uint64_t executed = 0;
    char error[256]{};
    const int result = scheduler_block
            ? mcrv64_dbt_run_scheduler_block(reinterpret_cast<mcrv64_dbt*>(handle), &state,
                    static_cast<std::uint64_t>(instruction_budget), &executed, error, sizeof(error))
            : mcrv64_dbt_run(reinterpret_cast<mcrv64_dbt*>(handle), &state,
                    static_cast<std::uint64_t>(instruction_budget), &executed, error, sizeof(error));
    if (result != 0) {
        throw_java(env, "java/lang/IllegalStateException",
                error[0] ? error : "native RV64 DBT execution failed");
        return 0;
    }
    if (!write_state(env, values, state)) return 0;
    return static_cast<jlong>(executed);
}

JNIEXPORT void JNICALL
Java_net_nestaida_mineriscraft_vm_NativeRv64Dbt_nativeRequestStop(JNIEnv*, jclass, jlong handle) {
    mcrv64_dbt_request_stop(reinterpret_cast<mcrv64_dbt*>(handle));
}

JNIEXPORT void JNICALL
Java_net_nestaida_mineriscraft_vm_NativeRv64Dbt_nativeClearStop(JNIEnv*, jclass, jlong handle) {
    mcrv64_dbt_clear_stop(reinterpret_cast<mcrv64_dbt*>(handle));
}

JNIEXPORT void JNICALL
Java_net_nestaida_mineriscraft_vm_NativeRv64Dbt_nativeInvalidateRange(
        JNIEnv*, jclass, jlong handle, jlong address, jlong size) {
    mcrv64_dbt_invalidate_range(reinterpret_cast<mcrv64_dbt*>(handle),
            static_cast<std::uint64_t>(address), static_cast<std::uint64_t>(size));
}

JNIEXPORT void JNICALL
Java_net_nestaida_mineriscraft_vm_NativeRv64Dbt_nativeInvalidateCodeTranslations(
        JNIEnv*, jclass, jlong handle) {
    mcrv64_dbt_invalidate_code_translations(reinterpret_cast<mcrv64_dbt*>(handle));
}

JNIEXPORT void JNICALL
Java_net_nestaida_mineriscraft_vm_NativeRv64Dbt_nativeInvalidateAll(JNIEnv*, jclass, jlong handle) {
    mcrv64_dbt_invalidate_all(reinterpret_cast<mcrv64_dbt*>(handle));
}

JNIEXPORT jlong JNICALL
Java_net_nestaida_mineriscraft_vm_NativeRv64Dbt_nativeCachedBlockCount(JNIEnv*, jclass, jlong handle) {
    return static_cast<jlong>(mcrv64_dbt_cached_blocks(reinterpret_cast<mcrv64_dbt*>(handle)));
}

} // extern "C"
