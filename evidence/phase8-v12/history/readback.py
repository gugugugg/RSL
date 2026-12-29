"""Read archived runs with an unpacked distribution. Does not start Minecraft."""
from kit import HERE, ROOT, Kit, parser, read, save
from pathlib import Path
from zipfile import ZipFile
import shutil
from scan import roster

ARCHIVE = HERE/'records'


def rate_windows(kit):
    measured={}
    with ZipFile(HERE.parent/'native/records.zip') as bundle:
        for run,expected in [('rates01',0),('rates02',1)]:
            target=kit.root/run
            target.mkdir()
            for file in ('observations.json','scenario.json','report.json'):
                (target/file).write_bytes(bundle.read(f'runs/{run}/{file}'))
            result=[]
            for group,item,count in [(0,'paper',expected),(1,'emerald',0)]:
                plan={'metric':'rate','group':group,'item':'minecraft:'+item,
                      'frozen':[{'id':item,'windowGt':3}]}
                row=kit.api(run+'-'+item,'farm_statistics',{'plan':plan,
                                 'samples':[{'id':item,'report':str(target)}]})
                assert row['valid']==1
                sample=row['samples'][0]
                raw=sample['raw']
                window=raw['observationWindow']
                assert (window['fromGt'],window['toGt'],window['phase'])==(4,7,'pre')
                assert raw['trialDurationGt']==8 and raw['completedGt']==raw['windowGt']==3
                assert raw['intake']==count and raw['firstDelivery']==dict(minimum=count,maximum=count)
                assert raw['net']==0 and raw['generated']==0
                assert sample['measurement']==dict(minimum=count*24000,maximum=count*24000)
                result.append(sample)
            measured[run]=result
    return measured


def carts(kit):
    samples=[{'id':name,'report':str(ARCHIVE/name)} for name in ('Manifest','Truncated')]
    plan={'metric':'firstDelivery','item':'minecraft:paper','frozen':[{'id':s['id']} for s in samples]}
    observed=kit.api('carts','farm_statistics',{'plan':plan,'samples':samples})
    assert observed['valid']==2
    full,part=[s['raw'] for s in observed['samples']]
    assert (full['intake'],full['net'],full['firstDelivery'])==(24,8,dict(minimum=8,maximum=8))
    assert part['intake']==8 and part['firstDelivery']==part['inTransit']==dict(minimum=0,maximum=8)
    for sample in samples:
        stored=kit.command(sample['id']+'-start','history','show',sample['report'],'--at','0','--phase','post')
        slot=stored['trials'][0]['history']['boundaries'][0]['inventory'][0]
        assert slot['holder'].startswith('entity:') and slot['holder'].endswith('#0') and slot['count']==24
    return observed


def catchment(kit):
    recorded=read(HERE/'checks/catchment.json')
    plan=recorded['plan']
    samples=[{'id':row['id'],'report':str(ARCHIVE/row['id'])} for row in plan['frozen']]
    result=kit.api('chute','farm_statistics',{'plan':plan,'samples':samples})
    assert result['valid']==2 and result['distribution']==recorded['distribution']
    assert result['distribution']['zeroSamples']==1
    for entry,born,delivered in zip(result['samples'],[1,3],[0,3],strict=True):
        raw=entry['raw']
        assert raw['windowGt']==raw['afkGt']==raw['participatedGt']==1800
        assert raw['naturalSpawns']==born and raw['generated']==raw['net']==delivered
        assert raw['intake']==delivered and raw['firstDelivery']==dict(minimum=delivered,maximum=delivered)
        assert entry['measurement']==dict(minimum=delivered*40,maximum=delivered*40)
    def history(gt):
        return kit.command('chute-'+str(gt),'history','show',ARCHIVE/'Catch853',
                           '--at',gt,'--phase','pre')['trials'][0]['history']
    natural={e['uuid'] for e in history(443)['facts'] if e['kind']=='naturalSpawn'}
    children=[e for e in history(658)['facts'] if e['kind']=='child']
    assert len(children)==2 and {c['parent'] for c in children}<=natural
    dropped=next(e for e in history(659)['events'] if e['kind']=='drop')
    assert dropped['count']==2 and dropped['batch']==dropped['source'] in {c['uuid'] for c in children}
    inventory=history(675)['boundaries'][0]['inventory']
    assert sum(v['count'] for v in inventory if v['item']=='minecraft:slime_ball' and ',-3,' in v['holder'])==3
    return dict(result=result,children=children,dropped=dropped,inventory=inventory)


