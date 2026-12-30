cmake_minimum_required(VERSION 3.22.1)
project(usb_exclusive_audio LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(
    usb_exclusive_audio
    SHARED
    common/dsd_packer.cpp
    aaudio/aaudio_exclusive_engine.cpp
    usb/uac_descriptor_parser.cpp
    usb/usb_direct_engine.cpp
    jni_bridge.cpp
)

target_include_directories(
    usb_exclusive_audio
    PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/common
    ${CMAKE_CURRENT_SOURCE_DIR}/aaudio
    ${CMAKE_CURRENT_SOURCE_DIR}/usb
)

target_compile_options(
    usb_exclusive_audio
    PRIVATE
    -O2
    -Wall
    -Wextra
    -fno-exceptions
    -fno-rtti
)

find_library(log-lib log)
find_library(aaudio-lib aaudio)

target_link_libraries(
    usb_exclusive_audio
    ${log-lib}
    ${aaudio-lib}
)
