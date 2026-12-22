/*
 * SPDX-License-Identifier: Apache-2.0
 */

// The checkpoint store adapters through DataStoreAdapterFactory, as the PE uses them: the
// fileSystem adapter (RocksDB, in the runtime library) and the redis adapter, which the factory
// loads with dlopen from $STREAMS_INSTALL/system/impl/lib with the hiredis it links. Each one
// stores, reads, overwrites and removes values from 1 byte to 3 MB and SPL values, writes and
// reads byte buffers as checkpoints do, and commits updates in a batch; buffers that the adapter
// allocates are freed here with delete[]. The redis adapter needs a redis-server:
// $REDIS_SERVER, which the test starts on a free port; without it the redis part is skipped.
// CMake registers the test once more with mimalloc preloaded where it is installed (not in
// sanitizer builds), so that the runtime, the adapter and hiredis are checked to use one
// allocator.

#include <SPL/Runtime/Operator/State/DataStoreAdapter.h>
#include <SPL/Runtime/Operator/State/DataStoreAdapterFactory.h>
#include <SPL/Runtime/Operator/State/DataStoreByteBuffer.h>
#include <SPL/Runtime/Operator/State/DataStoreEntry.h>
#include <SPL/Runtime/Operator/State/DataStoreException.h>
#include <SPL/Runtime/Operator/State/DataStoreUpdateBatch.h>
#include <SPL/Runtime/Operator/State/Option.h>
#include <SPL/Runtime/Type/SPLType.h>

#include <arpa/inet.h>
#include <csignal>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <iostream>
#include <memory>
#include <netinet/in.h>
#include <sstream>
#include <string>
#include <sys/socket.h>
#include <sys/wait.h>
#include <unistd.h>
#include <unordered_set>
#include <vector>

using namespace SPL;

