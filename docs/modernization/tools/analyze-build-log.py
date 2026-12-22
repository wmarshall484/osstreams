#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Group gcc/ninja diagnostics from the modern-toolchain build log by root cause.

Usage: analyze-build-log.py BUILD_LOG SRC_ROOT BUILD_ROOT [OUT_JSON]

Diagnostics are attributed to the ninja step that printed them (the FAILED
target, or the [n/N] step for warnings of steps that succeeded). Header
diagnostics repeat once per including TU: "unique" counts distinct
(file, line, message), "TUs" counts distinct steps that saw the category.
"""
import collections
import json
import re
import sys

log_path, src_root, build_root = sys.argv[1:4]
out_json = sys.argv[4] if len(sys.argv) > 4 else None
SRC = src_root.rstrip('/') + '/'
BLD = build_root.rstrip('/') + '/'

DIAG = re.compile(r'^(?P<file>[^\s:][^:]*):(?P<line>\d+):(?:(?P<col>\d+):)? (?P<kind>fatal error|error|warning): (?P<msg>.*)$')
STEP = re.compile(r'^\[\d+/\d+\] (?P<what>.*)$')
FAILED = re.compile(r'^FAILED: (?P<target>.*)$')
LINK = re.compile(r"(undefined reference to [`'](?P<sym>[^'`]+)|cannot find -l(?P<lib>\S+)|DSO missing from command line|multiple definition of)")


def norm(path):
    return path.replace(SRC, 'src/').replace(BLD, 'build/')


# Ordered: first match wins. (name, kinds, message regex, file regex or None)
RULES = [
    ('gettid-macro', ('error',), r'macro "gettid"|before .noexcept.', r'unistd_ext\.h'),
    ('tr1-ambiguity', ('error',), r"reference to '?.?(unordered_map|unordered_set|unordered_multimap|unordered_multiset|hash|shared_ptr|weak_ptr|tuple|function|bind|ref|cref|array|is_base_of|enable_shared_from_this)'?.? is ambiguous", None),
    ('icu-namespace', ('error',), r"did you mean .icu_\d+::", None),
    ('dyn-exception-spec', ('error',), r'ISO C\+\+17 does not allow dynamic exception specifications', None),
    ('register-keyword', ('error',), r"ISO C\+\+17 does not allow 'register'", None),
    ('const-invocable-comparator', ('error',), r'must be invocable as const', None),
    ('aws-sdk-api', ('error',), r'Aws::|aws/', None),
    ('aws-sdk-api', ('error',), r'.', r'aws/|S3Client'),
    ('prometheus-api', ('error',), r'prometheus', None),
    ('rocksdb-api', ('error',), r'rocksdb', None),
    ('openssl-api', ('error',), r'EVP_|HMAC_|SSL_|SSLv\d|TLSv\d|openssl', None),
    ('icu-TRUE-FALSE-macros', ('error',), r".(TRUE|FALSE). was not declared", None),
    ('iostream-explicit-bool', ('error',), r"no match for .operator<<. \(operand types are .std::basic_ostream<char>. and .std::(string|i|o)?stream|basic_[io]stream<char>.* to .bool.|cannot convert .std::basic_[io]stream", None),
    ('make-pair-explicit-args', ('error',), r'cannot bind rvalue reference of type', None),
    ('icu-uchar-char16', ('error',), r"(char16_t|UChar\b|Char16Ptr|u16string)", None),
    ('icu-namespace', ('error',), r"'(icu::)?(UnicodeString|Locale|Collator|BreakIterator|Normalizer2?|RegexMatcher|RegexPattern|Transliterator|UnicodeSet|StringPiece|MessageFormat|Formattable|FieldPosition|ParsePosition|ResourceBundle|NumberFormat|DecimalFormat|DateFormat|SimpleDateFormat|Calendar|GregorianCalendar|TimeZone|CharacterIterator|StringCharacterIterator|UnicodeString::\w+)' (was not declared|does not name a type|has not been declared|is not a)", None),
    ('icu-namespace', ('error',), r"(UnicodeString|Formattable|ResourceBundle|MessageFormat)", None),
    ('xerces-xmlch-char16', ('error',), r'(XMLCh|XMLSize_t|XMLFilePos|XMLFileLoc|xercesc)', None),
    ('boost-filesystem-api', ('error',), r"(filesystem|bf::|fs::|path)[^\n]*(has no member named|is not a member of|was not declared|no matching function)|has no member named '(leaf|branch_path|normalize|remove_leaf|native_file_string|native_directory_string|file_string|directory_string|is_complete|string_type|level|no_push)'|'(is_regular|basename|extension|change_extension|complete|initial_path|copy_option)' (is not a member|was not declared)", None),
    ('boost-other-api', ('error',), r'boost::', None),
    ('missing-header', ('fatal error',), r'No such file or directory', None),
    ('missing-std-include', ('error',), r"(is not a member of 'std'|is not a member of .std.|'(u?int(8|16|32|64)_t|size_t|memcpy|memset|strlen|strcmp|strcpy|strncpy|memcmp|abort|exit|getenv|free|malloc|numeric_limits|runtime_error|logic_error|invalid_argument|out_of_range|function|unique_ptr|shared_ptr|setw|setfill|ostringstream|istringstream|stringstream|min|max|sort|find|find_if|transform|for_each|reverse|swap|fill|copy)' (was not declared|is not a member|does not name a type|has not been declared))", None),
    ('narrowing', ('error',), r'narrowing conversion', None),
    ('tr1', ('error',), r'tr1', None),
    ('auto_ptr', ('error',), r'auto_ptr', None),
    ('bool-increment', ('error',), r"use of an operand of type 'bool' in 'operator\+\+'", None),
]


def classify(kind, msg, fp):
    if kind == 'warning':
        w = re.search(r'\[(-W[^\]=]+)', msg)
        return 'warning ' + (w.group(1) if w else '(no flag)')
    for name, kinds, rx, frx in RULES:
        if kind not in kinds:
            continue
        if re.search(rx, msg) and (frx is None or re.search(frx, fp)):
            return name
    return 'other-' + kind.replace(' ', '-')


failed = []
step = None
step_is_failed = False
diags = collections.defaultdict(set)       # key -> set(steps)
step_first_error = {}                      # failed step -> first error category
link = collections.defaultdict(set)        # failed link target -> symbols
pragmas = collections.Counter()

with open(log_path, errors='replace') as f:
    for raw in f:
        line = raw.rstrip('\n')
        m = FAILED.match(line)
        if m:
            step = m.group('target').strip()
            step_is_failed = True
            failed.append(step)
            continue
        m = STEP.match(line)
        if m:
            step = m.group('what').strip()
            step_is_failed = False
            continue
        lm = LINK.search(line)
        if lm and step_is_failed:
            link[step].add(lm.group('sym') or ('-l' + lm.group('lib') if lm.group('lib') else lm.group(0)))
        if '#pragma message' in line:
            pragmas[line.split('#pragma message:')[-1].strip()[:200]] += 1
        m = DIAG.match(line)
        if not m:
            continue
        fp = norm(m.group('file'))
        kind = m.group('kind')
        msg = m.group('msg')
        key = (fp, int(m.group('line')), kind, msg)
        diags[key].add(step)
        if step_is_failed and kind != 'warning' and step not in step_first_error:
            step_first_error[step] = (classify(kind, msg, fp), fp, msg)

cats = {}
for (fp, ln, kind, msg), steps in diags.items():
    c = classify(kind, msg, fp)
    d = cats.setdefault(c, {'unique': 0, 'steps': set(), 'files': collections.Counter(), 'examples': []})
    d['unique'] += 1
    d['steps'] |= steps
    d['files'][fp] += 1
    if len(d['examples']) < 8:
        d['examples'].append(f'{fp}:{ln}: {kind}: {msg}')

ROOTLESS = ('other-error', 'other-fatal-error')
tu_cats = collections.defaultdict(set)
for (fp, ln, kind, msg), steps in diags.items():
    if kind == 'warning':
        continue
    c = classify(kind, msg, fp)
    for st in steps:
        if st and st.endswith('.o'):
            tu_cats[st].add(c)

compile_failed = [s for s in failed if s.endswith('.o')]
link_failed = [s for s in failed if not s.endswith('.o')]
print(f'FAILED ninja steps: {len(failed)} ({len(compile_failed)} objects, {len(link_failed)} other)')
kinds = collections.Counter(k for (_, _, k, _) in diags)
print(f'unique diagnostics: {dict(kinds)}')
print()
print('FAILED objects per root category (an object can have several):')
per = collections.Counter()
only = collections.Counter()
for st in compile_failed:
    roots = tu_cats[st] - set(ROOTLESS)
    for c in roots:
        per[c] += 1
    if len(roots) == 1:
        only[next(iter(roots))] += 1
    if not roots:
        only['(no root category: needs review)'] += 1
for c, n in per.most_common():
    print(f'  {n:4d}  {c}   (sole root cause in {only[c]})')
print(f"  {only['(no root category: needs review)']:4d}  objects whose errors match no root category")
print()
print('FAILED objects by category of their FIRST error:')
first = collections.Counter(v[0] for s, v in step_first_error.items() if s.endswith('.o'))
for c, n in first.most_common():
    print(f'  {n:4d}  {c}')
print()
for name, d in sorted(cats.items(), key=lambda kv: (kv[0].startswith('warning'), -len(kv[1]['steps']))):
    print(f"== {name}: {d['unique']} unique, seen in {len(d['steps'])} steps, {len(d['files'])} files")
    for fp, n in d['files'].most_common(12):
        print(f'     {n:5d}  {fp}')
    for e in d['examples'][:4]:
        print('   e.g. ' + e[:320])
print()
print('pragma messages:')
for p, n in pragmas.most_common(10):
    print(f'  {n:5d} {p}')
print()
print('non-object FAILED steps:')
for s in link_failed:
    print('  ' + s[:200])
    for sym in sorted(link.get(s, []))[:10]:
        print('      ' + sym[:200])

if out_json:
    with open(out_json, 'w') as f:
        json.dump({
            'failed': failed,
            'first_error': {k: list(v) for k, v in step_first_error.items()},
            'tu_cats': {k: sorted(v) for k, v in tu_cats.items()},
            'categories': {k: {'unique': v['unique'], 'steps': sorted(x for x in v['steps'] if x),
                               'files': dict(v['files']), 'examples': v['examples']} for k, v in cats.items()},
            'link': {k: sorted(v) for k, v in link.items()},
        }, f, indent=1)
