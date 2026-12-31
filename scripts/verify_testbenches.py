"""Run independent testbench programs using the packaged CLI. No user world is used."""
from pathlib import Path
import json, shutil, subprocess, sys
from observations import HISTORY, PLAIN, read_original
CASES={
    'Inventory':'PASS','WrongQuantity':'FAIL','Ordered':'PASS','ReverseOrder':'FAIL','Measurement':None,
    'Entity':'PASS','EnvironmentOnly':'PASS','StructureOnly':'PASS','RedstoneOnly':'PASS','ComponentOnly':'PASS'
}
def read(file):return json.loads(file.read_text(encoding='utf-8-sig'))
def save(file,value):file.write_text(json.dumps(value,ensure_ascii=False,indent=2)+'\n',encoding='utf8')
def invoke(tool,args):
    p=subprocess.run([str(tool),*map(str,args),'--json'],capture_output=True,cwd=tool.parent)
    try:
        return json.loads(p.stdout.decode('utf-8-sig')),p.returncode
    except ValueError as err: raise RuntimeError((p.stdout[-250:],p.stderr[-450:])) from err
def run(root,where,names):
    tool=root/'rsl.bat'
    if not names:names=list(CASES)
    project=root/'examples/validation'
    where.mkdir(parents=True,exist_ok=True)
    for name in names:
        case=where/name
        if any((case/f).exists() for f in (PLAIN,HISTORY)):raise ValueError('Existing evidence '+str(case))
        case.mkdir(exist_ok=True)
        result,rc=invoke(tool,['compile','--test',name,'--project',project,'--out',case])
        if rc:
            print(name, 'compile error',str(result)[:280],flush=True)
            save(case/'compile-error.json',result)
            continue
        report,rc=invoke(tool,['test',name,'--project',project,'--blueprint',case/'candidate.rsbp','--results',where/'runs'])
        if not report.get('report'):
            save(case/'error.json',report)
            print(name,'No report',str(report)[:380],flush=True)
            continue
        out=Path(report['report']).parent
        for f in ['execution.json',PLAIN,HISTORY,'report.json','site.json','gametest.xml','profile-check.json']:
            if (out/f).exists():shutil.copyfile(out/f,case/f)
        print(name,report.get('status'),report.get('assertions'),report.get('measurementOnly'),report.get('runId'), flush=True)
    verify(where,names)
def verify(where,names,read_only=False):
    rows=[]
    for name in names:
        case=where/name
        r=read(case/'report.json')
        assert r.get('status')==CASES[name], (name,r.get('diagnostics'))
        if name=='Inventory':assert [x['value'] for x in r['metrics']]==[4,7]
        if name=='Measurement':assert r['measurementOnly'] and [x['value'] for x in r['metrics']]==[0,4]
        if name=='EnvironmentOnly':assert r.get('candidateId') is None and r['fixtureId'].startswith('fixture-')
        raw=read_original(case)
        for key in ['specId','runId','profileId','designId']: assert r[key]==raw[key]
        assert r.get('candidateId',r.get('fixtureId'))==raw['candidateId']
        rows.append({k:r.get(k) for k in ['test','status','measurementOnly','specId','candidateId','fixtureId','runId','assertions','runs','metrics']})
    if read_only:
        original=read(where/'review.json')
        assert original['status']=='PASS' and sorted(original['cases'],key=lambda x:x['test'])==sorted(rows,key=lambda x:x['test'])
    elif len(names)==len(CASES):save(where/'review.json',dict(status='PASS',cases=rows))
if __name__=='__main__':
    tool=Path(sys.argv[1]).resolve()
    dest=Path(sys.argv[2]).resolve()
    if sys.argv[3:]==['--read']:verify(dest,list(CASES),read_only=True)
    else:run(tool,dest,sys.argv[3:])
