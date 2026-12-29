"""Exercise frozen source projects, engine runs, recovery and reporting in a new directory."""
from pathlib import Path
import json
import shutil
from kit import Kit, parser, read, save

NATURAL = [{'id':'watch-851', 'arm':'natural', 'worldSeed':0, 'trialSeed':851, 'windowGt':260},
           {'id':'watch-852', 'arm':'natural', 'worldSeed':0, 'trialSeed':852, 'windowGt':260}]
NIGHT_PLAN = {'frozen':NATURAL, 'metric':'rate', 'sourceMetric':'firstDelivery',
              'item':'minecraft:slime_ball', 'entity':'minecraft:slime', 'observer':'witness',
              'requireAfk':True, 'windowGt':260}
CONTROLLED = ('Mixed', 'Partial', 'CrossOne', 'WrongBin', 'Sort', 'WrongSort', 'NoLoot', 'InitialInside')
SECTIONS = ('intake', 'sort', 'cooking', 'drops', 'split', 'natural', 'recovery', 'uncertain', 'minecart',
            'transfer','harvest','catchment','warehouse')


def execute(kit, project, test, label=None, parameters=None):
    key = label or test
    extra = ['--testParameters', json.dumps(parameters)] if parameters else []
    if test == 'Crown':
        extra += ['--checkpoints','[2]']
    def launch(title):
        candidate = kit.compile(project, test, title, parameters)
        return kit.command(title, 'test', test, '--blueprint', candidate, '--offline', *extra,
                           native=True, project=project)
    result = launch(key)
    if result.get('code') == 'RECOMPILE_REQUIRED':
        path = Path(result['message'].split('] ', 1)[1])
        if path.name != 'active-profile.json' or not path.resolve().is_relative_to(kit.project(project)):
            raise ValueError(path)
        shutil.copy2(path, kit.project(project)/'profiles/lab-fabric.json')
        result = launch(key+'-active')
    if not result.get('report'):
        raise RuntimeError(result)
    return result


def read_observations(report):
    return read(Path(report['report']).with_name('observations.json'))


def feedback(report):
    return read_observations(report)['trials'][0]


def intake(kit):
    full, partial, serial, wrong = [execute(kit, 'quay', name) for name in CONTROLLED[:4]]
    assert [x['status'] for x in (full,partial,serial,wrong)] == ['PASS','INCONCLUSIVE','PASS','FAIL']
    plan = {'metric':'firstDelivery', 'item':'minecraft:prismarine_shard',
            'frozen':[{'id':'full'}, {'id':'partial'}]}
    rows = [{'id':'full', 'report':full['report']}, {'id':'partial', 'report':partial['report']}]
    result = kit.api('intake-statistics', 'farm_statistics', {'plan':plan, 'samples':rows})
    f, p = [row['raw'] for row in result['samples']]
    assert (f['intake'], f['net'], f['firstDelivery']) == (24,8,{'minimum':8,'maximum':8})
    assert p['firstDelivery'] == {'minimum':0,'maximum':8}
    assert not feedback(serial)['history']['gaps']
    return [full, partial, serial, wrong]


def sort(kit):
    good, wrong = [execute(kit, 'assay', name) for name in ('Sort','WrongSort')]
    assert good['status'] == 'PASS' and wrong['status'] == 'FAIL'
    return [good,wrong]


def uncertain(kit):
    run=execute(kit,'quay','AmbiguousDrive')
    trace=feedback(run)
    assert trace['feedback'][0]['gt']==9 and trace['feedback'][0]['outcome']=='MATCH'
    assert trace['evaluations'][0]['status']=='INCONCLUSIVE' and not trace['driveReadbacks']
    assert run['status']=='INCONCLUSIVE' and run['unappliedActions'][0]['port']=='release'
    assert run['unappliedActions'][0]['gt']==10
    return [run]


def transfer(kit):
    run=execute(kit,'quay','Transfer')
    trace=feedback(run)
    matched=trace['feedback'][0]
    drive=trace['driveReadbacks'][0]
    assert run['status']=='PASS' and matched['outcome']=='MATCH'
    assert matched['gt']==run['checks'][0]['matchedGt']
    assert drive['gt']==matched['gt']+1 and drive['contact']==15 and drive['port']=='one'
    assert run['checks'][1]['status']=='PASS'
    return [run]


def harvest(kit):
    runs=[execute(kit,'marsh',name) for name in ('Harvest','Enclosed')]
    assert all(r.get('measurementOnly') for r in runs)
    return runs


