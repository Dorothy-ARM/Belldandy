cmake_minimum_required(VERSION 3.22)
project(verdandi LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

option(VERDANDI_BUILD_TESTS "Build Verdandi host verification tests" OFF)

set(VERDANDI_SOURCES
    src/pack.cpp
    src/fbank.cpp
    src/zipformer2.cpp
    src/ctc_align.cpp
    src/verdandi_api.cpp
    src/kernels/gemm_scalar.cpp
)

if(CMAKE_SYSTEM_PROCESSOR MATCHES "^(aarch64|arm64|ARM64)$" OR ANDROID_ABI STREQUAL "arm64-v8a")
    list(APPEND VERDANDI_SOURCES
        src/kernels/gemm_arm64_neon.cpp
        src/kernels/gemm_arm64_dotprod.cpp
        src/kernels/gemm_arm64_i8mm.cpp
    )
    # Strictly isolate per-ISA flags per translation unit; NEVER enable SME/SME2 or cross-TU LTO!
    set_source_files_properties(src/kernels/gemm_arm64_dotprod.cpp PROPERTIES
        COMPILE_OPTIONS "-march=armv8.2-a+dotprod"
    )
    set_source_files_properties(src/kernels/gemm_arm64_i8mm.cpp PROPERTIES
        COMPILE_OPTIONS "-march=armv8.2-a+dotprod+i8mm"
    )
endif()

add_library(verdandi SHARED ${VERDANDI_SOURCES})
target_include_directories(verdandi PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/include)
target_include_directories(verdandi PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/src)

target_compile_options(verdandi PRIVATE
    -O3
    -fno-math-errno
    -fvisibility=hidden
    -ffunction-sections
    -fdata-sections
    -Wall
    -Wextra
)

if(ANDROID)
    # 16 KB page alignment required by Android 15+ / 17+ and zero non-system DT_NEEDED
    target_link_options(verdandi PRIVATE
        -Wl,-z,max-page-size=16384
        -Wl,-z,common-page-size=16384
        -Wl,--gc-sections
        -Wl,--exclude-libs,ALL
        -static-libstdc++
    )
    target_link_libraries(verdandi PRIVATE m)
elseif(UNIX)
    target_link_libraries(verdandi PRIVATE m pthread)
endif()

if(VERDANDI_BUILD_TESTS)
    add_executable(test_verdandi tests/test_verdandi.cpp ${VERDANDI_SOURCES})
    target_include_directories(test_verdandi PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/include
        ${CMAKE_CURRENT_SOURCE_DIR}/src
    )
    target_compile_options(test_verdandi PRIVATE -O3 -fno-math-errno -Wall -Wextra)
endif()
