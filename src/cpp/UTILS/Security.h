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

#ifndef _SECURITY_H_
#define _SECURITY_H_

#include <UTILS/UTILSTypes.h>
#include <openssl/ssl.h>
#include <string>

UTILS_NAMESPACE_BEGIN

/**
 * The security of the transport between PEs (transportSecurityType): none, or the mutual TLS
 * 1.3 of the data plane (TlsContext).
 */
class Security
{
  public:
    enum Type
    {
        None,
        TLS
    };

    /**
     * "none" (or empty) is None; anything else is TLS: the values of Streams (TLSv1.2 and older,
     * SSLv3) ask for the transport's security, which is TLS 1.3 now, as does an unknown value
     * (a PE without the files of TLS then fails to start, rather than sending in clear).
     */
    static Security::Type parseType(std::string const& value);

    /** The errors of OpenSSL of this thread, and clear them. */
    static std::string getError();

    /** The name of an SSL_get_error() code. */
    static const char* getErrorName(int code);
};

UTILS_NAMESPACE_END

#endif
