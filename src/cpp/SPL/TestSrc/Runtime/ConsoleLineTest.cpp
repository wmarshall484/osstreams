/*
 * SPDX-License-Identifier: Apache-2.0
 */

/*
 * Lines that threads of one process write to its standard output at the same time stay whole. A
 * processing element on Kubernetes writes its trace and log there (ConsoleTracer, ConsoleLogger),
 * and its sinks print their tuples there (printStringLn, println): each writes the text of a line
 * and then its newline. Unless the lock of stdout is held across both, the text of another line
 * can come between them: the end-to-end tests on kind saw "...pendCkpt=0CR received seq=1719 ..."
 * in the log of a PE, a sink's record after the text of a trace line, and missed the record.
 *
 * The test points the standard output at a file, runs a thread per writer, each writing its lines
 * as fast as it can, and reads the file back: every line must be one that a writer wrote, whole,
 * and every line of each writer must be there, in order.
 */

#include "../Utility/UtlTestCommon.h"

#include <SPL/Runtime/Function/BuiltinUtilFunctions.h>
#include <SPL/Runtime/Type/SPLType.h>
#include <TRC/ConsoleLogger.h>
#include <TRC/ConsoleTracer.h>
#include <TRC/DistilleryDebug.h>
#include <UTILS/DistilleryApplication.h>

#include <unistd.h>

#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iostream>
#include <string>
#include <thread>
#include <vector>

using namespace std;
using namespace Distillery;

namespace {

const int LINES = 20000;

enum Writer
{
    SINK,    // printStringLn: "SINK seq=<n>"
    PRINTLN, // println of an rstring: "\"PRINTLN seq=<n>\""
    TRACE,   // ConsoleTracer: "<day> <Mon> <year> <time> [<tid>] ... TRACE seq=<n>"
    LOG,     // ConsoleLogger::output: "[<time>] [<instance>] ... LOG seq=<n>"
    WRITERS
};

const char* const NAMES[WRITERS] = { "SINK", "PRINTLN", "TRACE", "LOG" };

/* The writer and the number of a line, if it is one that a writer wrote whole; else -1. */
int parse(const string& line, int& seq)
{
    size_t at = line.find("seq=");
    if (at == string::npos || line.find("seq=", at + 1) != string::npos) {
        return -1;
    }
    size_t end = at + 4;
    while (end < line.size() && isdigit(static_cast<unsigned char>(line[end]))) {
        end++;
    }
    if (end == at + 4) {
        return -1;
    }
    seq = atoi(line.c_str() + at + 4);
    string before = line.substr(0, at);
    string after = line.substr(end);
    if (before == "SINK " && after.empty()) {
        return SINK;
    }
    if (before == "\"PRINTLN " && after == "\"") {
        return PRINTLN;
    }
    /* The trace and the log start with their headers, a date, and end with the message. */
    bool header = line.size() > 2 && isdigit(static_cast<unsigned char>(line[0])) &&
                  isdigit(static_cast<unsigned char>(line[1])) && line[2] == ' ';
    if (header && after.empty() && before.size() > 6 &&
        before.compare(before.size() - 6, 6, "TRACE ") == 0 &&
        before.find("TRACE ") == before.size() - 6) {
        return TRACE;
    }
    if (after.empty() && before.size() > 4 && before.compare(before.size() - 4, 4, "LOG ") == 0 &&
        before.find("SINK") == string::npos && before.find("PRINTLN") == string::npos &&
        before.find("TRACE ") == string::npos && line.find('[') != string::npos) {
        return LOG;
    }
    return -1;
}

}

namespace SPL {

class ConsoleLineTest : public DistilleryApplication
{
  public:
    ConsoleLineTest() {}

    virtual int run(const vector<string>& /*remains*/)
    {
        char path[] = "/tmp/console-line-test.XXXXXX";
        int fd = ::mkstemp(path);
        FASSERT(fd >= 0);

        /* stdout to the file. */
        cout.flush();
        fflush(stdout);
        int saved = ::dup(1);
        FASSERT(saved >= 0);
        FASSERT(::dup2(fd, 1) == 1);

        debug::ConsoleTracer tracer(L_INFO, true);
        debug::ConsoleLogger logger(L_INFO, true);
        atomic<int> ready(0);
        vector<thread> threads;
        for (int w = 0; w < WRITERS; w++) {
            threads.emplace_back([&, w] {
                ready++;
                while (ready.load() < WRITERS) {
                }
                for (int n = 0; n < LINES; n++) {
                    string text = string(NAMES[w]) + " seq=" + to_string(n);
                    switch (w) {
                        case SINK:
                            Functions::Utility::printStringLn(rstring(text));
                            break;
                        case PRINTLN:
                            Functions::Utility::println(rstring(text));
                            break;
                        case TRACE:
                            tracer.writeMessage(L_INFO, "Test", "", "run", "ConsoleLineTest.cpp",
                                                __LINE__, text);
                            break;
                        case LOG:
                            /* What writeMessage writes, without the instance it needs. */
                            logger.output("[2026-12-16T00:00:00] [test] [host] [Test] " + text);
                            break;
                    }
                }
            });
        }
        for (auto& t : threads) {
            t.join();
        }
        cout.flush();
        fflush(stdout);
        FASSERT(::dup2(saved, 1) == 1);
        ::close(saved);
        ::close(fd);

        int next[WRITERS] = { 0, 0, 0, 0 };
        int bad = 0, outOfOrder = 0, lines = 0;
        ifstream in(path);
        string line;
        while (getline(in, line)) {
            lines++;
            int seq = -1;
            int w = parse(line, seq);
            if (w < 0) {
                if (bad < 5) {
                    cerr << "not a whole line of a writer: " << line.substr(0, 300) << endl;
                }
                bad++;
                continue;
            }
            if (seq != next[w]) {
                if (outOfOrder < 5) {
                    cerr << NAMES[w] << ": seq " << seq << " where " << next[w] << " was due"
                         << endl;
                }
                outOfOrder++;
            }
            next[w] = seq + 1;
        }
        ::unlink(path);

        int failures = 0;
        cout << lines << " lines, " << bad << " not whole, " << outOfOrder << " out of order"
             << endl;
        if (bad > 0 || outOfOrder > 0) {
            cout << "FAIL every line is whole and in its writer's order" << endl;
            failures++;
        } else {
            cout << "ok   every line is whole and in its writer's order" << endl;
        }
        for (int w = 0; w < WRITERS; w++) {
            if (next[w] != LINES + 1) {
                cout << "FAIL " << NAMES[w] << ": the last line read is " << next[w] - 1 << ", not "
                     << LINES - 1 << endl;
                failures++;
            } else {
                cout << "ok   " << NAMES[w] << ": " << LINES << " lines" << endl;
            }
        }
        cout << (failures == 0 ? "PASSED" : "FAILED") << endl;
        return failures == 0 ? 0 : 1;
    }
};

}

MAIN_APP(SPL::ConsoleLineTest)
