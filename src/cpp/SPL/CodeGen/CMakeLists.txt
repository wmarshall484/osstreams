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

set(CMAKE_POSITION_INDEPENDENT_CODE 1)

file(GLOB SOURCES RELATIVE ${CMAKE_CURRENT_SOURCE_DIR} *.cpp *.h)

add_format_target(spl_codegen_format SOURCES)
add_lint_target(spl_codegen_lint gnu++17 SOURCES)

#
# sc compiles applications with the hardening flags of the runtime (see the
# top-level CMakeLists.txt and MakefileGenerator::createHeader).
#
string(STRIP "${HARDENING_FLAGS}" APP_HARDENING_CXXFLAGS)
set(APP_HARDENING 0)
if(NOT HARDENING_LEVEL STREQUAL "OFF")
  set(APP_HARDENING 1)
  if(HARDENING_GLIBCXX_ASSERTIONS)
    set(APP_HARDENING_CXXFLAGS "${APP_HARDENING_CXXFLAGS} -D_GLIBCXX_ASSERTIONS")
  endif()
endif()
set(APP_HARDENING_FORTIFY 0)
if(HARDENING_FORTIFY)
  set(APP_HARDENING_FORTIFY 1)
endif()
set_source_files_properties(MakefileGenerator.cpp PROPERTIES COMPILE_DEFINITIONS
  "STREAMS_HARDENING=${APP_HARDENING};STREAMS_HARDENING_FORTIFY=${APP_HARDENING_FORTIFY};STREAMS_HARDENING_CXXFLAGS=\"${APP_HARDENING_CXXFLAGS}\";STREAMS_HARDENING_LDFLAGS=\"${HARDENING_LINK_FLAGS}\"")

add_library(spl_codegen OBJECT ${SOURCES})
add_dependencies(spl_codegen schema_xsd streams_messages)
