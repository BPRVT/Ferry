# Builds the same FairPlay and ALAC code the Fire TV app uses (app/src/main/cpp), for a desktop JVM.
cmake_minimum_required(VERSION 3.16)
project(ferry_windows C CXX)

set(CPP ${CMAKE_CURRENT_SOURCE_DIR}/../../app/src/main/cpp)
set(CMAKE_LIBRARY_OUTPUT_DIRECTORY ${CMAKE_BINARY_DIR}/lib)
set(CMAKE_RUNTIME_OUTPUT_DIRECTORY ${CMAKE_BINARY_DIR}/lib)   # CMake calls a DLL a "runtime"

if(WIN32)
    set(JNI_PLATFORM win32)
else()
    set(JNI_PLATFORM linux)
endif()

add_library(playfair SHARED
    ${CPP}/fairplay_jni.c
    ${CPP}/playfair/playfair.c
    ${CPP}/playfair/omg_hax.c
    ${CPP}/playfair/hand_garble.c
    ${CPP}/playfair/modified_md5.c
    ${CPP}/playfair/sap_hash.c)
target_include_directories(playfair PRIVATE ${CPP}/playfair)

add_library(alac SHARED
    ${CPP}/alac_jni.cpp
    ${CPP}/alac/ALACDecoder.cpp
    ${CPP}/alac/ALACBitUtilities.c
    ${CPP}/alac/ag_dec.c
    ${CPP}/alac/dp_dec.c
    ${CPP}/alac/matrix_dec.c
    ${CPP}/alac/EndianPortable.c)
# include/ holds a desktop version of <android/log.h>, which alac_jni.cpp includes.
target_include_directories(alac PRIVATE ${CPP}/alac ${CMAKE_CURRENT_SOURCE_DIR}/include)

foreach(lib playfair alac)
    target_include_directories(${lib} PRIVATE ${JAVA_HOME_DIR}/include ${JAVA_HOME_DIR}/include/${JNI_PLATFORM})
    target_compile_options(${lib} PRIVATE -w)
    if(MINGW)
        # "playfair.dll", not "libplayfair.dll": System.loadLibrary adds no prefix on Windows.
        # Static runtime, so no MinGW DLLs have to travel with the app.
        set_target_properties(${lib} PROPERTIES PREFIX "")
        target_link_options(${lib} PRIVATE -static)
    endif()
endforeach()
