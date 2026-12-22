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

#include <TRANS/TCPInstance.h>
#include <TRANS/TCPSender.h>
#include <TRANS/TCPSenderDynamic.h>
#include <TRANS/TransportUtils.h>
#include <TRC/DistilleryDebug.h>
#include <TRC/RuntimeTrcAspects.h>
#include <UTILS/DistilleryException.h>
#include <UTILS/RuntimeMessages.h>
#include <UTILS/SupportFunctions.h>
#include <UTILS/TlsContext.h>

using namespace Distillery;
using namespace Distillery::debug;
using namespace std;

Mutex& TCPInstance::getMutex()
{
    // Function-local static variables force correct initialization
    static Mutex mtx_;
    return mtx_;
}

std::shared_ptr<TCPInstance>& TCPInstance::getInstancePtr()
{
    // Function-local static variables force correct initialization
    static shared_ptr theInstance;
    return theInstance;
}

std::shared_ptr<TCPInstance> TCPInstance::instance()
{
    shared_ptr& theInstance = TCPInstance::getInstancePtr();
    AutoMutex m(TCPInstance::getMutex());
    if (theInstance.use_count() == 0) {
        theInstance.reset(new TCPInstance(), TCPInstance::deleter());
    }
    return theInstance;
}

TCPInstance::TCPInstance()
  : secure_(false)
  , securityType_(Security::None)
  , securityDirectorySet_(false)
  , securityDirectory_()
  , crlFileSet_(false)
  , crlFile_()
  , checkedGeneration_(0)
  , heartBeatOn_(TransportUtils::configureHeartbeatOn())
  , monitor_(this)
{
    init();
    start();
}

void TCPInstance::init()
{
    // OpenSSL 1.1 and later initialize themselves.
    SPCDBG(L_INFO, "Successfully initialized", CORE_TRANS_TCP);
}

TCPInstance::~TCPInstance()
{
    SPCDBG(L_INFO, "TCPInstance destroyed", CORE_TRANS_TCP);
}

void TCPInstance::setSecureMethod(const std::string& method)
{
    Security::Type type = Security::parseType(method);
    if (type == Security::TLS) {
        std::string dir = securityDirectorySet_ ? securityDirectory_
                                                : TransportUtils::getTransportSecurityDirectory();
        /*
         * In a PE (its ID is set), the certificate must be of its job, and the peers' are checked
         * against the CRLs of the installation (none: no connection).
         */
        if (id_.peId != std::numeric_limits<uint64_t>::max()) {
            std::string crl = crlFileSet_ ? crlFile_ : TransportUtils::getTransportCrlFile();
            TlsContext::configure(dir, Distillery::getInstanceId(), id_.jobId, crl);
        } else {
            TlsContext::configure(dir, Distillery::getInstanceId(),
                                  crlFileSet_ ? crlFile_ : std::string());
        }
        if (!isSecure()) {
            SPCDBG(L_INFO,
                   "The connections between PEs use TLS 1.3 ("
                     << method << "), with the files of " << dir
                     << (TlsContext::checksRevocation() ? ", and the CRLs" : ", no CRL"),
                   CORE_TRANS_TCP);
        }
    }
    securityType_ = type;
    secure_.store(type != Security::None, std::memory_order_release);
}

void TCPInstance::start()
{
    // Create TCP monitor thread if the instance configuration has heartbeat on
    if (heartBeatOn_) {
        monitor_.create();
        SPCDBG(L_INFO, "TCPMonitorThread started", CORE_TRANS_TCP);
    } else {
        SPCDBG(L_INFO, "TCPMonitorThread configured to not start", CORE_TRANS_TCP);
    }
    SPCDBG(L_INFO, "Successfully started", CORE_TRANS_TCP);
}

void TCPInstance::stop()
{
    SPCDBG(L_INFO, "Stopping the monitor thread", CORE_TRANS_TCP);
    monitor_.shutdown();
    SPCDBG(L_INFO, "Successfully stopped", CORE_TRANS_TCP);
}

DataSender* TCPInstance::newSender(uint64_t portId,
                                   const std::vector<DataSender::PortDescription>& pds,
                                   const SenderType type)
{
    switch (type) {
        case Dynamic: {
            return new TCPSenderDynamic(portId, pds, TCPInstance::instance());
        }
        case Static: {
            return new TCPSender(portId, pds, TCPInstance::instance());
        }
    }
    return NULL;
}

