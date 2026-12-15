cmake_minimum_required(VERSION 3.20)

# The Windows LLVM package used by CI (and the supported conda-forge package)
# is built with the dynamic MSVC runtime (/MD). Set the policy and runtime
# before project() so every native target uses the same CRT deliberately,
# rather than relying on the generator's implicit default.
if(POLICY CMP0091)
    cmake_policy(SET CMP0091 NEW)
endif()
if(WIN32)
    set(CMAKE_MSVC_RUNTIME_LIBRARY "MultiThreaded$<$<CONFIG:Debug>:Debug>DLL")
endif()

project(mineriscraft_rv64_dbt LANGUAGES CXX)
if(WIN32)
    message(STATUS "MineRISCraft MSVC runtime selection: ${CMAKE_MSVC_RUNTIME_LIBRARY}")
endif()

# LLVM's exported LLVMSupport target references ZLIB::ZLIB. Resolve the
# conda-forge dependency before importing LLVM's exported targets.
find_package(ZLIB REQUIRED)
find_package(LLVM REQUIRED CONFIG)
find_package(Threads REQUIRED)
# The JNI bridge only needs the JNI headers. Requiring the AWT component
# unnecessarily rejects headless JDK installations used by CI/servers.
find_package(JNI REQUIRED COMPONENTS JVM)

# Some Windows LLVM binary packages retain a build-time absolute DIA SDK
# dependency in an imported target. Resolve the installed Visual Studio DIA
# library and repair only that stale imported-target entry.
if(WIN32)
    if(NOT DIA_SDK_LIB_DIR)
        message(FATAL_ERROR "DIA_SDK_LIB_DIR must point to the installed Visual Studio DIA SDK lib/amd64 directory.")
    endif()
    find_library(MINERISCRAFT_DIA_GUIDS_LIBRARY
        NAMES diaguids
        PATHS "${DIA_SDK_LIB_DIR}"
        NO_DEFAULT_PATH)
    if(NOT MINERISCRAFT_DIA_GUIDS_LIBRARY)
        message(FATAL_ERROR "diaguids.lib was not found under DIA_SDK_LIB_DIR='${DIA_SDK_LIB_DIR}'.")
    endif()
    get_property(_llvm_imported_targets DIRECTORY PROPERTY IMPORTED_TARGETS)
    set(_llvm_link_properties
        INTERFACE_LINK_LIBRARIES
        IMPORTED_LINK_INTERFACE_LIBRARIES
        IMPORTED_LINK_INTERFACE_LIBRARIES_RELEASE
        IMPORTED_LINK_INTERFACE_LIBRARIES_RELWITHDEBINFO
        IMPORTED_LINK_INTERFACE_LIBRARIES_MINSIZEREL
        IMPORTED_LINK_INTERFACE_LIBRARIES_DEBUG)
    foreach(_llvm_target IN LISTS _llvm_imported_targets)
        foreach(_link_property IN LISTS _llvm_link_properties)
            get_target_property(_llvm_links ${_llvm_target} ${_link_property})
            if(_llvm_links)
                string(REPLACE "\\DIA SDK\\lib\\amd64\\diaguids.lib"
                    "${MINERISCRAFT_DIA_GUIDS_LIBRARY}" _llvm_links_fixed "${_llvm_links}")
                string(REPLACE "/DIA SDK/lib/amd64/diaguids.lib"
                    "${MINERISCRAFT_DIA_GUIDS_LIBRARY}" _llvm_links_fixed "${_llvm_links_fixed}")
                if(NOT _llvm_links_fixed STREQUAL _llvm_links)
                    set_property(TARGET ${_llvm_target} PROPERTY
                        ${_link_property} "${_llvm_links_fixed}")
                    message(STATUS "Repaired stale DIA SDK dependency on ${_llvm_target} (${_link_property}): ${MINERISCRAFT_DIA_GUIDS_LIBRARY}")
                endif()
            endif()
        endforeach()
    endforeach()
endif()
if(LLVM_PACKAGE_VERSION VERSION_LESS 18)
    message(FATAL_ERROR "MineRISCraft native DBT requires LLVM 18 or newer.")
endif()
message(STATUS "Using LLVM ${LLVM_PACKAGE_VERSION} from ${LLVM_DIR}")

include_directories(SYSTEM ${LLVM_INCLUDE_DIRS})
add_definitions(${LLVM_DEFINITIONS})

