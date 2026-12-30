"""Import and re-evaluate the two sealed versions without launching Minecraft."""
from pathlib import Path
from zipfile import ZipFile
import argparse
import json
import os
import sys

base = Path(__file__).resolve().parent
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('distribution', type=Path)
parser.add_argument('work', type=Path, help='new local directory for the two imports')
args = parser.parse_args()
kit = args.distribution.resolve()
output = args.work.resolve()
output.mkdir(parents=True, exist_ok=False)
sys.path.insert(0, str(kit / 'sdk/python'))
from rsl import Client

os.environ.update(RSL_HOME=str(kit), RSL_LIBRARY=str(kit / 'library'))
launcher = str(kit / ('rsl.bat' if os.name == 'nt' else 'rsl'))
observed = []
for name, expected in [('初次', 'FAIL'), ('复验', 'PASS')]:
    path = base / (name + '.rsproj')
    with ZipFile(path) as z:
        bundle = json.loads(z.read('bundle.json'))
        group = next(r for r in bundle['runs']
                     if 'members' in json.loads(z.read(f'out/runs/{r}/report.json')))
    home = output / name
    home.mkdir()
    project = home / 'imported'
    os.environ.update(RSL_STATE_HOME=str(home / 'state'), RSL_JOBS=str(home / 'jobs'))
    with Client([launcher], cwd=home, mcp=True) as c:
        c.project_import(str(path), str(project))
        assert '[edit]' not in (project / 'rsl.toml').read_text(encoding='utf-8-sig')
        raw = c.sim_run(project=str(project), report=group)
        assert raw['status'] == expected and raw['complete']
        members = raw['members']
        assert [m['status'] for m in members] == ['PASS', expected]
        observed.append((raw['specId'], [(m['planId'], m['test'], m['role']) for m in members]))
        select = dict(project=str(project), report=members[1]['runId'])
        explanation = c.design_diagnose(**select, view='explain')
        assert explanation['verified'] and explanation['verdict'] == expected
        if expected == 'FAIL':
            timing, stock = explanation['problems'][:2]
            assert [timing['time'][key] for key in ('expectedGt', 'observedGt', 'evaluatedGt')] == [2, 6, 13]
            assert [stock['comparison'][key] for key in ('expected', 'actual')] == [1, 0]
            page = c.trace_read(**select, view='evidence', start=2, end=6,
                                evidence_ref=timing['evidenceRef'], limit=9)
            assert page['records'][-1]['values']['route'] == 15
            assert page['records'][0]['values']['route'] == 0
            print([(r['gt'], r['phase'], r['values']['route']) for r in page['records']])
        print(name, group, raw['status'], raw['specId'])
assert observed[0] == observed[1]