def catchment(kit):
    plan={'metric':'rate','item':'minecraft:slime_ball','entity':'minecraft:slime','observer':'witness',
          'requireAfk':True,'windowGt':1800,
          'frozen':[{'id':'Catch'+str(s),'trialSeed':s,'worldSeed':0,'windowGt':1800,'arm':'natural'}
                    for s in (852,853)]}
    save(kit.root/'catchment-plan.json',plan)
    runs=[execute(kit,'marsh','Catchment',slot['id'],{'series':slot['trialSeed']}) for slot in plan['frozen']]
    samples=[{'id':slot['id'],'report':r['report']} for slot,r in zip(plan['frozen'],runs,strict=True)]
    stats=kit.api('catchment-statistics','farm_statistics',{'plan':plan,'samples':samples})
    for record,sample in zip(runs,stats['samples'],strict=True):
        h=feedback(record)['history']
        births={e['uuid'] for e in h['facts'] if e['kind']=='naturalSpawn'}
        family=set(births)
        for e in h['facts']:
            if e['kind']=='child' and e['parent'] in family:
                family.add(e['uuid'])
        drops=sum(e['count'] for e in h['events'] if e['kind']=='drop' and e.get('source') in family
                  and e['item']=='minecraft:slime_ball')
        raw=sample['raw']
        assert raw['naturalSpawns']==len(births)
        assert raw['completedGt']==1800 and raw['afkGt']==1800
        print(sample['id'],len(births),len(family),drops,raw.get('firstDelivery'),raw.get('missing'))
        if 'measurement' in sample:
            assert raw['firstDelivery']['maximum']<=drops
    return runs


def warehouse_plan(group, end):
    return {'metric':'firstDelivery', 'group':group, 'item':'minecraft:slime_ball',
            'entity':'minecraft:slime', 'observer':'witness', 'requireAfk':True,
            'frozen':[{'id':f'Sortie{s}', 'worldSeed':0, 'trialSeed':s, 'arm':'natural',
                       'windowGt':end} for s in (852,853)]}


def warehouse_counts(kit, records, plans):
    """Read the same physical cart twice. Verify mass balance from raw hopper moves."""
    for plan in plans:
        group = plan['group']
        samples = [{'id':slot['id'], 'report':r['report']}
                   for slot,r in zip(plan['frozen'],records,strict=True)]
        stats = kit.api(f'warehouse-{group}-statistics','farm_statistics',{'plan':plan,'samples':samples})
        assert stats['valid'] == len(records)
        for record,sample in zip(records,stats['samples'],strict=True):
            ledger = feedback(record)['history']
            check = next(x for x in record['metrics'] if x['group']==group)
            raw = sample['raw']
            window = check['window']
            assert raw['observationWindow']==window and not ledger['gaps']
            scope = [e for e in ledger['events'] if e['seq']<=window['throughSeq']
                     and e['item']=='minecraft:slime_ball']
            initial = scope[0]
            assert initial['kind']=='initial' and initial['count']==16
            cart = initial['to'].split('#')[0]+'#'
            assert cart.startswith('entity:')
            drops = sum(e['count'] for e in scope if e['kind']=='drop')
            moves = [e for e in scope if e['kind']=='move']
            added = sum(e['count'] for e in moves if e['to'].startswith(cart))
            target = check['queries'][0]['targets'][0]+'#'
            intake = sum(e['count'] for e in moves if e['to'].startswith(target))
            delivered = raw['firstDelivery']
            assert raw['intake']==intake and delivered==check['queries'][0]['firstDelivery']
            assert max(0,intake-16)<=delivered['minimum']<=delivered['maximum']<=min(added,intake)
            assert raw['generated']==drops and raw['initial']==16
            print(sample['id'], window['toGt'], 'drops', drops, 'cart', added,
                  'intake', intake, 'new', delivered, 'in transit', raw['inTransit'])


def warehouse(kit):
    plans = [warehouse_plan(0,6966),warehouse_plan(2,7200)]
    save(kit.root/'warehouse-plan.json',plans)
    records = [execute(kit,'marsh','Sortie',slot['id'],{'series':slot['trialSeed']})
               for slot in plans[0]['frozen']]
    warehouse_counts(kit,records,plans)
    return records


def minecart(kit):
    records = [execute(kit,'quay',name) for name in ('Manifest','Truncated')]
    assert [r['status'] for r in records]==['PASS','INCONCLUSIVE']
    for record in records:
        ledger = feedback(record)['history']
        assert not ledger['gaps']
        first,added=ledger['events'][:2]
        assert first['kind']=='initial' and first['count']==16
        assert first['to']==added['to'] and first['to'].startswith('entity:') and first['to'].endswith('#0')
        assert added['kind']=='inject' and added['count']==8 and added['batch']=='envelope'
    plan={'item':'minecraft:paper','metric':'firstDelivery','frozen':[{'id':'full'},{'id':'some'}]}
    samples=[{'id':slot['id'],'report':r['report']} for slot,r in zip(plan['frozen'],records)]
    result=kit.api('cart-amounts','farm_statistics',{'plan':plan,'samples':samples})
    full,some=[r['raw'] for r in result['samples']]
    assert result['valid']==2
    assert (full['intake'],full['net'],full['firstDelivery'])==(24,8,{'minimum':8,'maximum':8})
    assert some['intake']==8 and some['firstDelivery']=={'minimum':0,'maximum':8}
    return records


