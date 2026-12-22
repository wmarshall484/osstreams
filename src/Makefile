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

# -*- makefile -*-

PWD := $(shell pwd)

REPO_ROOT :=  $(realpath $(PWD)/..)
DST_TOOLS := $(REPO_ROOT)/tools
BUILD_INFO := $(DST_TOOLS)/build-info
DESTDIR := $(shell $(BUILD_INFO) --installdir)
INSTALL_DIR := $(shell $(BUILD_INFO) --installdir)

NPROC ?= 12
DST_BUILD_DIR ?= $(shell $(BUILD_INFO) --gendir)/objects
BUILD_TYPE ?= Debug

# Hardening level of the runtime and of the applications sc compiles: ON, FULL
# or OFF (docs/modernization/HARDENING.md). Always passed, so that leaving it
# out resets a build directory configured with another level; -DHARDENING=...
# in CMAKE_ARGS wins.
HARDENING ?= ON

# Extra CMake arguments for `configure` (e.g. -DWARNINGS_AS_ERRORS=OFF) and
# extra ninja arguments for `all` (e.g. -k 0 to keep going after errors).
CMAKE_ARGS ?=
NINJA_ARGS ?=

# Sanitizers to build with, e.g. SANITIZE=address,undefined. Always passed, so
# that leaving it out resets a previously configured build directory.
SANITIZE ?=
override CMAKE_ARGS += -DSANITIZE=$(SANITIZE)

# Compile through ccache when CCACHE_DIR names its cache and ccache is
# installed (CI: the top-level Makefile passes CCACHE_DIR into the builder).
# Always passed, so that leaving it out resets a configured build directory.
COMPILER_LAUNCHER := $(if $(and $(CCACHE_DIR),$(shell command -v ccache 2> /dev/null)),ccache)
override CMAKE_ARGS += -DCMAKE_C_COMPILER_LAUNCHER=$(COMPILER_LAUNCHER) -DCMAKE_CXX_COMPILER_LAUNCHER=$(COMPILER_LAUNCHER)

# CentOS names the ninja binary ninja-build; most other systems call it ninja.
NINJA ?= $(shell command -v ninja-build 2>/dev/null || echo ninja)

SPL_MAKE_TOOLKIT = LD_LIBRARY_PATH=$(INSTALL_DIR)/lib:$(INSTALL_DIR)/system/impl/lib STREAMS_INSTALL=$(INSTALL_DIR) $(INSTALL_DIR)/bin/spl-make-toolkit
SPL_MAKE_DOC = LD_LIBRARY_PATH=$(INSTALL_DIR)/lib:$(INSTALL_DIR)/system/impl/lib STREAMS_INSTALL=$(INSTALL_DIR) $(INSTALL_DIR)/bin/spl-make-doc

PACKAGE_VERSION = $(shell $(DST_TOOLS)/product-info --version V.R.M.L)
PKG_CONFIG_INSTALL = $(DST_TOOLS)/install-pkg-config $(shell $(DST_TOOLS)/build-info --pkgconfigdir)

.PHONY: dstconfig configure all test format lint install pkgconfig toolkits clean distclean

default: dstconfig configure all pkgconfig install toolkits

$(DST_BUILD_DIR)/cpp/dst-config.h:
	mkdir -p $(DST_BUILD_DIR)/cpp
	printf '#pragma once\n\n#define PACKAGE_VERSION "%s"\n' "$(PACKAGE_VERSION)" > $@

configure: $(DST_BUILD_DIR)/cpp/dst-config.h
	cd $(DST_BUILD_DIR); cmake -GNinja -DCMAKE_BUILD_TYPE=$(BUILD_TYPE) -DHARDENING=$(HARDENING) $(CMAKE_ARGS) $(PWD); cd $(PWD)

all:
	$(NINJA) -C $(DST_BUILD_DIR) -j $(NPROC) $(NINJA_ARGS) $@

doc:
	$(NINJA) -C $(DST_BUILD_DIR) -j $(NPROC) spl_doc_generate

# The install step also installs PKGCONFIG files in BUILD so that some tests
# using ${BUILD}/tools/bin/dst-pkg-config.sh can pass.
#
install:
	$(NINJA) -C $(DST_BUILD_DIR) $@
	$(PKG_CONFIG_INSTALL) pkgconfigcfg/*.pc.tmpl
	$(PKG_CONFIG_INSTALL) ${DST_BUILD_DIR}/cpp/SPL/pkgconfigcfg/*.pc

# Extra ctest arguments, e.g. CTEST_ARGS='-E expression-evaluator-test'.
CTEST_ARGS ?=

test:
ifeq ($(strip $(CTEST_ARGS)),)
	$(NINJA) -C $(DST_BUILD_DIR) test
else
	cd $(DST_BUILD_DIR) && ctest --force-new-ctest-process $(CTEST_ARGS)
endif

format:
	$(NINJA) -C $(DST_BUILD_DIR) streams_format

lint:
	$(NINJA) -C $(DST_BUILD_DIR) streams_lint

clean:
	$(NINJA) -C $(DST_BUILD_DIR) $@

distclean:
	rm -rf $(DST_BUILD_DIR)

standard-toolkit:
	$(SPL_MAKE_TOOLKIT) -i $(INSTALL_DIR)/toolkits/spl
	$(SPL_MAKE_DOC) --output-directory $(INSTALL_DIR)/toolkits/spl/doc/en_US/spldoc -t $(INSTALL_DIR)/toolkits/spl --doc-title "SPL standard Toolkit"

toolkits: standard-toolkit