DataSender* TCPInstance::newSender(const std::vector<DataSender::PortDescription>& pds,
                                   const SenderType type)
{
    switch (type) {
        case Dynamic: {
            return new TCPSenderDynamic(0, pds, TCPInstance::instance());
        }
        case Static: {
            return new TCPSender(0, pds, TCPInstance::instance());
        }
    }
    return NULL;
}

DataSender* TCPInstance::newSender(const DataSender::PortDescription& pd, const SenderType type)
{
    std::vector<DataSender::PortDescription> pds;
    pds.push_back(pd);

    return newSender(pds, type);
}

DataSender* TCPInstance::newSender(const std::string& address, uint16_t port, const SenderType type)
{
    switch (type) {
        case Dynamic: {
            return new TCPSenderDynamic(address, port, TCPInstance::instance());
        }
        case Static: {
            return new TCPSender(address, port, TCPInstance::instance());
        }
    }
    return NULL;
}

InetSocket* TCPInstance::newSocket(const bool server)
{
    return newSocket(server, isSecure());
}

InetSocket* TCPInstance::newSocket(const bool server, const bool secure)
{
    if (secure) {
        return new SecureInetSocket(server);
    }
    return new InetSocket;
}

void TCPInstance::add(TCPSender* const sender)
{
    AutoMutex am(sendersMutex_);
    senders_.append(sender);
    SPCDBG(L_DEBUG,
           "Successfully added sender " << std::hex << std::showbase << sender
                                        << " the TCPInstance now has " << std::dec
                                        << std::noshowbase << senders_.size() << " senders",
           CORE_TRANS_TCP);
}

void TCPInstance::remove(TCPSender* const sender)
{
    AutoMutex am(sendersMutex_);
    for (TCPSenderList::list_iterator it(senders_.begin()); !it.end(); it++) {
        if (*it == sender) {
            senders_.erase(it);
            SPCDBG(L_DEBUG,
                   "Successfully removed sender id "
                     << sender->getId() << " the TCPInstance now has " << std::dec
                     << std::noshowbase << senders_.size() << " senders",
                   CORE_TRANS_TCP);
            break;
        }
    }
}

void TCPInstance::recheckPeers()
{
    const uint64_t generation = TlsContext::refresh();
    if (generation == checkedGeneration_) {
        return;
    }
    // Each connection knows the generation it was verified with: those of this one are skipped
    if (checkedGeneration_ != 0) {
        SPCDBG(L_INFO,
               "The TLS files changed: the receivers of the senders' connections are checked again",
               CORE_TRANS_TCP);
    }
    checkedGeneration_ = generation;
    AutoMutex am(sendersMutex_);
    for (TCPSenderList::list_iterator it(senders_.begin()); !it.end(); it++) {
        TCPSender* sender = *it;
        if (!sender->completedShutdown()) {
            sender->recheckPeers();
        }
    }
}

void TCPInstance::doHeartbeat(volatile bool* interruptFlag,
                              streams_time_t beforeTime,
                              streams_time_t curTime)
{
    if (isSecure()) {
        recheckPeers();
    }
    AutoMutex am(sendersMutex_);
    if (senders_.size() > 0) {
        SPCDBG(L_TRACE,
               "Sending heartbeat to "
                 << senders_.size()
                 << " senders on connections with latest write time earlier than " << beforeTime,
               CORE_TRANS_TCP);
    }

    for (TCPSenderList::list_iterator it(senders_.begin()); !it.end() && !(*interruptFlag); it++) {
        TCPSender* sender = *it;
        if (sender->completedShutdown()) {
            //
            // Skip this sender, it will be removed by TCPSender
            //
        } else {
            try {
                sender->doHeartbeat(interruptFlag, beforeTime, curTime);
            } catch (DistilleryException const& e) {
                SPCDBG(L_ERROR, "Unexpected exception " << e, CORE_TRANS_TCP);
            } catch (std::exception const& e) {
                SPCDBG(L_ERROR, "Unexpected exception " << e.what(), CORE_TRANS_TCP);
            } catch (...) {
                SPCDBG(L_ERROR, "Unexpected exception", CORE_TRANS_TCP);
            }
        }
    }
}

std::ostream& Distillery::operator<<(std::ostream& s, const Distillery::TCPInstance::Id& id)
{
    s << "(PE=" << id.peId << ", launchCount=" << id.peLaunchCount << ')';
    return s;
}