namespace {

int failures = 0;

// Progress, unbuffered, so that a test that ctest stops at its timeout shows where it was.
void step(const std::string& what)
{
    std::fprintf(stderr, "step: %s\n", what.c_str());
}

#define CHECK(cond)                                                                                \
    do {                                                                                           \
        if (!(cond)) {                                                                             \
            std::cerr << "FAIL " << __FILE__ << ":" << __LINE__ << ": " #cond << std::endl;        \
            ++failures;                                                                            \
        }                                                                                          \
    } while (0)

std::string pattern(size_t size, unsigned seed)
{
    std::string s(size, '\0');
    for (size_t i = 0; i < size; ++i) {
        s[i] = static_cast<char>((i * 131 + seed * 7 + (i >> 9)) & 0xff);
    }
    return s;
}

// Values of every size, below and above the adapter's value size limit (chunked).
void values(DataStoreEntry& entry)
{
    std::vector<size_t> sizes = { 1, 100, 4096, 65536, 1 << 20, 3 << 20 };
    for (size_t i = 0; i < sizes.size(); ++i) {
        std::string key = "value" + std::to_string(i);
        std::string v = pattern(sizes[i], i);
        entry.put(key, v.data(), v.size());
        CHECK(entry.isExistingKey(key));
        char* got = NULL;
        uint64_t size = 0;
        bool exists = false;
        entry.get(key, got, size, exists);
        std::unique_ptr<char[]> owner(got);
        CHECK(exists);
        CHECK(size == v.size());
        CHECK(got != NULL && std::memcmp(got, v.data(), v.size()) == 0);
    }
    // overwrite with a shorter value
    std::string shorter = pattern(10, 99);
    entry.put("value5", shorter.data(), shorter.size());
    char* got = NULL;
    uint64_t size = 0;
    bool exists = false;
    entry.get("value5", got, size, exists);
    std::unique_ptr<char[]> owner(got);
    CHECK(exists && size == shorter.size() && std::memcmp(got, shorter.data(), size) == 0);
    // SPL values, serialized
    entry.put("rstring", rstring("a checkpointed string"));
    entry.put("list", list<int64>(1000, 42));
    rstring s;
    list<int64> l;
    entry.get("rstring", s, exists);
    CHECK(exists && s == "a checkpointed string");
    entry.get("list", l, exists);
    CHECK(exists && l.size() == 1000 && l[999] == 42);
    for (size_t i = 0; i < sizes.size(); ++i) {
        std::string key = "value" + std::to_string(i);
        entry.remove(key);
        CHECK(!entry.isExistingKey(key));
    }
    entry.get("value0", got, size, exists);
    CHECK(!exists);
}

// Byte buffers, as Checkpoint writes and reads them.
void byteBuffers(DataStoreEntry& entry, DataStoreAdapter& adapter)
{
    std::string big = pattern(3 << 20, 7);
    DataStoreByteBuffer::Options options;
    options.mode = DataStoreByteBuffer::BB_MODE_WRITE;
    options.chunkSize = entry.getDefaultChunkSize();
    options.totalSize = 1024;
    options.truncate = true;
    options.startOffset = 0;
    std::unique_ptr<DataStoreUpdateBatch> batch(adapter.createUpdateBatch());
    {
        std::unique_ptr<DataStoreByteBuffer> b(
          entry.openByteBuffer("buffer", options, batch.get()));
        for (uint64_t i = 0; i < 10000; ++i) {
            b->addUInt64(i * 3);
        }
        b->addCharSequence(big.data(), big.size());
        b->addInt32(-5);
        b->finishWrite();
    }
    entry.put("batched", rstring("in the batch"), batch.get());
    entry.put("removed", rstring("removed in the batch"));
    entry.remove("removed", batch.get());
    batch->commit();
    CHECK(batch->getState() == DataStoreUpdateBatch::COMMITTED);
    CHECK(entry.isExistingByteBuffer("buffer"));

    options.mode = DataStoreByteBuffer::BB_MODE_READ;
    std::unique_ptr<DataStoreByteBuffer> r(entry.openByteBuffer("buffer", options));
    bool sequence = true;
    for (uint64_t i = 0; i < 10000; ++i) {
        sequence = sequence && r->getUInt64() == i * 3;
    }
    CHECK(sequence);
    std::unique_ptr<char[]> chars(new char[big.size()]);
    r->getFixedCharSequence(chars.get(), big.size());
    CHECK(std::memcmp(chars.get(), big.data(), big.size()) == 0);
    CHECK(r->getInt32() == -5);
    r.reset();
    rstring s;
    bool exists = false;
    entry.get("batched", s, exists);
    CHECK(exists && s == "in the batch");
    CHECK(!entry.isExistingKey("removed"));
    entry.removeByteBuffer("buffer");
    CHECK(!entry.isExistingByteBuffer("buffer"));
}

void exerciseAdapter(const std::string& type, const std::string& configuration)
{
    DataStoreAdapterFactory factory(type);
    std::unique_ptr<DataStoreAdapter> adapter(factory.createDataStoreAdapter(configuration));
    CHECK(adapter.get() != NULL);
    if (!adapter) {
        return;
    }
    Option option;
    option.create_if_missing = true;
    option.error_if_exist = false;
    for (int round = 0; round < 3; ++round) {
        // named as CheckpointNaming names them: <domain>/<instance>/<job>/<operator>
        std::string name = "test/instance/7/" + std::to_string(round);
        {
            step(name + ": open");
            std::unique_ptr<DataStoreEntry> entry(adapter->getDataStoreEntry(name, option));
            step(name + ": values");
            values(*entry);
            step(name + ": byte buffers");
            byteBuffers(*entry, *adapter);
        }
        CHECK(adapter->isExistingDataStoreEntry(name));
    }
    step("names");
    std::unordered_set<std::string> names;
    adapter->getDataStoreEntryNames("test/instance/7", names);
    CHECK(names.size() == 3 && names.count("test/instance/7/2") == 1);
    adapter->removeDataStoreEntries("test/instance/7");
    for (int round = 0; round < 3; ++round) {
        CHECK(!adapter->isExistingDataStoreEntry("test/instance/7/" + std::to_string(round)));
    }
    step("close");
}

void exercise(const std::string& type, const std::string& configuration)
{
    std::cout << "=== " << type << " " << configuration << std::endl;
    int before = failures;
    try {
        exerciseAdapter(type, configuration);
    } catch (DataStoreException const& e) {
        std::cerr << "FAIL " << type << ": " << e.getExplanation() << std::endl;
        ++failures;
    } catch (std::exception const& e) {
        std::cerr << "FAIL " << type << ": " << e.what() << std::endl;
        ++failures;
    }
    step(type + " closed");
    std::cout << type << ": " << (failures == before ? "passed" : "FAILED") << std::endl;
}

bool listening(int port)
{
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    sockaddr_in a = {};
    a.sin_family = AF_INET;
    a.sin_port = htons(port);
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    bool ok = connect(fd, reinterpret_cast<sockaddr*>(&a), sizeof(a)) == 0;
    close(fd);
    return ok;
}

// Starts redis-server on a free port with its files in dir; returns its pid, or 0.
pid_t startRedis(const char* server, const char* dir, int& port)
{
    port = 20000 + getpid() % 20000;
    while (listening(port)) {
        ++port;
    }
    pid_t pid = fork();
    if (pid == 0) {
        std::string p = std::to_string(port);
        int null = open("/dev/null", O_WRONLY);
        if (null < 0 || dup2(null, STDOUT_FILENO) < 0) {
            _exit(127);
        }
        execl(server, server, "--port", p.c_str(), "--bind", "127.0.0.1", "--save", "",
              "--appendonly", "no", "--dir", dir, "--loglevel", "warning", (char*)NULL);
        _exit(127);
    }
    for (int i = 0; i < 100 && !listening(port); ++i) {
        usleep(50000);
    }
    if (!listening(port)) {
        std::cerr << "FAIL: redis-server does not listen on port " << port << std::endl;
        ++failures;
    }
    return pid;
}

void stopRedis(pid_t pid)
{
    kill(pid, SIGTERM);
    for (int i = 0; i < 100; ++i) {
        if (waitpid(pid, NULL, WNOHANG) == pid) {
            return;
        }
        usleep(50000);
    }
    kill(pid, SIGKILL);
    waitpid(pid, NULL, 0);
}

} // namespace

