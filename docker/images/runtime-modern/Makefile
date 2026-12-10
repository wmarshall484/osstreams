# SPDX-License-Identifier: Apache-2.0

#
# streams-runtime-modern image. Needs the install tree of a build made in the
# streams-builder-modern image (`make platform runtime` at the top level), and
# that builder image. Usually driven from the top level:
#
#   make runtime-modern-image-build BUILD_TYPE=Release
#
# Variables:
#
#   BUILD_TYPE         build type of the install tree, part of the image tag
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

NAME := streams-runtime-modern
BUILD := $(shell echo "$(BUILD_TYPE)" | tr '[:upper:]' '[:lower:]')
VERSION := 7.$(DOCKER_ARCH).$(BUILD)
IMAGE ?= $(DOCKER_REGISTRY)/$(DOCKER_NAMESPACE)/$(NAME):$(VERSION)

REPO_ROOT := $(realpath $(CURDIR)/../../..)
WORKDIR := $(REPO_ROOT)/build/images/runtime-modern

PROXY_VARS := HTTPS_PROXY https_proxy HTTP_PROXY http_proxy NO_PROXY no_proxy
PROXY_ARGS := $(foreach v,$(PROXY_VARS),$(if $($(v)),--build-arg '$(v)=$($(v))'))

.PHONY: build push

build:
	@./prepare $(REPO_ROOT) $(WORKDIR)
	docker build \
		--build-arg DOCKER_ARCH=$(DOCKER_ARCH) \
		--build-arg DOCKER_NAMESPACE=$(DOCKER_NAMESPACE) \
		--build-arg DOCKER_REGISTRY=$(DOCKER_REGISTRY) \
		--build-arg BUILD_TYPE=$(BUILD) \
		$(PROXY_ARGS) \
		$(DOCKER_BUILD_ARGS) \
		-t $(IMAGE) \
		$(WORKDIR)

push:
	docker push $(IMAGE)
