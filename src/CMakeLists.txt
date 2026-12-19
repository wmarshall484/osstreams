#
# Copyright 2021 IBM Corporation
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#

#
# Project definition
#

project("streams" C CXX)
cmake_minimum_required(VERSION 3.5)

include(cmake/Antlr.cmake)
include(cmake/CamelToSnakeWithSep.cmake)
include(cmake/Dependencies.cmake)
include(cmake/Doc.cmake)
include(cmake/Format.cmake)
include(cmake/Generators.cmake)
include(cmake/Messages.cmake)
include(cmake/XsltProc.cmake)

#
# Uninstall target
#

configure_file(
  "${CMAKE_CURRENT_SOURCE_DIR}/cmake/cmake_uninstall.cmake.in"
  "${CMAKE_CURRENT_BINARY_DIR}/cmake/cmake_uninstall.cmake"
  IMMEDIATE @ONLY)

add_custom_target(uninstall
    COMMAND ${CMAKE_COMMAND} -P ${CMAKE_CURRENT_BINARY_DIR}/cmake/cmake_uninstall.cmake)

#
# Global definitions
#

set(CMAKE_MODULE_PATH ${CMAKE_SOURCE_DIR}/cmake ${CMAKE_MODULE_PATH})
set(CMAKE_EXPORT_COMPILE_COMMANDS ON)

include(FindPackageHandleStandardArgs)

if(NOT CMAKE_BUILD_TYPE)
  set(CMAKE_BUILD_TYPE Debug)
endif()

message(STATUS "Build type: ${CMAKE_BUILD_TYPE}")

#
# Override the installation prefix
#

set(CMAKE_INSTALL_PREFIX ${INSTALL_DIR})

#
# Options
#

option(AVOID_SCHED_YIELD            "Avoid sched_yield" ON)
option(INCLUDE_OBJECTSTORAGE        "Build IBM ObjectStorage adapter" ON)
option(DISABLE_TEST                 "Disable the build of test artifacts" OFF)
option(DISABLE_RDYNAMIC             "Disable rdynamic used by backtrace" OFF)
option(ENABLE_DEBUG_INSTRUMENTATION "Enable debug instrumentation" OFF)
option(ENABLE_SPL_SHARED_VARIABLES  "Enable SPL shared variables" OFF)
option(ENABLE_SPL_VSTRING           "Enable SPL vstring" OFF)
option(GENERATE_DOCUMENTATION       "Generate the documentation with the build" OFF)
option(WARNINGS_AS_ERRORS           "Compile with -Werror" ON)
set(SANITIZE "" CACHE STRING
    "Comma-separated GCC sanitizers to build with, e.g. address,undefined or thread")

#
# Language standard
#

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS ON)

#
# Flags preferences
#

if(${INCLUDE_OBJECTSTORAGE} AND NOT (${CMAKE_SYSTEM_PROCESSOR} STREQUAL "x86_64"))
  set(INCLUDE_OBJECTSTORAGE OFF)
endif()

set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -Wall")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -Wextra")

#
# Sanitizers (see docs/modernization/SANITIZERS.md). GCC's instrumentation makes
# some of its own warnings report false positives, so -Werror is off with them.
#
if(SANITIZE)
  message(STATUS "Sanitizers: ${SANITIZE} (WARNINGS_AS_ERRORS off)")
  set(WARNINGS_AS_ERRORS OFF)
  set(SANITIZE_FLAGS "-fsanitize=${SANITIZE} -fno-omit-frame-pointer -g")
  # UBSan's vptr check makes code reference the type_info of every polymorphic
  # class it calls through, and some libraries use classes that live in libraries
  # they do not link (streams-apputils uses SBuffer from streams-runtime), which
  # -Wl,-z,defs rejects.
  if(SANITIZE MATCHES "undefined")
    set(SANITIZE_FLAGS "${SANITIZE_FLAGS} -fno-sanitize=vptr")
  endif()
  set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} ${SANITIZE_FLAGS}")
  set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} ${SANITIZE_FLAGS}")
  set(CMAKE_EXE_LINKER_FLAGS "${CMAKE_EXE_LINKER_FLAGS} -fsanitize=${SANITIZE}")
  set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} -fsanitize=${SANITIZE}")
  set(CMAKE_MODULE_LINKER_FLAGS "${CMAKE_MODULE_LINKER_FLAGS} -fsanitize=${SANITIZE}")
endif()