add_library(mineriscraft_rv64_dbt STATIC src/rv64_dbt.cpp)
target_compile_features(mineriscraft_rv64_dbt PUBLIC cxx_std_20)
target_include_directories(mineriscraft_rv64_dbt PUBLIC include)
# Prefer LLVM's monolithic shared library when the package exports it.
# This avoids leaking static LLVM's platform-specific DIA SDK link dependency
# into every consumer (including the JNI DLL and native tests) on Windows.
if(TARGET LLVM)
    target_link_libraries(mineriscraft_rv64_dbt PRIVATE LLVM)
else()
    llvm_map_components_to_libnames(LLVM_LIBS Core OrcJIT ExecutionEngine RuntimeDyld native Passes Support)
    target_link_libraries(mineriscraft_rv64_dbt PRIVATE ${LLVM_LIBS})
endif()
set_target_properties(mineriscraft_rv64_dbt PROPERTIES
    POSITION_INDEPENDENT_CODE ON
    OUTPUT_NAME mineriscraft_rv64_dbt_core)

add_library(mineriscraft_rv64_dbt_c SHARED src/rv64_dbt_c.cpp)
target_compile_features(mineriscraft_rv64_dbt_c PUBLIC cxx_std_20)
target_include_directories(mineriscraft_rv64_dbt_c PUBLIC include)
target_compile_definitions(mineriscraft_rv64_dbt_c PRIVATE MINERISCRAFT_DBT_C_EXPORTS)
target_link_libraries(mineriscraft_rv64_dbt_c PRIVATE mineriscraft_rv64_dbt Threads::Threads)
set_target_properties(mineriscraft_rv64_dbt_c PROPERTIES
    OUTPUT_NAME mineriscraft_rv64_dbt
    CXX_VISIBILITY_PRESET hidden
    VISIBILITY_INLINES_HIDDEN YES)

# Optional Windows loader/CRT diagnostics. The map file records the object
# files and symbols that contribute to the final core DLL; /VERBOSE:LIB records
# which archive members the linker selected. Keep this opt-in for normal builds.
option(MINERISCRAFT_NATIVE_LINK_DIAGNOSTICS
    "Emit a linker map and library-selection log for Windows DLL initialization analysis" OFF)
if(MINERISCRAFT_NATIVE_LINK_DIAGNOSTICS AND MSVC)
    target_link_options(mineriscraft_rv64_dbt_c PRIVATE
        /MAP
        /MAPINFO:EXPORTS
        /VERBOSE:LIB)
    message(STATUS "MineRISCraft native link diagnostics enabled: /MAP /MAPINFO:EXPORTS /VERBOSE:LIB")
endif()

# JNI is a thin adapter over the stable C ABI; it does not expose LLVM/C++ types.
# The JVM loads this library, so it must not link back to libjvm.
add_library(mineriscraft_rv64_dbt_jni SHARED src/rv64_dbt_jni.cpp)
target_compile_features(mineriscraft_rv64_dbt_jni PRIVATE cxx_std_20)
target_include_directories(mineriscraft_rv64_dbt_jni PRIVATE include ${JNI_INCLUDE_DIRS})
target_link_libraries(mineriscraft_rv64_dbt_jni PRIVATE mineriscraft_rv64_dbt_c)
set_target_properties(mineriscraft_rv64_dbt_jni PROPERTIES
    OUTPUT_NAME mineriscraft_rv64_dbt_jni
    CXX_VISIBILITY_PRESET hidden
    VISIBILITY_INLINES_HIDDEN YES)

add_executable(rv64-dbt-benchmark tools/benchmark.cpp)
target_compile_features(rv64-dbt-benchmark PRIVATE cxx_std_20)
target_link_libraries(rv64-dbt-benchmark PRIVATE mineriscraft_rv64_dbt)

enable_testing()
add_executable(rv64-dbt-tests tests/rv64_dbt_tests.cpp)
target_compile_features(rv64-dbt-tests PRIVATE cxx_std_20)
target_link_libraries(rv64-dbt-tests PRIVATE mineriscraft_rv64_dbt Threads::Threads)
add_test(NAME rv64-dbt-tests COMMAND rv64-dbt-tests)

add_executable(rv64-dbt-c-api-tests tests/rv64_dbt_c_api_tests.cpp)
target_compile_features(rv64-dbt-c-api-tests PRIVATE cxx_std_20)
target_link_libraries(rv64-dbt-c-api-tests PRIVATE mineriscraft_rv64_dbt_c)
add_test(NAME rv64-dbt-c-api-tests COMMAND rv64-dbt-c-api-tests)
