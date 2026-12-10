/*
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

#ifndef SPL_TESTSRC_RUNTIME_UNUSEDOPERATOR_H
#define SPL_TESTSRC_RUNTIME_UNUSEDOPERATOR_H

#include <SPL/Runtime/Operator/Operator.h>

namespace SPL {

/// The window classes take a reference to their operator, but the code paths
/// the window tests exercise never use it.  The tests used to bind that
/// reference to a null pointer, which is undefined behaviour and is reported
/// by UBSan.  Bind it to storage of the right size and alignment instead.
/// No Operator is constructed there, so the window code under test must still
/// not call into the operator.
inline Operator& unusedOperator()
{
    alignas(Operator) static unsigned char storage[sizeof(Operator)];
    return *reinterpret_cast<Operator*>(storage);
}

} // namespace SPL

#endif // SPL_TESTSRC_RUNTIME_UNUSEDOPERATOR_H
