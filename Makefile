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

PWD := $(shell pwd)
NPROC ?= $(shell nproc --all)
BUILD_TYPE ?= Debug

DOCKER_NAMESPACE ?= openstreams
DOCKER_REGISTRY ?= docker.io

IMAGE_BUILD = $(shell echo "$(BUILD_TYPE)" | tr '[:upper:]' '[:lower:]')

#
# Builder container settings, used by every target that runs in the builder.
#
#  BUILDER_IMAGE    image the build runs in. Default: MODERN_BUILDER_IMAGE,
#                   the Ubuntu 24.04 / gcc 13 / Java 17 toolchain. The legacy
#                   CentOS 7 / gcc 4.8 toolchain image, LEGACY_BUILDER_IMAGE,
#                   stays selectable: make BUILDER_IMAGE=<legacy image> ...
#  DOCKER_RUN_ARGS  extra `docker run` arguments: proxy variables, extra mounts,
#                   `--network host`, ... Quote values that contain spaces, e.g.
#                   DOCKER_RUN_ARGS='-e JAVA_TOOL_OPTIONS="-Da=1 -Db=2"'.
#                   Newlines are allowed; whitespace runs collapse to a space.
#  DOCKER_TTY       terminal flags for `docker run`: `-it` when stdin is a
#                   terminal, empty otherwise (CI, pipes, cron).
#  AS_UID, AS_GID   identity the build runs as (default: the caller). The
#                   image's `doas` maps it to a `builder` user so that files in
#                   the source tree stay owned by the caller; uid 0 runs the
#                   command directly as root instead.
#  M2_DIR           host Maven cache shared with the container.
#  CCACHE_DIR       host directory of a ccache cache (unset: none). When set,
#                   it is mounted into the builder at the same path and the
#                   runtime's C and C++ compilations go through ccache, which
#                   the builder image has (src/Makefile). CI sets it
#                   (docs/modernization/BUILDING.md, Continuous integration).
#  SANITIZE         GCC sanitizers for the runtime build, e.g. address,undefined
#                   (see docs/modernization/SANITIZERS.md).
#  CMD              shell command line run by the `shell` target.
#
# Fuzzing (docs/modernization/FUZZING.md) runs in FUZZ_IMAGE, the builder plus
# clang's libFuzzer runtime (`make fuzz-image` builds it):
#
#  FUZZ_TARGETS     fuzz targets to build or run (default: all)
#  FUZZ_TIME        seconds each target runs in `fuzz-run` (default: 300)
#  FUZZ_JOBS        fuzzing processes per target in `fuzz-run` (default: 1)
#
MODERN_BUILDER_IMAGE := $(DOCKER_REGISTRY)/$(DOCKER_NAMESPACE)/streams-builder-modern:7.$(shell uname -m)
LEGACY_BUILDER_IMAGE := $(DOCKER_REGISTRY)/$(DOCKER_NAMESPACE)/streams-builder:6.$(shell uname -m)
FUZZ_IMAGE ?= $(DOCKER_REGISTRY)/$(DOCKER_NAMESPACE)/streams-fuzz:7.$(shell uname -m)
BUILDER_IMAGE ?= $(MODERN_BUILDER_IMAGE)
DOCKER_RUN_ARGS ?=
DOCKER_TTY ?= $(shell test -t 0 && echo -it)
AS_UID ?= $(shell id -u)
AS_GID ?= $(shell id -g)
M2_DIR ?= $(HOME)/.m2
CCACHE_DIR ?=

ifeq ($(AS_UID),0)
BUILDER_HOME := /root
BUILDER_ENTRY := bash -c
else
BUILDER_HOME := /home/builder
BUILDER_ENTRY = doas $(AS_UID) $(AS_GID) $(PWD)
endif

# Quote $(1) as a single shell word.
shell_quote = '$(subst ','\'',$(1))'

# Variables passed to the in-container make. NPROC is only passed when set
# explicitly so that the container's defaults (Maven test fork count) are kept.
BUILD_ARGS := BUILD_TYPE=$(BUILD_TYPE)
ifneq ($(origin NPROC),file)
BUILD_ARGS += NPROC=$(NPROC)
endif
ifneq ($(SANITIZE),)
BUILD_ARGS += SANITIZE=$(SANITIZE)
endif
FUZZ_VARS := FUZZ_TARGETS FUZZ_TIME FUZZ_JOBS
BUILD_ARGS += $(foreach v,$(FUZZ_VARS),$(if $($(v)),$(v)=$(call shell_quote,$($(v)))))


