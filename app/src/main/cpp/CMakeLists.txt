cmake_minimum_required(VERSION 3.22.1)
project(filmcamera_engine)

# v1 backend: C++/NEON-capable threaded CPU (spec §12). v2: Vulkan compute.
add_library(filmcamera_engine SHARED
    film_engine_jni.cpp
    engine.cpp
    pack.cpp
    dng.cpp
    color.cpp
    spatial.cpp
    grain.cpp
    png_encode.cpp)

find_library(log-lib log)
target_link_libraries(filmcamera_engine ${log-lib} z)

# libjpeg-turbo (vendored, third_party/libjpeg-turbo @3.1.2, BSD/Zlib/IJG):
# guaranteed JPEG 4:4:4 encode in the native tail (Skia Bitmap.compress has
# no subsampling control). Built static/scalar via ExternalProject (upstream
# CMake forbids add_subdirectory); SIMD off keeps the Android build simple.
include(ExternalProject)
ExternalProject_Add(libjpeg_turbo_ext
    SOURCE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/third_party/libjpeg-turbo
    BINARY_DIR ${CMAKE_CURRENT_BINARY_DIR}/libjpeg-turbo-build
    CMAKE_ARGS
        -DCMAKE_TOOLCHAIN_FILE=${CMAKE_TOOLCHAIN_FILE}
        -DANDROID_ABI=${ANDROID_ABI}
        -DANDROID_PLATFORM=android-26
        -DCMAKE_BUILD_TYPE=Release
        -DENABLE_SHARED=OFF -DENABLE_STATIC=ON
        -DWITH_TURBOJPEG=ON -DWITH_TOOLS=OFF -DWITH_TESTS=OFF
        -DWITH_SIMD=OFF -DWITH_ARITH_ENC=OFF -DWITH_ARITH_DEC=OFF
        -DCMAKE_INSTALL_PREFIX=${CMAKE_CURRENT_BINARY_DIR}/libjpeg-turbo-install
    BUILD_BYPRODUCTS ${CMAKE_CURRENT_BINARY_DIR}/libjpeg-turbo-build/libturbojpeg.a)
add_library(libjpeg_turbo STATIC IMPORTED GLOBAL)
set_target_properties(libjpeg_turbo PROPERTIES IMPORTED_LOCATION
    ${CMAKE_CURRENT_BINARY_DIR}/libjpeg-turbo-build/libturbojpeg.a)
target_include_directories(libjpeg_turbo INTERFACE
    ${CMAKE_CURRENT_SOURCE_DIR}/third_party/libjpeg-turbo/src
    ${CMAKE_CURRENT_BINARY_DIR}/libjpeg-turbo-build)
add_dependencies(filmcamera_engine libjpeg_turbo_ext)
target_link_libraries(filmcamera_engine libjpeg_turbo)
# NOTE: no -ffast-math. It enables -ffinite-math-only, which lets the compiler
# fold std::isfinite() checks away — pack.cpp's NaN-row filter depends on them.
target_compile_options(filmcamera_engine PRIVATE -O3 -fno-math-errno -fno-trapping-math)
