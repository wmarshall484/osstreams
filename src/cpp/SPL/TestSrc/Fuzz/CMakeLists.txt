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
# Fuzz targets (docs/modernization/FUZZING.md). Each *Fuzzer.cpp defines
# LLVMFuzzerTestOneInput. Here they are linked with FuzzReplayMain.cpp and the
# regular build flags (so also under SANITIZE=...), and each one replays its
# corpus in corpus/<binary name>/ as a unit test. The libFuzzer builds are made
# with clang by tools/fuzz/build.sh.
#

file(GLOB SOURCES RELATIVE ${CMAKE_CURRENT_SOURCE_DIR} *Fuzzer.cpp)

set(FORMAT_SOURCES ${SOURCES} FuzzReplayMain.cpp)
add_format_target(spl_testsrc_fuzz_format FORMAT_SOURCES)

# Targets that need the SPL compiler library; the others only need the runtime.
set(COMPILER_TARGETS spl-parser-fuzzer)

foreach(SOURCE ${SOURCES})
  get_filename_component(FILENAME ${SOURCE} NAME_WE)
  CamelToSnakeWithSep(BINARY ${FILENAME} "-")
  add_executable(${BINARY} ${SOURCE} FuzzReplayMain.cpp)
  if(BINARY IN_LIST COMPILER_TARGETS)
    target_link_libraries(${BINARY} -Wl,-z,defs streams-spl-compiler)
  else()
    target_link_libraries(${BINARY} -Wl,-z,defs streams-spl-runtime)
  endif()
  add_test(NAME ${BINARY}-test
    COMMAND ${BINARY} ${CMAKE_CURRENT_SOURCE_DIR}/corpus/${BINARY})
  set_property(TEST ${BINARY}-test PROPERTY ENVIRONMENT
      "STREAMS_INSTALL=${INSTALL_DIR}")
endforeach()
