# SPDX-License-Identifier: Apache-2.0

#
# Modern builder image. Usually driven from docker/Makefile:
#
#   make -C docker builder-modern         # build the image
#   make -C docker builder-modern-test    # smoke-test the image
#
# Variables:
#
#   NPROC              parallel jobs inside each from-source stage (default 2)
#   WITH_AWS_SDK       1 (default) builds aws-sdk-cpp (S3 only); 0 leaves it out,
#                      and the S3/object storage checkpoint adapters are then
#                      skipped by the CMake build
#   BUILD_CA           PEM file with an extra CA certificate that downloads
#                      trust, for TLS-intercepting proxies. Passed as a BuildKit
#                      secret: it is never stored in the image.
#   DOCKER_BUILD_ARGS  extra `docker build` arguments, e.g. --network host
#
# HTTPS_PROXY/https_proxy/NO_PROXY/no_proxy (and the HTTP ones) are forwarded
# from the environment as build arguments. Docker does not keep these
# predefined proxy arguments in the image.
#

DOCKER_ARCH ?= $(shell uname -m)
DOCKER_NAMESPACE ?= openstreams
DOCKER_REGISTRY ?= docker.io
NPROC ?= 2
WITH_AWS_SDK ?= 1
BUILD_CA ?=
DOCKER_BUILD_ARGS ?=

NAME := streams-builder-modern
VERSION := 7.$(DOCKER_ARCH)
IMAGE ?= $(DOCKER_REGISTRY)/$(DOCKER_NAMESPACE)/$(NAME):$(VERSION)

# The build context is docker/, for the in-tree decNumber sources and doas.
CONTEXT := $(realpath $(CURDIR)/../..)

PROXY_VARS := HTTPS_PROXY https_proxy HTTP_PROXY http_proxy NO_PROXY no_proxy
PROXY_ARGS := $(foreach v,$(PROXY_VARS),$(if $($(v)),--build-arg '$(v)=$($(v))'))
, := ,
SECRET_ARGS := $(if $(BUILD_CA),--secret id=build_ca$(,)src=$(abspath $(BUILD_CA)))

.PHONY: build test push shell

build:
	DOCKER_BUILDKIT=1 docker build \
		--build-arg NPROC=$(NPROC) \
		--build-arg WITH_AWS_SDK=$(WITH_AWS_SDK) \
		$(PROXY_ARGS) \
		$(SECRET_ARGS) \
		$(DOCKER_BUILD_ARGS) \
		-f $(CURDIR)/Dockerfile \
		-t $(IMAGE) \
		$(CONTEXT)

test:
	docker run --rm \
		-v $(CURDIR)/smoke-test.sh:/smoke-test.sh:ro \
		$(IMAGE) bash /smoke-test.sh

push:
	docker push $(IMAGE)

shell:
	docker run --rm -it $(IMAGE) bash