def archived_branches(kit):
    kept=[]
    with ZipFile(ROOT/'evidence/review-v11/复核材料.zip') as legacy:
        for key in ('24010291','4618e67b','900a205f','9ec04407','fa9f3b4d'):
            record=next(n for n in legacy.namelist() if '/run-'+key in n and n.endswith('/report.json'))
            prefix=record.rsplit('/',1)[0]
            folder=kit.root/'prior'/Path(prefix).name
            folder.mkdir(parents=True)
            for file in ['branch.json','candidate.rsbp','observations.json','report.json','scenario.json']:
                (folder/file).write_bytes(legacy.read(prefix+'/'+file))
            prior=read(folder/'report.json')
            now=kit.command('legacy-'+key,'test','--blueprint',folder/'candidate.rsbp','--report',folder)
            assert now['runId']==prior['runId'] and now['branch']==prior['branch']==read(folder/'branch.json')
            assert now.get('historicalStatus',now.get('status'))==prior['status']
            kept.append(dict(runId=now['runId'],status=now.get('status'),recordedStatus=prior['status'],
                             branch=now['branch']))
    save(kit.root/'earlier-branches.json',kept)
    return kept


def boundaries(kit):
    parent=ARCHIVE/'Crown/history.rsev'
    old=kit.command('legacy','history','show',ROOT/'evidence/05/history/baseline/history.rsev','--at','2')
    assert old.get('gt')==2 or old.get('at')==2,old.keys()
    crossing=kit.command('tick6','history','show',parent,'--at','6','--phase','any','--trial','default')
    trial=crossing['trials'][0]
    assert trial['samples'][0]['values']['northLamp']==15
    assert [e['seq'] for e in trial['events']]==list(range(11,17))
    advanced=kit.command('pre6-slice','history','show',parent,'--at','6','--phase','pre')['trials'][0]
    assert advanced['events']==trial['events']
    driven=kit.command('post0-slice','history','show',parent,'--at','0','--phase','post')['trials'][0]
    assert [e['port'] for e in driven['driveReadbacks']]==['one','two']
    assert all(e['phase']=='action' for e in driven['events'])
    relays=[e for e in trial['events'] if e['kind']=='dispatch']
    assert [e['world'] for e in relays]==[dict(x=-42,y=92,z=z) for z in (34,38)]
    assert all(any(c['world']==e['world'] and c['block']=='minecraft:repeater'
                   for c in crossing['installation']['cells']) for e in relays)
    missing=kit.command('beyond','history','show',parent,'--at',trial['duration']+1,'--phase','post')
    assert missing['status']=='INCONCLUSIVE' and missing['reason']=='MISSING_SAMPLE'
    branch=ARCHIVE/'branch/history.rsev'
    prefix=kit.command('pre2','history','compare',parent,branch,'--at','2','--trial','default')
    assert prefix['identical']
    action=kit.command('replacement','history','show',branch,'--at','2','--phase','action')
    writes=action['trials'][0]['events']
    assert len(writes)==1 and writes[0]['kind']=='drive' and writes[0]['port']=='two'
    reordered=kit.command('pre6','history','compare',parent,ARCHIVE/'diverged/history.rsev','--at','6')
    diff=reordered['firstDifference']
    assert diff['gt']==6 and diff['phase']=='tick' and not reordered['identical']
    furnace=kit.command('copper','history','show',ARCHIVE/'Copper','--at','100','--phase','tick')
    converted=furnace['trials'][0]['history']['events']
    assert any(e['kind']=='convert' and e['item']=='minecraft:raw_copper' and
               e['outputItem']=='minecraft:copper_ingot' for e in converted)
    assert furnace['trials'][0]['events'][0]['world']==dict(x=75,y=105,z=-14)
    replay=kit.command('feedback','history','compare',ARCHIVE/'CrossOne',ARCHIVE/'ReplayOne')
    assert replay['identical'] and read(ARCHIVE/'ReplayOne/report.json')['branch']['mode']=='L2'
    with ZipFile(HERE.parent/'native/records.zip') as shared:
        for name in ['linked02','isolated']:
            path=kit.root/name
            path.mkdir()
            (path/'observations.json').write_bytes(shared.read(f'runs/{name}/observations.json'))
    link=kit.command('linked','history','show',kit.root/'linked02','--at','6','--phase','any')
    assert link['dimensions']=={'dispatch':'minecraft:overworld','landing':'minecraft:the_nether'}
    assert link['mounts']['dispatch']==link['mounts']['landing']==dict(x=-14,y=100,z=-14)
    assert {c['part'] for c in link['installation']['cells']}=={'dispatch','landing'}
    assert link['transfers'][0]['before']['dimension']=='minecraft:overworld'
    assert link['transfers'][0]['after']['dimension']=='minecraft:the_nether'
    selected=kit.command('multitrial','history','show',kit.root/'isolated','--at','3','--trial','case-2')
    assert [t['id'] for t in selected['trials']]==['case-2']
    offspring=kit.command('split','history','show',ARCHIVE/'Split','--at','44','--phase','pre')
    family=[f for f in offspring['trials'][0]['history']['facts'] if f['kind']=='child']
    dropped=kit.command('childDrops','history','show',ARCHIVE/'Split','--at','45','--phase','pre')
    deaths=[f for f in dropped['trials'][0]['history']['facts'] if f['kind']=='settled']
    assert len(family)==2 and len({f['parent'] for f in family})==1
    assert {f['uuid'] for f in family}=={f['batch'] for f in deaths}=={f['uuid'] for f in deaths}
    assert sorted(f['drops']['minecraft:slime_ball'] for f in deaths)==[1,2]
    decision=kit.command('uncertain','history','show',ARCHIVE/'AmbiguousDrive','--at','10','--phase','post')
    halted=decision['trials'][0]
    assert not halted['driveReadbacks'] and halted['evaluations'][0]['status']=='INCONCLUSIVE'
    assert read(ARCHIVE/'AmbiguousDrive/report.json')['unappliedActions'][0]['port']=='release'
    def transfer(gt,phase):
        return kit.command('mixed-'+str(gt)+phase,'history','show',ARCHIVE/'Transfer',
                           '--at',gt,'--phase',phase)['trials'][0]
    assert not transfer(45,'pre')['feedback']
    reached=transfer(45,'post')
    assert reached['feedback'][0]['outcome']=='MATCH'
    assert any(v['item']=='minecraft:amethyst_shard' and v['count']==4
               for v in reached['history']['boundaries'][0]['inventory'])
    released=transfer(46,'post')['driveReadbacks'][0]
    assert released['port']=='one' and released['contact']==15
    assert transfer(52,'pre')['samples'][0]['values']['northLamp']==15
    return dict(relays=relays,levels=trial['samples'],missing=missing['reason'],write=writes,prefix=prefix,
                mixedFeedback=reached['feedback'],mixedDrive=released,
                pre6Sequences=[e['seq'] for e in advanced['events']],post0Drives=driven['driveReadbacks'],
                children=family,childDrops=deaths,unresolved=halted['evaluations'],
                reordered=diff,feedback=replay,conversion=converted,selected=selected['trials'][0]['id'],
                dimensions=link['dimensions'],mounts=link['mounts'],transfers=link['transfers'])


