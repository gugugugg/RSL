"""Exercise the installed CLI from a separate copy of the source, preserving the original specification."""
import argparse, json, shutil, subprocess
from pathlib import Path
from observations import HISTORY, PLAIN, read_original

def load(path):
    return json.loads(path.read_text(encoding='utf-8-sig'))
def write(path,data):
    path.write_text(json.dumps(data,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
def run(tool,where):
    where.mkdir(parents=True,exist_ok=False)
    def cli(*args,rc=0):
        p=subprocess.run([str(tool/'rsl.bat'),*map(str,args),'--json'],cwd=tool,capture_output=True)
        if p.returncode!=rc:raise RuntimeError((args[:2],p.returncode,p.stdout.decode('utf-8','replace')[:550],p.stderr[-250:]))
        return json.loads(p.stdout.decode('utf-8-sig'))
    project=where/'original'
    shutil.copytree(tool/'examples/twin',project,ignore=shutil.ignore_patterns('out','preview'))
    src=project/'src/twin.rsl'
    saved=src.read_bytes()
    tamper=where/'different-test'
    shutil.copytree(project,tamper)
    text=saved.decode('utf-8')
    assert text.count('return 8gt')==1
    (tamper/'src/twin.rsl').write_bytes(text.replace('return 8gt','return 10gt').encode('utf8'))
    def compile(case,p):
        return cli('compile','--test','Timing','--project',p,'--out',where/case)
    original=compile('twin',project)
    other=compile('alternative',tamper)
    assert original['designId']==other['designId'] and original['specId']!=other['specId']
    assert original['cells']==other['cells']==16
    print('Design fixed, changed specification',original['specId'],other['specId'],flush=True)
    changes=where/'changes.json'
    write(changes,[dict(path='b.tail',before='3rt',value='2rt')])
    def patch(bp,p,rev,change,d,rc=0):
        return cli('patch',bp,'--project',p,'--baseRevision',rev,'--changes','@'+str(change),'--out',where/d,rc=rc)
    repaired=patch(original['blueprint'],project,original['revision'],changes,'repair')
    assert repaired['specId']==original['specId'] and repaired['parentCandidateId']==original['candidateId']
    assert original['designId']!=repaired['designId']
    assert repaired['physicalChanges']==[dict(kind='state',change='modified',part='main',pos=dict(x=2,y=1,z=2),block='minecraft:repeater',
        property='delay',before='3',after='2',sourcePath='b.tail')]
    diff=cli('diff',original['blueprint'],repaired['blueprint'])
    assert diff['physicalChanges']==repaired['physicalChanges']
    assert all(row in diff['changes'] for row in diff['physicalChanges'])
    write(where/'difference.json',diff)
    # A child snapshot must not mask newer edits to the source file that supplied its parent.
    stale=patch(repaired['blueprint'],tamper,repaired['revision'],changes,'stale',2)
    assert stale['code']=='STALE_REVISION'
    forbidden=where/'forbidden.json'
    write(forbidden,[dict(path='a.tail',value='3rt')])
    rejected=patch(original['blueprint'],project,original['revision'],forbidden,'forbidden',2)
    assert 'OUT_OF_SCOPE' in str(rejected)
    write(where/'permissions.json',dict(stale=stale['code'],unauthorized='OUT_OF_SCOPE'))
    for case,p,choice,spec,expected in [
        ('twin',project,original,original['spec'],'FAIL'),
        ('tamper',tamper,other,original['spec'],'FAIL'),
        ('alternative',tamper,other,other['spec'],'PASS'),
        ('repair',project,repaired,original['spec'],'PASS')]:
        directory=where/case
        directory.mkdir(exist_ok=True)
        # The same second blueprint is measured under the old and the new specification.
        result=cli('test','--blueprint',choice['blueprint'],'--spec',spec,'--project',p,
                   '--results',where/'runs','--offline',rc=1 if expected=='FAIL' else 0)
        assert result['status']==expected
        actual=Path(result['report']).parent
        optional = (PLAIN,HISTORY,'reservation.json','acceptance.json','profile.json','installation.json','tick-usage.json')
        for file in ['candidate.rsbp','execution.json','gametest.xml','report.json','profile-check.json',
                     'scenario.json','site.json',*(f for f in optional if (actual/f).is_file())]:
            if (directory/file).is_file():
                assert (directory/file).read_bytes()==(actual/file).read_bytes(),file
                continue
            shutil.copyfile(actual/file,directory/file)
        replay=cli('test','--blueprint',directory/'candidate.rsbp','--report',directory/'report.json',
                   rc=1 if expected=='FAIL' else 0)
        assert replay==load(directory/'report.json')
        print(case,result['status'],result['observedEdges'],result['runId'],flush=True)
    forged=load(where/'alternative/scenario.json')
    forged['specId']=original['specId']
    write(where/'altered.json',forged)
    response=cli('test','--blueprint',where/'twin/candidate.rsbp','--report',where/'twin/report.json',
                 '--spec',where/'altered.json',rc=2)
    assert 'planId' in response['message'] or 'FROZEN_SPEC_CHANGED' in response['message'],response
    write(where/'forged-verdict.json',response)
    assert src.read_bytes()==saved

def review(where):
    rows=[]
    for case,status,delay in [('twin','FAIL',10),('tamper','FAIL',10),('alternative','PASS',10),('repair','PASS',8)]:
        d=where/case
        r=load(d/'report.json')
        obs=read_original(d)
        spec=load(d/'scenario.json')
        for key in ['profileId','specId','candidateId','designId','planId','runId']:assert r[key]==obs[key]
        assert r['specId']==spec['specId'] and r['status']==status and r['ports']['outA']=='PASS'
        keys = ['default/outA/firstRise','default/outB/firstRise'] if 'default/outA/firstRise' in r['observedEdges'] else ['default.outA.firstRise','default.outB.firstRise']
        assert r['observedEdges']==dict(zip(keys,[8,delay]))
        assert r['profileCheck']['identical'] and not r['profileCheck']['conflicts']
        t=obs['trials'][0]
        assert len(t['events'])==16 and len(t['samples'])==50
        if status=='FAIL':
            e,=r['diagnostics']
            assert e['probeWorld']==dict(x=3,y=81,z=2) and e['upstreamWorld']==dict(x=2,y=81,z=2)
            assert (e['expectedGt'],e['observedGt'],e['evaluatedGt'],e['source']['path'])==(8,10,12,'b.tail')
        rows.append(dict(case=case,**{key:r[key] for key in ['runId','specId','planId','candidateId','designId',
            'profileId','observedEdges','status','assertions','ports']}))
    a,b,c,d=rows
    for key in ('specId','planId'):assert a[key]==b[key]==d[key]!=c[key]
    assert a['designId']==b['designId']==c['designId']!=d['designId']
    assert b['candidateId']==c['candidateId']!=a['candidateId'] and len({i['runId'] for i in rows})==4
    assert load(where/'forged-verdict.json')['status']=='ERROR'
    assert load(where/'permissions.json')==dict(stale='STALE_REVISION',unauthorized='OUT_OF_SCOPE')
    return dict(status='PASS',runs=rows,changes=load(where/'difference.json')['physicalChanges'])

if __name__=='__main__':
    ap=argparse.ArgumentParser()
    ap.add_argument('package',type=Path)
    ap.add_argument('work',type=Path)
    ap.add_argument('--read',action='store_true')
    args=ap.parse_args()
    root=args.work.resolve()
    if args.read:
        assert review(root)==load(root/'verification.json')
    else:
        run(args.package.resolve(),root)
        write(root/'verification.json',review(root))
    print('PASS',root)

