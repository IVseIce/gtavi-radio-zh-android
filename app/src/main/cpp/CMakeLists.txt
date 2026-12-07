cmake_minimum_required(VERSION 3.22.1)
project(gamesub_engine LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

option(GAMESUB_BUILD_HOST_TEST "Build standalone test_engine executable" OFF)

set(GAMESUB_CORE_SOURCES
    audfprint_extractor.cpp
    fp_index.cpp
    mic_array_dsp.cpp
    spectral_denoiser.cpp
    conversation_engine.cpp
    police_matcher.cpp
    tracker.cpp
    recognition_session.cpp
)

if(ANDROID AND NOT GAMESUB_BUILD_HOST_TEST)
    add_library(gamesub_engine SHARED
        ${GAMESUB_CORE_SOURCES}
        engine_jni.cpp
    )
    target_compile_options(gamesub_engine PRIVATE -O3 -fno-math-errno -Wall -Wextra)
    find_library(log-lib log)
    find_library(z-lib z)
    target_link_libraries(gamesub_engine ${log-lib} ${z-lib})
else()
    add_library(gamesub_core STATIC ${GAMESUB_CORE_SOURCES})
    if(ANDROID)
        target_compile_options(gamesub_core PRIVATE -O2 -fno-math-errno -Wall -Wextra)
        find_library(log-lib log)
        find_library(z-lib z)
        target_link_libraries(gamesub_core PRIVATE ${log-lib} ${z-lib})
    else()
        find_package(ZLIB QUIET)
        if(ZLIB_FOUND)
            target_link_libraries(gamesub_core PRIVATE ZLIB::ZLIB)
        else()
            target_compile_definitions(gamesub_core PRIVATE GAMESUB_NO_ZLIB=1)
        endif()
        if(NOT MSVC)
            target_compile_options(gamesub_core PRIVATE -O2 -Wall -Wextra)
        endif()
    endif()
    add_executable(test_engine host_test.cpp)
    target_link_libraries(test_engine PRIVATE gamesub_core)
    if(NOT ANDROID AND NOT MSVC)
        target_link_libraries(test_engine PRIVATE pthread)
    endif()
endif()
