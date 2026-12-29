"""Recheck a frozen member in an isolated copy with a new job and a new run receipt."""
from kit import Kit, parser, read, save
import shutil
from pathlib import Path


def main():
    options=parser()
    options.add_argument('--member',type=Path,required=True,help='a native run folder')
    options.add_argument('--at',type=int,default=0)
    options.add_argument('--wrong-profile',action='store_true')
    args=options.parse_args()
    k=Kit(args)
    original=args.member.resolve()
    prior=read(original/'report.json')
    project=next(d for d in original.parents if (d/'rsl.toml').is_file())
    work=k.root/'copy'
    target=work/'out/runs'/original.name
    target.mkdir(parents=True)
    for file in ('rsl.toml','rsl.lock'):
        if (project/file).exists():
            shutil.copy2(project/file,work/file)
    for folder in ('src','profiles'):
        if (project/folder).exists():
            shutil.copytree(project/folder,work/folder)
    for file in ('candidate.rsbp','scenario.json','profile.json','acceptance.json','report.json',
                 'observations.json','history.rsev'):
        shutil.copy2(original/file,target/file)
    if (original/'history').exists():
        shutil.copytree(original/'history',target/'history')
    flags=[]
    if args.wrong_profile:
        checkpoint=read(target/'history/0'/f'pre-{args.at}.rssp')
        checkpoint['profileId']='archive-with-another-profile'
        save(k.root/'changed.rssp',checkpoint)
        flags=['--snapshot',k.root/'changed.rssp']
    replay=k.command('restore','history','restore',target,'--at',args.at,'--offline',*flags,
                     project='copy',native=True)
    k.command('spec','spec','--spec-from-run',replay['runId'],project='copy')
    summarize(k.root,original.name,args.wrong_profile)


def summarize(destination,parent,wrong_profile):
    target=destination/'copy/out/runs'/parent
    prior=read(target/'report.json')
    replay=read(destination/'logs/restore.json')
    run=Path(replay['report']).parent
    receipt=read(run/'observations.json')['receipt']
    frozen=read(run/'acceptance.json')
    source=read(target/'acceptance.json')
    spec=read(destination/'logs/spec.json')
    assert frozen==source and replay['runId']!=prior['runId']
    assert receipt['runId']==replay['runId'] and 'groupRunId' not in receipt
    for key in ('specRevision','member','role','specId'):
        assert prior[key]==receipt[key]==replay[key]
    assert spec['revision']==frozen['revision']==prior['specRevision']
    assert replay['branch']['baseMember']==prior['member']
    assert replay['branch']['baseRole']==prior['role']
    if 'groupRunId' in prior:
        assert replay['branch']['baseGroupRunId']==prior['groupRunId']
    if wrong_profile:
        assert 'profileId' in replay['branch']['reason'] and not replay['branch']['checkpoint']['applied']
        if replay['branch']['comparison']=='DIVERGED':
            assert replay['level']=='L1' and replay['branch']['firstDifference']
        else:
            assert replay['level']=='L2'
    else:
        assert replay['branch']['comparison']=='MATCH'
    save(destination/'result.json',dict(source=prior['runId'],sourceRevision=prior['specRevision'],
        sourceGroup=prior.get('groupRunId'),receipt=receipt,level=replay['level'],branch=replay['branch'],
        revisionByRun=spec['revision'],rule=frozen['rule'],memberCount=len(frozen['members'])))


if __name__=='__main__':
    main()
