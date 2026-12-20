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

bool write_state(JNIEnv* env, jlongArray values, const mcrv64_cpu_state& state);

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

struct JavaMmioContext {
    JNIEnv* env{};
    jobject target{};
    jobject uart_target{};
    jfieldID uart_lsr_field{};
    jmethodID load_method{};
    jmethodID store_method{};
    jclass memory_access_exception_class{};
    jthrowable deferred_exception{};
};

bool prepare_mmio_context(JNIEnv* env, jobject target, JavaMmioContext& context) {
    context.env = env;
    context.target = target;
    jclass callback_class = env->GetObjectClass(target);
    if (!callback_class) return false;
    context.load_method = env->GetMethodID(callback_class, "nativeMmioLoad", "(JI)J");
    if (!context.load_method) {
        env->DeleteLocalRef(callback_class);
        return false;
    }
    context.store_method = env->GetMethodID(callback_class, "nativeMmioStore", "(JJI)V");
    if (!context.store_method) {
        env->DeleteLocalRef(callback_class);
        return false;
    }

    // NativeR5Cpu exposes the mapped Sedna UART optionally. Other callback targets
    // continue to use the normal Java MemoryMap callback without this optimization.
    const jfieldID uart_field = env->GetFieldID(callback_class, "nativeUart",
            "Lli/cil/sedna/device/serial/UART16550A;");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    } else if (uart_field) {
        context.uart_target = env->GetObjectField(target, uart_field);
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(callback_class);
            return false;
        }
        if (context.uart_target) {
            jclass uart_class = env->GetObjectClass(context.uart_target);
            if (!uart_class) {
                env->DeleteLocalRef(callback_class);
                return false;
            }
            context.uart_lsr_field = env->GetFieldID(uart_class, "lsr", "B");
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                context.uart_lsr_field = nullptr;
            }
            env->DeleteLocalRef(uart_class);
        }
    }
    env->DeleteLocalRef(callback_class);
    context.memory_access_exception_class =
            env->FindClass("li/cil/sedna/api/memory/MemoryAccessException");
    return context.memory_access_exception_class != nullptr;
}

void capture_mmio_exception(JavaMmioContext& context) {
    JNIEnv* env = context.env;
    jthrowable exception = env->ExceptionOccurred();
    env->ExceptionClear();
    if (exception && context.memory_access_exception_class
            && env->IsInstanceOf(exception, context.memory_access_exception_class)) {
        env->DeleteLocalRef(exception);
        return; // Let Sedna re-execute the access and deliver its architectural fault.
    }
    context.deferred_exception = exception;
}

int java_mmio_load(void* opaque, std::uint64_t address,
        std::uint32_t size_log2, std::uint64_t* value) {
    auto& context = *static_cast<JavaMmioContext*>(opaque);
    if (!context.env || !context.target || !context.load_method
            || !value || context.deferred_exception || context.env->ExceptionCheck()) {
        return 0;
    }
    // UART16550A.load(LSR) only has read side effects when BI or OE is set.
    // For ordinary status reads, a volatile field read is equivalent but avoids
    // a Java callback and MemoryMap/device monitor acquisition in the firmware poll loop.
    if (address == 0x10000005ULL && size_log2 == 0
            && context.uart_target && context.uart_lsr_field) {
        const jbyte status = context.env->GetByteField(
                context.uart_target, context.uart_lsr_field);
        if (context.env->ExceptionCheck()) {
            capture_mmio_exception(context);
            return 0;
        }
        const auto unsigned_status = static_cast<std::uint8_t>(status);
        if ((unsigned_status & 0x12U) == 0U) { // BI | OE are clear-on-read bits
            *value = unsigned_status;
            return 1;
        }
        // Sticky BI/OE must use Sedna's synchronized clear-on-read implementation.
    }

    const jlong result = context.env->CallLongMethod(context.target, context.load_method,
            static_cast<jlong>(address), static_cast<jint>(size_log2));
    if (context.env->ExceptionCheck()) {
        capture_mmio_exception(context);
        return 0;
    }
    *value = static_cast<std::uint64_t>(result);
    return 1;
}

int java_mmio_store(void* opaque, std::uint64_t address,
        std::uint64_t value, std::uint32_t size_log2) {
    auto& context = *static_cast<JavaMmioContext*>(opaque);
    if (!context.env || !context.target || !context.store_method
            || context.deferred_exception || context.env->ExceptionCheck()) {
        return 0;
    }
    context.env->CallVoidMethod(context.target, context.store_method,
            static_cast<jlong>(address), static_cast<jlong>(value),
            static_cast<jint>(size_log2));
    if (context.env->ExceptionCheck()) {
        capture_mmio_exception(context);
        return 0;
    }
    return 1;
}

int run_dbt(JNIEnv* env, jlong handle, jobject mmio_target, jlongArray values,
        mcrv64_cpu_state& state, jlong instruction_budget, jboolean scheduler_block,
        std::uint64_t& executed, char* error, std::size_t error_capacity) {
    JavaMmioContext context{};
    mcrv64_mmio_callbacks callbacks{};
    const mcrv64_mmio_callbacks* callback_pointer = nullptr;
    if (mmio_target) {
        if (!prepare_mmio_context(env, mmio_target, context)) {
            if (context.memory_access_exception_class) {
                env->DeleteLocalRef(context.memory_access_exception_class);
            }
            return -1;
        }
        callbacks = {&context, java_mmio_load, java_mmio_store};
        callback_pointer = &callbacks;
    }

    const int result = mcrv64_dbt_run_with_mmio(reinterpret_cast<mcrv64_dbt*>(handle),
            &state, static_cast<std::uint64_t>(instruction_budget), callback_pointer,
            scheduler_block ? 1 : 0, &executed, error, error_capacity);
    if (result == 0 && !write_state(env, values, state)) {
        if (context.deferred_exception) env->DeleteLocalRef(context.deferred_exception);
        if (context.memory_access_exception_class) env->DeleteLocalRef(context.memory_access_exception_class);
        return -1;
    }
    if (context.deferred_exception) {
        if (!env->ExceptionCheck()) {
            env->Throw(context.deferred_exception);
        }
        env->DeleteLocalRef(context.deferred_exception);
    }
    if (context.memory_access_exception_class) {
        env->DeleteLocalRef(context.memory_access_exception_class);
    }
    if (context.uart_target) {
        env->DeleteLocalRef(context.uart_target);
    }
    return result;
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
        jlong ram_base, jlong instruction_budget, jboolean scheduler_block,
        jobject mmio_target) {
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
    const int result = run_dbt(env, handle, mmio_target, values, state,
            instruction_budget, scheduler_block, executed, error, sizeof(error));
    if (result != 0) {
        if (!env->ExceptionCheck()) {
            throw_java(env, "java/lang/IllegalStateException",
                    error[0] ? error : "native RV64 DBT execution failed");
        }
        return 0;
    }
    return static_cast<jlong>(executed);
}

JNIEXPORT jlong JNICALL
Java_net_nestaida_mineriscraft_vm_NativeRv64Dbt_nativeRunAddress(
        JNIEnv* env, jclass, jlong handle, jlongArray values, jlong ram_address,
        jlong ram_size, jlong ram_base, jlong instruction_budget, jboolean scheduler_block,
        jobject mmio_target) {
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
    const int result = run_dbt(env, handle, mmio_target, values, state,
            instruction_budget, scheduler_block, executed, error, sizeof(error));
    if (result != 0) {
        if (!env->ExceptionCheck()) {
            throw_java(env, "java/lang/IllegalStateException",
                    error[0] ? error : "native RV64 DBT execution failed");
        }
        return 0;
    }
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
