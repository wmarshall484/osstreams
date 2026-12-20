#!/bin/bash
# SPDX-License-Identifier: Apache-2.0

#
# Smoke test for the streams-builder-modern image. Run inside the image:
#
#   docker run --rm -v $PWD/smoke-test.sh:/smoke-test.sh:ro IMAGE bash /smoke-test.sh
#
# For each dependency of the C++ build, compile a small C++17 program with
# the warning flags of src/CMakeLists.txt (-Wall -Wextra -Werror and its
# -Wno-* list), link it the way src/cpp/CMakeLists.txt links it, and run it.
# Then check the tools.
# Exits non-zero if any check fails.
#

set -u

WORK=$(mktemp -d)
trap 'rm -rf "${WORK}"' EXIT
cd "${WORK}"

CXX=${CXX:-g++}
CXXFLAGS="-std=gnu++17 -O1 -Wall -Wextra -Werror -Wno-deprecated-declarations -Wno-ignored-qualifiers"
CXXFLAGS="${CXXFLAGS} -Wno-missing-field-initializers -Wno-parentheses -Wno-sign-compare"
CXXFLAGS="${CXXFLAGS} -Wno-unused-parameter -Wno-unused-local-typedefs"
PASSED=0
FAILED=()

# check NAME COMMAND...: run COMMAND, record and print the result.
check() {
  local name=$1
  shift
  if "$@" > "${name}.log" 2>&1; then
    printf 'PASS  %-16s %s\n' "${name}" "$(tail -n 1 "${name}.log")"
    PASSED=$((PASSED + 1))
  else
    printf 'FAIL  %-16s\n' "${name}"
    sed 's/^/      /' "${name}.log" | tail -n 30
    FAILED+=("${name}")
  fi
}

# cxx NAME LIBS...: compile NAME.cpp, link it with LIBS, run it.
cxx() {
  local name=$1
  shift
  check "${name}" bash -c "${CXX} ${CXXFLAGS} -o ${name} ${name}.cpp $* && ./${name}"
}

#
# Boost 1.83: filesystem, iostreams, thread (the components the build asks
# for), regex, and a few header-only libraries the code uses.
#

cat > boost.cpp << 'EOF'
#include <boost/filesystem.hpp>
#include <boost/iostreams/device/back_inserter.hpp>
#include <boost/iostreams/filter/gzip.hpp>
#include <boost/iostreams/filtering_stream.hpp>
#include <boost/lexical_cast.hpp>
#include <boost/property_tree/ptree.hpp>
#include <boost/regex.hpp>
#include <boost/shared_ptr.hpp>
#include <boost/thread.hpp>
#include <boost/version.hpp>
#include <cstdio>
#include <string>
int main()
{
    namespace bf = boost::filesystem;
    bf::path dir = bf::temp_directory_path() / bf::unique_path();
    bf::create_directories(dir / "a");
    if (!bf::is_directory(dir / "a") || (dir / "a/b.txt").filename() != "b.txt") return 1;
    bf::remove_all(dir);

    std::string gz;
    {
        boost::iostreams::filtering_ostream os;
        os.push(boost::iostreams::gzip_compressor());
        os.push(boost::iostreams::back_inserter(gz));
        os << "hello, streams";
    }
    if (gz.size() < 10) return 2;

    int value = 0;
    boost::mutex mutex;
    boost::thread worker([&] {
        boost::mutex::scoped_lock lock(mutex);
        value = boost::lexical_cast<int>("42");
    });
    worker.join();
    if (value != 42) return 3;

    if (!boost::regex_match(std::string("abc123"), boost::regex("[a-z]+[0-9]+"))) return 4;

    boost::property_tree::ptree tree;
    tree.put("a.b", 7);
    boost::shared_ptr<int> p(new int(tree.get<int>("a.b")));
    if (*p != 7) return 5;

    std::printf("boost %d.%d.%d\n", BOOST_VERSION / 100000, BOOST_VERSION / 100 % 1000, BOOST_VERSION % 100);
    return 0;
}
EOF
cxx boost -lboost_filesystem -lboost_iostreams -lboost_thread -lboost_regex -lpthread

#
# ICU
#

