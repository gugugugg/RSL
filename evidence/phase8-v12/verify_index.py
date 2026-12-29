"""Read-only consistency check for the saved RSL v1.2 reports, release ZIP and optional unpacked kit."""
from collections import Counter
from pathlib import Path
import argparse,json,zipfile

def read(path):
    return json.loads(path.read_text('utf-8-sig'))

parser=argparse.ArgumentParser(description=__doc__)
parser.add_argument('package',type=Path,help='RSL-0.1.0-v1.2-stage8.zip')
parser.add_argument('--folder',type=Path,help='Compare every unpacked file to the ZIP')
args=parser.parse_args()
root=Path(__file__).resolve().parent
op=root/'operators/records'
index=read(root/'verification.json')
clauseRows=index['clauses']
taskRows=index['tasks']
stages={int(k):v['name'] for k,v in index['scope']['stages'].items()}
labelChanges=index['changes']

def check_paths():
    refs={}
    for file in root.glob('*/coverage.json'):
        for k,row in read(file).items():
            assert k not in refs,k
            entry=clauseRows[k]
            assert entry['recordSet']==file.parent.name and entry['state']==row['state']
            assert entry['scope']==row['scope']
            refs[k]=file.parent.name
            for key in ('evidence','additional','inputOrMethod'):
                if key not in entry:
                    continue
                data=(root/entry[key].split('#')[0]).resolve()
                assert data.is_relative_to(root) and data.is_file() and data.stat().st_size,(k,data)
    assert len(refs)==253 and set(refs)==set(clauseRows)
    assert len(taskRows)==86
    for k,t in taskRows.items():
        assert t['stage']==int(k[1]) and t['clauses'],k
        assert all(k in clauseRows[c]['tasks'] for c in t['clauses']),k
    for c,r in clauseRows.items():
        assert r['tasks'] and all(c in taskRows[k]['clauses'] for k in r['tasks']),c
    print('Referenced records',len(clauseRows),'clauses,',len(taskRows),'tasks')