if(${WARNINGS_AS_ERRORS})
  set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -Werror")
endif()

if(NOT ${DISABLE_RDYNAMIC})
  set(RDYNAMIC_FLAG "-rdynamic")
endif()

if(${ENABLE_DEBUG_INSTRUMENTATION})
  add_definitions(-DDST_DBG_INST=1)
endif()

if(${ENABLE_SPL_SHARED_VARIABLES})
  add_definitions(-DENABLE_SPL_SHARED_VARIABLES=1)
endif()

if(${ENABLE_SPL_VSTRING})
  add_definitions(-DUSE_VSTRING_AS_RSTRING_BASE=1)
endif()

#
# Still needed for the Boost.Filesystem v2 names (leaf(), branch_path(),
# normalize(), complete(), ...; removed in Boost 1.85), the digest functions
# of OpenSSL that 3.0 deprecated (OpenSSL_add_all_digests) and
# std::random_shuffle in the optimizer. The runtime headers that
# generated code includes are free of deprecated declarations.
#
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -Wno-deprecated-declarations")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -Wno-ignored-qualifiers")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -Wno-missing-field-initializers")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -Wno-parentheses")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -Wno-sign-compare")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -Wno-unused-parameter")

if(CMAKE_CXX_COMPILER_ID STREQUAL "GNU")
  if(CMAKE_CXX_COMPILER_VERSION VERSION_GREATER "4.4.7")
    set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -Wno-unused-local-typedefs")
  endif()
  #
  # GCC 13 takes any reference that a function returns from a temporary
  # argument for a dangling one. The runtime gets such references from value
  # handles (which refer to values that they do not own) and from
  # Meta::BaseType::makeType (which returns types that live until the process
  # exits): these are not dangling.
  #
  if(CMAKE_CXX_COMPILER_VERSION VERSION_GREATER_EQUAL "13")
    set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -Wno-dangling-reference")
  endif()
endif()

#
# Hardening; see docs/modernization/HARDENING.md. The flags are set explicitly
# so that every toolchain gets the same code, whatever it turns on by default.
# Applications that sc compiles get the same set (see
# cpp/SPL/CodeGen/CMakeLists.txt). Levels:
#
#   ON (default)  _FORTIFY_SOURCE=3, PIE, full RELRO, non-executable stack:
#                 nothing on the per-tuple path. The stack protector, stack
#                 clash protection and CET stay off (Ubuntu's GCC turns them
#                 on by default): they cost instructions per tuple, CET in
#                 every function and PLT stub a tuple passes through, the
#                 stack protector in the code sc generates.
#   FULL          ON plus -fstack-protector-strong, -fstack-clash-protection
#                 and -fcf-protection=full.
#   OFF           as Streams 6 was built: no hardening flags, and Ubuntu's
#                 defaults (including _FORTIFY_SOURCE) turned off.
#
set(HARDENING ON CACHE STRING "Hardening level: OFF, ON or FULL")
set_property(CACHE HARDENING PROPERTY STRINGS OFF ON FULL)
option(HARDENING_GLIBCXX_ASSERTIONS
       "Also check C++ standard library preconditions (-D_GLIBCXX_ASSERTIONS)" OFF)
option(HARDENING_AUTO_VAR_INIT
       "Also zero-initialize automatic variables (-ftrivial-auto-var-init=zero)" OFF)

string(TOUPPER "${HARDENING}" HARDENING_LEVEL)
if(HARDENING_LEVEL MATCHES "^(1|TRUE|YES|Y)$")
  set(HARDENING_LEVEL ON)
elseif(HARDENING_LEVEL MATCHES "^(0|FALSE|NO|N)$")
  set(HARDENING_LEVEL OFF)
endif()
if(NOT HARDENING_LEVEL MATCHES "^(OFF|ON|FULL)$")
  message(FATAL_ERROR "HARDENING must be OFF, ON or FULL, not '${HARDENING}'")
endif()

include(CheckCXXCompilerFlag)

set(HARDENING_FLAGS "")
set(HARDENING_FORTIFY OFF)
set(HARDENING_LINK_FLAGS "")
if(HARDENING_LEVEL STREQUAL "FULL")
  set(HARDENING_CODEGEN_FLAGS -fstack-protector-strong -fstack-clash-protection -fcf-protection=full)
else()
  set(HARDENING_CODEGEN_FLAGS -fno-stack-protector -fno-stack-clash-protection -fcf-protection=none)
