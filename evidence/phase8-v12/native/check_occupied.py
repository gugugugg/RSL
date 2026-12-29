"""Run a frozen input where the world's floor occupies the requested barrel position."""
import argparse
from pathlib import Path
import zipfile
from run_native import HERE, extract, invoke, read, save

parser=argparse.ArgumentParser(description=__doc__)
parser.add_argument('--kit',type=Path,required=True)
parser.add_argument('--out',type=Path,required=True)
parser.add_argument('--records',type=Path,default=HERE/'occupied.zip')
args=parser.parse_args()
out=args.out.resolve()
project=out/'project'
project.mkdir(parents=True)
inputs=project/'frozen'
with zipfile.ZipFile(args.records) as archive:
    for name in ('rsl.toml','rsl.lock','src/marsh.rsl'):
        extract(archive,'project/'+name,project/name)
    for name in ('candidate.rsbp','scenario.json','acceptance.json','profile.json'):
        extract(archive,'frozen/'+name,inputs/name)
    extract(archive,'frozen/profile.json',project/'profiles/lab-fabric.json')
    extract(archive,'before/site.json',out/'conditions.json')

reply=invoke(args.kit.resolve(),out,'result','test','--project',project,'--blueprint',inputs/'candidate.rsbp',
             '--spec',inputs/'acceptance.json','--offline','--results',out/'runs')
if (reply.get('status'),reply.get('code'),reply.get('stage')) != ('ERROR','SITE_FAIL','installation'):
    raise ValueError('Expected an unmet installation condition, see result.json')
run=out/'runs'/reply['runId']
site=read(run/'site.json')
conditions=read(out/'conditions.json')
conflict=site['installConflict']
usage=read(run/'tick-usage.json')
started=read(run/'native-started.json')
if site!=reply['site'] or site['status']!='FAIL' or site['code']!='SITE_OCCUPIED':
    raise ValueError(site)
if site['conditionStatus']!=conditions['status'] or not site['chunks'] or site['rules']!=conditions['rules']:
    raise ValueError('Original site readings were lost or changed')
expected=dict(dimension='minecraft:overworld',partId='main',role='cell',actualBlock='minecraft:sandstone',
              requestedBlock='minecraft:barrel',world=dict(x=238,y=3,z=298),machinePos=dict(x=14,y=-5,z=10))
if any(conflict.get(k)!=v for k,v in expected.items()):
    raise ValueError(conflict)
source=conflict['source']
text=(project/'src/marsh.rsl').read_bytes().decode('utf-8')
if source['line']!=168 or text[source['start']:source['end']]!='mc.barrel':
    raise ValueError(source)
if started['runId']!=reply['runId'] or usage['advancedGt']!=reply['budget']['counts']['SIMULATION']:
    raise ValueError((started,usage))
record={k:reply[k] for k in ('runId','candidateId','specId','status','code','stage','stopReason')}
record.update(conditionStatus=site['conditionStatus'],siteCode=site['code'],installConflict=conflict,
              nativeStarted=True,usage=usage,simulation=reply['budget']['counts']['SIMULATION'])
save(out/'occupied.json',record)
print(record)
