cmake_minimum_required(VERSION 3.22.1)
project(schlen-native-runtime C CXX ASM)

set(PROOT_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/proot)
set(TALLOC_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/talloc)

add_library(schlen_pty SHARED pty_jni.cpp)
find_library(log-lib log)
target_link_libraries(schlen_pty ${log-lib})
target_link_options(schlen_pty PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")

add_definitions(-D_FILE_OFFSET_BITS=64 -D_GNU_SOURCE -DWITHOUT_PYTHON)
include_directories(${PROOT_DIR}/src ${PROOT_DIR}/lib/uthash/src ${TALLOC_DIR})

set(PROOT_SOURCES
    ${PROOT_DIR}/src/cli/cli.c ${PROOT_DIR}/src/cli/note.c ${PROOT_DIR}/src/cli/proot.c
    ${PROOT_DIR}/src/execve/aoxp.c ${PROOT_DIR}/src/execve/auxv.c ${PROOT_DIR}/src/execve/elf.c
    ${PROOT_DIR}/src/execve/enter.c ${PROOT_DIR}/src/execve/exit.c ${PROOT_DIR}/src/execve/ldso.c
    ${PROOT_DIR}/src/execve/shebang.c ${PROOT_DIR}/src/extension/extension.c
    ${PROOT_DIR}/src/extension/fake_id0/fake_id0.c ${PROOT_DIR}/src/extension/kompat/kompat.c
    ${PROOT_DIR}/src/extension/link2symlink/link2symlink.c ${PROOT_DIR}/src/extension/portmap/map.c
    ${PROOT_DIR}/src/extension/portmap/portmap.c ${PROOT_DIR}/src/path/binding.c
    ${PROOT_DIR}/src/path/canon.c ${PROOT_DIR}/src/path/glue.c ${PROOT_DIR}/src/path/path.c
    ${PROOT_DIR}/src/path/proc.c ${PROOT_DIR}/src/path/temp.c ${PROOT_DIR}/src/ptrace/ptrace.c
    ${PROOT_DIR}/src/ptrace/user.c ${PROOT_DIR}/src/ptrace/wait.c ${PROOT_DIR}/src/syscall/chain.c
    ${PROOT_DIR}/src/syscall/enter.c ${PROOT_DIR}/src/syscall/exit.c ${PROOT_DIR}/src/syscall/heap.c
    ${PROOT_DIR}/src/syscall/rlimit.c ${PROOT_DIR}/src/syscall/seccomp.c ${PROOT_DIR}/src/syscall/socket.c
    ${PROOT_DIR}/src/syscall/syscall.c ${PROOT_DIR}/src/syscall/sysnum.c ${PROOT_DIR}/src/tracee/event.c
    ${PROOT_DIR}/src/tracee/mem.c ${PROOT_DIR}/src/tracee/reg.c ${PROOT_DIR}/src/tracee/tracee.c
)

file(WRITE ${CMAKE_CURRENT_BINARY_DIR}/build.h
"#ifndef BUILD_H\n#define BUILD_H\n#define VERSION \"5.1.107-android\"\n#define HAVE_PROCESS_VM 1\n#define HAVE_SECCOMP_FILTER 1\n#endif\n")
file(WRITE ${CMAKE_CURRENT_BINARY_DIR}/config.h
"#ifndef CONFIG_H\n#define CONFIG_H\n#define HAVE_STDINT_H 1\n#define HAVE_STDLIB_H 1\n#define HAVE_STRING_H 1\n#define HAVE_UNISTD_H 1\n#define HAVE_SYS_TYPES_H 1\n#define HAVE_SYS_STAT_H 1\n#define HAVE_INTTYPES_H 1\n#define HAVE_STDARG_H 1\n#define HAVE_LIMITS_H 1\n#define HAVE_ERRNO_H 1\n#define HAVE_FCNTL_H 1\n#define HAVE_SYS_TIME_H 1\n#define HAVE_SYS_RESOURCE_H 1\n#define HAVE_PWD_H 1\n#define HAVE_GRP_H 1\n#define HAVE_GETPAGESIZE 1\n#define HAVE_MMAP 1\n#define HAVE_STRERROR 1\n#define HAVE_DLADDR 1\n#define HAVE_ATOMIC_FALLBACK 1\n#endif\n")
include_directories(${CMAKE_CURRENT_BINARY_DIR})
set_source_files_properties(${PROOT_SOURCES} PROPERTIES COMPILE_DEFINITIONS "HAVE_BUILD_H=1")

add_library(loader_blob OBJECT loader_blob.S)
set_target_properties(loader_blob PROPERTIES POSITION_INDEPENDENT_CODE ON)

add_library(proot_core STATIC ${PROOT_SOURCES} $<TARGET_OBJECTS:loader_blob>)
target_include_directories(proot_core PRIVATE ${PROOT_DIR}/src ${PROOT_DIR}/lib/uthash/src ${TALLOC_DIR} ${CMAKE_CURRENT_BINARY_DIR})

add_library(talloc_static STATIC ${TALLOC_DIR}/talloc.c)
target_include_directories(talloc_static PUBLIC ${TALLOC_DIR} ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_definitions(talloc_static PRIVATE
    NO_CONFIG_H __STDC_WANT_LIB_EXT1__=1 HAVE_BOOL
    TALLOC_BUILD_VERSION_MAJOR=2 TALLOC_BUILD_VERSION_MINOR=4 TALLOC_BUILD_VERSION_RELEASE=3
)

add_library(libproot SHARED ${PROOT_DIR}/src/cli/proot.c)
target_link_libraries(libproot proot_core talloc_static ${log-lib})
target_link_options(libproot PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")
set_target_properties(libproot PROPERTIES OUTPUT_NAME "proot" POSITION_INDEPENDENT_CODE ON)

# Fallback loader package. The real upstream loader build is tracked in docs/workbuddy2api-plan.md
# and requires a freestanding link without Android C++ runtime libraries.
add_library(libproot_loader SHARED ${PROOT_DIR}/src/loader/loader.c)
target_include_directories(libproot_loader PRIVATE ${PROOT_DIR}/src ${CMAKE_CURRENT_BINARY_DIR})
target_compile_options(libproot_loader PRIVATE -fPIC -ffreestanding -DARCH_ARM64=1)
target_link_options(libproot_loader PRIVATE "-nostdlib" "-Wl,-z,noexecstack" "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")
set_target_properties(libproot_loader PROPERTIES OUTPUT_NAME "proot_loader" POSITION_INDEPENDENT_CODE ON)
