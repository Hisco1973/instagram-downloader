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

# la build vulkan di ncnn porta con se' glslang, SPIRV e SPIRV-Tools:
# si linkano TUTTE le .a installate dentro un gruppo, cosi' l'ordine
# non conta (si referenziano tra loro)
file(GLOB NCNN_STATIC_LIBS ${NCNN_DIR}/lib/arm64-v8a/*.a)
if(NOT NCNN_STATIC_LIBS)
  message(FATAL_ERROR "nessuna libreria .a in ${NCNN_DIR}/lib/arm64-v8a")
endif()

add_library(sg_upscale SHARED sg_upscale.cpp)
target_include_directories(sg_upscale PRIVATE ${NCNN_DIR}/include)
target_link_libraries(sg_upscale PRIVATE -Wl,--start-group)
foreach(NCNN_LIB ${NCNN_STATIC_LIBS})
  target_link_libraries(sg_upscale PRIVATE ${NCNN_LIB})
endforeach()
target_link_libraries(sg_upscale PRIVATE -Wl,--end-group)
target_link_libraries(sg_upscale PRIVATE vulkan android jnigraphics log)
# ncnn e' compilata con OpenMP: runtime OpenMP statica del NDK
target_link_options(sg_upscale PRIVATE -fopenmp -static-openmp)
