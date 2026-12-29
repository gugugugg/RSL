"""Run a named portion of the release checks against an unpacked Windows distribution."""
import argparse,os,sys,time,subprocess,shutil,json
from pathlib import Path
root=Path(__file__).resolve().parent
repo=root.parents[1]
operator=root/'operators'
exchange=root/'exchange'
one,two=(root.parent/f'phase{i}-v12' for i in (1,2))
p=argparse.ArgumentParser()
p.add_argument('package',type=Path)
p.add_argument('destination',type=Path)
p.add_argument('steps',nargs='+')
p.add_argument('--lane',type=Path)
p.add_argument('--fixture',type=Path)
args=p.parse_args()
kit=args.package.resolve()
d=args.destination.resolve()
d.mkdir(exist_ok=True,parents=True)
env=dict(os.environ,RSL_LIBRARY=str(kit/'library'),RSL_HOME=str(kit),PYTHONDONTWRITEBYTECODE='1',PYTHONUTF8='1')
def task(out,*cmd,live=False,label=None,state=None):
    label=label or out
    folder=d/((state or out)+'-state')
    opts=dict(env,RSL_STATE_HOME=str(folder),RSL_JOBS=str(folder/'jobs'))
    if live and args.lane:cmd=[args.lane.resolve(),*cmd]
    outlog=d/(label+'.log')
    print(time.strftime('%H:%M:%S'),label,'waiting' if live else 'start',flush=True)
    if str(cmd[0]).endswith('.ps1'):
        call=['pwsh','-NoProfile','-File',*cmd]
    else:call=[sys.executable,'-B','-u',*cmd]
    with outlog.open('wb') as f:
        c=subprocess.run(call,cwd=repo,env=opts,stdout=f,stderr=subprocess.STDOUT)
    if c.returncode:
        print(outlog.name,outlog.read_text('utf8',errors='replace')[-770:],flush=True)
        c.check_returncode()
    print(time.strftime('%H:%M:%S'),label,'done',flush=True)
for key in args.steps:
    name=key+'-final'
    if key in ['front','pause','writes','pins','cross','scope','classify','mounts','budget','reads','lesson','inputs','replace','deploy','stdio_flow','tutorial']:
        source=(exchange if key=='mounts' else operator)/(('deployment' if key=='deploy' else key)+'.py')
        task(name,source,kit,d/name,live=key in ['budget','reads','lesson','inputs','replace','deploy','stdio_flow','tutorial'])
    elif key=='bindings':
        name='bnd-06'
        task(name,operator/'bindings.py',kit,d/name)
        task(name,operator/'bindings.py',kit,d/name,'native',live=True,label=name+'-native')
    elif key=='calibration':
        task(name,kit/'scripts/Run-Calibration.ps1','-Results',d/name,'-EngineScript',kit/'scripts/Run-World.ps1','-Offline',live=True)
    elif key=='legacy':
        for n,base in enumerate([one,two],1):
            folder='earlier-final-'+str(n)
            task(folder,base/'replay.py',kit,d/folder)
    elif key=='archive':
        (d/name).mkdir()
        task(name,two/'archive/replay.py',shutil.which('java'),kit/'tools/lib/*',d/name)
    elif key=='ir':
        for stage in ['ir','reuse','startup']:
            task(name,operator/'startup.py' if stage=='startup' else two/'verify_stage2.py',kit,d/name/stage,stage,label=name+'-'+stage)
    elif key=='shared':
        task(name,operator/'shared.py',kit,d/name,live=True)
    elif key=='roles':
        task(name,two/'verify_stage2.py',kit,d/name,'roles',live=True)
    elif key=='jobs':
        task(name,repo/'scripts/verify_jobs.py',d/name,'--kit',kit,live=True)
    elif key=='original':
        for stage in ['base','changed','renew --routes cli','renew --routes java','renew --routes sdk','renew --routes mcp','compare']:
            task(name,operator/'original.py',kit,d/name,'--step',*stage.split(),live=stage!='compare',label=name+'-'+stage.split()[-1])
    elif key in ('groups','selections'):
        for case in (['extended','fixed','roles'] if key=='groups' else ['no-spec','other-target','env-only']):
            task('group-final',operator/'groups.py',kit,d/'group-final'/case,case,
                 live=case in ('extended','fixed','roles','env-only'),label='group-final-'+case,state='group-final/state-'+case)
    elif key=='exchange':
        for command in ['signal failed','package failures failed-bundle incomplete exchange workshop catalog external isolation']:
            task(name,exchange/'checks.py',d/name,*command.split(),live=command.startswith('signal'),label=name+'-'+command.split()[0])
    elif key=='workshop':
        task(name,exchange/'operation.py',kit,d/'exchange-final',d/name,live=True)
    elif key=='profiles':
        task(name,operator/'profiles.py',kit,args.fixture.resolve(),d/name,'base','auto','native','change','native-old','native2','verify',live=True)
    elif key=='distribution':
        task('report-clean',repo/'scripts/verify_release.py',kit,d/'report-clean')
    else: raise ValueError(key)
