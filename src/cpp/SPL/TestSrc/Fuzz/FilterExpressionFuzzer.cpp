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

// Fuzz target: import filter expressions.
//
// The input is the text of a filter expression, as given to an Import
// operator, to setInputPortImportFilterExpression() or to the evalPredicate()
// SPL function, which takes it from tuple data. It is parsed against three
// tuple types that together have every attribute type a filter supports (and
// two it does not), and each expression that is accepted is compiled into a
// FilterClause and evaluated on a tuple with edge-case values.
//
// Contract checked, besides the absence of memory errors and undefined
// behaviour:
//  - fromString() either returns an expression, returns null (the expression
//    does not fit the tuple type), or throws an SPLRuntimeFilterException
//    (syntax error); no other exception.
//  - An accepted expression can be printed, compiled and evaluated on any
//    tuple of its type, and evaluates to a boolean without throwing.
//  - Its printed form is accepted again and evaluates to the same value.
//  - The parser is reusable afterwards: a fixed expression parsed after each
//    input gives the same result as on a fresh parser.

#define SPL_TMP_TUPLE
#include <SPL/Runtime/Common/RuntimeException.h>
#include <SPL/Runtime/Operator/Port/FilterEvaluator.h>
#include <SPL/Runtime/Operator/Port/FilterExpression.h>
#include <SPL/Runtime/Type/SPLType.h>

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <limits>
#include <memory>
#include <string>

using namespace SPL;
using namespace SPL::Filter;

namespace {

// Attribute names are global to the translation unit (they are types).
MAKE_SPL_TUPLE_FIELD(fred);
MAKE_SPL_TUPLE_FIELD(irving);
MAKE_SPL_TUPLE_FIELD(a);
MAKE_SPL_TUPLE_FIELD(sam);
MAKE_SPL_TUPLE_FIELD(ali);
MAKE_SPL_TUPLE_FIELD(al);
MAKE_SPL_TUPLE_FIELD(lherbert);
MAKE_SPL_TUPLE_FIELD(as);
MAKE_SPL_TUPLE_FIELD(f);
MAKE_SPL_TUPLE_FIELD(herbert);

MAKE_SPL_TUPLE_FIELD(i8);
MAKE_SPL_TUPLE_FIELD(i16);
MAKE_SPL_TUPLE_FIELD(i32);
MAKE_SPL_TUPLE_FIELD(u8);
MAKE_SPL_TUPLE_FIELD(u16);
MAKE_SPL_TUPLE_FIELD(u32);
MAKE_SPL_TUPLE_FIELD(u64);
MAKE_SPL_TUPLE_FIELD(f32);
MAKE_SPL_TUPLE_FIELD(b);
MAKE_SPL_TUPLE_FIELD(li32);

MAKE_SPL_TUPLE_FIELD(lmin);
MAKE_SPL_TUPLE_FIELD(imin);
MAKE_SPL_TUPLE_FIELD(imax);
MAKE_SPL_TUPLE_FIELD(lu8);
MAKE_SPL_TUPLE_FIELD(lb);
MAKE_SPL_TUPLE_FIELD(lf32);
MAKE_SPL_TUPLE_FIELD(li8);
MAKE_SPL_TUPLE_FIELD(lu64);
MAKE_SPL_TUPLE_FIELD(m);
MAKE_SPL_TUPLE_FIELD(us);

// The tuple type of FilterEvaluationTest, so that its expressions are seeds.
typedef tuple<list<int64> FIELD(fred),
              int64 FIELD(irving),
              int64 FIELD(a),
              list<float64> FIELD(sam),
              list<int64> FIELD(ali),
              list<float64> FIELD(al),
              list<rstring> FIELD(lherbert),
              rstring FIELD(as),
              float64 FIELD(f),
              rstring FIELD(herbert)>
  TupleA;

// Narrow and unsigned scalars, at their extremes.
typedef tuple<int8 FIELD(i8),
              int16 FIELD(i16),
              int32 FIELD(i32),
              uint8 FIELD(u8),
              uint16 FIELD(u16),
              uint32 FIELD(u32),
              uint64 FIELD(u64),
              float32 FIELD(f32),
              boolean FIELD(b),
              list<int32> FIELD(li32)>
  TupleB;

// Lists of every other element type, int64 extremes, and two attribute
// types that filters do not support.
typedef tuple<list<int64> FIELD(lmin),
              int64 FIELD(imin),
              int64 FIELD(imax),
              list<uint8> FIELD(lu8),
              list<boolean> FIELD(lb),
              list<float32> FIELD(lf32),
              list<int8> FIELD(li8),
              list<uint64> FIELD(lu64),
              map<rstring, int64> FIELD(m),
              ustring FIELD(us)>
  TupleC;

struct Tuples
{
    TupleA ta;
    TupleB tb;
    TupleC tc;

