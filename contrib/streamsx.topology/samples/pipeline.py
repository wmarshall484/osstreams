# SPDX-License-Identifier: Apache-2.0
"""Sample streamsx.topology application for OSStreams.

A source of integers feeds a filter (a lambda) and a map (a plain Python
function), and a sink prints each result::

    Numbers -> Evens (lambda) -> Describe (function) -> Print

Build the application bundle (``<namespace>.<name>.sab`` in the current
directory) and run it standalone::

    export STREAMS_INSTALL=...   # OSStreams install with the toolkit built
    export PYTHONPATH=$STREAMS_INSTALL/toolkits/com.ibm.streamsx.topology/opt/python/packages
    python3 pipeline.py --count 20 --context BUNDLE
    java -jar osstreams.sample.Pipeline.sab

or in one step with ``--context STANDALONE``. ``--count 0`` makes the
source endless (for a job on Kubernetes) and ``--isolate`` puts the source
and the sink in separate processing elements, so tuples cross the
transport between pods.
"""

import argparse
import itertools
import time

from streamsx.topology import context
from streamsx.topology.topology import Topology


class Numbers:
    """Source: 0, 1, 2, ... (``count`` values, or forever when 0)."""

    def __init__(self, count, period):
        self.count = count
        self.period = period

    def __call__(self):
        values = itertools.count() if self.count == 0 else range(self.count)
        for n in values:
            if self.period:
                time.sleep(self.period)
            yield n


def describe(n):
    """Map: a plain Python function."""
    return 'n={} square={}'.format(n, n * n)


def emit(text):
    """Sink: print with a marker the tests look for."""
    print('PYTHON received ' + text, flush=True)


def topology(count, period, isolate):
    topo = Topology('Pipeline', namespace='osstreams.sample')
    numbers = topo.source(Numbers(count, period), name='Numbers')
    if isolate:
        numbers = numbers.isolate()
    evens = numbers.filter(lambda n: n % 2 == 0, name='Evens')
    described = evens.map(describe, name='Describe')
    if isolate:
        described = described.isolate()
    described.for_each(emit, name='Print')
    return topo


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('--count', type=int, default=20,
                        help='number of source tuples, 0 for an endless source')
    parser.add_argument('--period', type=float, default=0.0,
                        help='seconds between source tuples')
    parser.add_argument('--isolate', action='store_true',
                        help='source and sink in separate processing elements')
    parser.add_argument('--context', default=context.ContextTypes.BUNDLE,
                        help='BUNDLE (default), STANDALONE or TOOLKIT')
    args = parser.parse_args()

    topo = topology(args.count, args.period, args.isolate)
    result = context.submit(args.context, topo)
    if result['return_code'] != 0:
        raise SystemExit('submission failed: {!r}'.format(result))
    if 'bundlePath' in result:
        print('bundle: ' + result['bundlePath'])


if __name__ == '__main__':
    main()