def cooking(kit):
    trial = execute(kit, 'foundry', 'Copper')
    assert trial['status'] == 'PASS'
    ledger = feedback(trial)['history']
    assert not ledger['gaps']
    consumed = [e for e in ledger['events'] if e['kind'] == 'consume' and e['item'] == 'minecraft:coal']
    converted = [e for e in ledger['events'] if e['kind'] == 'convert' and
                 e['item'] == 'minecraft:raw_copper' and e['outputItem'] == 'minecraft:copper_ingot']
    assert sum(e['count'] for e in consumed) == 1 and sum(e['outCount'] for e in converted) == 2
    return [trial]


def drops(kit):
    empty = execute(kit, 'kiln', 'NoLoot')
    inside = execute(kit, 'kiln', 'InitialInside')
    assert empty['status'] == 'INCONCLUSIVE' and empty['uncovered']
    assert inside['status'] == 'FAIL'
    result = [empty,inside]
    for name, verdict in (('Live','PASS'), ('LiveWrong','FAIL')):
        trials = [execute(kit, 'kiln', name, name+'-'+str(i)) for i in [1,2,3]]
        result.extend(trials)
        covered = 0
        for run in trials:
            facts = feedback(run)['history']['facts']
            settled = next(f for f in facts if f['kind'] == 'settled')
            if settled['drops'].get('minecraft:slime_ball',0) > 0:
                assert run['status'] == verdict
                covered += 1
            else:
                assert run['status'] == 'INCONCLUSIVE' and run['uncovered']
        assert covered > 0, 'No slime ball from any trial of '+name
    return result


def split(kit):
    run = execute(kit,'kiln','Split')
    facts = feedback(run)['history']['facts']
    parent = next(f['uuid'] for f in facts if f['kind']=='injected')
    children = [f['uuid'] for f in facts if f['kind']=='child' and f['parent']==parent]
    assert run['status']=='PASS' and len(children)>=2 and len(set(children+[parent]))==len(children)+1
    settled = [f for f in facts if f['kind']=='settled' and f['uuid'] in children]
    assert settled and all(f['batch']==f['uuid'] and f['batch']!='family' for f in settled)
    return [run]


def natural(kit):
    save(kit.root/'natural-plan.json', NIGHT_PLAN)
    records = [execute(kit, 'marsh', 'NightWatch', slot['id'], {'series':slot['trialSeed']})
               for slot in NIGHT_PLAN['frozen']]
    rows = [{'id':slot['id'], 'report':record['report']}
            for slot, record in zip(NIGHT_PLAN['frozen'], records)]
    result = kit.api('natural-statistics', 'farm_statistics', {'plan':NIGHT_PLAN,'samples':rows})
    assert result['valid'] == len(rows)
    for sample in result['samples']:
        arm = sample['raw']
        assert arm['afkGt'] == 260 and arm['participatedGt'] > 0
    no_player = execute(kit, 'marsh', 'Loaded')
    assert not read_observations(no_player)['playerParticipation']
    assert not any(f['kind']=='naturalSpawn' for f in feedback(no_player)['history']['facts'])
    return records+[no_player]


def recovery(kit):
    source = execute(kit, 'quay', 'Crown')
    parent = Path(source['report']).parent
    checkpoint = parent/'history/0/pre-2.rssp'
    assert source['status'] == 'PASS' and checkpoint.is_file()
    kit.command('show', 'history', 'show', parent, '--at', '2', project='quay')
    results = [source]
    for case in ('restore','branch','missing','swap'):
        op = 'branch' if case == 'branch' else 'restore'
        args = ['history',op,parent,'--at','2']
        if case == 'branch':
            args += ['--inputs', '[{"port":"two","value":true}]']
        if case in ('missing','swap'):
            copy = read(checkpoint)
            world = copy['worlds']['main']
            if case == 'missing':
                del world['blockTicks']
            else:
                first,second = world['blockTicks']
                first['order'],second['order'] = second['order'],first['order']
                world['blockTicks'].reverse()
            name = kit.root/(case+'.rssp')
            save(name, copy)
            args += ['--snapshot',name]
        child = kit.command(case, *args, project='quay', native=True)
        comparison = kit.command('compare-'+case,'history','compare',parent,child['report'],project='quay')
        assert child['level'] == ('L2' if case in ('missing','swap') else 'L3')
        assert child['branch']['comparison'] == 'MATCH'
        if case == 'branch':
            assert child['status'] == 'FAIL' and comparison['firstDifference']['gt'] == 2
        else:
            assert child['status'] == 'PASS' and comparison['identical']
        if case == 'missing':
            assert 'blockTicks' in child['branch']['reason']
        if case == 'swap':
            assert child['snapshotAttempt']['branch']['evidence']['firstDifference']['gt'] == 6
        results.append(child)
    return results


if __name__ == '__main__':
    options = parser()
    options.add_argument('--sections', nargs='+', choices=SECTIONS, default=SECTIONS)
    args = options.parse_args()
    kit = Kit(args)
    summary = {}
    for section in args.sections:
        runs = globals()[section](kit)
        summary[section] = [{field:r.get(field) for field in ('runId','report','status','level','measurementOnly')}
                            for r in runs]
        save(kit.root/'summary.json', summary)
    print(kit.root)

