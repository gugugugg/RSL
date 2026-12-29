"""Drive a real isolated world, pause on a transition and compare every event against A02."""
import json
import pathlib
import subprocess
import time
import sys

ROOT = pathlib.Path(__file__).resolve().parents[1]
ORIGIN = ROOT / 'evidence' / '02' / 'twin'
def read(path):
    return json.loads(path.read_text(encoding='utf-8'))
def save(path, record):
    path.write_text(json.dumps(record, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
def command(folder, action, **kw):
    staged = folder / 'command.part'
    save(staged, dict(action=action, **kw))
    staged.replace(folder / 'control.json')

def check(folder):
    run = next(folder.glob('run-*'))
    original = read(ORIGIN / 'observations.json')['trials'][0]
    actual = read(run / 'observations.json')['trials'][0]
    log = read(run / 'breakpoints.json')
    trigger = log['actions'][0]
    assert trigger['gt'] == 10 and trigger['phase'] == 'post'
    assert trigger['trigger'] == original['events'][15]
    assert log['final'] and read(run / 'live.json')['status'] == 'COMPLETE'
    assert actual['samples'] == original['samples']
    assert actual['events'] == original['events']
    raw = [json.loads(s) for s in (run / 'samples.jsonl').read_text(encoding='utf-8').splitlines()]
    assert [e for row in raw for e in row['events']] == actual['events']
    assert [{k: v for k, v in row.items() if k not in ('trial', 'events')} for row in raw] == actual['samples']
    assert read(run / 'report.json')['status'] == 'FAIL'
    return dict(status='PASS', runId=run.name, candidateId=read(run/'report.json')['candidateId'],
                boundaries=len(raw), events=len(actual['events']), trigger=trigger, commands=log['actions'][1:],
                machineStatus='FAIL', independentTraceMatch=True)

def run(folder):
    folder.mkdir(parents=True, exist_ok=False)
    cfg = folder / 'test-debug.json'
    save(cfg, dict(speed=1, breakpoints=[dict(kind='power', port='outB', after=15)]))
    command_line = [str(ROOT / 'rsl.bat'), 'test', 'Timing', '--project', str(ROOT / 'examples/twin'),
                    '--results', str(folder), '--blueprint', str(ORIGIN / 'candidate.rsbp'),
                    '--debug', '@'+str(cfg), '--json']
    with (folder/'verdict.json').open('wb') as output, (folder/'errors.txt').open('wb') as errors:
        process = subprocess.Popen(command_line, cwd=ROOT, stdout=output, stderr=errors)
        state = 0
        snapshots = []
        while process.poll() is None:
            path = next(folder.glob('run-*/live.json'), None)
            if path and path.exists() and not (path.parent/'control.json').exists():
                row=read(path)
                if row['status']=='PAUSED':
                    snapshots.append(row)
                    if state==0:
                        command(path.parent,'step')
                    elif state==1 and row['gt']==11:
                        command(path.parent,'speed',speed=4)
                    elif state==2 and row['speed']==4:
                        command(path.parent,'resume')
                    else:
                        time.sleep(.03)
                        continue
                    state+=1
            time.sleep(.05)
        save(folder/'steps.json', snapshots)
        assert process.returncode==1 and state==3, (process.returncode, state)
    result=check(folder)
    save(folder/'verification.json',result)
    print(json.dumps(result, ensure_ascii=False))

if __name__=='__main__':
    where=pathlib.Path(sys.argv[1]).resolve()
    if '--read' in sys.argv: print(json.dumps(check(where),ensure_ascii=False))
    else: run(where)
