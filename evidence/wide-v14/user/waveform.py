"""Reopen a trace page with the shipped Python SDK and no development classes."""
from pathlib import Path
import argparse
import json
import os
import sys
import time


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('kit', type=Path)
    p.add_argument('work', type=Path)
    p.add_argument('project', type=Path)
    p.add_argument('report')
    p.add_argument('--at', type=int, default=20000)
    p.add_argument('--trial', default='default')
    p.add_argument('--heap', default='4g')
    p.add_argument('--extra-pages', action='store_true')
    args = p.parse_args()
    kit = args.kit.resolve()
    work = args.work.resolve()
    work.mkdir(parents=True, exist_ok=False)
    os.environ.update(RSL_STATE_HOME=str(work/'state'), RSL_LIBRARY=str(kit/'library'))
    sys.path.insert(0, str(kit/'sdk/python'))
    from rsl import Client
    opts = ['java', '-Xmx'+args.heap, '-XX:ActiveProcessorCount=3', '-Dfile.encoding=UTF-8',
            '-cp', str(kit/'tools/lib/*'), 'dev.rsl.tools.Main']
    with Client(opts, mcp=True, cwd=work) as client:
        def read(tag, view, **kwargs):
            t = time.perf_counter()
            data = client.trace_read(args.report, project=str(args.project.resolve()),
                                     trial=args.trial, view=view, limit=2, **kwargs)
            (work/(tag+'.json')).write_text(json.dumps(data, indent=2, ensure_ascii=False), encoding='utf-8')
            print(tag, data['runId'], data['total'], round(time.perf_counter()-t, 3), 's', flush=True)
            return data
        t = args.at
        wave = read('one', 'waveform', start=t, end=t)
        assert [(s['gt'], s['phase']) for s in wave['samples']] == [(t, 'pre'), (t, 'post')]
        assert wave['total'] == 2 and 'next' not in wave
        if args.extra_pages:
            page = read('window', 'waveform', start=0, offset=2*t)
            assert page['samples'] == wave['samples']
            stats = read('stats', 'stats', start=t, end=t)
            for short, long in zip(stats['stats'], wave['waveforms']):
                assert {k:v for k,v in long.items() if k!='segments'} == short


if __name__ == '__main__':
    main()