cat > icu.cpp << 'EOF'
#include <unicode/uclean.h>
#include <unicode/ucnv.h>
#include <unicode/unistr.h>
#include <unicode/ustdio.h>
#include <unicode/uversion.h>
#include <cstdio>
#include <string>
int main()
{
    icu::UnicodeString s = icu::UnicodeString::fromUTF8("stra\xc3\x9f" "e");
    s.toUpper();
    std::string out;
    s.toUTF8String(out);
    if (out != "STRASSE") return 1;
    UErrorCode status = U_ZERO_ERROR;
    UConverter* conv = ucnv_open("ISO-8859-1", &status);
    if (U_FAILURE(status)) return 2;
    ucnv_close(conv);
    u_cleanup();
    std::printf("icu %s\n", U_ICU_VERSION);
    return 0;
}
EOF
cxx icu -licuio -licui18n -licuuc -licudata

#
# Xerces-C
#

cat > xerces.cpp << 'EOF'
#include <xercesc/dom/DOM.hpp>
#include <xercesc/framework/MemBufInputSource.hpp>
#include <xercesc/parsers/XercesDOMParser.hpp>
#include <xercesc/util/PlatformUtils.hpp>
#include <xercesc/util/XercesVersion.hpp>
#include <cstdio>
#include <cstring>
XERCES_CPP_NAMESPACE_USE
int main()
{
    XMLPlatformUtils::Initialize();
    int rc = 0;
    {
        static const char xml[] = "<root><child a='1'/></root>";
        MemBufInputSource src(reinterpret_cast<const XMLByte*>(xml), std::strlen(xml), "mem");
        XercesDOMParser parser;
        parser.parse(src);
        if (parser.getErrorCount() != 0 || parser.getDocument()->getDocumentElement() == nullptr) rc = 1;
    }
    XMLPlatformUtils::Terminate();
    std::printf("xerces-c %s\n", XERCES_FULLVERSIONDOT);
    return rc;
}
EOF
cxx xerces -lxerces-c

#
# XQilla
#

cat > xqilla.cpp << 'EOF'
#include <xqilla/xqilla-simple.hpp>
#include <xqilla/xqilla-dom3.hpp>
#include <cstdio>
#include <string>
int main()
{
    XQilla xqilla;
    AutoDelete<XQQuery> query(xqilla.parse(X("string-join(for $i in 1 to 3 return string($i * 2), ',')")));
    AutoDelete<DynamicContext> context(query->createDynamicContext());
    Result result = query->execute(context);
    Item::Ptr item = result->next(context);
    std::string value = UTF8(item->asString(context));
    if (value != "2,4,6") return 1;
    std::printf("xqilla %s\n", value.c_str());
    return 0;
}
EOF
cxx xqilla -lxqilla -lxerces-c

#
# ANTLR 3.1.3: generate a C parser with the tool jar and compile it as C++
# against libantlr3c, as src/cmake/Antlr.cmake does.
#

mkdir -p antlr
cat > antlr/Expr.g << 'EOF'
grammar Expr;
options { language = C; }
prog : INT ('+' INT)* EOF ;
INT  : '0'..'9'+ ;
WS   : ' '+ { $channel = HIDDEN; } ;
EOF
cat > antlr3.cpp << 'EOF'
#include "ExprLexer.h"
#include "ExprParser.h"
#include <cstdio>
#include <cstring>
static int parse(const char* text)
{
    pANTLR3_INPUT_STREAM input = antlr3NewAsciiStringInPlaceStream(
      (pANTLR3_UINT8)text, (ANTLR3_UINT32)std::strlen(text), (pANTLR3_UINT8)"smoke");
    pExprLexer lexer = ExprLexerNew(input);
    pANTLR3_COMMON_TOKEN_STREAM tokens = antlr3CommonTokenStreamSourceNew(ANTLR3_SIZE_HINT, TOKENSOURCE(lexer));
    pExprParser parser = ExprParserNew(tokens);
    parser->prog(parser);
    int errors = (int)parser->pParser->rec->state->errorCount;
    parser->free(parser);
    tokens->free(tokens);
    lexer->free(lexer);
    input->close(input);
    return errors;
}
int main()
{
    if (sizeof(void*) == 8 && sizeof(ANTLR3_MARKER) != 8) return 1;
    if (parse("1 + 22 + 333") != 0) return 2;
    if (parse("1 + + 2") == 0) return 3;
    std::printf("antlr3 tool + libantlr3c %s\n", "3.1.3");
    return 0;
}
EOF
check antlr3 bash -c "
  set -e
  java -cp /usr/local/lib/antlr-3.1.3.jar org.antlr.Tool -fo antlr antlr/Expr.g
  mv antlr/ExprLexer.c antlr/ExprLexer.cpp
  mv antlr/ExprParser.c antlr/ExprParser.cpp
  ${CXX} -std=gnu++17 -w -Iantlr -o antlr3 antlr3.cpp antlr/ExprLexer.cpp antlr/ExprParser.cpp -lantlr3c
  ./antlr3 2>/dev/null"