    Tuples()
    {
        ta.getFIELD(fred) = list<int64>();
        int64 fred[] = { -4, -78, 7, 8, 10, 0 };
        ta.getFIELD(fred).assign(fred, fred + 6);
        ta.getFIELD(irving) = 10;
        ta.getFIELD(a) = -78;
        float64 sam[] = { -4.5, 10.2, 5.6, 7, 8 };
        ta.getFIELD(sam).assign(sam, sam + 5);
        int64 ali[] = { 66, -4, 7, 8, 0 };
        ta.getFIELD(ali).assign(ali, ali + 5);
        ta.getFIELD(al) = ta.getFIELD(sam);
        ta.getFIELD(lherbert).push_back("hi");
        ta.getFIELD(lherbert).push_back("I am a string");
        ta.getFIELD(lherbert).push_back("there");
        ta.getFIELD(lherbert).push_back("");
        ta.getFIELD(as) = "I am a string";
        ta.getFIELD(f) = 10.2;
        ta.getFIELD(herbert) = "";

        tb.getFIELD(i8) = std::numeric_limits<int8>::min();
        tb.getFIELD(i16) = std::numeric_limits<int16>::min();
        tb.getFIELD(i32) = std::numeric_limits<int32>::min();
        tb.getFIELD(u8) = std::numeric_limits<uint8>::max();
        tb.getFIELD(u16) = std::numeric_limits<uint16>::max();
        tb.getFIELD(u32) = std::numeric_limits<uint32>::max();
        tb.getFIELD(u64) = std::numeric_limits<uint64>::max();
        tb.getFIELD(f32) = 1.5f;
        tb.getFIELD(b) = true;
        int32 li32[] = { std::numeric_limits<int32>::min(), -1, 0, 7 };
        tb.getFIELD(li32).assign(li32, li32 + 4);

        int64 lmin[] = { std::numeric_limits<int64>::min(), -1, std::numeric_limits<int64>::max(),
                         0 };
        tc.getFIELD(lmin).assign(lmin, lmin + 4);
        tc.getFIELD(imin) = std::numeric_limits<int64>::min();
        tc.getFIELD(imax) = std::numeric_limits<int64>::max();
        tc.getFIELD(lu8).push_back(0);
        tc.getFIELD(lu8).push_back(255);
        tc.getFIELD(lb).push_back(true);
        tc.getFIELD(lb).push_back(false);
        tc.getFIELD(lf32).push_back(-0.0f);
        tc.getFIELD(lf32).push_back(std::numeric_limits<float32>::infinity());
        tc.getFIELD(lf32).push_back(std::numeric_limits<float32>::quiet_NaN());
        tc.getFIELD(lf32).push_back(1.5f);
        tc.getFIELD(li8).push_back(std::numeric_limits<int8>::min());
        tc.getFIELD(li8).push_back(std::numeric_limits<int8>::max());
        tc.getFIELD(lu64).push_back(std::numeric_limits<uint64>::max());
        tc.getFIELD(lu64).push_back(0);
        tc.getFIELD(m).insert(std::make_pair(rstring("k"), int64(1)));
        tc.getFIELD(us) = ustring("u");
    }
};

void fail(const char* what, const std::string& text, const std::string& detail)
{
    std::fprintf(stderr, "filter expression fuzzer: %s\n  input: '%s'\n  detail: %s\n", what,
                 text.c_str(), detail.c_str());
    std::abort();
}

// Parse, and return null for an expression that the parser rejects in a
// documented way.
FilterExpressionPtr parse(const Tuple& tuple, const std::string& text)
{
    try {
        return FilterExpression::fromString(tuple, text);
    } catch (const SPLRuntimeFilterException&) {
        return FilterExpressionPtr();
    }
}

bool evaluate(const Tuple& tuple, FilterExpression& expn, const std::string& text)
{
    std::unique_ptr<FilterClause> clause;
    try {
        clause.reset(&FilterClause::create(expn));
    } catch (const SPLRuntimeException& e) {
        fail("accepted expression does not compile", text, e.getExplanation());
    }
    try {
        return clause->evaluate(tuple);
    } catch (const SPLRuntimeException& e) {
        fail("accepted expression does not evaluate to a boolean", text, e.getExplanation());
    }
    return false;
}

void check(const Tuple& tuple, const std::string& text)
{
    FilterExpressionPtr expn = parse(tuple, text);
    if (!expn) {
        return;
    }
    std::string printed = expn->toString();
    bool value = evaluate(tuple, *expn, text);

    // The printed form is what getInputPortImportFilterExpression() returns
    // and what the platform hands to other PEs.
    FilterExpressionPtr reparsed = parse(tuple, printed);
    if (!reparsed) {
        fail("printed form is not accepted", text, printed);
    }
    if (evaluate(tuple, *reparsed, printed) != value) {
        fail("printed form evaluates differently", text, printed);
    }
}

// A fixed expression parsed after every input: catches parser state that
// leaks from one fromString() call into the next.
void checkParserReusable(const Tuples& tuples, const std::string& text)
{
    static const std::string canary = "(irving == 10) && (a < 0)";
    FilterExpressionPtr expn;
    try {
        expn = FilterExpression::fromString(tuples.ta, canary);
    } catch (const SPLRuntimeException& e) {
        fail("parser not reusable after this input", text, e.getExplanation());
    }
    if (!expn) {
        fail("parser not reusable after this input", text, "fixed expression rejected");
    }
    std::string printed = expn->toString();
    if (printed != "(irving == 10) && (a < 0)") {
        fail("parser not reusable after this input", text, printed);
    }
}

} // namespace

extern "C" int LLVMFuzzerTestOneInput(const uint8_t* data, size_t size)
{
    static const Tuples tuples;
    std::string text(reinterpret_cast<const char*>(data), size);

    check(tuples.ta, text);
    check(tuples.tb, text);
    check(tuples.tc, text);
    checkParserReusable(tuples, text);
    return 0;
}
