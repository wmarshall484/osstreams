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

#include <SPL/Runtime/Window/WindowCommon.h>

#include <SPL/Runtime/Operator/Operator.h>
#include <SPL/Runtime/Operator/OperatorImpl.h>
#include <SPL/Runtime/ProcessingElement/PEImpl.h>

#include <UTILS/DistilleryException.h>

namespace {
// Older window tests pass a reference to a NULL operator. A reference cannot
// be NULL in C++, so the compiler drops a plain `&ref != NULL` test. Hide
// where the address comes from to keep the test.
template<class T>
inline bool isNullRef(T& ref)
{
    T* p = &ref;
    asm("" : "+r"(p));
    return p == NULL;
}

// Storage that stands for "no operator". Windows only compare its address;
// no object is ever constructed or used there.
template<class T>
T& placeholder()
{
    alignas(T) static unsigned char storage[sizeof(T)];
    return *reinterpret_cast<T*>(storage);
}

bool hasOperator(SPL::Operator& oper)
{
    return &oper != &SPL::BaseWindow::noOperator() && !isNullRef(oper);
}
}

using namespace SPL;

Operator& BaseWindow::noOperator()
{
    return placeholder<Operator>();
}

BaseWindow::BaseWindow(Operator& oper, uint32_t port)
  : oper_(hasOperator(oper) ? PEImpl::instance().getOperatorImpl(oper)
                            : placeholder<OperatorImpl>())
  , port_(hasOperator(oper) ? port : std::numeric_limits<uint32_t>::max())
{
    if (&oper_ != &placeholder<OperatorImpl>())
        oper_.registerWindow(*this, port);
}

BaseWindow::BaseWindow()
  : oper_(placeholder<OperatorImpl>())
  , port_(std::numeric_limits<uint32_t>::max())
{}

BaseWindow::~BaseWindow()
{
    if (&oper_ != &placeholder<OperatorImpl>())
        oper_.unregisterWindow(*this, port_);
}

Operator& BaseWindow::getOperator() const
{
    if (&oper_ != &placeholder<OperatorImpl>())
        return oper_.getOperator();
    return noOperator();
}

/////////////////////////////////////////////////////////////////////////////
#include <SPL/Runtime/Window/WindowPolicyCommon.h>

static const char* windowPolicyTypeStrings[] = { "Count", "Delta", "Punct", "Time", "EventTime" };
const char* WindowPolicy::typeToString() const
{
    return windowPolicyTypeStrings[type_];
}
