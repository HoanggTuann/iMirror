cmake_minimum_required(VERSION 3.22.1)
project(imirror C CXX)

# RPiPlay's FairPlay (playfair) implementation + a thin JNI bridge -> libplayfair.so / playfair.dll.
add_library(playfair SHARED
    fairplay_jni.c
    playfair/playfair.c
    playfair/omg_hax.c
    playfair/hand_garble.c
    playfair/modified_md5.c
    playfair/sap_hash.c)

target_include_directories(playfair PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/playfair)

# Apple's open-source ALAC decoder + a JNI bridge -> libalac.so / alac.dll.
add_library(alac SHARED
    alac_jni.cpp
    alac/ALACDecoder.cpp
    alac/ALACBitUtilities.c
    alac/ag_dec.c
    alac/dp_dec.c
    alac/matrix_dec.c
    alac/EndianPortable.c)

target_include_directories(alac PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/alac)

if(ANDROID)
    # The reverse-engineered/upstream C triggers benign warnings; keep them non-fatal.
    target_compile_options(playfair PRIVATE -w)
    target_compile_options(alac PRIVATE -w)

    # __android_log_print for native error logging.
    find_library(log-lib log)
    target_link_libraries(alac ${log-lib})
else()
    find_package(JNI REQUIRED)
    target_include_directories(playfair PRIVATE ${JNI_INCLUDE_DIRS})
    target_include_directories(alac PRIVATE ${JNI_INCLUDE_DIRS})
    if(MSVC)
        target_compile_options(playfair PRIVATE /W0)
        target_compile_options(alac PRIVATE /W0)
    else()
        target_compile_options(playfair PRIVATE -w)
        target_compile_options(alac PRIVATE -w)
    endif()
    if(WIN32)
        target_compile_definitions(alac PRIVATE TARGET_OS_WIN32=1)
    endif()
endif()