def summarize():
    release=op/'release'
    readback=read(release/'verification.json')
    header=read(release/'manifest.json')
    package=read(release/'scan.json')
    rebuild=read(release/'rebuild.json')
    assert package['status']==rebuild['status']==readback['status']=='PASS'
    assert len(header['files'])+1==package['files']==rebuild['verifiedFiles']==135
    assert len(readback['projects'])==14 and all(p['status']=='STATIC_OK' for p in readback['projects'])
    assert readback['mcpTools']==len(read(release/'tools.json'))==package['tools']==54
    assert header['build']=='v1.2-stage8'
    kit='RSL-0.1.0-v1.2-stage8'
    folder=args.folder
    archive=args.package
    assert package['compressedBytes']==archive.stat().st_size
    paths={v['name'] for v in header['files']}|{'manifest.json'}
    with zipfile.ZipFile(archive) as z:
        assert {p.filename for p in z.infolist() if not p.is_dir()}=={kit+'/'+f for f in paths}
        assert json.loads(z.read(kit+'/manifest.json'))==header
        for item in header['files']:
            assert z.getinfo(kit+'/'+item['name']).file_size==item['bytes'],item['name']
        assert z.testzip() is None
        if folder:
            for f in paths:
                assert (folder/f).read_bytes()==z.read(kit+'/'+f),f
            assert {p.relative_to(folder).as_posix()for p in folder.rglob('*') if p.is_file()}==paths
    counter=Counter(a['state']for a in clauseRows.values())
    tc=Counter(a['state']for a in taskRows.values())
    batch=read(root/'space/records/mcp/terminal-runs.json')
    assert batch['status']=='PASS'
    native=read(release/'rejudge.json')
    assert native['nativeJudgments']==62 and len(native['siteRejections'])==2
    assert native['timingJudgments']==21 and not native['timingDifferences']
    timing=read(root/'timing/replayed.json')
    logic=read(root/'logic/current/release-01-by-terminal-rsl.json')
    assert len(logic)==32 and all(q['matched']for q in logic.values())
    histories=read(root/'history/release-mcp/review/rejudge.json')
    assert len(histories['runs'])==31
    tutorial=read(op/'tutorial/verification.json')
    assert tutorial['status']=='PASS' and len(tutorial['runs'])==5 and tutorial['connections']==8
    seq=[q['status'] for q in tutorial['runs']]
    assert seq==['FAIL','FAIL','PASS','PASS','PASS']
    witness=read(op/'projection/verification.json')
    a,b=readback['samples']
    assert a['status']=='FAIL' and b['status']=='PASS' and a['specId']==b['specId']
    assert a['candidateId']==witness['selected']['candidateId'] and b['candidateId']==witness['revised']
    assert witness['upstream']['upstreamSource']['path']=='b.tail'
    assert a['observedEdges']=={'default/outA/firstRise':8,'default/outB/firstRise':10}
    assert b['observedEdges']=={'default/outA/firstRise':8,'default/outB/firstRise':8}
    q=read(op/'stdio/verification.json')
    assert (q['sourcePreserved'] and q['readOnly'] and q['initial']['status']=='FAIL' and
            q['reproduction']['status']=='FAIL' and q['fresh']['status']=='PASS')
    routed=read(root/'routing/results/native.json')
    geometry=read(root/'routing/results/geometry.json')
    changes={z['candidateId']:len(z['changedCells'])for z in geometry}
    jobs=[]
    for label,errors,size,edit in [('river16',18,576,22),('river10',12,240,18)]:
        rec=routed[label]
        before,after=rec['attempts'][:2]
        assert before['specId']==after['specId'] and before['candidateId']!=after['candidateId']
        assert (before['failedAssertions'],after['failedAssertions'])==(errors,0)
        assert before['assertions']==after['assertions']==size and changes[after['candidateId']]==edit
        jobs.append(dict(label=label,failures=errors,after=0,assertions=size,changedCells=edit,runIds=[before['runId'],after['runId']]))
    suite=read(root/'construction/records/stage8-mcp/index.json')['suite']
    assert len(suite)==8 and all(q['status']=='PASS' for q in suite.values())
    probe=read(op/'calibration/comparison.json')
    assert probe['status']=='PASS' and len(probe['cases'])==5
    trials=[z for row in probe['cases'].values()for z in row['runs'].values()]
    assert len(trials)==20 and all(z['boundaries']==50 for z in trials)
    players=read(root/'history/checks/arms9.json')
    ticks={q['id']:q['raw']['participatedGt']for q in players['samples']}
    assert ticks=={'connected':260,'virtual':260,'loaded':0}
    snapshot=read(root/'history/release-mcp/recovery.json')['children']
    levels={q['case']:q['level']for q in snapshot}
    assert levels=={'restore':'L3','branch':'L3','missing':'L2'}
    costs=read(root/'routing/results/cost/calibration.json')
    assert costs['routing']['runs']==60 and costs['routing']['peakNets']==64
    byCategory={
      'A01':dict(Counter(v['status']for v in batch['runs'].values())),
      'logic':dict(Counter(z['status']for z in logic.values())),
      'native':{('MEASURE' if k=='measurement' else k):v for k,v in native['nativeOutcomes'].items()},
      'timing':dict(Counter('MEASURE' if q['measurementOnly'] else q['verdict'] for q in timing['records'])),
      'history':histories['verdicts'],'tutorial':dict(Counter(seq))}
    scope={'verified':counter['verified'],'total':len(clauseRows),'states':dict(counter),
        'tasks':dict(tc),'planned':len(taskRows),'stages':{str(i):{'name':name,'tasks':sum(q['stage']==i for q in taskRows.values())}for i,name in stages.items()}}
    return dict(release=dict(build=header['build'],version=header['version'],minecraft=header['minecraft'],semanticRevision=header['semanticRevision'],
           files=package['files'],bytes=package['compressedBytes'],tools=package['tools'],examples=len(readback['projects']),offlineRebuildEqual=not rebuild['differences']),
           scope=scope,calibrations=dict(probeRuns=len(trials),boundariesPerRun=50,playerParticipationGt=ticks,
           zeroSamples=players['distribution']['zeroSamples'],restoreLevels=levels,defaultWork=costs['defaultWork'],routing=costs['routing']),
           outcomes=byCategory,siteRejected=native['siteRejections'],routing=jobs,
           manualPlayers=0,changes=labelChanges,clauses=clauseRows,tasks=taskRows)

