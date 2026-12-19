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

// Fuzz target: import subscription expressions.
//
// The input is the text of a subscription expression, as given to an Import
// operator, to setInputPortImportSubscription() (from any operator at run
// time) or to the subscription evaluator that the platform calls through
// JNI. Each expression that is accepted is evaluated against stream
// properties of every supported type, with edge-case values.
//
// Contract checked, besides the absence of memory errors and undefined
// behaviour:
//  - SubscriptionExpression::fromString() returns an expression or null
//    (syntax error), or throws an SPLRuntimeSubscriptionException (an
//    invalid clause such as a zero modulus); no other exception.
//  - SubsExpressionEvaluator::evaluate() on the text either evaluates or
//    throws an SPLRuntimeException.
//  - An accepted expression evaluates without throwing, its printed form
//    is accepted again, is equal to it and evaluates to the same value.
//  - The parser is reusable afterwards: a fixed expression parsed after each
//    input gives the same result as on a fresh parser.

#include <SPL/Runtime/Common/RuntimeException.h>
#include <SPL/Runtime/Operator/Port/StreamProperty.h>
#include <SPL/Runtime/Operator/Port/StreamPropertyCollection.h>
#include <SPL/Runtime/Operator/Port/SubsExpressionEvaluator.h>
#include <SPL/Runtime/Operator/Port/SubscriptionExpression.h>

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <limits>
#include <string>

using namespace SPL;

namespace {

struct Properties
{
    StreamPropertyCollection props;

    Properties()
    {
        props.push_back(StreamProperty("i", int64(2)));
        props.push_back(StreamProperty("imin", std::numeric_limits<int64>::min()));
        props.push_back(StreamProperty("imax", std::numeric_limits<int64>::max()));
        props.push_back(StreamProperty("f", float64(2.5)));
        props.push_back(StreamProperty("fnan", std::numeric_limits<float64>::quiet_NaN()));
        props.push_back(StreamProperty("s", rstring("abc")));
        props.push_back(StreamProperty("empty", rstring("")));
        list<int64> li;
        li.push_back(1);
        li.push_back(std::numeric_limits<int64>::min());
        li.push_back(-1);
        props.push_back(StreamProperty("li", li));
        list<float64> lf;
        lf.push_back(1.5);
        lf.push_back(-0.0);
        props.push_back(StreamProperty("lf", lf));
        list<rstring> ls;
        ls.push_back("abc");
        ls.push_back("");
        props.push_back(StreamProperty("ls", ls));
        props.push_back(StreamProperty("lempty", list<int64>()));
    }
};

void fail(const char* what, const std::string& text, const std::string& detail)
{
    std::fprintf(stderr, "subscription expression fuzzer: %s\n  input: '%s'\n  detail: %s\n", what,
                 text.c_str(), detail.c_str());
    std::abort();
}

SubscriptionExpressionPtr parse(const std::string& text)
{
    try {
        return SubscriptionExpression::fromString(text);
    } catch (const SPLRuntimeSubscriptionException&) {
        return SubscriptionExpressionPtr();
    }
}

bool evaluate(const SubscriptionExpression& expn,
              const StreamPropertyCollection& props,
              const std::string& text)
{
    try {
        return SubsExpressionEvaluator::evaluate(expn, props);
    } catch (const SPLRuntimeException& e) {
        fail("accepted expression does not evaluate", text, e.getExplanation());
    }
    return false;
}

void checkParserReusable(const std::string& text)
{
    static const std::string canary = "a == 1 && b[2] % 3 != \"x\"";
    SubscriptionExpressionPtr expn = SubscriptionExpression::fromString(canary);
    if (!expn) {
        fail("parser not reusable after this input", text, "fixed expression rejected");
    }
    std::string printed = expn->toString();
    if (printed != "(a == 1) && (b[2] % 3 != \"x\")") {
        fail("parser not reusable after this input", text, printed);
    }
}

} // namespace

extern "C" int LLVMFuzzerTestOneInput(const uint8_t* data, size_t size)
{
    static const Properties properties;
    std::string text(reinterpret_cast<const char*>(data), size);

    // The evaluator's entry point for text, which the JNI wrapper calls.
    try {
        SubsExpressionEvaluator::evaluate(text, properties.props);
    } catch (const SPLRuntimeException&) {
    }
    checkParserReusable(text);

    SubscriptionExpressionPtr expn = parse(text);
    checkParserReusable(text);
    if (!expn) {
        return 0;
    }
    std::string printed = expn->toString();
    bool value = evaluate(*expn, properties.props, text);

    SubscriptionExpressionPtr reparsed = parse(printed);
    if (!reparsed) {
        fail("printed form is not accepted", text, printed);
    }
    // Printing rounds real literals to 15 significant digits, and the
    // parser's reading of reals is not correctly rounded, so the reparsed
    // literal may differ in its last bits (FUZZING.md, Findings): compare
    // the printed forms.
    if (reparsed->toString() != printed) {
        fail("printed form is a different expression", text,
             printed + " vs " + reparsed->toString());
    }
    if (evaluate(*reparsed, properties.props, printed) != value) {
        fail("printed form evaluates differently", text, printed);
    }
    return 0;
}
