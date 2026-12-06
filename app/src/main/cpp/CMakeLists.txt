cmake_minimum_required(VERSION 3.22.1)
project(novastream_enet LANGUAGES C CXX)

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

add_library(novastream_enet SHARED novastream_enet.cpp)
target_include_directories(novastream_enet PRIVATE ${enet_SOURCE_DIR}/include)
find_library(android-log log)
target_link_libraries(novastream_enet PRIVATE enet_static ${android-log})
