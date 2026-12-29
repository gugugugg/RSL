"""Verify revision/profile pinning and file-specific project checks through the public APIs."""
from pathlib import Path
import os, json, shutil, sys, subprocess, time
kit, work=[Path(v).resolve() for v in sys.argv[1:]]
os.environ.update(RSL_HOME=str(kit),RSL_LIBRARY=str(kit/"library"),RSL_STATE_HOME=str(work/"state"))
sys.path.insert(0, str(kit/"sdk/python"))
from rsl import Client, RslError
tool=kit/'rsl.bat'
p=work/'boat'
shutil.copytree(kit/'examples/twin',p,ignore=shutil.ignore_patterns('out','.rsl'))
def save(label,row):
    (work/(label+'.json')).write_text(json.dumps(row,ensure_ascii=False,indent=2)+'\n','utf8')
def cli(label,*args,code=0,human=False):
    proc=subprocess.run([tool,*args,'--project',p,*([] if human else ['--json'])],cwd=work,capture_output=True)
    output=proc.stdout.decode('utf8')
    if human:
        (work/(label+'.txt')).write_text(output,'utf8')
    else:
        output=json.loads(output)
        save(label,output)
    print(label,proc.returncode,str(output)[:157],flush=True)
    assert proc.returncode==code,(output,proc.stderr[-212:])
    return output
def rejected(method,code,**kwargs):
    try: method(**kwargs)
    except RslError as err:
        assert err.error['code']==code,str(err.error)[:528]
        return err.error
    raise AssertionError('accepted '+code)
with Client([tool],cwd=work,mcp=True) as mcp,Client([tool],cwd=p) as sdk:
    methods={e['name']:e for e in mcp.tools()}
    for op in ['design_check','design_compile','design_optimize']:
        assert {'revision','profileId'}<=methods[op]['inputSchema']['properties'].keys()
    baseline=sdk.project_inspect(project=p)
    save('inspection',baseline)
    fixed=dict(project=p,revision=baseline['revision'],profile_id=baseline['profileId'])
    accepted=mcp.design_check(**fixed)
    save('correct',accepted)
    assert accepted['status']=='STATIC_OK'
    for name,user in [('mcp',mcp),('sdk',sdk)]:
        for op in ['design_check','design_compile']:
            for field,wrong,code in [('revision','rev-other','STALE_REVISION'),('profile_id','rsl-other','PROFILE_MISMATCH')]:
                blocked=rejected(getattr(user,op),code,**{**fixed,field:wrong})
                save(name+'-'+op+'-'+field,blocked)
    assert not list(p.glob('out/candidates/**/*.rsbp'))
    ok=cli('compile','compile','--revision',fixed['revision'],'--profile-id',fixed['profile_id'])
    assert (ok['revision'],ok['profileId'])==(baseline['revision'],baseline['profileId'])
    bad=p/'src/warehouse.rsl'
    bad.write_text('module depot.tools\nmachine Spare {\n    place Missing() as ghost at (0,0,0)\n}\n',encoding='utf8')
    stale=rejected(sdk.design_compile,'STALE_REVISION',**fixed)
    save('stale',stale)
    named=cli('named','check',bad,code=2)
    plain=cli('named-readable','check',bad,code=2,human=True)
    assert named['code'] in plain and bad.name in plain
    reason=named['diagnostics'][0]
    assert reason['source']['line']==3 and reason['source']['file'].endswith(bad.name)
    diagnosis=rejected(mcp.design_check,named['code'],project=p,source=bad)
    assert diagnosis['diagnostics']==named['diagnostics']
    save('diagnosis',diagnosis)
    save('verification',dict(status='PASS',accepted={k:ok[k] for k in ('revision','profileId','candidateId')},
         refused=['STALE_REVISION','PROFILE_MISMATCH'],diagnostics=named['diagnostics'],readable=plain.strip()))