def inspect_records(record):
    proof=op/'release'
    paired=read(proof/'package-comparison.json')
    assert paired['checkedFolders'] and paired['unchanged']==131
    assert paired['added']==paired['removed']==[]
    entries=next(v['entries']for v in paired['changed'] if 'entries' in v)
    assert [q['path'].split('/')[-1] for q in entries['changed']]==['PatchPlan.class','RslApi.class']
    assert not entries['added'] and not entries['removed']
    assert read(proof/'legacy.json')['matched']==152
    bank=read(root/'history/release-mcp/rejudge.json')
    assert len(bank['runs'])==10 and bank['verdicts']==dict(MEASURE=2,PASS=6,FAIL=1,INCONCLUSIVE=1)
    natural=read(root/'history/release-mcp/natural.json')
    assert natural['valid']==2 and natural['distribution']['zeroSamples']==2
    for q in natural['samples']:
        s=q['raw']
        assert s['participatedGt']==s['completedGt']==1800 and s['participants']=={'witness':'virtual'}
    record['outcomes']['historyMcp']=bank['verdicts']
    record['calibrations']['farm']=dict(samples=natural['valid'],zeroSamples=2,windowGt=1800,
        seeds=[s['raw']['trialSeed'] for s in natural['samples']])
    logic=read(root/'logic/current/terminal-mcp-by-terminal-rsl.json')
    assert {k:z['status'] for k,z in logic.items()}=={'Truth':'PASS','Miswired':'ERROR','CounterTiming':'PASS'}
    assert all(z['matched']for z in logic.values())
    record['outcomes']['logicMcp']=dict(Counter(z['status']for z in logic.values()))
    portal=read(root/'history/release-mcp/portal.json')
    assert len(set(portal['dimensions'].values()))==2
    items=portal['arrivals']
    assert {q['item']:q['count']for q in items}=={'minecraft:emerald':3,'minecraft:quartz':7,'minecraft:redstone':5}
    assert all(q['uuid']==q['before']['uuid']==q['after']['uuid'] and q['before']['dimension']!=q['after']['dimension'] for q in items)
    assert sorted((q['injected'],q['arrived']) for q in items)==[(4,6),(382,384),(382,384)]
    assert len({q['before']['dimension']for q in items if q['injected']==382})==2
    record['portal']={'runId':portal['runId'],'items':items}
    assert portal['mounts']['dispatch']==portal['mounts']['landing']
    assert read(op/'budget/verification.json')['simulationTicks']==48
    off=read(op/'shared/matrix.json')
    assert {u['label']:u['status'] for u in off}=={'C1-S0':'FAIL','C0-S1':'FAIL','C0-S0':'PASS','C1-S1':'PASS'}
    supp=read(root/'independent/supplement/mcp/summary.json')
    groups=[supp[k]for k in ('reported','reproduced','corrected')]
    assert [q['status']for q in groups]==['FAIL','FAIL','PASS'] and len({q['specId']for q in groups})==1
    ids=[u['runId']for q in groups for u in q['members']]
    assert len(ids)==len(set(ids))==9
    assert supp['accounting']['nativeRuns']==14 and supp['accounting']['freshRunsFromReview']==0
    record['groups']=dict(accounting=supp['accounting'],sampleRuns=ids,specId=groups[0]['specId'],groupRuns=[g['runId']for g in groups],
        statuses=[g['status']for g in groups])
    a=read(root/'exchange/terminal/verification.json')
    results=a['observations']
    assert a['status']=='PASS' and results['signal-run']['status']=='PASS' and results['signal-too-early']['status']=='FAIL'
    assert results['signal-run']['candidateId']==results['signal-too-early']['candidateId']
    assert results['signal-run']['specId']!=results['signal-too-early']['specId']
    assert (op/'projection/projection-upstream.png').stat().st_size>0
    return record

