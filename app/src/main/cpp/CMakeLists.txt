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

# v1.2.18 (ristampa): WORKER DEL DEBLUR, esecutivo nativo separato. Il
# padre (libsg_upscale.so) lo lancia con fork+execv: un processo NUOVO
# di zecca, perche' il figlio da fork nudo ereditava binder/ART/thread
# dell'app e il driver Adreno si impallava caricando NAFNet (log
# 01/01/2027 ore 14:52/14:54). Il nome lib*.so e' obbligatorio: solo
# cosi' l'APK lo impacchetta e lo estrae nella cartella lib dell'app,
# l'unico posto da cui un'app puo' fare exec (regola Android 10+).
add_executable(libsg_deblur_worker.so sg_deblur_worker.cpp)
target_include_directories(libsg_deblur_worker.so PRIVATE ${NCNN_DIR}/include)
target_link_libraries(libsg_deblur_worker.so PRIVATE -Wl,--start-group)
foreach(NCNN_LIB ${NCNN_STATIC_LIBS})
  target_link_libraries(libsg_deblur_worker.so PRIVATE ${NCNN_LIB})
endforeach()
target_link_libraries(libsg_deblur_worker.so PRIVATE -Wl,--end-group)
target_link_libraries(libsg_deblur_worker.so PRIVATE vulkan android jnigraphics log)
target_link_options(libsg_deblur_worker.so PRIVATE -fopenmp -static-openmp)