endif()
foreach(FLAG ${HARDENING_CODEGEN_FLAGS})
  string(MAKE_C_IDENTIFIER "HAVE${FLAG}" FLAG_VAR)
  check_cxx_compiler_flag(${FLAG} ${FLAG_VAR})
  if(${FLAG_VAR})
    set(HARDENING_FLAGS "${HARDENING_FLAGS} ${FLAG}")
  endif()
endforeach()
if(HARDENING_LEVEL STREQUAL "OFF")
  set(HARDENING_FLAGS " -U_FORTIFY_SOURCE${HARDENING_FLAGS}")
else()
  #
  # _FORTIFY_SOURCE needs optimization (glibc warns about it at -O0, and Debug
  # builds -O0). Level 3 needs GCC 12 or clang 9 and glibc 2.34; older ones
  # fall back to level 2. Undefine it first: the compiler may predefine it.
  # Sanitizer builds (SANITIZE=...) go without: the sanitizers check memory
  # accesses themselves and do not see into glibc's checking functions.
  #
  if(NOT SANITIZE)
    set(HARDENING_FORTIFY ON)
    add_compile_options($<$<NOT:$<CONFIG:Debug>>:-U_FORTIFY_SOURCE>
                        $<$<NOT:$<CONFIG:Debug>>:-D_FORTIFY_SOURCE=3>)
  endif()
  if(HARDENING_GLIBCXX_ASSERTIONS)
    add_definitions(-D_GLIBCXX_ASSERTIONS)
  endif()
  if(HARDENING_AUTO_VAR_INIT)
    set(HARDENING_FLAGS "${HARDENING_FLAGS} -ftrivial-auto-var-init=zero")
  endif()
  #
  # Position-independent executables (-fPIE/-pie): CMake adds -pie to
  # executables only under policy CMP0083 (CMake 3.14 and later).
  #
  if(POLICY CMP0083)
    cmake_policy(SET CMP0083 NEW)
    include(CheckPIESupported)
    check_pie_supported()
  endif()
  set(CMAKE_POSITION_INDEPENDENT_CODE ON)
  #
  # Full RELRO (relocations read-only after start-up, including the GOT of
  # the shared objects) and a non-executable stack.
  #
  if(CMAKE_SYSTEM_NAME STREQUAL "Linux")
    set(HARDENING_LINK_FLAGS "-Wl,-z,relro -Wl,-z,now -Wl,-z,noexecstack")
    set(CMAKE_EXE_LINKER_FLAGS "${CMAKE_EXE_LINKER_FLAGS} ${HARDENING_LINK_FLAGS}")
    set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} ${HARDENING_LINK_FLAGS}")
    set(CMAKE_MODULE_LINKER_FLAGS "${CMAKE_MODULE_LINKER_FLAGS} ${HARDENING_LINK_FLAGS}")
  endif()
endif()
set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} ${HARDENING_FLAGS}")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} ${HARDENING_FLAGS}")
message(STATUS "Hardening: ${HARDENING_LEVEL} (fortify: ${HARDENING_FORTIFY},"
               " assertions: ${HARDENING_GLIBCXX_ASSERTIONS}):${HARDENING_FLAGS} ${HARDENING_LINK_FLAGS}")

#
# Build options for speed; see docs/modernization/BUILDING.md ("Build options
# for speed") and BENCHMARKS.md ("Result: build options").
#
#   SEMANTIC_INTERPOSITION  OFF builds with -fno-semantic-interposition: a
#                           function of a shared library may be inlined into,
#                           and is called directly from, the code of the same
#                           library, instead of through the PLT in case
#                           another library or the executable defines it too.
#                           Weak definitions stay interposable.
#   ALIGN_FUNCTIONS,        -falign-functions=N and -falign-loops=N, so that
#   ALIGN_LOOPS             the placement of hot code in the instruction cache
#                           does not depend on the code before it. Empty: the
#                           compiler's default.
#   TLS_MODEL               -ftls-model=MODEL for the thread-local variables
#                           of the runtime; default initial-exec. The
#                           compiler's default for shared libraries,
#                           global-dynamic (TLS_MODEL empty), calls
#                           __tls_get_addr for every access, and the operator
#                           tracker that every tuple passes through makes 30
#                           of them per tuple in a fused pipeline;
#                           initial-exec reads them at a fixed offset from the
#                           thread pointer. A library with initial-exec TLS
#                           that is loaded with dlopen (Java loads
#                           libstreams-spl-runtime.so, which has 72 bytes of
#                           TLS) takes them from glibc's static TLS surplus.
#   LTO                     link-time optimization within each library and
#                           executable (-flto=auto -fno-fat-lto-objects).
#   PGO                     profile-guided optimization: GENERATE builds with
#                           instrumentation that writes profiles to PGO_DIR,
#                           USE builds with them (tools/pgo/build.sh does both
#                           and the training run in between).
#
# Sanitizer builds (SANITIZE=...) go without LTO and PGO.
#
option(SEMANTIC_INTERPOSITION
       "Let functions of the runtime libraries be interposed (OFF: -fno-semantic-interposition)" ON)
