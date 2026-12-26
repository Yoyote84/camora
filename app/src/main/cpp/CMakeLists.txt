cmake_minimum_required(VERSION 3.22.1)
project(camora_uac LANGUAGES C CXX)

if(NOT DEFINED UVC_LIBUSB_DIR)
    message(FATAL_ERROR "UVC_LIBUSB_DIR is required; Gradle extracts the matching libusb library from UVCAndroid.")
endif()

file(GLOB UVC_LIBUSB_CANDIDATES
    "\${UVC_LIBUSB_DIR}/\${ANDROID_ABI}/*usb*.so"
)
list(FILTER UVC_LIBUSB_CANDIDATES EXCLUDE REGEX ".*uvc.*")
list(LENGTH UVC_LIBUSB_CANDIDATES UVC_LIBUSB_COUNT)
if(UVC_LIBUSB_COUNT LESS 1)
    message(FATAL_ERROR "No libusb shared library found in \${UVC_LIBUSB_DIR}/\${ANDROID_ABI}")
endif()
list(GET UVC_LIBUSB_CANDIDATES 0 UVC_LIBUSB_LIBRARY)

add_library(UVCUsb SHARED IMPORTED)
set_target_properties(UVCUsb PROPERTIES IMPORTED_LOCATION "\${UVC_LIBUSB_LIBRARY}")

set(LIBUAC_ROOT "\${CMAKE_CURRENT_SOURCE_DIR}/libuac")
add_library(camora_uac SHARED
    uac_jni.cpp
    \${LIBUAC_ROOT}/src/uac_context.cpp
    \${LIBUAC_ROOT}/src/uac_device.cpp
    \${LIBUAC_ROOT}/src/uac_exceptions.cpp
    \${LIBUAC_ROOT}/src/uac_parser.cpp
    \${LIBUAC_ROOT}/src/uac_streaming.cpp
)

target_include_directories(camora_uac PRIVATE
    "\${LIBUAC_ROOT}/include"
    "\${LIBUAC_ROOT}/src"
    "\${LIBUAC_ROOT}/android"
    "\${CMAKE_CURRENT_SOURCE_DIR}/third_party/libusb"
)

target_compile_features(camora_uac PRIVATE cxx_std_17)
target_compile_options(camora_uac PRIVATE -fexceptions -frtti -Wall -Wextra -Wno-unused-parameter)
target_link_libraries(camora_uac PRIVATE UVCUsb log android)