def confirm_flow(record):
    transport=read(root/'exchange/linux/verification.json')
    before=read(root/'exchange/terminal/verification.json')['observations']['signal-run']
    assert transport['referenceRun']==before['runId'] and transport['status']=='PASS'
    assert transport['candidateId']==before['candidateId'] and transport['specId']==before['specId']
    assert transport['metadataDifferences']==0 and transport['physicalChanges']==[] and transport['recompiledCells']==56
    assert len({transport['referenceRun'],*(z['runId'] for z in transport['runs'])})==3
    assert transport['adapters']==['lo'] and 'Linux' in transport['guest']
    assert {s['selector']for s in transport['runs']}=={'by-spec','by-run'}
    for z in transport['runs']:
        assert z['status']=='PASS' and z['sameSamples'] and z['sameRelativeEvents']
        assert z['trials'][0]['samples']==92 and z['trials'][0]['events']==15
        assert (root/'exchange/linux'/z['gameTest']).is_file()
    record['exchange']={k:transport[k]for k in ['guest','candidateId','specId','referenceRun','recompiledCells','runs']}
    saved=read(root/'portable/verification.json')['runs']
    assert [a['status'] for a in saved]==['FAIL','FAIL','PASS','PASS']
    assert saved[0]['specId']==saved[1]['specId']==saved[3]['specId']!=saved[2]['specId']
    assert saved[0]['observedEdges']==saved[1]['observedEdges']==saved[2]['observedEdges']!=saved[3]['observedEdges']
    device=read(op/'projection/verification.json')['upstream']
    assert device['runId']==saved[0]['runId'] and device['world']==dict(x=3,y=81,z=2)
    assert device['upstreamWorld']==dict(x=2,y=81,z=2) and device['upstreamSource']['line']==27
    record['projection']={k:device[k]for k in ['candidateId','runId','specId','world','upstreamWorld','upstreamSource']}
    check=read(op/'groups/verification.json')
    assert check['status']=='PASS' and check['controls']['other-target/refused']['code']=='WRONG_TARGET'
    assert {k:v['status'] for k,v in check['cases'].items()}=={'extended':'PASS','roles':'PASS','fixed':'FAIL'}
    cross=read(op/'cross/verification.json')
    assert cross['lost']=='INTERRUPTED' and cross['cancelled']=='CANCELLED' and cross['status']=='PASS'
    control=read(root/'history/release-mcp/controlled.json')
    full,partial=[z['raw'] for z in control['samples']]
    assert (full['intake'],full['net'],full['firstDelivery'])==(24,8,{'minimum':8,'maximum':8})
    assert partial['firstDelivery']=={'minimum':0,'maximum':8}
    record['deliveries']=[{k:item[k]for k in ['runId','status','initial','net','generated','intake','firstDelivery']}for item in [full,partial]]
    return record

def check_shipped(record):
    compile=read(op/'release/recompile.json')
    errors=read(op/'release/invalid.json')
    logic=read(op/'release/logic-static.json')
    space=read(root/'space/records/rsl/terminal/summary.json')['compiler']
    assert space['cases']==175 and space['poses']==96 and space['roundTripCells']==384 and space['failures']==0
    assert compile['status']=='PASS' and len(compile['runs'])==62 and not compile['mismatches']
    assert len({v['project'] for v in compile['runs']})==33 and all(v['status']=='STATIC_OK' for v in compile['runs'])
    assert len(errors)==13 and all(q['matches']for q in errors.values())
    assert len(logic['cases'])==85 and all(s['matched'] for s in logic['cases'].values())
    assert logic['counts']=={'ERROR':55,'IR_OK':3,'STATIC_OK':27}
    record['compilation']=dict(nativeInputs=62,projectCount=33,invalid=13,logic=logic['counts'],logicDifferences=logic['previousDifferences'],
                           poses=space['poses'],cells=space['roundTripCells'],spaceInputs=space['cases'])
    run=read(root/'routing/final/result.json')
    before,after,shape,work=[run[k] for k in ('before','after','geometry','work')]
    assert run['status']=='PASS' and before['specId']==after['specId']==run['spec']
    assert before['runId']!=after['runId'] and before['assertions']==after['assertions']==576
    assert before['failedAssertions']==18 and after['failedAssertions']==0
    assert shape['fixed']==39 and shape['ports']==32 and shape['sweep']==16 and len(shape['changedCells'])==22
    assert shape['baselineCrossings']==shape['retestedCrossings']==64
    assert work['used']==72314 and work['allocated']==0 and work['remaining']+work['used']==work['limits']['work']
    record['routeFinal']=dict(job=run['job'],spec=run['spec'],before=before,after=after,changedCells=len(shape['changedCells']),work=work)
    archived=read(root/'history/final/review/rejudge.json')
    assert len(archived['runs'])==10 and archived['verdicts']==record['outcomes']['historyMcp']
    fresh=read(root/'history/final/recovery.json')
    assert [(q['case'],q['level'],q['status'])for q in fresh['children']]==[
        ('restore','L3','PASS'),('branch','L3','FAIL'),('missing','L2','PASS')]
    assert 'blockTicks' in fresh['children'][-1]['reason']
    record['historyFinal']=dict(parent=fresh['parent'],at=fresh['at'],phase=fresh['phase'],children=fresh['children'])
    area=root/'construction/records/stage8-mcp'
    conn=read(area/'connections/connections.json')
    vanilla=read(area/'vanilla/summary.json')
    assert conn['status']==vanilla['result']=='PASS' and len(conn['players'])==2 and conn['connections']==3
    assert conn['raceRequests']==2 and conn['racePlaced']==1 and conn['disconnectCleanedGrant']
    assert vanilla['checks']==162 and vanilla['clicks']==56 and vanilla['totalWithFixtures']==vanilla['restoredStates']==427
    record['construction']=dict(actors=read(area/'index.json')['actors'],connected=len(conn['players']),sessions=conn['connections'],
       commands=conn['commands'],vanilla={k:vanilla[k] for k in ['worldId','deployments','clicks','checks','machineCells','restoredStates']})
    quay=read(root/'independent/mcp/results.json')
    attempts=[quay[key]for key in ['original','retake','corrected','restore']]
    assert [q['status']for q in attempts]==['FAIL','FAIL','PASS','PASS'] and len({q['specId']for q in attempts})==1
    assert quay['readback']['level']=='L3' and not quay['findings']
    record['independent']={'specId':attempts[0]['specId'],'runs':[q['runId'] for q in attempts]}
    return record