int main()
{
    char dir[] = "/tmp/data-store-adapter-test-XXXXXX";
    if (mkdtemp(dir) == NULL) {
        std::perror("mkdtemp");
        return EXIT_FAILURE;
    }
    // The PE creates the job's directory before its operators open their entries; redis-server
    // gets a directory of its own.
    std::string mkdir = std::string("mkdir -p ") + dir + "/test/instance/7 " + dir + "/redis";
    if (std::system(mkdir.c_str()) != 0) {
        std::cerr << "cannot create the directories in " << dir << std::endl;
        return EXIT_FAILURE;
    }
    // redis-server first, while this process has one thread (fork).
    const char* server = std::getenv("REDIS_SERVER");
    pid_t redis = 0;
    int port = 0;
    if (server != NULL && *server != '\0') {
        step("start redis-server");
        redis = startRedis(server, (std::string(dir) + "/redis").c_str(), port);
    }

    exercise("fileSystem", std::string("{ \"Dir\" : \"") + dir + "\" }");

    if (server == NULL || *server == '\0') {
        std::cout << "SKIP redis: REDIS_SERVER is not set" << std::endl;
    } else {
        if (listening(port)) {
            std::ostringstream config;
            config << "{ \"replicas\" : 1, \"shards\" : 1, \"replicaGroups\" : [ { \"servers\" "
                      ": [ \"127.0.0.1:"
                   << port << "\" ], \"description\" : \"test\" } ] }";
            exercise("redis", config.str());
        }
        step("stop redis-server");
        stopRedis(redis);
    }
    std::string rm = std::string("rm -rf ") + dir;
    if (std::system(rm.c_str()) != 0) {
        std::cerr << "cannot remove " << dir << std::endl;
    }
    step("done");
    std::cout << (failures == 0 ? "PASS" : "FAILED") << std::endl;
    return failures == 0 ? EXIT_SUCCESS : EXIT_FAILURE;
}
