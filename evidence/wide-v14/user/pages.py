"""Check the original and revised trace readers on an isolated copy of the bend trial."""
import json
import os
from pathlib import Path
import shutil
import sys


def load(p):
    return json.loads(p.read_text(encoding='utf-8-sig'))


def main():
    previous, current, bend, work = [Path(x).resolve() for x in sys.argv[1:]]
    work.mkdir(parents=True, exist_ok=False)
    sys.path.insert(0, str(current / 'sdk/python'))
    from rsl import Client
    run = load(bend/'crossing-001/native.json')['runId']
    root = work/'local'
    shutil.copytree(bend/'base', root, ignore=shutil.ignore_patterns('out'))
    trial = root/'out/runs'/run
    shutil.copytree(bend/'trials'/run, trial)
    path = trial/'observations.json'
    requests = [
        dict(view='waveform', start=7, end=10, offset=2, limit=2),
        dict(view='waveform', start=29, end=34, phase='post', port='finish', limit=4),
        dict(view='stats', limit=1),
        dict(view='stats', offset=1, limit=1),
        dict(view='stats', start=8, end=28, phase='pre'),
        dict(view='waveform', start=8, end=8),
        dict(view='events', start=8, end=12),
        dict(view='waveform', start=0, offset=99, limit=1),
    ]
    answers = []
    for i, kit in enumerate([previous, current]):
        os.environ.update(RSL_STATE_HOME=str(work/f'state-{i}'), RSL_LIBRARY=str(kit/'library'))
        command = ['java', '-Xmx384m', '-XX:ActiveProcessorCount=2', '-Dfile.encoding=UTF-8',
                   '-cp', str(kit/'tools/lib/*'), 'dev.rsl.tools.Main']
        with Client(command, mcp=True, cwd=work) as client:
            def read(query):
                return client.trace_read(run, project=str(root), trial='default', **query)

            pages = [read(req) for req in requests]
            answers.append(pages)
            if i:
                assert answers[0] == pages
                stamp = path.stat()
                original = path.read_bytes()
                data = load(path)
                samples = data['trials'][0]['samples']
                target = next(x for x in samples if x['gt']==8 and x['phase']=='post')
                assert target['values']['finish']==15
                target['values']['finish']=12
                changed = json.dumps(data, ensure_ascii=False, separators=(',', ':')).encode()
                assert len(changed)<=len(original)
                try:
                    path.write_bytes(changed.ljust(len(original)))
                    os.utime(path, ns=(stamp.st_atime_ns,stamp.st_mtime_ns))
                    assert path.stat().st_mtime_ns==stamp.st_mtime_ns
                    after = read(requests[5])
                    assert after['samples'][-1]['values']['finish']==12
                finally:
                    path.write_bytes(original)
                    os.utime(path, ns=(stamp.st_atime_ns,stamp.st_mtime_ns))
                assert read(requests[5])==pages[5]
    facts = dict(runId=run, previous=previous.name, current=current.name,
                 sameResponses=len(requests), sameSizeAndTimestamp=[15,12,15], queries=requests)
    (work/'verified.json').write_text(json.dumps(facts,indent=2), encoding='utf-8')
    print(facts)


if __name__ == '__main__':
    main()
