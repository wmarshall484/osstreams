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

#include <UTILS/Security.h>
#include <openssl/err.h>

UTILS_NAMESPACE_USE;

Security::Type Security::parseType(const std::string& value)
{
    if (value.empty() || value == "none") {
        return Security::None;
    }
    return Security::TLS;
}

std::string Security::getError()
{
    BIO* bio = BIO_new(BIO_s_mem());
    if (bio == NULL) {
        ERR_clear_error();
        return "";
    }
    ERR_print_errors(bio);
    char* buf = NULL;
    long len = BIO_get_mem_data(bio, &buf);
    std::string result(buf != NULL ? buf : "", len > 0 ? len : 0);
    BIO_free(bio);
    return result;
}

const char* Security::getErrorName(int code)
{
    switch (code) {
        case SSL_ERROR_NONE:
            return "SSL_ERROR_NONE";
        case SSL_ERROR_ZERO_RETURN:
            return "SSL_ERROR_ZERO_RETURN";
        case SSL_ERROR_WANT_READ:
            return "SSL_ERROR_WANT_READ";
        case SSL_ERROR_WANT_WRITE:
            return "SSL_ERROR_WANT_WRITE";
        case SSL_ERROR_WANT_CONNECT:
            return "SSL_ERROR_WANT_CONNECT";
        case SSL_ERROR_WANT_ACCEPT:
            return "SSL_ERROR_WANT_ACCEPT";
        case SSL_ERROR_WANT_X509_LOOKUP:
            return "SSL_ERROR_WANT_X509_LOOKUP";
        case SSL_ERROR_SYSCALL:
            return "SSL_ERROR_SYSCALL";
        case SSL_ERROR_SSL:
            return "SSL_ERROR_SSL";
        default:
            return "SSL_ERROR_UNKNOWN";
    }
}