#
# RocksDB
#

cat > rocksdb.cpp << 'EOF'
#include <rocksdb/db.h>
#include <rocksdb/options.h>
#include <rocksdb/version.h>
#include <cstdio>
#include <cstdlib>
#include <memory>
#include <string>
int main()
{
    char dir[] = "/tmp/rocksdb-smoke-XXXXXX";
    if (mkdtemp(dir) == nullptr) return 1;
    rocksdb::Options options;
    options.create_if_missing = true;
    rocksdb::DB* raw = nullptr;
    if (!rocksdb::DB::Open(options, dir, &raw).ok()) return 2;
    std::unique_ptr<rocksdb::DB> db(raw);
    if (!db->Put(rocksdb::WriteOptions(), "key", "value").ok()) return 3;
    std::string value;
    if (!db->Get(rocksdb::ReadOptions(), "key", &value).ok() || value != "value") return 4;
    db.reset();
    rocksdb::DestroyDB(dir, options);
    std::printf("rocksdb %d.%d.%d\n", ROCKSDB_MAJOR, ROCKSDB_MINOR, ROCKSDB_PATCH);
    return 0;
}
EOF
cxx rocksdb -lrocksdb

#
# prometheus-cpp (static core + pull, as streams-k8s-pe links them)
#

cat > prometheus.cpp << 'EOF'
#include <prometheus/counter.h>
#include <prometheus/exposer.h>
#include <prometheus/registry.h>
#include <prometheus/text_serializer.h>
#include <cstdio>
#include <memory>
#include <sstream>
int main()
{
    auto registry = std::make_shared<prometheus::Registry>();
    auto& family = prometheus::BuildCounter().Name("smoke_total").Help("smoke").Register(*registry);
    family.Add({{"op", "test"}}).Increment(3);
    std::ostringstream out;
    prometheus::TextSerializer().Serialize(out, registry->Collect());
    if (out.str().find("smoke_total{op=\"test\"} 3") == std::string::npos) return 1;
    prometheus::Exposer exposer{"127.0.0.1:0"};
    exposer.RegisterCollectable(registry);
    if (exposer.GetListeningPorts().empty()) return 2;
    std::printf("prometheus-cpp ok\n");
    return 0;
}
EOF
cxx prometheus -lprometheus-cpp-pull -lprometheus-cpp-core -lz -lpthread

#
# hiredis
#

cat > hiredis.cpp << 'EOF'
#include <hiredis/hiredis.h>
#include <cstdio>
#include <cstring>
int main()
{
    redisReader* reader = redisReaderCreate();
    const char* data = "+OK\r\n:42\r\n";
    redisReaderFeed(reader, data, std::strlen(data));
    void* reply = nullptr;
    if (redisReaderGetReply(reader, &reply) != REDIS_OK || static_cast<redisReply*>(reply)->type != REDIS_REPLY_STATUS) return 1;
    freeReplyObject(reply);
    if (redisReaderGetReply(reader, &reply) != REDIS_OK || static_cast<redisReply*>(reply)->integer != 42) return 2;
    freeReplyObject(reply);
    redisReaderFree(reader);
    std::printf("hiredis %d.%d.%d\n", HIREDIS_MAJOR, HIREDIS_MINOR, HIREDIS_PATCH);
    return 0;
}
EOF
cxx hiredis -lhiredis

#
# decNumber++ (include path hard-coded by tools/pkgconfighelper)
#

cat > decnumber.cpp << 'EOF'
#include <decimal>
#include <cdecfloat>
#include <cstdio>
int main()
{
    ibm::decimal::decimal64 a("1.25");
    ibm::decimal::decimal64 b("2.75");
    if (!(a + b == ibm::decimal::decimal64(4))) return 1;
    ibm::decimal::decimal128 c = ibm::decimal::decimal128(a) * 4;
    if (!(c == ibm::decimal::decimal128(5))) return 2;
    std::printf("decNumber++ ok\n");
    return 0;
}
EOF
cxx decnumber -I/usr/local/include/decNumber++ -ldecNumber++

#
# aws-sdk-cpp (S3 client), when the image includes it
#

if [ -f /usr/local/include/aws/s3/S3Client.h ]; then
  cat > aws-s3.cpp << 'EOF'
