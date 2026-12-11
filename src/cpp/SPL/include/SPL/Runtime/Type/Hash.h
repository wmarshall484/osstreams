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

#ifndef SPL_RUNTIME_TYPE_HASH_H
#define SPL_RUNTIME_TYPE_HASH_H

/*!
 * \file Hash.h \brief Definition of the SPL::hash function object.
 */

#include <cstddef>
#include <functional>
#include <string>

namespace SPL
{
#ifndef DOXYGEN_SKIP_FOR_USERS
    namespace hash_detail
    {
        /// FNV-1a over the bytes of an object, computed exactly as libstdc++'s
        /// std::tr1::_Fnv_hash does, including the sign extension of each byte
        /// where plain char is signed.
        inline std::size_t fnv1a(const void * p, std::size_t n)
        {
            const bool wide = sizeof(std::size_t) == 8;
            std::size_t h = wide ? static_cast<std::size_t>(14695981039346656037ULL)
                                 : static_cast<std::size_t>(2166136261UL);
            const std::size_t prime = wide ? static_cast<std::size_t>(1099511628211ULL)
                                           : static_cast<std::size_t>(16777619UL);
            const char * c = static_cast<const char *>(p);
            for (; n; --n) {
                h ^= static_cast<std::size_t>(*c++);
                h *= prime;
            }
            return h;
        }
    }
#endif /* DOXYGEN_SKIP_FOR_USERS */

    /// \brief Hash function object for SPL values.
    ///
    /// SPL::hash computes the hash behind the hashCode() function, the
    /// hashCode() members of the SPL types, the map and set types and the
    /// partitioning of parallel regions. Its values are those of the
    /// std::tr1::hash that Streams 6 used: integers hash to themselves,
    /// floating-point numbers and std::string with FNV-1a (0.0 and -0.0 hash
    /// to 0). std::hash gives other values for floating-point numbers and
    /// strings, so code that needs the SPL hash of a value must use SPL::hash.
    ///
    /// SPL class types (rstring, list, tuples, ...) hash through their
    /// std::hash specialization, which returns their hashCode().
    template <class T>
    struct hash : public std::hash<T>
    {};

#ifndef DOXYGEN_SKIP_FOR_USERS
    template <>
    struct hash<float>
    {
        std::size_t operator()(float v) const
        {
            return v != 0.0f ? hash_detail::fnv1a(&v, sizeof(v)) : 0;
        }
    };

    template <>
    struct hash<double>
    {
        std::size_t operator()(double v) const
        {
            return v != 0.0 ? hash_detail::fnv1a(&v, sizeof(v)) : 0;
        }
    };

    template <>
    struct hash<std::string>
    {
        std::size_t operator()(const std::string & s) const
        {
            return hash_detail::fnv1a(s.data(), s.size());
        }
    };
#endif /* DOXYGEN_SKIP_FOR_USERS */
}

#endif /* SPL_RUNTIME_TYPE_HASH_H */