def check_retests(record):
    receipt=read(op/'jobs/verification.json')['simulations']
    assert len(receipt['receipts'])==3 and receipt['matchingPrefix']=={'samples':33,'events':10}
    assert receipt['rootJobId']==receipt['batchJob']==receipt['branchJob']
    roles=read(op/'roles/roles.json')
    assert [s['status'] for s in roles]==['FAIL','FAIL','PASS','PASS','PASS']
    d=read(op/'deployment/verification.json')
    assert len(d['committed'])==1 and d['status']=='PASS'
    assert [d['calls'][k]['status'] for k in ('view-only','revoked','wrong-candidateId','wrong-planRevision')]==[
        'FORBIDDEN','SESSION_REVOKED','CANDIDATE_MISMATCH','STALE_REVISION']
    assert all(d['calls']['worker-'+k]['status']=='READY'for k in ('cli','java','sdk','mcp'))
    old=read(op/'original/verification.json')
    assert old['distinctMemberRuns']==20 and len(old['groups'])==10 and old['originalSpec']!=old['newSpec']
    assert all(old[k]for k in ['mixedSelectorsRejected','duplicateIgnored','splicingRejected'])
    assert set(old['callers'])=={'cli','java','sdk','mcp'}
    replacement=read(op/'replace/verification.json')
    assert replacement['status']=='PASS' and replacement['sourcePreserved'] and replacement['sameSpec']
    assert replacement['sourceChange']['instance']=='rightGate' and replacement['original']!=replacement['replacement']
    assert replacement['originalTests']==2 and replacement['currentTests']==3
    record['tools']=dict(replacementSpec=replacement['sameSpec'],sharedRoot=receipt['rootJobId'],retestMembers=20,retestGroups=10,
      callers=old['callers'],frozen=old['originalSpec'],new=old['newSpec'],deployment=d['deployment'],committed=len(d['committed']))
    independent=read(root/'independent/final/verification.json')
    assert len(independent['runs'])==19 and independent['counts']=={'PASS':12,'FAIL':7}
    assert Counter(r['project'] for r in independent['runs'].values())=={'quay':5,'salt':14}
    quay=read(root/'independent/mcp/results.json')
    assert quay['portableRestore']['status']=='PASS' and quay['portableRestore']['level']=='L3'
    record['independent']['runs'].append(quay['portableRestore']['runId'])
    assert set(record['independent']['runs'])=={k for k,v in independent['runs'].items() if v['project']=='quay'}
    assert set(record['groups']['sampleRuns']).issubset(independent['runs'])
    record['outcomes']['independentMcp']=independent['counts']
    current=read(root/'history/final/rejudge.json')
    assert current['verdicts']=={'PASS':4,'FAIL':1,'INCONCLUSIVE':1}
    record['outcomes']['historyFinal']=current['verdicts']
    physical=read(root/'history/final/controlled.json')['samples']
    assert all(row[k]==data['raw'][k] for row,data in zip(record['deliveries'],physical,strict=True)for k in row if k!='runId')
    record['deliveriesFinal']=[{k:s['raw'][k]for k in record['deliveries'][0]}for s in physical]
    records=read(root/'logic/final/records.json')['runs']
    review=read(root/'logic/final/review.json')
    assert set(records)==set(review) and len(review)==10
    assert all(q['matched'] and q['runId']==records[k]['runId'] for k,q in review.items())
    outcome=Counter(q['status']for q in review.values())
    assert outcome=={'PASS':7,'FAIL':2,'ERROR':1}
    record['outcomes']['logicFinal']=dict(outcome)
    return record


if __name__=='__main__':
    check_paths()
    actual=check_retests(check_shipped(confirm_flow(inspect_records(summarize()))))
    assert set(actual)==set(index)
    for k,v in actual.items():
        assert v==index[k],k
    print('PASS',actual['release']['build'],actual['release']['files'],'files,',actual['release']['tools'],'MCP tools')
