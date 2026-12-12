# syntax=docker/dockerfile:1
# SPDX-License-Identifier: Apache-2.0

#
# streams-fuzz: the modern builder plus what clang's libFuzzer needs.
#
# The builder image has clang 18 (pulled in by clang-tidy-18) but not
# compiler-rt, which holds libFuzzer and clang's sanitizer runtimes. This image
# adds it, and llvm-symbolizer so that sanitizer reports have source lines. It
# is only used to build and run the fuzz targets (docs/modernization/FUZZING.md);
# the regular build never needs it.
#
# The packages are the same clang 18 release as the builder's clang-18
# (Ubuntu 24.04 ships one); apt refuses a mismatch through the versioned
# dependencies of libclang-rt-18-dev on clang-18's libraries.
#
# The build context is the docker/ directory:
#
#   docker build -f docker/images/fuzz/Dockerfile docker/
#

ARG BUILDER_IMAGE=docker.io/openstreams/streams-builder-modern:7.x86_64

FROM ${BUILDER_IMAGE}
ARG DEBIAN_FRONTEND=noninteractive

RUN apt-get update \
 && apt-get install -y --no-install-recommends \
        libclang-rt-18-dev \
        llvm-18 \
 && rm -rf /var/lib/apt/lists/* \
 && find "$(clang++-18 -print-resource-dir)/lib" -name 'libclang_rt.fuzzer*.a' | grep -q . \
 && ln -sf /usr/bin/llvm-symbolizer-18 /usr/local/bin/llvm-symbolizer

LABEL org.opencontainers.image.title="streams-fuzz" \
      org.opencontainers.image.description="OSStreams builder with clang 18 compiler-rt (libFuzzer, sanitizers)" \
      org.opencontainers.image.licenses="Apache-2.0"

CMD ["/bin/bash"]
