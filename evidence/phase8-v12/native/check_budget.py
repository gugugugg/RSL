"""Reserve a shorter budget than the sensor can possibly use. No world is started."""
import argparse
import shutil
import zipfile
from pathlib import Path
from run_native import HERE, extract, invoke, read, save

parser = argparse.ArgumentParser()
parser.add_argument('--kit', type=Path, required=True)
parser.add_argument('--out', type=Path, required=True)
args = parser.parse_args()
kit = args.kit.resolve()
out = args.out.resolve()
out.mkdir(parents=True)
case = next(row for row in read(HERE/'summary.json') if row['id'] == 'drop01')
project = out/'project'
shutil.copytree(HERE/'projects'/case['project'], project)
with zipfile.ZipFile(HERE/'records.zip') as archive:
    extract(archive, 'profiles/'+case['profileId']+'.json', project/'profiles/lab-fabric.json')
initial = invoke(kit, out, 'compile', 'compile', '--project', project, '--test', case['test'], '--out', out/'built')
save(out/'limit.json', {'simulationTicks': 8})
result = invoke(kit, out, 'short', 'test', '--project', project, '--blueprint', initial['candidateId'],
                '--spec', initial['specId'], '--results', out/'runs', '--offline', '--budget', '@'+str(out/'limit.json'))
detail = {k:result[k] for k in ('status','code','message','diagnostics','budget','complete') if k in result}
detail['nativeRuns'] = len(list((out/'runs').glob('run-*')))
save(out/'budget.json', detail)
print(detail)
if result.get('status') != 'BUDGET_EXHAUSTED' or detail['nativeRuns'] or 'TIMEOUT' in str(result):
    raise SystemExit(1)
