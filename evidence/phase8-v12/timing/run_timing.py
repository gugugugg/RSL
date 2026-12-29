"""Compile and run the timing cases in an independent installation of the RSL package."""
from pathlib import Path
import argparse
import json
import os
import shutil
import subprocess
import time

HERE = Path(__file__).resolve().parent
CASES = ('tighter','looser','deadline','dual','pair','negative','swapped','oknone','measurement',
         'untriggered','recovery','event','route','debug')


def read(path):
    return json.loads(path.read_text(encoding='utf-8-sig'))


def save(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2)+'\n', encoding='utf-8')


def follow_debug(proc, folder):
    # Only issue a command after the native controller has published the preceding state.
    history = []
    step = 0
    while proc.poll() is None:
        path = next(folder.glob('run-*/live.json'), None)
        if path and not (path.parent/'control.json').exists():
            state = read(path)
            if state['status'] == 'PAUSED':
                action = None
                if step == 0:
                    action = {'action': 'step'}
                elif step == 1 and state['gt'] == history[0]['gt']+1:
                    action = {'action': 'speed', 'speed': 4}
                elif step == 2 and state['speed'] == 4:
                    action = {'action': 'resume'}
                if action:
                    history.append(state)
                    staged = path.parent/'next.part'
                    save(staged, action)
                    staged.replace(path.parent/'control.json')
                    step += 1
        time.sleep(.04)
    save(folder/'steps.json', history)


def run(kit, folder, label, args, debug=False):
    env = dict(os.environ, RSL_HOME=str(kit), RSL_LIBRARY=str(kit/'library'),
               RSL_STATE_HOME=str(folder/'state'))
    command = [str(kit/'rsl.bat'), *map(str, args), '--json']
    result = folder/(label+'.json')
    with result.open('wb') as out, (folder/(label+'.log')).open('wb') as err:
        proc = subprocess.Popen(command, cwd=kit, stdout=out, stderr=err, env=env)
        if debug:
            follow_debug(proc, folder/'runs')
        proc.wait()
    data = read(result)
    print(folder.name, label, data.get('status','measurement'), data.get('runId',''),
          data.get('code',''), str(data.get('message',''))[:180], flush=True)
    return data


def acquire(kit, root, name, compile_only):
    folder = root/name
    folder.mkdir(parents=True, exist_ok=True)
    project = folder/'project'
    if not project.exists():
        shutil.copytree(HERE/'projects'/('looser' if name == 'debug' else name), project)
        shutil.copytree(kit/'examples/twin/profiles', project/'profiles')
        shutil.copyfile(kit/'examples/twin/rsl.lock', project/'rsl.lock')
    build = run(kit, folder, 'compile', ['compile','--project',project,'--test','Arrival','--out',folder/'built'])
    if not build.get('specId'):
        raise ValueError(f"{name} did not compile: {build.get('message')}")
    if compile_only:
        return
    launch(kit,folder,name)
    export(kit,folder,name)


def launch(kit,folder,name):
    project=folder/'project'
    build=read(folder/'compile.json')
    args = ['test','--project',project,'--blueprint',build['candidateId'],'--spec',build['specId'],
            '--results',folder/'runs','--offline']
    if name == 'debug':
        cfg = folder/'debug.json'
        save(cfg, {'speed': .75, 'breakpoints': [{'kind': 'power', 'port': 'arrival', 'edge': 'rise'}]})
        args.extend(['--debug','@'+str(cfg)])
    verdict = run(kit,folder,'run',args,name == 'debug')
    if 'report' not in verdict:
        raise ValueError(f"{name} has no native report: {verdict.get('message')}")


def export(kit,folder,name):
    if name in ('debug','route'):
        verdict=read(folder/'run.json')
        extra = ['trace',verdict['report']]
        run(kit,folder,'waveform',[*extra,'--view','waveform','--from','0','--limit','6'])
        run(kit,folder,'events',[*extra,'--view','events','--port','arrival'])
        run(kit,folder,'stats',[*extra,'--view','stats','--from','0'])
        run(kit,folder,'instances',[*extra,'--view','instances'])
        run(kit,folder,'breakpoints',[*extra,'--view','breakpoints'])
        raw = read(Path(verdict['report']).with_name('observations.json'))
        edge = next(e for e in raw['trials'][0]['events'] if e.get('port') == 'arrival'
                    and e.get('kind') == 'power' and e.get('after',0)>0)
        cursor = f"default@{edge['gt']}:{edge['phase']}#{edge['seq']}"
        run(kit,folder,'cursor',[*extra,'--cursor',cursor,'--view','scene','--limit','3'])
        out = folder/('trace-'+verdict['runId']+'.html')
        run(kit,folder,'scene',[*extra,'--cursor',cursor,'--view','scene','--out',out])


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--kit',type=Path,required=True)
    p.add_argument('--results',type=Path,required=True)
    p.add_argument('--compile-only',action='store_true')
    p.add_argument('cases',nargs='*')
    options = p.parse_args()
    for case in options.cases or CASES:
        if case not in CASES:
            p.error('Unknown test '+case)
        acquire(options.kit.resolve(),options.results.resolve(),case,options.compile_only)