set(ALIGN_FUNCTIONS "" CACHE STRING "Function alignment in bytes (-falign-functions); empty: the compiler's default")
set(ALIGN_LOOPS "" CACHE STRING "Loop alignment in bytes (-falign-loops); empty: the compiler's default")
set(TLS_MODEL initial-exec CACHE STRING "TLS model (-ftls-model): global-dynamic, local-dynamic or initial-exec; empty: the compiler's default")
set_property(CACHE TLS_MODEL PROPERTY STRINGS "" global-dynamic local-dynamic initial-exec)
option(LTO "Link-time optimization (-flto=auto -fno-fat-lto-objects)" OFF)
set(PGO OFF CACHE STRING "Profile-guided optimization: OFF, GENERATE or USE")
set_property(CACHE PGO PROPERTY STRINGS OFF GENERATE USE)
set(PGO_DIR "${CMAKE_BINARY_DIR}/pgo" CACHE PATH "Directory of the PGO profiles (.gcda files)")

set(SPEED_FLAGS "")
if(NOT SEMANTIC_INTERPOSITION)
  set(SPEED_FLAGS "${SPEED_FLAGS} -fno-semantic-interposition")
endif()
foreach(ALIGN FUNCTIONS LOOPS)
  if(NOT "${ALIGN_${ALIGN}}" STREQUAL "")
    if(NOT "${ALIGN_${ALIGN}}" MATCHES "^[0-9]+$")
      message(FATAL_ERROR "ALIGN_${ALIGN} must be a number of bytes, not '${ALIGN_${ALIGN}}'")
    endif()
    string(TOLOWER "${ALIGN}" ALIGN_KIND)
    set(SPEED_FLAGS "${SPEED_FLAGS} -falign-${ALIGN_KIND}=${ALIGN_${ALIGN}}")
  endif()
endforeach()

if(NOT "${TLS_MODEL}" STREQUAL "")
  if(NOT TLS_MODEL MATCHES "^(global-dynamic|local-dynamic|initial-exec)$")
    message(FATAL_ERROR "TLS_MODEL must be global-dynamic, local-dynamic or initial-exec, not '${TLS_MODEL}'")
  endif()
  set(SPEED_FLAGS "${SPEED_FLAGS} -ftls-model=${TLS_MODEL}")
endif()

set(LTO_STATUS OFF)
if(LTO)
  if(SANITIZE)
    set(LTO_STATUS "OFF (not with SANITIZE)")
  else()
    # INTERPROCEDURAL_OPTIMIZATION is honored only under policy CMP0069
    # (CMake 3.9 and later).
    cmake_policy(SET CMP0069 NEW)
    include(CheckIPOSupported)
    check_ipo_supported(RESULT LTO_SUPPORTED OUTPUT LTO_ERROR LANGUAGES C CXX)
    if(NOT LTO_SUPPORTED)
      message(FATAL_ERROR "LTO=ON, but the toolchain does not support it: ${LTO_ERROR}")
    endif()
    set(CMAKE_INTERPROCEDURAL_OPTIMIZATION ON)
    set(LTO_STATUS ON)
    #
    # With LTO the middle end runs at link time, and its warnings come from
    # code inlined across sources: GCC 13 reports the copy of a
    # boost::variant (FilterExpression::Literal) as maybe-uninitialized and
    # the int32_t size in blist::swap as a possibly negative allocation size,
    # false positives. Without LTO the same warnings are errors at compile
    # time; at the LTO link they stay warnings.
    #
    foreach(KIND EXE SHARED MODULE)
      set(CMAKE_${KIND}_LINKER_FLAGS "${CMAKE_${KIND}_LINKER_FLAGS} -Wno-error")
    endforeach()
  endif()
endif()

