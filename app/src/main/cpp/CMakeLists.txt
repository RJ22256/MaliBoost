cmake_minimum_required(VERSION 3.22.1)
project(maliboost_lsfg LANGUAGES C CXX)

# Optional Lossless Scaling (LSFG) backend.
# Built on lsfg-vk-android (MIT): https://github.com/GameNative/lsfg-vk-android
# Gradle only enables this build when third_party/lsfg-vk-android is present.
set(LSFG ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/lsfg-vk-android)

set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(VOLK_STATIC_DEFINES VK_USE_PLATFORM_ANDROID_KHR CACHE STRING "" FORCE)
add_compile_definitions(VK_USE_PLATFORM_ANDROID_KHR)
add_compile_options(-fPIC -Wno-deprecated-declarations -Wno-unused-template)

add_subdirectory(${LSFG}/thirdparty/dxbc dxbc EXCLUDE_FROM_ALL)
add_subdirectory(${LSFG}/thirdparty/pe-parse/pe-parser-library pe-parse EXCLUDE_FROM_ALL)
add_subdirectory(${LSFG}/thirdparty/volk volk EXCLUDE_FROM_ALL)
add_subdirectory(${LSFG}/framegen framegen EXCLUDE_FROM_ALL)

add_library(maliboost_lsfg SHARED
    lsfg_bridge.cpp
    ${LSFG}/src/extract/trans.cpp)

set_target_properties(maliboost_lsfg PROPERTIES CXX_STANDARD 20 CXX_STANDARD_REQUIRED ON)
target_include_directories(maliboost_lsfg PRIVATE ${LSFG}/include)
target_link_libraries(maliboost_lsfg PRIVATE
    lsfg-vk-framegen pe-parse dxbc volk
    android nativewindow log EGL GLESv3)
target_link_options(maliboost_lsfg PRIVATE "-Wl,-z,max-page-size=16384")