# Runtime build settings, also passed to the in-container make:
#  HARDENING   hardening level of the runtime and of the applications sc
#              compiles: ON (default), FULL or OFF
#              (docs/modernization/HARDENING.md).
#  CMAKE_ARGS  extra CMake arguments for the runtime, e.g.
#              CMAKE_ARGS=-DHARDENING_GLIBCXX_ASSERTIONS=ON.
HARDENING ?= ON
BUILD_ARGS += HARDENING=$(HARDENING)
ifneq ($(strip $(CMAKE_ARGS)),)
BUILD_ARGS += CMAKE_ARGS=$(call shell_quote,$(strip $(CMAKE_ARGS)))
endif

# $(call in_builder,COMMAND LINE): run a shell command line in the builder
# container, from the source tree, with the in-container targets selected.
in_builder = docker run --rm $(DOCKER_TTY) \
	-e DOCKER=1 -e SOURCE_PATH=$(PWD) -w $(PWD) \
	-v $(PWD):$(PWD):rw \
	-v $(M2_DIR):$(BUILDER_HOME)/.m2:rw \
	$(if $(CCACHE_DIR),-v $(CCACHE_DIR):$(CCACHE_DIR):rw -e CCACHE_DIR=$(CCACHE_DIR)) \
	$(strip $(DOCKER_RUN_ARGS)) \
	$(BUILDER_IMAGE) $(BUILDER_ENTRY) $(call shell_quote,$(1))

BUILDER_TARGETS := platform platform-test runtime runtime-doc runtime-test format lint \
	python-toolkit python-test messages-test threading-test tuples-test java-test
# Targets that run in FUZZ_IMAGE instead of BUILDER_IMAGE.
FUZZ_TARGETS_IN_IMAGE := fuzz-build fuzz-run

.PHONY: all info prepare builder builder-legacy $(BUILDER_TARGETS) shell \
	fuzz-image $(FUZZ_TARGETS_IN_IMAGE) \
	interactive clean test image

all: info platform runtime

# Build the modern builder image locally (push it with
# `make -C docker builder-modern-push`).
builder:
	@make -C docker \
		DOCKER_NAMESPACE=$(DOCKER_NAMESPACE) \
		DOCKER_REGISTRY=$(DOCKER_REGISTRY) \
		builder-modern

# Build the fuzzing image (the modern builder plus clang's libFuzzer runtime)
# locally from the modern builder image.
fuzz-image:
	@DOCKER_BUILDKIT=1 docker build \
		--build-arg BUILDER_IMAGE=$(MODERN_BUILDER_IMAGE) \
		-f docker/images/fuzz/Dockerfile -t $(FUZZ_IMAGE) docker

# Build the legacy builder image and the package images it is made of, and
# push them all.
builder-legacy:
	@make -C docker builder

info:
	@echo "Building using ${NPROC} processors"

prepare:
	@mkdir -p $(M2_DIR)

ifeq ($(DOCKER),)

$(BUILDER_TARGETS): prepare
	@$(call in_builder,make $(BUILD_ARGS) $@)

$(FUZZ_TARGETS_IN_IMAGE): BUILDER_IMAGE = $(FUZZ_IMAGE)
$(FUZZ_TARGETS_IN_IMAGE): prepare
	@$(call in_builder,make $(BUILD_ARGS) $@)

# Run CMD in the builder, e.g. `make shell CMD='gcc --version && mvn -v'`;
# without CMD, open a shell (same as `interactive`). CMD reaches the container
# shell verbatim, so `$VAR` there refers to the container environment.
shell: prepare
	@$(call in_builder,$(or $(value CMD),bash))

interactive: prepare
	@$(call in_builder,bash)

else

platform:
	@mvn -ntp -T ${NPROC} package

platform-test:
	@mvn -ntp -T ${NPROC} -DskipTests=false -Dassembly.skipAssembly=true package

runtime:
	@make -C src -f Makefile NPROC=$(NPROC) BUILD_TYPE=$(BUILD_TYPE) SANITIZE=$(SANITIZE)

runtime-doc:
	@make -C src -f Makefile NPROC=$(NPROC) BUILD_TYPE=$(BUILD_TYPE) doc

runtime-test:
	@make -C src -f Makefile BUILD_TYPE=$(BUILD_TYPE) test

format:
	@make -C src -f Makefile BUILD_TYPE=$(BUILD_TYPE) format

lint:
	@make -C src -f Makefile BUILD_TYPE=$(BUILD_TYPE) lint

# Python applications (contrib/streamsx.topology): build the toolkit into the
# install tree, and compile and run the sample application standalone.
python-toolkit:
	@STREAMS_INSTALL=$(shell tools/build-info --installdir) contrib/streamsx.topology/build.sh

python-test:
	@STREAMS_INSTALL=$(shell tools/build-info --installdir) contrib/streamsx.topology/tests/standalone.sh

