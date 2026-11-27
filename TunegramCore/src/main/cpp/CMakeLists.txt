cmake_minimum_required(VERSION 3.20)
project(tunegram_lt_android LANGUAGES C CXX)

# The shared session core (synced copy, see ../../../sync-core.sh). Library only.
set(LT_CORE_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LT_CORE_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LT_CORE_NO_EXCEPTIONS ON CACHE BOOL "" FORCE)
add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../../../core ${CMAKE_CURRENT_BINARY_DIR}/lt_core)
target_compile_options(lt_core PRIVATE -Os)

add_library(tunegram_lt SHARED lt_core_jni.cpp)
target_compile_features(tunegram_lt PRIVATE cxx_std_20)
target_compile_options(tunegram_lt PRIVATE -Os -fno-exceptions -fno-rtti -fvisibility=hidden -ffunction-sections -fdata-sections)
target_link_libraries(tunegram_lt PRIVATE lt_core log)
target_link_options(tunegram_lt PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384)
