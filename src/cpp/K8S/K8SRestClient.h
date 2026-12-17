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

#pragma once

#include <K8S/K8SRestTrace.h>
#include <K8S/K8STypes.h>

K8S_NAMESPACE_BEGIN

class K8SRestClient
{
  public:
    enum HTTPCode
    {
        Ok = 200,
        NoContent = 204,
        BadRequest = 400,
        NotFound = 404
    };

    /*
     * A client of the controller's REST API (streams-api.<ns>): the requests of the class "state"
     * (connectivity) carry the trace context of the PE's launch, those of "subscriptions" (import
     * and export, as often as the application calls) none (K8SRestTrace.h).
     */
    K8SRestClient(std::string const& ns,
                  std::string const& cls,
                  std::string const& jobName,
                  const uint64_t peId);

    /*
     * A client of another service's REST API (a consistent region operator's): no trace context
     * (its completions are repeated at every checkpoint).
     */
    K8SRestClient(std::string const& service, std::string const& ns, std::string const& cls);

    long del(std::string const& path);
    long del(std::string const& path, std::string const& content, std::string const& type);
    long get(std::string const& path, std::ostream& response);
    long patch(std::string const& path, std::string const& content, std::string const& type);
    long post(std::string const& path,
              std::string const& content,
              std::string const& type,
              std::ostream& response);
    long put(std::string const& path, std::string const& content, std::string const& type);

  private:
    static size_t onWrite(void* content, size_t size, size_t nmemb, void* userp);

    /* The headers of every request: the token, and the trace context of a traced request. */
    struct curl_slist* headers(struct curl_slist* hs) const;

    std::string m_svc;
    RestRequest m_request;
};

K8S_NAMESPACE_END
