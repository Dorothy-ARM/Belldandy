cmake_minimum_required(VERSION 3.31)
project(hoshi_en_native_tests LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 23)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

enable_testing()

set(HOSHIDICTS_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../third_party/hoshidicts-kotlin-bridge/app/src/main/cpp/hoshidicts")
add_subdirectory("${HOSHIDICTS_ROOT}" hoshidicts EXCLUDE_FROM_ALL)

if(CMAKE_CXX_COMPILER_ID MATCHES "Clang")
  target_compile_options(hoshidicts PRIVATE "$<$<COMPILE_LANGUAGE:CXX>:-Wno-c23-extensions>")
endif()

add_executable(hoshidicts_en_native_test hoshidicts_en_native_test.cpp)
target_compile_options(hoshidicts_en_native_test PRIVATE -Wall -Wextra -Werror)
target_link_libraries(hoshidicts_en_native_test PRIVATE hoshidicts)

add_test(NAME hoshidicts_en_native COMMAND hoshidicts_en_native_test)
