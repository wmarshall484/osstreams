# SPDX-License-Identifier: Apache-2.0

#
# streams-runtime-modern: runs OSStreams built with the modern toolchain.
#
# The counterpart of images/runtime for the streams-builder-modern build:
# Ubuntu 24.04 with the shared libraries the runtime needs, OpenJDK 17,
# and g++ with the headers and libraries that sc needs to compile
# applications. The libraries that Ubuntu does not package come from the
# builder image the install was built with.
#
# The build context is prepared by ./prepare (`make build` in this directory),
# which copies the install tree of the build into it.
#

ARG DOCKER_REGISTRY=docker.io
ARG DOCKER_NAMESPACE=openstreams
ARG DOCKER_ARCH=x86_64
ARG UBUNTU_IMAGE=ubuntu:24.04

FROM ${DOCKER_REGISTRY}/${DOCKER_NAMESPACE}/streams-builder-modern:7.${DOCKER_ARCH} AS builder

FROM ${UBUNTU_IMAGE}
ARG DEBIAN_FRONTEND=noninteractive
ARG BUILD_TYPE

# Locale, as in the builder.
RUN apt-get update \
 && apt-get install -y --no-install-recommends ca-certificates locales \
 && sed -i 's/^# *en_US.UTF-8/en_US.UTF-8/' /etc/locale.gen \
 && locale-gen \
 && rm -rf /var/lib/apt/lists/*
ENV LANG=en_US.UTF-8 \
    LC_ALL=en_US.UTF-8

# Java 17. The JDK rather than the JRE: sc runs jar to make the application
# bundle. libjvm.so is in $JAVA_HOME/lib/server.
RUN apt-get update \
 && apt-get install -y --no-install-recommends openjdk-17-jdk-headless \
 && ln -s "$(dirname "$(dirname "$(readlink -f /usr/bin/java)")")" /usr/lib/jvm/java-17 \
 && rm -rf /var/lib/apt/lists/*
ENV JAVA_HOME=/usr/lib/jvm/java-17

# The shared libraries of the runtime, and redis for checkpointing.
# libmimalloc2.0 is the default heap allocator of the processing elements:
# their launchers preload it unless STREAMS_ALLOCATOR=glibc
# (system/impl/bin/streams-allocator).
RUN apt-get update \
 && apt-get install -y --no-install-recommends \
        libbinutils \
        libboost-atomic1.83.0 \
        libboost-chrono1.83.0 \
        libboost-date-time1.83.0 \
        libboost-filesystem1.83.0 \
        libboost-iostreams1.83.0 \
        libboost-program-options1.83.0 \
        libboost-random1.83.0 \
        libboost-regex1.83.0 \
        libboost-system1.83.0 \
        libboost-thread1.83.0 \
        libcap2 \
        libcurl4t64 \
        libhiredis1.1.0 \
        libicu74 \
        libldap2 \
        libmimalloc2.0 \
        libpam0g \
        libprotobuf32t64 \
        librocksdb8.9 \
        libssl3t64 \
        libtecla1t64 \
        libxerces-c3.2t64 \
        libxml2 \
        libxslt1.1 \
        zlib1g \
        \
        libxml-simple-perl \
        libxml-sax-expat-perl \
        libxml-sax-perl \
        libparse-recdescent-perl \
        libyaml-perl \
        perl \
        \
        procps \
        redis-server \
 && ([ "${BUILD_TYPE}" != "debug" ] || apt-get install -y --no-install-recommends gdb valgrind) \
 && rm -rf /var/lib/apt/lists/*

# The compiler toolchain, required for SC, with the headers and link libraries
# that the generated code uses (see dst-pe-ext.pc and dst-spl-pe-install*.pc).
RUN apt-get update \
 && apt-get install -y --no-install-recommends \
        g++ \
        make \
        libboost1.83-dev \
        libboost-filesystem1.83-dev \
        libboost-iostreams1.83-dev \
        libiberty-dev \
        libicu-dev \
        libssl-dev \
        libtecla-dev \
        libxerces-c-dev \
        libxml2-dev \
        zlib1g-dev \
 && rm -rf /var/lib/apt/lists/*

# Libraries built from source in the builder (libantlr3c, XQilla, decNumber++,
# aws-sdk-cpp, ...), and the DITA Open Toolkit that spl-make-doc runs.
COPY --from=builder /usr/local/lib/ /usr/local/lib/
COPY --from=builder /usr/local/include/ /usr/local/include/
COPY --from=builder /usr/local/DITA-OT1.5.4/ /usr/local/DITA-OT1.5.4/

# Add the doas script
#
COPY doas /usr/local/bin/

# Build information
#
COPY build.json /etc/

# Add the install files
#
ENV STREAMS_INSTALL=/usr/local/streams
ENV PATH="/usr/local/streams/bin:${PATH}"
COPY install /usr/local/streams

# Update ld.so.conf
#
RUN echo "/usr/local/lib" > /etc/ld.so.conf.d/usr-local.conf \
 && echo "${JAVA_HOME}/lib/server" > /etc/ld.so.conf.d/openjdk.conf \
 && echo "${STREAMS_INSTALL}/lib" > /etc/ld.so.conf.d/streams.conf \
 && echo "${STREAMS_INSTALL}/system/impl/lib" >> /etc/ld.so.conf.d/streams.conf \
 && ldconfig

LABEL org.opencontainers.image.title="streams-runtime-modern" \
      org.opencontainers.image.description="OSStreams runtime: Ubuntu 24.04, OpenJDK 17, gcc 13" \
      org.opencontainers.image.licenses="Apache-2.0"
