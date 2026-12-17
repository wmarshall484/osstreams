/*
# Licensed Materials - Property of IBM
# Copyright IBM Corp. 2015,2016
*/

/*
 * OSStreams: hand-written replacement for the header that
 * spl-make-toolkit generated from the toolkit's message set
 * (impl/nl/<locale>/TopologySplpyResource.xlf).
 *
 * The message set needs the ICU XLIFF tooling, which OSStreams does
 * not ship, so the port keeps the English text of the six messages
 * here. The message ids (CDIST030nX) are those of streamsx.topology.
 */

#ifndef __SPL__TOPOLOGY_SPLPY_RESOURCE_H
#define __SPL__TOPOLOGY_SPLPY_RESOURCE_H

#include <sstream>
#include <string>

namespace streamsx {
  namespace topology {
    namespace messages {

/* Replace {0}, {1}, ... in text with the arguments, in order. */
inline void __splpy_args(std::string &, int) {}

template <typename T, typename... Rest>
inline void __splpy_args(std::string & text, int index, const T & arg, const Rest &... rest) {
    std::ostringstream key;
    key << '{' << index << '}';
    std::ostringstream value;
    value << arg;
    const std::string k = key.str();
    const std::string v = value.str();
    for (std::string::size_type pos = text.find(k); pos != std::string::npos;
         pos = text.find(k, pos + v.size())) {
        text.replace(pos, k.size(), v);
    }
    __splpy_args(text, index + 1, rest...);
}

template <typename... Args>
inline std::string format(const char * id, const char * text, const Args &... args) {
    std::string msg(text);
    __splpy_args(msg, 0, args...);
    return std::string(id) + " " + msg;
}

}}}

#define TOPOLOGY_PYTHONHOME(p0) \
    ::streamsx::topology::messages::format("CDIST0301I", "PYTHONHOME={0}.", p0)

#define TOPOLOGY_PYTHONHOME_NO(p0) \
    ::streamsx::topology::messages::format("CDIST0302I", \
      "PYTHONHOME environment variable not set. Please set PYTHONHOME to a valid Python {0} install.", p0)

#define TOPOLOGY_LOAD_LIB(p0) \
    ::streamsx::topology::messages::format("CDIST0303I", "Loading Python library: {0}.", p0)

#define TOPOLOGY_LOAD_LIB_ERROR(p0, p1, p2) \
    ::streamsx::topology::messages::format("CDIST0304E", \
      "Fatal error: could not open Python library: {0} : {2}. Please set PYTHONHOME to a valid Python {1} install.", \
      p0, p1, p2)

#define TOPOLOGY_IMPORT_MODULE_ERROR(p0) \
    ::streamsx::topology::messages::format("CDIST0305E", "Fatal error: missing module: {0}.", p0)

#define TOPOLOGY_IMPORT_MODULE(p0) \
    ::streamsx::topology::messages::format("CDIST0306I", "Imported  module: {0}.", p0)

#endif
