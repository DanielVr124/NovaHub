cmake_minimum_required(VERSION 3.22.1)
project(novastream_enet LANGUAGES C CXX)

# Keep the existing ENet JNI shim temporarily while the app is migrated to
# Moonlight's connection API. The Moonlight core below owns its own ENet
# transport and implements the complete GameStream RTSP/RTP/FEC pipeline.
set(ENET_TEST OFF CACHE BOOL "" FORCE)
set(ENET_STATIC ON CACHE BOOL "" FORCE)
set(ENET_SHARED OFF CACHE BOOL "" FORCE)
include(FetchContent)
FetchContent_Declare(enet
    GIT_REPOSITORY https://github.com/zpl-c/enet.git
    GIT_TAG 0f2cd89ece8d2c626d5aaef3a748ea888de388d8
    GIT_SHALLOW FALSE
)
FetchContent_MakeAvailable(enet)

# Moonlight common core depends on mbedTLS for its native crypto provider.
# Build it from source for Android rather than relying on platform OpenSSL.
set(ENABLE_PROGRAMS OFF CACHE BOOL "" FORCE)
set(ENABLE_TESTING OFF CACHE BOOL "" FORCE)
set(MBEDTLS_FATAL_WARNINGS OFF CACHE BOOL "" FORCE)
set(USE_SHARED_MBEDTLS_LIBRARY OFF CACHE BOOL "" FORCE)
set(USE_STATIC_MBEDTLS_LIBRARY ON CACHE BOOL "" FORCE)
FetchContent_Declare(mbedtls
    GIT_REPOSITORY https://github.com/Mbed-TLS/mbedtls.git
    GIT_TAG v3.6.4
    GIT_SUBMODULES_RECURSE TRUE
    GIT_SHALLOW FALSE
)
FetchContent_MakeAvailable(mbedtls)

set(USE_MBEDTLS ON CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF)
FetchContent_Declare(moonlight_common_c
    GIT_REPOSITORY https://github.com/moonlight-stream/moonlight-common-c.git
    GIT_TAG 874ac9548f1bd6f095ef2b435c42cdde460e7821
    GIT_SUBMODULES_RECURSE TRUE
    GIT_SHALLOW FALSE
)
FetchContent_MakeAvailable(moonlight_common_c)

add_library(novastream_enet SHARED novastream_enet.cpp)
target_include_directories(novastream_enet PRIVATE ${enet_SOURCE_DIR}/include)
find_library(android-log log)
target_link_libraries(novastream_enet PRIVATE enet_static ${android-log})

# Stable native entry point for the upcoming Kotlin/JNI adapter. Linking the
# common core here ensures the Android build compiles the same protocol engine
# used by Moonlight, including RTP packet queues and Reed-Solomon FEC recovery.
add_library(novastream_moonlight SHARED novastream_moonlight.cpp)
target_include_directories(novastream_moonlight PRIVATE
    ${moonlight_common_c_SOURCE_DIR}/src
)
target_link_libraries(novastream_moonlight PRIVATE
    moonlight-common-c
    mbedcrypto
    ${android-log}
)