def campaigns(kit):
    plan=roster()
    points=[{'id':x['id'],'direction':x['direction'],'ordinal':x['ordinal'],
             'report':str(ARCHIVE/('Scan'+x['id'].capitalize()))} for x in plan['frozen']]
    scan=kit.api('scan','farm_statistics',{'plan':plan,'samples':points})
    assert scan['status']=='PASS' and scan['valid']==2
    assert [r['measurement']['minimum'] for r in scan['samples']]==[3000,3000,6000,6000]
    assert [r['raw']['direction'] for r in scan['samples']]==['east','west','east','west']
    swapped=[dict(row) for row in points]
    swapped[0]['report'],swapped[1]['report']=points[1]['report'],points[0]['report']
    mismatch=kit.api('scan-swapped','farm_statistics',{'plan':plan,'samples':swapped})
    assert mismatch['status']=='INCONCLUSIVE' and mismatch['valid']==1
    assert mismatch['pairs'][0]['missing']=='FROZEN_MISMATCH_direction'
    for point in points:
        cut=kit.command(point['id'],'history','show',point['report'],'--at','48','--phase','post')
        hopper=next(c for c in cut['installation']['cells'] if c['block']=='minecraft:hopper')
        assert 'facing='+point['direction'] in hopper['actualState']
        assert hopper['world']==dict(x=172,y=126,z=226)
    players=['connected','virtual','loaded']
    plan={'frozen':[{'id':kind,'trialSeed':851,'windowGt':260} for kind in players],
          'metric':'naturalSpawns','observer':'witness','entity':'minecraft:slime'}
    points=[]
    for kind in players:
        directory=ARCHIVE/('Client'+kind.capitalize())
        client=read(directory/'client.json')
        assert client['connected'] and client['attached']==(kind=='connected')
        assert read(directory/'profile-check.json')['identical']
        points.append({'id':kind,'report':str(directory)})
    people=kit.api('participation','farm_statistics',{'plan':plan,'samples':points})
    assert people['valid']==3
    for row,kind in zip(people['samples'],players,strict=True):
        raw=row['raw']
        assert raw['naturalSpawns']==0 and raw['completedGt']==260
        assert raw['participants'].get('witness')==(None if kind=='loaded' else kind)
        assert raw['afkGt']==raw['participatedGt']==(0 if kind=='loaded' else 260)
    return dict(scan=scan,swapped=mismatch,players=people)


