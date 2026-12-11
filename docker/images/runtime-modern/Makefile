# SPDX-License-Identifier: Apache-2.0

#
# Runtime images of the modern toolchain (see Dockerfile). They need the
# install tree of a build made in the streams-builder-modern image
# (`make platform runtime` at the top level), and that builder image. Usually
# driven from the top level:
#
#   make runtime-image-build BUILD_TYPE=Release          # streams-runtime
#   make runtime-modern-image-build BUILD_TYPE=Release   # streams-runtime-modern
#
# Targets: build, push (streams-runtime-modern, the `sdk` stage) and
# build-runtime, push-runtime (streams-runtime, the `runtime` stage).
#
# Variables:
#
#   BUILD_TYPE         build type of the install tree, part of the image tags
#   DOCKER_BUILD_ARGS  extra `docker build` arguments, e.g. --network host
#
# HTTPS_PROXY/https_proxy/NO_PROXY/no_proxy (and the HTTP ones) are forwarded
# from the environment as build arguments. Docker does not keep these
# predefined proxy arguments in the image.
#

DOCKER_ARCH ?= $(shell uname -m)
DOCKER_NAMESPACE ?= openstreams
DOCKER_REGISTRY ?= docker.io
BUILD_TYPE ?= Debug
DOCKER_BUILD_ARGS ?=

BUILD := $(shell echo "$(BUILD_TYPE)" | tr '[:upper:]' '[:lower:]')
VERSION := 7.$(DOCKER_ARCH).$(BUILD)
IMAGE ?= $(DOCKER_REGISTRY)/$(DOCKER_NAMESPACE)/streams-runtime-modern:$(VERSION)
RUNTIME_IMAGE ?= $(DOCKER_REGISTRY)/$(DOCKER_NAMESPACE)/streams-runtime:$(VERSION)

REPO_ROOT := $(realpath $(CURDIR)/../../..)
WORKDIR := $(REPO_ROOT)/build/images/runtime-modern

PROXY_VARS := HTTPS_PROXY https_proxy HTTP_PROXY http_proxy NO_PROXY no_proxy
PROXY_ARGS := $(foreach v,$(PROXY_VARS),$(if $($(v)),--build-arg '$(v)=$($(v))'))

# $(call docker_build,TARGET,IMAGE)
docker_build = docker build \
		--target $(1) \
		--build-arg DOCKER_ARCH=$(DOCKER_ARCH) \
		--build-arg DOCKER_NAMESPACE=$(DOCKER_NAMESPACE) \
		--build-arg DOCKER_REGISTRY=$(DOCKER_REGISTRY) \
		--build-arg BUILD_TYPE=$(BUILD) \
		$(PROXY_ARGS) \
		$(DOCKER_BUILD_ARGS) \
		-t $(2) \
		$(WORKDIR)

.PHONY: prepare build build-runtime push push-runtime

prepare:
	@./prepare $(REPO_ROOT) $(WORKDIR)

build: prepare
	$(call docker_build,sdk,$(IMAGE))

build-runtime: prepare
	$(call docker_build,runtime,$(RUNTIME_IMAGE))

push:
	docker push $(IMAGE)

push-runtime:
	docker push $(RUNTIME_IMAGE)
