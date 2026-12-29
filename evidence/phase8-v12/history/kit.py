"""Run the packaged public commands in a fresh, disposable RSL project."""
from pathlib import Path
import argparse
import json
import os
import shutil
import subprocess
import sys

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]


def read(path):
    return json.loads(Path(path).read_text(encoding='utf-8-sig'))


def save(path, value):
    Path(path).write_text(json.dumps(value, indent=2, ensure_ascii=False) + '\n', encoding='utf8')


def parser():
    options = argparse.ArgumentParser()
    options.add_argument('--id', required=True, help='new directory name in .lab/phase8-v12/history/')
    options.add_argument('--release', type=Path, required=True, help='unpacked RSL distribution')
    options.add_argument('--profile', type=Path, help='active-profile.json for the natural spawn environment')
    return options


class Kit:
    def __init__(self, args):
        if Path(args.id).name != args.id or args.id in ('', '.', '..'):
            raise ValueError('Use a new directory name as --id')
        self.root = ROOT / '.lab/phase8-v12/history' / args.id
        self.root.mkdir(parents=True, exist_ok=False)
        self.release = args.release.resolve()
        self.profile = args.profile
        self.env = os.environ.copy()
        homes = [Path(self.env.get('JAVA_HOME', ''))]
        homes.extend(sorted((Path(self.env.get('ProgramFiles', r'C:\Program Files')) / 'Eclipse Adoptium').glob('jdk-25*')))
        jdk = next(p for p in homes if (p/'release').is_file() and
                   'JAVA_VERSION="25' in (p/'release').read_text(encoding='utf8', errors='replace'))
        self.env.update(JAVA_HOME=str(jdk), RSL_HOME=str(self.release),
                        RSL_LIBRARY=str(self.release/'library'), RSL_STATE_HOME=str(self.root/'state'))
        self.java = jdk / 'bin' / ('java.exe' if os.name == 'nt' else 'java')
        self.cmd = [str(self.java), '-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8', '-Dfile.encoding=UTF-8',
                    '-cp', str(self.release/'tools/lib/*'), 'dev.rsl.tools.Main']
        self.logs = self.root/'logs'
        self.logs.mkdir()

    def project(self, key):
        project = self.root/key
        if not project.exists():
            shutil.copytree(HERE/key, project)
            template = self.release/'examples/validation'
            shutil.copy2(template/'rsl.lock', project/'rsl.lock')
            (project/'profiles').mkdir()
            profile = self.profile if key == 'marsh' and self.profile else template/'profiles/lab-fabric.json'
            shutil.copy2(profile, project/'profiles/lab-fabric.json')
        return project

    def command(self, name, *args, project=None, native=False):
        cmd = [*self.cmd, *map(str, args), '--json']
        if project:
            cmd += ['--project', str(self.project(project))]
        lane = ROOT/'.lab/phase8-v12/lane.py'
        if native and lane.is_file() and 'RSL_ENGINE_QUEUE_PARENT' not in self.env:
            cmd = [sys.executable, '-B', str(lane), *cmd]
        proc = subprocess.run(cmd, capture_output=True, env=self.env)
        raw = proc.stdout.decode('utf8', errors='replace')
        if raw.startswith('running engine-'):
            raw = raw.split('\n', 1)[1]
        (self.logs/(name+'.log')).write_bytes(proc.stderr)
        (self.logs/(name+'.json')).write_text(raw, encoding='utf8')
        try:
            obj = json.loads(raw)
        except ValueError as error:
            raise RuntimeError(f'{name} failed, see {self.logs}') from error
        print(name, obj.get('status', ''), obj.get('level', ''), obj.get('runId', ''),
              obj.get('message', ''), flush=True)
        return obj

    def api(self, name, operation, request):
        spec = self.logs/(name+'.request.json')
        save(spec, request)
        return self.command(name, 'api', operation, '@'+str(spec))

    def compile(self, project, test, label=None, parameters=None):
        args = ['--testParameters', json.dumps(parameters)] if parameters else []
        data = self.command('compile-'+(label or test), 'compile', '--test', test, *args, project=project)
        if data.get('status') != 'STATIC_OK':
            raise RuntimeError(f'{test} did not compile. See {self.logs}')
        return Path(data['blueprint'])

