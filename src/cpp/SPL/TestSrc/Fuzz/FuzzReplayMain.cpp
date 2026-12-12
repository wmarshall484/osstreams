/*
 * Copyright 2021 IBM Corporation
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

// Replays a corpus through a fuzz target without libFuzzer.
//
// Each fuzz target defines LLVMFuzzerTestOneInput (and optionally
// LLVMFuzzerInitialize). Linked with this file instead of libFuzzer, the
// target becomes a regression test: every argument is a file, or a directory
// whose regular files are replayed in name order. A failing input aborts the
// process, as it would under the fuzzer. See docs/modernization/FUZZING.md.

#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
#include <fstream>
#include <iostream>
#include <iterator>
#include <string>
#include <sys/stat.h>
#include <vector>

extern "C" int LLVMFuzzerTestOneInput(const uint8_t* data, size_t size);
extern "C" int LLVMFuzzerInitialize(int* argc, char*** argv) __attribute__((weak));

namespace {

bool isDirectory(const std::string& path)
{
    struct stat st;
    return ::stat(path.c_str(), &st) == 0 && S_ISDIR(st.st_mode);
}

void collect(const std::string& path, std::vector<std::string>& files)
{
    if (!isDirectory(path)) {
        files.push_back(path);
        return;
    }
    DIR* dir = ::opendir(path.c_str());
    if (dir == NULL) {
        std::cerr << "cannot open directory " << path << std::endl;
        ::exit(2);
    }
    std::vector<std::string> entries;
    while (struct dirent* e = ::readdir(dir)) {
        if (e->d_name[0] == '.') {
            continue;
        }
        std::string child = path + "/" + e->d_name;
        if (!isDirectory(child)) {
            entries.push_back(child);
        }
    }
    ::closedir(dir);
    std::sort(entries.begin(), entries.end());
    files.insert(files.end(), entries.begin(), entries.end());
}

} // namespace

int main(int argc, char** argv)
{
    if (LLVMFuzzerInitialize) {
        LLVMFuzzerInitialize(&argc, &argv);
    }
    std::vector<std::string> files;
    for (int i = 1; i < argc; ++i) {
        collect(argv[i], files);
    }
    if (files.empty()) {
        std::cerr << "usage: " << argv[0] << " FILE|DIR..." << std::endl;
        return 2;
    }
    for (std::vector<std::string>::const_iterator it = files.begin(); it != files.end(); ++it) {
        std::ifstream in(it->c_str(), std::ios::binary);
        if (!in) {
            std::cerr << "cannot read " << *it << std::endl;
            return 2;
        }
        std::vector<char> bytes((std::istreambuf_iterator<char>(in)),
                                std::istreambuf_iterator<char>());
        std::cout << "replay " << *it << " (" << bytes.size() << " bytes)" << std::endl;
        // Copy into an exactly sized allocation, as libFuzzer does, so that
        // a read past the end of the input is visible to AddressSanitizer.
        uint8_t* data = static_cast<uint8_t*>(::malloc(bytes.size() ? bytes.size() : 1));
        if (!bytes.empty()) {
            ::memcpy(data, &bytes[0], bytes.size());
        }
        LLVMFuzzerTestOneInput(data, bytes.size());
        ::free(data);
    }
    std::cout << files.size() << " inputs replayed" << std::endl;
    return 0;
}