#include <aws/core/Aws.h>
#include <aws/core/VersionConfig.h>
#include <aws/core/auth/AWSCredentials.h>
#include <aws/core/client/ClientConfiguration.h>
#include <aws/s3/S3Client.h>
#include <aws/s3/model/PutObjectRequest.h>
#include <cstdio>
int main()
{
    Aws::SDKOptions options;
    Aws::InitAPI(options);
    {
        Aws::Client::ClientConfiguration config;
        config.endpointOverride = "127.0.0.1:1";
        config.scheme = Aws::Http::Scheme::HTTP;
        Aws::Auth::AWSCredentials credentials("id", "secret");
        Aws::S3::S3Client client(credentials, config,
                                 Aws::Client::AWSAuthV4Signer::PayloadSigningPolicy::Never, false);
        Aws::S3::Model::PutObjectRequest request;
        request.SetBucket("bucket");
        request.SetKey("key");
    }
    Aws::ShutdownAPI(options);
    std::printf("aws-sdk-cpp %s\n", AWS_SDK_VERSION_STRING);
    return 0;
}
EOF
  cxx aws-s3 -laws-cpp-sdk-s3 -laws-cpp-sdk-core
else
  echo "SKIP  aws-s3           (image built with WITH_AWS_SDK=0)"
fi

#
# The other libraries the build links (find_package in src/CMakeLists.txt).
#

cat > syslibs.cpp << 'EOF'
#include <bfd.h>
#include <curl/curl.h>
#include <google/protobuf/stubs/common.h>
#include <lber.h>
#include <ldap.h>
#include <libtecla.h>
#include <libxml/parser.h>
#include <libxslt/xslt.h>
#include <libxslt/xsltconfig.h>
#include <libxslt/xsltInternals.h>
#include <openssl/evp.h>
#include <openssl/opensslv.h>
#include <security/pam_appl.h>
#include <sys/capability.h>
#include <zlib.h>
#include <cstdio>
#include <cstring>
int main()
{
    bfd_init();
    if (curl_version_info(CURLVERSION_NOW) == nullptr) return 1;
    GetLine* gl = new_GetLine(1024, 2048);
    if (gl == nullptr) return 2;
    del_GetLine(gl);
    xmlDocPtr doc = xmlReadMemory("<a/>", 4, "mem.xml", nullptr, 0);
    if (doc == nullptr) return 3;
    xmlFreeDoc(doc);
    unsigned char md[EVP_MAX_MD_SIZE];
    unsigned int len = 0;
    if (!EVP_Digest("abc", 3, md, &len, EVP_sha256(), nullptr) || len != 32) return 4;
    cap_t caps = cap_get_proc();
    if (caps == nullptr) return 5;
    cap_free(caps);
    if (std::strlen(ldap_err2string(LDAP_SUCCESS)) == 0) return 6;
    if (std::strlen(zlibVersion()) == 0) return 7;
    if (pam_strerror(nullptr, PAM_SUCCESS) == nullptr) return 8;
    std::printf("bfd curl tecla libxml2 libxslt(%s) openssl(%s) libcap ldap zlib pam protobuf(%d) ok\n",
                LIBXSLT_DOTTED_VERSION, OPENSSL_VERSION_STR, GOOGLE_PROTOBUF_VERSION);
    return 0;
}
EOF
cxx syslibs "$(pkg-config --cflags libxml-2.0)" -lbfd -lcurl -ltecla -lxml2 -lxslt -lexslt -lssl -lcrypto -lcap -lldap -llber -lz -lpam -lprotobuf

#
# xsd (cxx-tree, with the flags of src/schema) + Xerces in C++17
#

cat > model.xsd << 'EOF'
<?xml version="1.0"?>
<xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema"
           xmlns="http://www.ibm.com/xmlns/prod/streams/smoke"
           targetNamespace="http://www.ibm.com/xmlns/prod/streams/smoke"
           elementFormDefault="qualified">
  <xs:complexType name="itemType">
    <xs:sequence>
      <xs:element name="name" type="xs:string"/>
    </xs:sequence>
    <xs:attribute name="count" type="xs:unsignedInt" use="required"/>
  </xs:complexType>
  <xs:element name="item" type="itemType"/>
