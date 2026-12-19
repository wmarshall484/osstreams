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

// IBM
//
// Class Description:
//
// Implement helpers for using hash_maps

#ifndef HASHMAPHELPERS_H
#define HASHMAPHELPERS_H

#include <inttypes.h>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <vector>

namespace std {

// std::unordered_map/set have == and != since C++11 (TR1 did not).

template<class U, class V>
struct hash<std::pair<U, V> >
{
    inline size_t operator()(const std::pair<U, V>& p) const
    {
        size_t hval = 17;
        hval = hval * 37 + hash<U>()(p.first);
        hval = hval * 37 + hash<V>()(p.second);
        return hval;
    }
};

}

#endif
