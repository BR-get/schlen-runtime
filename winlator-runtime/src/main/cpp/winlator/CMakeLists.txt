cmake_minimum_required(VERSION 3.22.1)

Project(Winlator)

set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -O2 -Wno-unused-function -Wimplicit-function-declaration")

include_directories(include)

# Console-only Schlen fork: keep SysV shared memory / xconnector / Wine registry
# support and drop the drawable, GPU image and GPU helper sources (XServer/Vortek/Gladio).
add_library(winlator SHARED
            src/sysvshared_memory.c
            src/xconnector_epoll.c
            src/xinput_stream.c
            src/xoutput_stream.c
            src/arrays.c
            src/ring_buffer.c
            src/wine_registry_editor.c)

target_link_libraries(winlator
                      log
                      android)
target_link_options(winlator PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")
