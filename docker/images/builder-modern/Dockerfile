# syntax=docker/dockerfile:1
# SPDX-License-Identifier: Apache-2.0

#
# streams-builder-modern: the modern toolchain builder for OSStreams.
#
# Ubuntu 24.04, gcc 13, CMake 3.28, Boost 1.83, ICU 74, OpenJDK 17, plus the
# dependencies that are not packaged by Ubuntu, built from pinned and
# checksummed sources in throw-away stages:
#
#   ANTLR 3.1.3        complete tool jar (bundles StringTemplate 3.2 and the
#                      ANTLR 2.7.7 runtime) -> /usr/local/lib/antlr-3.1.3.jar
#   libantlr3c 3.1.3   C runtime, --enable-64bit as in the legacy image
#   XQilla 2.3.4       against the distro xerces-c 3.2
#   prometheus-cpp     1.3.0, static + PIC, core/pull/push
#   decNumber++        the in-tree copy under docker/packages/decnumber
#   aws-sdk-cpp        1.11.x, BUILD_ONLY=s3 (skip with WITH_AWS_SDK=0)
#   DITA-OT 1.5.4      the full easy-install package (bundles Ant and Saxon),
#                      which spl-make-doc runs -> /usr/local/DITA-OT1.5.4
#
# Everything from source installs under /usr/local, where the CMake build and
# the generated pkg-config files look for it.
#
# Each of those stages removes its sources and build tree in the step that
# builds them, so that its layers (kept in CI's layer cache) hold only what it
# installs.
#
# The build context is the docker/ directory:
#
#   docker build -f docker/images/builder-modern/Dockerfile docker/
#
# See docker/images/builder-modern/README.md for proxies and private CAs.
#

ARG UBUNTU_IMAGE=ubuntu:24.04
ARG NPROC=2

ARG ANTLR3_VERSION=3.1.3
ARG ANTLR3_JAR_SHA256=09405aa83a5e5663befcd54b179e9642e7a7fc3879534cc3a1cdcb493c9081b8
ARG ANTLR3C_SHA256=6f4e7199afdb6fb78dcebb2415c43c3d066340c9c3a91d7ed2bb41a49e0f5875
ARG XQILLA_VERSION=2.3.4
ARG XQILLA_SHA256=adfd4df011fcda08be3f51771006da23e852bac81e2fe63159beddc3633b3f55
ARG PROMETHEUS_CPP_VERSION=1.3.0
ARG PROMETHEUS_CPP_SHA256=62bc2cc9772db2314dbaae506ae2a75c8ee897dab053d8729e86a637b018fdb6
ARG WITH_AWS_SDK=1
ARG AWS_SDK_CPP_VERSION=1.11.946
ARG AWS_SDK_CPP_COMMIT=266f4641566a3429a331f03144f342d0c70ba823
ARG DITA_OT_VERSION=1.5.4
ARG DITA_OT_SHA256=e043c72c939dd03575e77bd2467e36364e1d80aa19479dd38de9d17072e220d6

################################################################################
# Common build environment for the from-source stages
################################################################################