string(TOUPPER "${PGO}" PGO_MODE)
if(PGO_MODE MATCHES "^(0|FALSE|NO|N|)$")
  set(PGO_MODE OFF)
endif()
if(NOT PGO_MODE MATCHES "^(OFF|GENERATE|USE)$")
  message(FATAL_ERROR "PGO must be OFF, GENERATE or USE, not '${PGO}'")
endif()
set(PGO_STATUS ${PGO_MODE})
set(PGO_LINK_FLAGS "")
if(SANITIZE AND NOT PGO_MODE STREQUAL "OFF")
  set(PGO_STATUS "OFF (not with SANITIZE)")
elseif(PGO_MODE STREQUAL "GENERATE")
  #
  # The runtime is multi-threaded: atomic counter updates keep the profile
  # consistent.
  #
  set(SPEED_FLAGS "${SPEED_FLAGS} -fprofile-generate=${PGO_DIR} -fprofile-update=prefer-atomic")
  set(PGO_LINK_FLAGS "-fprofile-generate=${PGO_DIR}")
  #
  # Each library has its own copy of the profiling runtime (libgcov.a); do
  # not export it, or an executable binds its own profiling calls to the
  # first library that has them, which can pull in a library (such as
  # streams-spl-runtime-nrgdb) whose undefined symbols the executable's link
  # does not resolve.
  #
  set(PGO_SHARED_LINK_FLAGS "-Wl,--exclude-libs,libgcov.a")
  set(PGO_STATUS "GENERATE (${PGO_DIR})")
elseif(PGO_MODE STREQUAL "USE")
  if(NOT IS_DIRECTORY "${PGO_DIR}")
    message(FATAL_ERROR "PGO=USE, but there are no profiles in ${PGO_DIR}: build with PGO=GENERATE and run the training first (tools/pgo/build.sh)")
  endif()
  #
  # -fprofile-partial-training: code the training did not run is optimized as
  # without profiles, not for size. -fprofile-correction: counts around
  # fork() (ProcessLauncher) and threads are not flow-consistent; smooth
  # them instead of failing. A source without a profile (none of its code
  # ran in training) is not an error; a profile that does not match its
  # source (changed since the training) is a warning, not an error.
  #
  set(SPEED_FLAGS "${SPEED_FLAGS} -fprofile-use=${PGO_DIR} -fprofile-partial-training -fprofile-correction -Wno-missing-profile -Wno-error=coverage-mismatch")
  set(PGO_STATUS "USE (${PGO_DIR})")
endif()
if(PGO_LINK_FLAGS)
  set(CMAKE_EXE_LINKER_FLAGS "${CMAKE_EXE_LINKER_FLAGS} ${PGO_LINK_FLAGS}")
  set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} ${PGO_LINK_FLAGS} ${PGO_SHARED_LINK_FLAGS}")
  set(CMAKE_MODULE_LINKER_FLAGS "${CMAKE_MODULE_LINKER_FLAGS} ${PGO_LINK_FLAGS} ${PGO_SHARED_LINK_FLAGS}")
endif()

set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS}${SPEED_FLAGS}")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS}${SPEED_FLAGS}")
set(TLS_MODEL_STATUS "${TLS_MODEL}")
if(TLS_MODEL_STATUS STREQUAL "")
  set(TLS_MODEL_STATUS "default")
endif()
message(STATUS "Build options: semantic interposition: ${SEMANTIC_INTERPOSITION}, TLS model: ${TLS_MODEL_STATUS},"
               " LTO: ${LTO_STATUS}, PGO: ${PGO_STATUS}:${SPEED_FLAGS}")

#
# Ubuntu's linker writes run paths as DT_RUNPATH by default; the legacy one
# wrote DT_RPATH. The runtime relies on DT_RPATH: the DT_RPATH of a PE
# executable also applies to the libraries that the operator shared objects it
# loads need (libstreams-stdtk-runtime, ...), the DT_RUNPATH does not.
#
if(CMAKE_SYSTEM_NAME STREQUAL "Linux")
  set(CMAKE_EXE_LINKER_FLAGS "${CMAKE_EXE_LINKER_FLAGS} -Wl,--disable-new-dtags")
  set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} -Wl,--disable-new-dtags")
  set(CMAKE_MODULE_LINKER_FLAGS "${CMAKE_MODULE_LINKER_FLAGS} -Wl,--disable-new-dtags")
endif()