def records(kit):
    parent = ARCHIVE/'Crown/history.rsev'
    copied = kit.root/'warehouse.rsev'
    shutil.copy2(parent, copied)
    cut = kit.command('inventory', 'history', 'show', copied, '--at', '2', '--phase', 'pre')
    original = kit.command('snapshot', 'history','show',parent,'--at','2','--phase','pre')
    source = original['trials'][0]['history']['snapshots'][0]
    moved = cut['trials'][0]['history']['snapshots'][0]
    assert source['saved'] and moved['saved'] and source['available'] and not moved['available']
    assert source['path']==moved['path'] and moved['availabilityReason']=='SNAPSHOT_FILE_MISSING'
    boundary = cut['trials'][0]['history']['boundaries'][0]
    assert sorted(entry['count'] for entry in boundary['inventory']) == [1,5,15]
    assert boundary['lastObservedPositions'][0]['velocity'][1] < 0
    fallback = kit.command('standalone', 'history', 'restore', copied, '--at', '2')
    assert fallback['level'] == 'L1' and fallback['reason'] == 'FROZEN_INPUT_MISSING'
    assert set(fallback['missing']) == {'candidate.rsbp','profile.json','scenario.json'}
    for name,gt in [('restore',None),('branch',2),('diverged',6),('missing',None),('swap',None)]:
        other = ARCHIVE/name/'history.rsev'
        result = kit.command(name, 'history', 'compare', copied, other)
        assert result['identical'] == (gt is None)
        if gt is not None:
            assert result['firstDifference']['gt'] == gt
    parent_id = read(ARCHIVE/'Crown/report.json')['runId']
    for name,mode in [('restore','L3'),('branch','L3'),('diverged','L1'),('missing','L2'),('swap','L2')]:
        branch = read(ARCHIVE/name/'report.json')['branch']
        assert branch['mode'] == mode and branch['parentRunId'] == parent_id
    plan = {'frozen':[{'id':'Mixed'}, {'id':'Partial'}], 'metric':'firstDelivery',
            'item':'minecraft:prismarine_shard'}
    samples = [{'id':slot['id'], 'report':str(ARCHIVE/slot['id'])} for slot in plan['frozen']]
    stock = kit.api('intake', 'farm_statistics', {'plan':plan, 'samples':samples})
    f,p = [row['raw'] for row in stock['samples']]
    assert (f['intake'], f['net'], f['firstDelivery']) == (24, 8, {'minimum':8,'maximum':8})
    assert p['firstDelivery'] == {'minimum':0,'maximum':8}
    roster = [{'id':'NightWatch', 'worldSeed':0, 'trialSeed':851, 'arm':'natural', 'windowGt':260}]
    if (ARCHIVE/'Watch852').exists():
        roster.append({'id':'Watch852','worldSeed':0,'trialSeed':852,'arm':'natural','windowGt':260})
    plan = {'frozen':roster, 'metric':'rate', 'sourceMetric':'firstDelivery', 'requireAfk':True,
            'observer':'witness', 'item':'minecraft:slime_ball', 'entity':'minecraft:slime'}
    samples = [{'id':slot['id'], 'report':str(ARCHIVE/slot['id'])} for slot in roster]
    night = kit.api('natural', 'farm_statistics', {'plan':plan,'samples':samples})
    assert night['valid'] == len(roster)
    for row in night['samples']:
        assert row['raw']['afkGt'] == 260 and row['raw']['participatedGt'] > 0
    assert [r['raw']['naturalSpawns'] for r in night['samples']] == [0,4][:len(roster)]
    for label, expected in [('Sort', 'minecraft:amethyst_shard'), ('WrongSort', 'minecraft:quartz')]:
        end = kit.command(label, 'history','show', ARCHIVE/label, '--at','160','--phase','post')
        inventory = end['trials'][0]['history']['boundaries'][0]['inventory']
        assert next(row for row in inventory if row['holder']=='main@0,0,0#0')['item'] == expected
    events = kit.command('empty', 'history', 'show', ARCHIVE/'NoLoot', '--at','81', '--phase','any')
    facts = events['trials'][0]['history']['facts']
    assert next(f for f in facts if f['kind']=='settled')['drops'] == {}
    cross = kit.command('joint', 'history', 'show', ARCHIVE/'CrossOne', '--at','9', '--phase','any')
    assert cross['trials'][0]['feedback'][0]['outcome'] == 'MATCH'
    return {'stock':stock, 'natural':night, 'checkpoint':boundary,'snapshotFiles':[source,moved],
            'rates':rate_windows(kit),'minecart':carts(kit),'catchment':catchment(kit),
            'boundaries':boundaries(kit),'campaigns':campaigns(kit),'earlier':archived_branches(kit)}


if __name__ == '__main__':
    kit = Kit(parser().parse_args())
    save(kit.root/'readback.json',records(kit))
    print(kit.root)