FROM ${UBUNTU_IMAGE} AS buildenv
ARG DEBIAN_FRONTEND=noninteractive
RUN apt-get update \
 && apt-get install -y --no-install-recommends \
        autoconf \
        automake \
        autotools-dev \
        build-essential \
        ca-certificates \
        cmake \
        curl \
        file \
        git \
        libtool \
        ninja-build \
        patch \
        pkg-config \
        xz-utils \
 && rm -rf /var/lib/apt/lists/*
COPY images/builder-modern/scripts/fetch images/builder-modern/scripts/with-build-ca /usr/local/sbin/
WORKDIR /src

################################################################################
# ANTLR 3.1.3 tool
################################################################################

FROM buildenv AS antlr3
ARG ANTLR3_VERSION
ARG ANTLR3_JAR_SHA256
RUN --mount=type=secret,id=build_ca \
    mkdir -p /stage/usr/local/lib \
 && cd /stage/usr/local/lib \
 && with-build-ca fetch ${ANTLR3_JAR_SHA256} antlr-${ANTLR3_VERSION}.jar \
      https://raw.githubusercontent.com/antlr/website-antlr3/gh-pages/download/antlr-${ANTLR3_VERSION}.jar \
      https://www.antlr3.org/download/antlr-${ANTLR3_VERSION}.jar

################################################################################
# libantlr3c 3.1.3
################################################################################

FROM buildenv AS antlr3c
ARG NPROC
ARG ANTLR3_VERSION
ARG ANTLR3C_SHA256
RUN --mount=type=secret,id=build_ca \
    with-build-ca fetch ${ANTLR3C_SHA256} libantlr3c.tar.gz \
      https://www.antlr3.org/download/C/libantlr3c-${ANTLR3_VERSION}.tar.gz \
      https://raw.githubusercontent.com/antlr/website-antlr3/gh-pages/download/C/libantlr3c-${ANTLR3_VERSION}.tar.gz \
 && tar -xzf libantlr3c.tar.gz \
 && cd libantlr3c-${ANTLR3_VERSION} \
 && cp /usr/share/misc/config.guess /usr/share/misc/config.sub . \
 && ./configure --prefix=/usr/local --enable-64bit \
 && make -j ${NPROC} \
 && make install DESTDIR=/stage \
 && rm -f /stage/usr/local/lib/*.la \
 && rm -rf /src/*

################################################################################
# XQilla
################################################################################

FROM buildenv AS xqilla
ARG DEBIAN_FRONTEND=noninteractive
ARG NPROC
ARG XQILLA_VERSION
ARG XQILLA_SHA256
RUN apt-get update \
 && apt-get install -y --no-install-recommends libxerces-c-dev \
 && rm -rf /var/lib/apt/lists/*
# deb.debian.org carries the source while a Debian release ships XQilla;
# snapshot.debian.org keeps the same file (addressed by its SHA-1) forever.
# XQilla's std::set comparators are not const-invocable, which libstdc++
# rejects in C++17 mode: build the library itself as C++14 (same ABI).
RUN --mount=type=secret,id=build_ca \
    with-build-ca fetch ${XQILLA_SHA256} xqilla.tar.gz \
      https://deb.debian.org/debian/pool/main/x/xqilla/xqilla_${XQILLA_VERSION}.orig.tar.gz \
      https://snapshot.debian.org/file/73548321f2fd04ae39136e615041c510eb2e3129 \
 && tar -xzf xqilla.tar.gz \
 && cd XQilla-${XQILLA_VERSION} \
 && cp /usr/share/misc/config.guess /usr/share/misc/config.sub autotools/ \
 && ./configure --prefix=/usr/local --with-xerces=/usr --disable-static --disable-rpath \
      CXXFLAGS="-O2 -std=gnu++14" \
 && make -j ${NPROC} \
 && make install DESTDIR=/stage \
 && rm -f /stage/usr/local/lib/*.la \
 && rm -rf /src/*

################################################################################
# prometheus-cpp
################################################################################

FROM buildenv AS prometheus-cpp
ARG DEBIAN_FRONTEND=noninteractive
ARG NPROC
ARG PROMETHEUS_CPP_VERSION
ARG PROMETHEUS_CPP_SHA256
RUN apt-get update \
 && apt-get install -y --no-install-recommends libcurl4-openssl-dev zlib1g-dev \
 && rm -rf /var/lib/apt/lists/*
RUN --mount=type=secret,id=build_ca \
    with-build-ca fetch ${PROMETHEUS_CPP_SHA256} prometheus-cpp.tar.gz \
      https://github.com/jupp0r/prometheus-cpp/releases/download/v${PROMETHEUS_CPP_VERSION}/prometheus-cpp-with-submodules.tar.gz \
 && tar -xzf prometheus-cpp.tar.gz \
 && cmake -S prometheus-cpp-with-submodules -B build -G Ninja \
      -DCMAKE_BUILD_TYPE=Release \
      -DCMAKE_INSTALL_PREFIX=/usr/local \
      -DCMAKE_INSTALL_LIBDIR=lib \
      -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
      -DBUILD_SHARED_LIBS=OFF \
      -DENABLE_COMPRESSION=ON \
      -DENABLE_PULL=ON \
      -DENABLE_PUSH=ON \
      -DENABLE_TESTING=OFF \
      -DUSE_THIRDPARTY_LIBRARIES=ON \
      -DTHIRDPARTY_CIVETWEB_WITH_SSL=OFF \
 && cmake --build build -j ${NPROC} \
 && DESTDIR=/stage cmake --install build \
 && rm -rf /src/*

################################################################################
# decNumber++ (sources kept in this repository)
################################################################################

FROM buildenv AS decnumber
ARG NPROC
COPY packages/decnumber/decNumber /src/decNumber
RUN cmake -S decNumber -B build -G Ninja \
      -DCMAKE_BUILD_TYPE=Release \
      -DCMAKE_INSTALL_PREFIX=/usr/local \
 && cmake --build build -j ${NPROC} \
 && DESTDIR=/stage cmake --install build \
 && rm -rf /src/build

################################################################################
# aws-sdk-cpp, S3 client only
################################################################################

FROM buildenv AS aws-sdk-cpp
ARG DEBIAN_FRONTEND=noninteractive
ARG NPROC
ARG WITH_AWS_SDK
ARG AWS_SDK_CPP_VERSION
ARG AWS_SDK_CPP_COMMIT
RUN apt-get update \
 && apt-get install -y --no-install-recommends libcurl4-openssl-dev libssl-dev zlib1g-dev \
 && rm -rf /var/lib/apt/lists/*
# The SDK needs its git submodules (aws-crt-cpp and the aws-c-* libraries),
# which release archives do not carry. The checked-out commit is verified, and
# it pins every submodule commit.
RUN --mount=type=secret,id=build_ca \
    mkdir -p /stage \
 && if [ "${WITH_AWS_SDK}" != "1" ]; then echo "aws-sdk-cpp: skipped"; exit 0; fi \
 && with-build-ca git -c advice.detachedHead=false clone \
      --depth 1 --branch ${AWS_SDK_CPP_VERSION} \
      --recurse-submodules --shallow-submodules \
      https://github.com/aws/aws-sdk-cpp.git aws-sdk-cpp \
 && test "$(git -C aws-sdk-cpp rev-parse HEAD)" = "${AWS_SDK_CPP_COMMIT}" \
 && cmake -S aws-sdk-cpp -B build -G Ninja \
      -DCMAKE_BUILD_TYPE=Release \
      -DCMAKE_INSTALL_PREFIX=/usr/local \
      -DCMAKE_INSTALL_LIBDIR=lib \
      -DBUILD_ONLY=s3 \
      -DBUILD_SHARED_LIBS=ON \
      -DCPP_STANDARD=17 \
      -DENABLE_TESTING=OFF \
      -DAUTORUN_UNIT_TESTS=OFF \
      -DENABLE_UNITY_BUILD=ON \
      -DAWS_SDK_WARNINGS_ARE_ERRORS=OFF \
      -DUSE_OPENSSL=ON \
 && cmake --build build -j ${NPROC} \
 && DESTDIR=/stage cmake --install build \
 && rm -rf /src/*

################################################################################
# DITA Open Toolkit 1.5.4, which spl-make-doc runs from /usr/local/DITA-OT1.5.4
################################################################################

FROM buildenv AS dita-ot
ARG DITA_OT_VERSION
ARG DITA_OT_SHA256
RUN --mount=type=secret,id=build_ca \
    with-build-ca fetch ${DITA_OT_SHA256} dita-ot.tar.gz \
      "https://downloads.sourceforge.net/project/dita-ot/DITA-OT%20Stable%20Release/DITA%20Open%20Toolkit%20${DITA_OT_VERSION}/DITA-OT${DITA_OT_VERSION}_full_easy_install_bin.tar.gz" \
 && mkdir -p /stage/usr/local \
 && tar -C /stage/usr/local --no-same-owner -xzf dita-ot.tar.gz \
 && test -f /stage/usr/local/DITA-OT${DITA_OT_VERSION}/lib/dost.jar \
 && rm -f dita-ot.tar.gz

################################################################################
# The builder image
################################################################################

FROM ${UBUNTU_IMAGE} AS builder-modern
ARG DEBIAN_FRONTEND=noninteractive

# Locale used by the build and the tests, as in the legacy image.
RUN apt-get update \
 && apt-get install -y --no-install-recommends ca-certificates locales \
 && sed -i 's/^# *en_US.UTF-8/en_US.UTF-8/' /etc/locale.gen \
 && locale-gen \
 && rm -rf /var/lib/apt/lists/*
ENV LANG=en_US.UTF-8 \
    LC_ALL=en_US.UTF-8

# JDK 17 first so that maven and ant do not pull the distro default JDK.
# libjvm.so is in $JAVA_HOME/lib/server on JDK 9+ (JDK 8: jre/lib/<arch>/server);
# put it in the loader path as the legacy image does for its JDK 8.
RUN apt-get update \
 && apt-get install -y --no-install-recommends openjdk-17-jdk-headless openjdk-17-jdk \
 && ln -s "$(dirname "$(dirname "$(readlink -f /usr/bin/javac)")")" /usr/lib/jvm/java-17 \
 && echo /usr/lib/jvm/java-17/lib/server > /etc/ld.so.conf.d/openjdk.conf \
 && ldconfig \
 && rm -rf /var/lib/apt/lists/*
ENV JAVA_HOME=/usr/lib/jvm/java-17

RUN apt-get update \
 && apt-get install -y --no-install-recommends \
        ant \
        maven \
        \
        build-essential \
        clang-format-18 \
        clang-tidy-18 \
        cmake \
        g++-13 \
        gcc-13 \
        gdb \
        ninja-build \
        pkg-config \
        valgrind \
        \
        binutils-dev \
        libboost1.83-dev \
        libboost-atomic1.83-dev \
        libboost-chrono1.83-dev \
        libboost-date-time1.83-dev \
        libboost-filesystem1.83-dev \
        libboost-iostreams1.83-dev \
        libboost-program-options1.83-dev \
        libboost-random1.83-dev \
        libboost-regex1.83-dev \
        libboost-system1.83-dev \
        libboost-thread1.83-dev \
        libcap-dev \
        libcurl4-openssl-dev \
        libhiredis-dev \
        libiberty-dev \
        icu-devtools \
        libicu-dev \
        libldap-dev \
        libpam0g-dev \
        libprotobuf-dev \
        librocksdb-dev \
        libmimalloc2.0 \
        libssl-dev \
        libtecla-dev \
        libxerces-c-dev \
        libxml2-dev \
        libxslt1-dev \
        protobuf-compiler \
        xsdcxx \
        xsltproc \
        zlib1g-dev \
        \
        libparse-recdescent-perl \
        libxml-sax-expat-perl \
        libxml-sax-perl \
        libxml-simple-perl \
        libyaml-perl \
        perl \
        \
        doxygen \
        tidy \
        \
        bzip2 \
        ccache \
        curl \
        file \
        git \
        jq \
        less \
        procps \
        python3 \
        redis-server \
        rsync \
        unzip \
        xz-utils \
        zip \
 && rm -rf /var/lib/apt/lists/*

# Unversioned clang-format/clang-tidy, as called by src/cmake/Format.cmake and
# tools/clang-tidy.
RUN update-alternatives --install /usr/bin/clang-format clang-format /usr/bin/clang-format-18 100 \
 && update-alternatives --install /usr/bin/clang-tidy clang-tidy /usr/bin/clang-tidy-18 100

# Ubuntu images ship a "ubuntu" user with uid/gid 1000, which collides with
# the caller identity that doas maps into the container.
RUN userdel -r ubuntu 2>/dev/null || true
COPY images/builder/doas /usr/local/bin/doas

# From-source dependencies.
COPY --from=antlr3         /stage/ /
COPY --from=antlr3c        /stage/ /
COPY --from=xqilla         /stage/ /
COPY --from=prometheus-cpp /stage/ /
COPY --from=decnumber      /stage/ /
COPY --from=aws-sdk-cpp    /stage/ /
COPY --from=dita-ot        /stage/ /
RUN echo /usr/local/lib > /etc/ld.so.conf.d/usr-local.conf \
 && ldconfig

ARG ANTLR3_VERSION
ARG XQILLA_VERSION
ARG PROMETHEUS_CPP_VERSION
ARG WITH_AWS_SDK
ARG AWS_SDK_CPP_VERSION
ARG DITA_OT_VERSION
RUN mkdir -p /usr/local/share/streams-builder \
 && { echo "antlr3=${ANTLR3_VERSION}"; \
      echo "libantlr3c=${ANTLR3_VERSION}"; \
      echo "xqilla=${XQILLA_VERSION}"; \
      echo "prometheus-cpp=${PROMETHEUS_CPP_VERSION}"; \
      echo "decnumber=1.0.0"; \
      if [ "${WITH_AWS_SDK}" = "1" ]; then echo "aws-sdk-cpp=${AWS_SDK_CPP_VERSION}"; else echo "aws-sdk-cpp=none"; fi; \
      echo "dita-ot=${DITA_OT_VERSION}"; \
    } > /usr/local/share/streams-builder/versions

# Python applications (contrib/streamsx.topology): the Python 3.12 headers to
# compile the operators that embed CPython, and dill, which the streamsx
# package uses to serialize the application's functions. The runtime image
# installs the same distribution dill so that both ends agree.
RUN apt-get update \
 && apt-get install -y --no-install-recommends python3-dev python3-dill \
 && rm -rf /var/lib/apt/lists/*

LABEL org.opencontainers.image.title="streams-builder-modern" \
      org.opencontainers.image.description="OSStreams builder: Ubuntu 24.04, gcc 13, Boost 1.83, ICU 74, OpenJDK 17" \
      org.opencontainers.image.licenses="Apache-2.0"

CMD ["/bin/bash"]
