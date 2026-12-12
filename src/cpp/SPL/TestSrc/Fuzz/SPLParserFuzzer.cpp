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

// Fuzz target: the SPL parser (FrontEnd/grammars/SPL.g, ANTLR 3 C runtime).
//
// The input is an SPL source file. It is parsed the way the compiler parses
// a compilation unit (SPLAst::compilationUnitFromFile, as FrontEndDriver
// does); a tree without error nodes is then printed as a tree and, if
// there was no syntax error, as SPL source.
//
// Contract: any input either parses or is reported as syntax errors
// (SysOut::errorln); never a crash, assertion failure or memory error.
//
// Only the parser runs: the later front-end stages (name resolution, type
// checking) need a compiler configuration, the toolkits and the symbol
// table, and are out of scope (docs/modernization/FUZZING.md).
//
// The AST nodes live in the AstPool singleton until the process exits, as in
// the compiler, so memory grows with every input: run with -fork (FUZZING.md)
// so that libFuzzer restarts the process.

#include <SPL/Core/CompilerConfiguration.h>
#include <SPL/Core/MixedModeLineMapper.h>
#include <SPL/FrontEnd/AstNode.h>
#include <SPL/FrontEnd/SourceLocationFactory.h>
#include <SPL/FrontEnd/TreeHelper.h>

#include <sys/mman.h>
#include <unistd.h>

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <iostream>
#include <sstream>
#include <streambuf>
#include <string>

using namespace SPL;

namespace {

// Discards the compiler's error messages, which go to std::cerr.
class NullBuffer : public std::streambuf
{
  protected:
    int overflow(int c) { return c; }
};

int inputFd = -1;
std::string inputPath;

void fail(const char* what)
{
    std::fprintf(stderr, "SPL parser fuzzer: %s\n", what);
    std::abort();
}

} // namespace

extern "C" int LLVMFuzzerInitialize(int* /*argc*/, char*** /*argv*/)
{
    // The singletons a parse uses (the compiler creates them in CompilerApp
    // and FrontEndDriver). The configuration has every option unset.
    static CompilerConfiguration config;
    static MixedModeLineMapper lineMapper;
    static SourceLocationFactory locations;
    static AstPool pool;

    // The parser reads a file: the input goes to an in-memory one.
    inputFd = memfd_create("spl-parser-fuzzer.spl", 0);
    if (inputFd < 0) {
        fail("cannot create the input file");
    }
    inputPath = "/proc/self/fd/" + std::to_string(inputFd);

    if (std::getenv("SPL_PARSER_FUZZER_VERBOSE") == NULL) {
        static NullBuffer null;
        std::cerr.rdbuf(&null);
    }
    return 0;
}

extern "C" int LLVMFuzzerTestOneInput(const uint8_t* data, size_t size)
{
    if (ftruncate(inputFd, 0) != 0 ||
        (size > 0 && pwrite(inputFd, data, size, 0) != static_cast<ssize_t>(size))) {
        fail("cannot write the input file");
    }

    SPLAst& unit = SPLAst::compilationUnitFromFile(inputPath);
    if (unit.astPtr() != NULL && !astHasErrorNodes(unit.ast(), &unit.parserContext())) {
        std::ostringstream tree;
        tree << unit.ast();
        // As the compiler does (FrontEndDriver, --print-source): after a
        // syntax error the tree may not be a valid AST (FUZZING.md).
        if (unit.parserContext()._lastSyntaxError == NULL) {
            std::ostringstream source;
            prettyPrint(source, unit.ast());
        }
    }
    // As in the compiler, the parser context stays allocated (the AST
    // refers to it).
    delete &unit;
    return 0;
}
