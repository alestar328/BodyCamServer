# Transcripción de la evidencia: whisper.cpp v1.9.4 copiado en whisper.cpp/ (solo
# el núcleo y el backend de CPU; ver whisper.cpp/VERSION) y un puente JNI propio.
cmake_minimum_required(VERSION 3.22.1)
project(falcon_whisper C CXX)

set(CMAKE_CXX_STANDARD 17)

# Siempre optimizado, también en la variante debug de la app: ggml sin -O3 es
# decenas de veces más lento y en la unidad ya va justo.
set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Todo estático dentro de libwhisper_jni.so: una sola .so por ABI.
set(BUILD_SHARED_LIBS        OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS      OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES   OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER     OFF CACHE BOOL "" FORCE)
set(WHISPER_ALL_WARNINGS     OFF CACHE BOOL "" FORCE)
# NATIVE apagado: se compila en el PC para la unidad, y -mcpu=native sería la CPU
# del PC. Sin GGML_CPU_ARM_ARCH queda el mínimo del NDK (armv8-a en 64 bits), que
# es justo lo que tiene el SC9832e: Cortex-A53, sin dotprod ni fp16. El móvil
# compila para armv8.2 y por eso su configuración no sirve aquí.
set(GGML_NATIVE              OFF CACHE BOOL "" FORCE)
# Con OpenMP habría que empaquetar libomp.so; el pool de hilos propio de ggml basta.
set(GGML_OPENMP              OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL          OFF CACHE BOOL "" FORCE)

add_subdirectory(whisper.cpp)

add_library(whisper_jni SHARED whisper_jni.cpp)
target_link_libraries(whisper_jni PRIVATE whisper android log)
