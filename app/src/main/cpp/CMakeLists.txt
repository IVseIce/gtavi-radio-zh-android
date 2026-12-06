cmake_minimum_required(VERSION 3.22.1)
project(gamesub_engine LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if(ANDROID)
    add_library(gamesub_engine SHARED
        audfprint_extractor.cpp
        fp_index.cpp
        police_matcher.cpp
        tracker.cpp
        recognition_session.cpp
        engine_jni.cpp
    )
    target_compile_options(gamesub_engine PRIVATE -O3 -fno-math-errno -Wall -Wextra)
    find_library(log-lib log)
    find_library(z-lib z)
    target_link_libraries(gamesub_engine ${log-lib} ${z-lib})
else()
    # Host-side test library/binary
    add_library(gamesub_core STATIC
        audfprint_extractor.cpp
        fp_index.cpp
        tracker.cpp
        recognition_session.cpp
    )
    add_executable(test_engine host_test.cpp)
    target_link_libraries(test_engine gamesub_core)
endif()
