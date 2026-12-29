"""Re-use the previous fixed and feedback trials. Keep default and named anchor changes distinct."""
import sys,os,shutil
from pathlib import Path
baseline=Path(__file__).resolve().parents[2]/'phase2-v12'
sys.path.insert(0,str(baseline))
from verify_stage2 import run,inputs,copy_project,save,read
kit,x=(Path(p).resolve() for p in sys.argv[1:3])
os.environ.update(RSL_HOME=str(kit),RSL_STATE_HOME=str(x/'state'),RSL_JOBS=str(x/'state/jobs'))
x.mkdir(exist_ok=False,parents=True)
source=baseline/'projects'
original=copy_project(source/'regions',x/'one-anchor',kit)
chosen=run(kit,x,'one','compile','--project',original,'--test','Count','--out',x/'first')
assert chosen['parts'][0]['anchor']=={'x':1,'y':0,'z':0}
save(x/'change.json',{'marker':2})
first=run(kit,x,'mount','compile','--project',original,'--spec',chosen['specId'],'--parameters','@'+str(x/'change.json'),'--out',x/'second',code=2)
assert first['code']=='FIXED_MOUNT' and 'main' in first['message']
projects=x/'inputs'
for name in ['regions','dispatch']:copy_project(source/name,projects/name,kit)
path=next((projects/'regions/src').glob('*.rsl'))
body=path.read_text('utf8')
assert body.count('    anchor checkFloor')==1
path.write_text(body.replace('    anchor checkFloor','    default anchor reference = Pos(0, 0, 0)\n    anchor checkFloor'),'utf8')
inputs(kit,x,projects)
report=read(x/'responses/inventory.json')
codes={k:read(x/'responses'/(k+'.json'))['code'] for k in ('mount','reject-bin','reject-marker','reject-span')}
assert list(codes.values())==['FIXED_MOUNT','FIXED_HOLDER','FIXED_ANCHOR','FIXED_AREA']
save(x/'verification.json',dict(status='PASS',cases=read(x/'timings.json'),inventory={k:report[k] for k in ('status','specId','candidateId','runId','checks')},rejected=codes))
print('PASS',codes)
