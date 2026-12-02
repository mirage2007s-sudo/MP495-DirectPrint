cmake_minimum_required(VERSION 3.22.1)
project("mp495driver" C)

# libgutenprint.so собирается в CI (см. .github/workflows/main.yml)
add_library(gutenprint SHARED IMPORTED)
set_target_properties(gutenprint PROPERTIES
    IMPORTED_LOCATION ${CMAKE_SOURCE_DIR}/libs/${ANDROID_ABI}/libgutenprint.so)

add_library(mp495driver SHARED printer_bridge.c)
target_include_directories(mp495driver PRIVATE ${CMAKE_SOURCE_DIR}/include)
target_link_libraries(mp495driver gutenprint log)
target_link_options(mp495driver PRIVATE -Wl,-z,max-page-size=16384)