messages-test:
	@STREAMS_INSTALL=$(shell tools/build-info --installdir) tests/toolkits/messageset/test.sh

# End-to-end test of the threading models: compile tests/runtime/threading with sc and
# run each application standalone (LOOP=n repeats the runs).
threading-test:
	@STREAMS_INSTALL=$(shell tools/build-info --installdir) tests/runtime/threading/test.sh

# Tuple types end to end: compile tests/runtime/tuples with typed and with facade tuples, run
# it standalone and compare its output with the expected one.
tuples-test:
	@STREAMS_INSTALL=$(shell tools/build-info --installdir) tests/runtime/tuples/test.sh

# The JVM of sc, spl-make-toolkit and the PE with each heap allocator: compile
# tests/runtime/java (a Java primitive operator, Java functions, JavaOp) with sc
# and run it standalone with STREAMS_ALLOCATOR=glibc and =mimalloc.
java-test:
	@STREAMS_INSTALL=$(shell tools/build-info --installdir) tests/runtime/java/test.sh

# libFuzzer builds of the fuzz targets, against the runtime built by
# `make runtime` (docs/modernization/FUZZING.md).
fuzz-build:
	@tools/fuzz/build.sh

fuzz-run:
	@tools/fuzz/run.sh

shell:
	@bash -c $(call shell_quote,$(or $(value CMD),bash))

interactive:
	@bash

endif

clean:
	@rm -rf build

#
# Runtime images, from the install tree of the last `make runtime` (modern
# toolchain). Built locally; the push targets publish them.
#
#  runtime-image-*         streams-runtime:7.<arch>.<build type>: what the
#                          Kubernetes controller and processing elements run
#                          (deploy/helm/osstreams)
#  runtime-modern-image-*  streams-runtime-modern:7.<arch>.<build type>: the
#                          runtime and the SPL compiler (sc)
#
# The legacy (CentOS 7) runtime image is `make -C docker runtime`.
#
# DOCKER_BUILD_ARGS passes extra `docker build` arguments, e.g. --network host.
#

runtime-image-build:
	@make -C docker \
		DOCKER_NAMESPACE=$(DOCKER_NAMESPACE) \
		DOCKER_REGISTRY=$(DOCKER_REGISTRY) \
		BUILD_TYPE=$(BUILD_TYPE) \
		runtime-k8s

image-build: runtime-image-build

runtime-image-push:
	@make -C docker \
		DOCKER_NAMESPACE=$(DOCKER_NAMESPACE) \
		DOCKER_REGISTRY=$(DOCKER_REGISTRY) \
		BUILD_TYPE=$(BUILD_TYPE) \
		runtime-k8s-push

image-push: runtime-image-push

runtime-modern-image-build:
	@make -C docker \
		DOCKER_NAMESPACE=$(DOCKER_NAMESPACE) \
		DOCKER_REGISTRY=$(DOCKER_REGISTRY) \
		BUILD_TYPE=$(BUILD_TYPE) \
		runtime-modern

runtime-modern-image-push:
	@make -C docker \
		DOCKER_NAMESPACE=$(DOCKER_NAMESPACE) \
		DOCKER_REGISTRY=$(DOCKER_REGISTRY) \
		BUILD_TYPE=$(BUILD_TYPE) \
		runtime-modern-push

#
# Multi-architecture manifest of the runtime image, streams-runtime:7.<build
# type>, the controller's default processing element image when
# STREAMS_RUNTIME_IMAGE is not set. Push the per-architecture images first.
#

runtime-manifest-build-x86:
	@docker manifest create --amend --insecure \
		$(DOCKER_REGISTRY)/$(DOCKER_NAMESPACE)/streams-runtime:7.${IMAGE_BUILD} \
		$(DOCKER_REGISTRY)/$(DOCKER_NAMESPACE)/streams-runtime:7.x86_64.${IMAGE_BUILD}

manifest-build-x86: runtime-manifest-build-x86

runtime-manifest-build:
	@docker manifest create --amend --insecure \
		$(DOCKER_REGISTRY)/$(DOCKER_NAMESPACE)/streams-runtime:7.${IMAGE_BUILD} \
		$(DOCKER_REGISTRY)/$(DOCKER_NAMESPACE)/streams-runtime:7.ppc64le.${IMAGE_BUILD} \
		$(DOCKER_REGISTRY)/$(DOCKER_NAMESPACE)/streams-runtime:7.x86_64.${IMAGE_BUILD}

manifest-build: runtime-manifest-build

runtime-manifest-push:
	@docker manifest push --purge --insecure \
		$(DOCKER_REGISTRY)/$(DOCKER_NAMESPACE)/streams-runtime:7.${IMAGE_BUILD}

manifest-push: runtime-manifest-push
