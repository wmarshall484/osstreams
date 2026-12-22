# coding=utf-8
# Licensed Materials - Property of IBM
# Copyright IBM Corp. 2018,2019

## Common PEP396 version for modules shipped with streamsx packages
__version__='2.2.0'

import importlib.metadata
import sys
import warnings


def _parse_version(v):
    """Release part of a version string as a tuple of ints, e.g. '2.2.0.dev1' -> (2, 2, 0)."""
    parts = []
    for p in str(v).split('.'):
        digits = ''
        for c in p:
            if not c.isdigit():
                break
            digits += c
        if not digits:
            break
        parts.append(int(digits))
        if len(digits) != len(p):
            break
    return tuple(parts)


# Attempt to detect cases where the python code does not
# match the package install. Typically due to having
# PYTHONPATH point into an older topology toolkit as
# is set by default by streamsprofile.sh
def _mismatch_check(module_name):
    try:
        spv = importlib.metadata.version('streamsx')
    except importlib.metadata.PackageNotFoundError:
        spv = __version__

    if module_name not in sys.modules:
        return

    sm = sys.modules[module_name]

    file_name = sm.__file__ if hasattr(sm, '__file__') else 'unknown location'

    # Pre 1.11 versions did not maintain a version
    # number so they must be older than this code
    # added in 1.11
    if not hasattr(sm, '__version__'):
        warnings.warn(_warning_msg(spv, module_name, file_name))
        return

    if _parse_version(sm.__version__) < _parse_version(spv):
        warnings.warn(_warning_msg(spv, module_name, file_name, sm.__version__))
        return

def _warning_msg(spv, module_name, file_name, version=None):
    version = ": " + str(version) if version else ""
    return "Version mismatch: streamsx " + str(spv) + " is installed but " + module_name + " from " + file_name +  " is at an older version" + version + "."
