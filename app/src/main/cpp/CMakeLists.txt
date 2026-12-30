cmake_minimum_required(VERSION 3.22.1)
project(sg_upscale)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# ncnn precompilata (la CI la scarica da Tencent/ncnn release 20250503
# android-vulkan e la copia qui dentro prima della build)
set(NCNN_DIR ${CMAKE_CURRENT_SOURCE_DIR}/ncnn)
if(NOT EXISTS ${NCNN_DIR}/include/ncnn/net.h)
  message(FATAL_ERROR "ncnn non trovata in app/src/main/cpp/ncnn (la CI la scarica prima della build)")
endif()
if(NOT EXISTS ${NCNN_DIR}/lib/arm64-v8a/libncnn.a)
  message(FATAL_ERROR "libncnn.a arm64-v8a non trovata")
endif()

add_library(ncnn STATIC IMPORTED)
set_target_properties(ncnn PROPERTIES
    IMPORTED_LOCATION ${NCNN_DIR}/lib/arm64-v8a/libncnn.a
    INTERFACE_INCLUDE_DIRECTORIES ${NCNN_DIR}/include)

add_library(sg_upscale SHARED sg_upscale.cpp)
target_link_libraries(sg_upscale ncnn vulkan android jnigraphics log)
