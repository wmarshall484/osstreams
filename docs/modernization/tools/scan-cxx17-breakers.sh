#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
#
# Static scan for constructs that C++17, gcc 13, Boost 1.83, ICU 74 or JDK 17
# break or deprecate. Counts hits in C++ sources and, separately, in the code
# generator templates (.cgt/.pm), whose output is compiled with the
# application. Lines that start with a comment are skipped; string literals
# are not, so check the listed hits before trusting a count.
#
# Usage: scan-cxx17-breakers.sh [SRC_DIR [OUT_DIR]]
#   SRC_DIR  defaults to src/ of this repository
#   OUT_DIR  if given, receives one <name>.txt file listing the hits of each pattern

set -eu
here=$(cd "$(dirname "$0")" && pwd)
src=${1:-$here/../../../src}
out=${2:-}
cd "$src"

CXX='--include=*.h --include=*.hpp --include=*.cpp --include=*.cc --include=*.c --include=*.in'
GEN='--include=*.cgt --include=*.pm'

hits() { # include-set regex
  grep -rnIP $1 "$2" . 2>/dev/null | grep -vP '^[^:]+:\d+:\s*(//|\*|/\*)' || true
}
count() { # text -> "N hits in F files"
  local n f
  n=$(printf '%s' "$1" | grep -c . || true)
  f=$(printf '%s' "$1" | cut -d: -f1 | sort -u | grep -c . || true)
  printf '%5d/%-4d' "$n" "$f"
}

printf '%-26s %-14s %s\n' pattern 'C++ hits/files' 'codegen hits/files'
scan() { # name regex
  local c g
  c=$(hits "$CXX" "$2")
  g=$(hits "$GEN" "$2")
  printf '%-26s %-14s %s\n' "$1" "$(count "$c")" "$(count "$g")"
  if [ -n "$out" ]; then
    mkdir -p "$out"
    printf '%s\n%s\n' "$c" "$g" | grep . > "$out/$1.txt" || true
  fi
}

# Errors in C++17
scan dyn_exc_spec_nonempty  '\)\s*(const\s*)?(volatile\s*)?throw\s*\(\s*[A-Za-z_:][^)]*\)'
scan register_keyword       '^[^"]*\bregister\s+(?!_)[A-Za-z_]'
scan trigraphs              '\?\?[=/\x27()!<>-]'
scan make_pair_explicit     'make_pair\s*<'
# Removed from C++17 but still provided (deprecated) by libstdc++ 13
scan auto_ptr               'auto_ptr\s*<'
scan bind1st_bind2nd        '\bbind[12](st|nd)\s*\('
scan ptr_fun_mem_fun        '\b(ptr_fun|mem_fun|mem_fun_ref)\s*[<(]'
scan unary_binary_function  '\b(unary_function|binary_function)\s*<'
scan random_shuffle         '\brandom_shuffle\s*\('
scan dyn_exc_spec_empty     '\)\s*(const\s*)?(volatile\s*)?throw\s*\(\s*\)'
scan std_iterator_base      'public\s+std::iterator\s*<'
scan uncaught_exception     '\buncaught_exception\s*\('
scan strstream              '<strstream>|\bstrstream\b'
# TR1 (ambiguous with std:: once both namespaces are imported)
scan std_tr1                '\btr1::|<tr1/'
scan using_namespace_tr1    'using\s+namespace\s+(std::)?tr1'
scan ext_hash               '<ext/hash_|__gnu_cxx::hash_'
# Boost 1.83
scan boost_bind_placeholders '(?<![\w:])_[1-9]\b'
scan boost_fs_deprecated    '\.(leaf|branch_path|normalize|remove_leaf|native_file_string|native_directory_string|file_string|directory_string)\s*\(|\b(bf|fs|filesystem)::(is_regular|basename|extension|change_extension|complete|initial_path)\s*\(|copy_option'
scan boost_asio_io_service  'boost::asio|boost/asio|io_service'
# ICU 74
scan icu_unqualified_class  '(?<![\w:])(UnicodeString|Locale|Collator|BreakIterator|Normalizer|RegexMatcher|RegexPattern|Transliterator|StringPiece|UnicodeSet|CharacterIterator|Calendar|TimeZone|DateFormat|SimpleDateFormat|NumberFormat|DecimalFormat)\b(?!\.h)'
scan icu_using_namespace    'using\s+namespace\s+(icu|U_ICU_NAMESPACE)'
scan uchar_uint16_casts     '\(\s*(const\s+)?(UChar|XMLCh)\s*\*\s*\)|reinterpret_cast<\s*(const\s+)?(UChar|XMLCh)\s*\*|(unsigned short|uint16_t)\s*\*'
# glibc >= 2.30 declares gettid()
scan gettid_macro           '#\s*define\s+gettid\b'
# JDK 9+ layout, generated-code language level
scan jre_lib_layout         'jre/lib|j9vm'
scan old_std_flags          'std=(gnu|c)\+\+(98|03|0x|11)\b'
scan rocksdb_api            'rocksdb::'
# CMake: language levels still requested by build rules (lint targets etc.)
CXX='--include=CMakeLists.txt --include=*.cmake' GEN='--include=none'
scan cmake_old_std_flags    '\b(gnu|c)\+\+(98|03|0x|11)\b'