set(CMAKE_CXX_FLAGS_DEBUG "-ggdb -g3 -O0")
set(CMAKE_CXX_FLAGS_RELEASE "-O3")
set(CMAKE_CXX_FLAGS_RELWITHDEBINFO "-ggdb -g3 -O3")

#
# Extra definitions
#

add_definitions(-DSTREAMS_VERSION="${STREAMS_VERSION}")

#
# Dependencies checks
#

# The S3/object storage checkpoint adapters are built only when aws-sdk-cpp is
# available.
if(${INCLUDE_OBJECTSTORAGE})
  find_package(AWSSDKCPP)
  if(NOT AWSSDKCPP_FOUND)
    message(WARNING "aws-sdk-cpp not found: the object storage adapters are disabled")
    set(INCLUDE_OBJECTSTORAGE OFF)
  endif()
endif()

find_package(Boost 1.55.0 REQUIRED COMPONENTS filesystem iostreams thread)
find_package(BFD 2.27 REQUIRED)
find_package(CURL 7.0.0 REQUIRED)
find_package(Decnumber 1.0.0 REQUIRED)
find_package(Doxygen REQUIRED)
find_package(Hiredis 0.12.0 REQUIRED)
find_package(ICU 56.1 REQUIRED COMPONENTS data i18n io tu uc)
find_package(JNI REQUIRED)
find_package(Ldap 2.4.44 REQUIRED)
find_package(Lber 2.4 REQUIRED)
find_package(LibANTLR3C 3.1.3 REQUIRED)
find_package(Libcap 2.22 REQUIRED)
find_package(LibXml2 2.9.1 REQUIRED)
find_package(LibXslt 1.1.28 REQUIRED)
find_package(OpenSSL 1.0.2 REQUIRED)
find_package(PAM)
find_package(PrometheusCpp 0.11.0 REQUIRED)
find_package(RocksDB 5.18.3 REQUIRED)
find_package(Tecla 1.6.1 REQUIRED)
find_package(Threads REQUIRED)
find_package(Tidyp REQUIRED)
find_package(ZLIB 1.2.7 REQUIRED)
find_package(XercesC 3.1.1 REQUIRED)
find_package(Xqilla 2.3.0 REQUIRED)
find_package(XSD 3.3.0 REQUIRED)

#
# Local include directories
#

include_directories(
  ${CMAKE_SOURCE_DIR}/cpp
  ${CMAKE_BINARY_DIR}/cpp
  ${CMAKE_SOURCE_DIR}/cpp/SPL
  ${CMAKE_SOURCE_DIR}/cpp/SPL/include
  ${CMAKE_BINARY_DIR}/cpp/SPL/include
  ${CMAKE_SOURCE_DIR}/cpp/SPL/toolkit/impl/include
  ${CMAKE_SOURCE_DIR}/schema
  ${CMAKE_BINARY_DIR}/schema)

#
# Enable testing
#

enable_testing()

#
# Subdirectories
#

add_subdirectory(cpp)
add_subdirectory(messages)
add_subdirectory(pkgconfigcfg)
add_subdirectory(schema)

#
# Build product file
#

BuildProductFile(PRODUCT_FILE)
add_custom_target(build_prodfile ALL DEPENDS ${PRODUCT_FILE})
install(FILES ${PRODUCT_FILE} DESTINATION .)

#
# A timeout for every test that sets none of its own: ctest has no default,
# so a test that hangs would hold its CI step until the step's timeout (60-90
# minutes). The slowest of those tests took 8.4 s on CI (console-line-test
# under TSan; 8.0 s without a sanitizer); the transport and data store tests
# set longer ones.
#
set(TEST_TIMEOUT 300 CACHE STRING "Timeout in seconds of the tests that set none of their own")
function(streams_default_test_timeout dir)
  get_property(tests DIRECTORY "${dir}" PROPERTY TESTS)
  foreach(test IN LISTS tests)
    get_property(has_timeout TEST "${test}" DIRECTORY "${dir}" PROPERTY TIMEOUT SET)
    if(NOT has_timeout)
      set_property(TEST "${test}" DIRECTORY "${dir}" PROPERTY TIMEOUT ${TEST_TIMEOUT})
    endif()
  endforeach()
  get_property(subdirs DIRECTORY "${dir}" PROPERTY SUBDIRECTORIES)
  foreach(subdir IN LISTS subdirs)
    streams_default_test_timeout("${subdir}")
  endforeach()
endfunction()
streams_default_test_timeout("${CMAKE_CURRENT_SOURCE_DIR}")
