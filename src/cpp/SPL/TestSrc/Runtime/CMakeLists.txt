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

file(GLOB SOURCES RELATIVE ${CMAKE_CURRENT_SOURCE_DIR} *.cpp)

list(REMOVE_ITEM SOURCES 
  XmlTest.cpp)

add_format_target(spl_testsrc_runtime_format SOURCES)

#
# NOTE(xrg): TumblingWindow.h uses a BOOST_STATIC_ASSERT that does not play
# well with clang-tidy. Once this is fixed, please uncomment the line below:
#
# add_lint_target(spl_testsrc_runtime_lint gnu++17 SOURCES)
#

foreach(SOURCE ${SOURCES})
  get_filename_component(FILENAME ${SOURCE} NAME_WE)
  CamelToSnakeWithSep(BINARY ${FILENAME} "-")
  add_executable(${BINARY} ${SOURCE})
  target_link_libraries(${BINARY} -Wl,-z,defs streams-spl-compiler)
  add_test(NAME ${BINARY}-test COMMAND ${BINARY})
  set_property(TEST ${BINARY}-test PROPERTY ENVIRONMENT
    "STREAMS_INSTALL=${INSTALL_DIR}")
endforeach()

#
# The data plane's TLS: the test makes its certificates and CRLs with
# OpenSSL, at run time, and runs a sender and a receiver per case (each case
# waits a few seconds for what must not arrive; those of new TLS files wait
# for the runtime to read them again, every 10 s at most).
#
target_link_libraries(transport-tls-test ${OPENSSL_LIBRARIES})
set_property(TEST transport-tls-test-test PROPERTY TIMEOUT 600)

#
# What a sender of a consistent region drops after its connection breaks and
# comes back (until a ResetMarker): a sender and two receivers per case.
#
set_property(TEST transport-reconnect-test-test PROPERTY TIMEOUT 120)

#
# The checkpoint store adapters: the redis adapter with a redis-server of its
# own when there is one, and the whole test once more with mimalloc preloaded
# (system/impl/bin/streams-allocator) where it is installed, except in
# sanitizer builds, whose run-time library replaces malloc.
#
find_program(REDIS_SERVER redis-server)
find_library(MIMALLOC_LIBRARY NAMES libmimalloc.so.2)
set(DATA_STORE_TEST_ENVIRONMENT "STREAMS_INSTALL=${INSTALL_DIR}")
if(REDIS_SERVER)
  list(APPEND DATA_STORE_TEST_ENVIRONMENT "REDIS_SERVER=${REDIS_SERVER}")
endif()
set_property(TEST data-store-adapter-test-test PROPERTY ENVIRONMENT
  ${DATA_STORE_TEST_ENVIRONMENT})
set_property(TEST data-store-adapter-test-test PROPERTY TIMEOUT 300)
if(MIMALLOC_LIBRARY AND NOT SANITIZE)
  add_test(NAME data-store-adapter-test-mimalloc-test COMMAND data-store-adapter-test)
  set_property(TEST data-store-adapter-test-mimalloc-test PROPERTY ENVIRONMENT
    ${DATA_STORE_TEST_ENVIRONMENT} "LD_PRELOAD=${MIMALLOC_LIBRARY}")
  set_property(TEST data-store-adapter-test-mimalloc-test PROPERTY TIMEOUT 300)
endif()