</xs:schema>
EOF
cat > xsd.cpp << 'EOF'
#include "model.h"
#include <cstdio>
#include <sstream>
using namespace xmlns::prod::streams::smoke;
int main()
{
    ::xercesc::XMLPlatformUtils::Initialize();
    std::istringstream in("<item xmlns='http://www.ibm.com/xmlns/prod/streams/smoke' count='3'><name>x</name></item>");
    int rc = 0;
    {
        // Generated with --std c++11 (std::unique_ptr), like src/schema.
        std::unique_ptr<itemType> parsed(
          item(in, xml_schema::flags::dont_validate | xml_schema::flags::dont_initialize));
        if (parsed->count() != 3 || parsed->name() != "x") rc = 1;
        std::ostringstream out;
        out << *parsed;
    }
    ::xercesc::XMLPlatformUtils::Terminate();
    std::printf("xsd cxx-tree ok\n");
    return rc;
}
EOF
check xsd bash -c "
  set -e
  xsdcxx cxx-tree --proprietary-license --generate-serialization --generate-inline \
    --generate-default-ctor --generate-ostream --hxx-suffix .h --cxx-suffix .cpp \
    --std c++11 model.xsd
  ${CXX} ${CXXFLAGS} -I. -o xsd xsd.cpp model.cpp -lxerces-c
  ./xsd"

#
# JNI: start a JVM from C++ through $JAVA_HOME/lib/server/libjvm.so
#

cat > jni.cpp << 'EOF'
#include <jni.h>
#include <cstdio>
int main()
{
    JavaVM* jvm = nullptr;
    JNIEnv* env = nullptr;
    JavaVMInitArgs args{};
    args.version = JNI_VERSION_10;
    args.nOptions = 0;
    if (JNI_CreateJavaVM(&jvm, reinterpret_cast<void**>(&env), &args) != JNI_OK) return 1;
    jclass system = env->FindClass("java/lang/System");
    jmethodID getProperty = env->GetStaticMethodID(system, "getProperty", "(Ljava/lang/String;)Ljava/lang/String;");
    jstring version = static_cast<jstring>(env->CallStaticObjectMethod(system, getProperty, env->NewStringUTF("java.version")));
    const char* chars = env->GetStringUTFChars(version, nullptr);
    std::printf("jni java.version=%s\n", chars);
    env->ReleaseStringUTFChars(version, chars);
    jvm->DestroyJavaVM();
    return 0;
}
EOF
check jni bash -c "
  set -e
  ${CXX} ${CXXFLAGS} -I\${JAVA_HOME}/include -I\${JAVA_HOME}/include/linux -o jni jni.cpp \
    -L\${JAVA_HOME}/lib/server -Wl,-rpath,\${JAVA_HOME}/lib/server -ljvm
  ./jni"

#
# Perl modules used by the code generators and build scripts
#

check perl perl -MXML::Simple -MXML::SAX -MXML::SAX::Expat -MParse::RecDescent -MYAML \
  -MData::Dumper -MFile::Temp -MGetopt::Long -MList::Util -MTime::HiRes -MEncode \
  -e 'XML::Simple::XMLin("<a b=\"1\"/>")->{b} == 1 or die; print "perl $^V modules ok\n"'

#
# Tools
#

check gcc      bash -c 'gcc --version | head -n 1'
check cmake    bash -c 'cmake --version | head -n 1'
check ninja    bash -c 'echo "ninja $(ninja --version)"'
check ccache   bash -c 'ccache --version | sed -n 1p'
check java     bash -c 'java -version 2>&1 | head -n 1'
check javac    bash -c 'javac -version 2>&1'
check mvn      bash -c 'mvn -v 2>&1 | head -n 1'
check ant      bash -c 'ant -version'
check xsdcxx   bash -c 'xsdcxx --version | head -n 1'
check genrb    bash -c 'genrb --version 2>&1 | head -n 1; command -v pkgdata'
check libjvm   bash -c 'ldconfig -p | grep -F "$JAVA_HOME/lib/server/libjvm.so"'
check antlr3   bash -c 'java -cp /usr/local/lib/antlr-3.1.3.jar org.antlr.Tool -version 2>&1 | head -n 1'
check xsltproc bash -c 'xsltproc --version | head -n 1'
check protoc   protoc --version
check doxygen  bash -c 'echo "doxygen $(doxygen --version)"'
check tidy     bash -c 'tidy -version'
check clang-format bash -c 'clang-format --version'
check clang-tidy   bash -c 'clang-tidy --version | grep -m 1 version'
check gdb      bash -c 'gdb --version | head -n 1'

echo
echo "${PASSED} passed, ${#FAILED[@]} failed${FAILED[*]:+: ${FAILED[*]}}"
[ ${#FAILED[@]} -eq 0 ]
