# SPDX-License-Identifier: Apache-2.0

#
# Runtime images of OSStreams built with the modern toolchain: the install
# tree of a streams-builder-modern build on Ubuntu 24.04, with the shared
# libraries the runtime needs and OpenJDK 17. The libraries that Ubuntu does
# not package come from the builder image the install was built with. Two
# targets:
#
#   runtime  streams-runtime:7.<arch>.<build type>. What runs on Kubernetes:
#            the instance operator (controller), its bundle repository
#            (redis-server) and the processing elements, whose bootstrap
#            fetches the bundle with redis-cli and unpacks it with unzip, and
#            Python 3.12 for Python applications. The Java runtime, not the
#            JDK, and no C++ compiler. Runs as the
#            streams user (uid 2098, gid 2015), the identity the controller
#            gives the processing element pods.
#   sdk      streams-runtime-modern:7.<arch>.<build type>. The runtime plus
#            what sc needs to compile applications: g++ with the headers and
#            libraries of the generated code, and the JDK (javac for Java
#            operators, jar for bundles); and the DITA Open Toolkit for
#            spl-make-doc. Runs as root.
#
# The build context is prepared by ./prepare (`make build` or
# `make build-runtime` in this directory), which copies the install tree of
# the build into it.
#

ARG DOCKER_REGISTRY=docker.io
ARG DOCKER_NAMESPACE=openstreams
ARG DOCKER_ARCH=x86_64
ARG UBUNTU_IMAGE=ubuntu:24.04

FROM ${DOCKER_REGISTRY}/${DOCKER_NAMESPACE}/streams-builder-modern:7.${DOCKER_ARCH} AS builder

#
# What both images share.
#
FROM ${UBUNTU_IMAGE} AS base
ARG DEBIAN_FRONTEND=noninteractive

# Locale, as in the builder.
RUN apt-get update \
 && apt-get install -y --no-install-recommends ca-certificates locales \
 && sed -i 's/^# *en_US.UTF-8/en_US.UTF-8/' /etc/locale.gen \
 && locale-gen \
 && rm -rf /var/lib/apt/lists/*
ENV LANG=en_US.UTF-8 \
    LC_ALL=en_US.UTF-8

# Java 17: the Java runtime, which the controller and the Java operators of
# processing elements run on; the sdk image adds the JDK. libjvm.so is in
# $JAVA_HOME/lib/server. unzip unpacks bundles in the processing element
# bootstrap (streams-k8s-bootstrap).
RUN apt-get update \
 && apt-get install -y --no-install-recommends openjdk-17-jre-headless unzip \
 && ln -s "$(dirname "$(dirname "$(readlink -f /usr/bin/java)")")" /usr/lib/jvm/java-17 \
 && rm -rf /var/lib/apt/lists/*
ENV JAVA_HOME=/usr/lib/jvm/java-17

# The shared libraries of the runtime, and redis for the bundle repository
# and checkpointing. libmimalloc2.0 is the default heap allocator of the
# processing elements: their launchers preload it unless STREAMS_ALLOCATOR=glibc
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
        redis-server \
        redis-tools \
 && rm -rf /var/lib/apt/lists/*

# Python 3.12 for processing elements of Python applications
# (contrib/streamsx.topology): their operators load libpython3.12 and
# unpickle the application's functions with dill, the same distribution
# packages as in the builder. About 40 MB.
RUN apt-get update \
 && apt-get install -y --no-install-recommends libpython3.12t64 python3-dill \
 && rm -rf /var/lib/apt/lists/*

# Libraries built from source in the builder (libantlr3c, XQilla, decNumber++,
# aws-sdk-cpp, prometheus-cpp, ...).
COPY --from=builder /usr/local/lib/ /usr/local/lib/

ENV STREAMS_INSTALL=/usr/local/streams
ENV PATH="/usr/local/streams/bin:${PATH}"
RUN echo "/usr/local/lib" > /etc/ld.so.conf.d/usr-local.conf \
 && echo "${JAVA_HOME}/lib/server" > /etc/ld.so.conf.d/openjdk.conf \
 && echo "${STREAMS_INSTALL}/lib" > /etc/ld.so.conf.d/streams.conf \
 && echo "${STREAMS_INSTALL}/system/impl/lib" >> /etc/ld.so.conf.d/streams.conf

#
# streams-runtime: Kubernetes.
#
FROM base AS runtime
ARG DEBIAN_FRONTEND=noninteractive
ARG BUILD_TYPE

RUN ([ "${BUILD_TYPE}" != "debug" ] \
     || (apt-get update \
         && apt-get install -y --no-install-recommends gdb valgrind \
         && rm -rf /var/lib/apt/lists/*)) \
 && groupadd -g 2015 streams \
 && useradd -m -u 2098 -g 2015 -s /bin/bash streams

COPY build.json /etc/
COPY install /usr/local/streams
RUN ldconfig

LABEL org.opencontainers.image.title="streams-runtime" \
      org.opencontainers.image.description="OSStreams runtime for Kubernetes: Ubuntu 24.04, OpenJDK 17 JRE" \
      org.opencontainers.image.licenses="Apache-2.0"

USER 2098:2015
WORKDIR /home/streams

#
# streams-runtime-modern: the runtime and the SPL compiler.
#
FROM base AS sdk
ARG DEBIAN_FRONTEND=noninteractive
ARG BUILD_TYPE

# Perl modules of the compiler, procps, and the debuggers of debug builds.
RUN apt-get update \
 && apt-get install -y --no-install-recommends \
        libxml-simple-perl \
        libxml-sax-expat-perl \
        libxml-sax-perl \
        libparse-recdescent-perl \
        libyaml-perl \
        perl \
        procps \
 && ([ "${BUILD_TYPE}" != "debug" ] || apt-get install -y --no-install-recommends gdb valgrind) \
 && rm -rf /var/lib/apt/lists/*

# The compiler toolchain, required for SC, with the headers and link libraries
# that the generated code uses (see dst-pe-ext.pc and dst-spl-pe-install*.pc),
# and the JDK: sc compiles Java operators with javac (javax.tools) and
# spl-bundle-builder runs jar.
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
        openjdk-17-jdk-headless \
        python3-dev \
        zlib1g-dev \
 && rm -rf /var/lib/apt/lists/*

# Headers of the libraries built from source, and the DITA Open Toolkit that
# spl-make-doc runs.
COPY --from=builder /usr/local/include/ /usr/local/include/
COPY --from=builder /usr/local/DITA-OT1.5.4/ /usr/local/DITA-OT1.5.4/

# Add the doas script
#
COPY doas /usr/local/bin/

COPY build.json /etc/
COPY install /usr/local/streams
RUN ldconfig

LABEL org.opencontainers.image.title="streams-runtime-modern" \
      org.opencontainers.image.description="OSStreams runtime and SPL compiler: Ubuntu 24.04, OpenJDK 17, gcc 13" \
      org.opencontainers.image.licenses="Apache-2.0"
