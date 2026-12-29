"""Read native records side by side without recompiling, changing or launching their worlds."""
import argparse
import json
from pathlib import Path
from zipfile import ZipFile

base = Path(__file__).resolve().parent
parser = argparse.ArgumentParser()
parser.add_argument('--out', type=Path, required=True)
parser.add_argument('--records', type=Path, default=base/'records.zip')
parser.add_argument('--groups', nargs='+', help='Selected keys from audit.json, default all groups')
args = parser.parse_args()
results = {}


def audit(label, ids):
    def run(check):
        if args.groups and label not in args.groups:
            return
        names = ids.split()
        if absent := [n for n in names if n not in summary]:
            results[label] = {'missing':absent}
            return
        results[label] = {'runs':names, 'observed':check(*names)}
    return run


def require(condition, details):
    if not condition:
        raise ValueError(details)


def data(name, file='observations.json'):
    return json.loads(records.read(f'runs/{name}/{file}'))


def sequence(rows, key):
    return [row[key] for row in rows]


with ZipFile(args.records) as records:
    fresh = 'summary.json' in records.namelist()
    summary = {row['id']: row for row in json.loads(records.read('summary.json') if fresh else (base/'summary.json').read_bytes())}
    @audit('handsAndChunks','hands01 hands02')
    def hands(blocked, released):
        for name in (blocked,released):
            raw=data(name)
            clicks=[v for v in raw['players'] if v['action']=='use']
            require(sequence(clicks,'name')==['willow','fir'] and sequence(clicks,'selectedSlot')==[2,4],clicks)
            require([v['handBefore']['id'] for v in clicks]==['minecraft:honeycomb','minecraft:iron_axe'],clicks)
            require(all(v['consumed'] for v in clicks) and 'waxed_copper_block' in clicks[0]['after']
                    and 'weathered_copper' in clicks[1]['after'], clicks)
        unticketed=data(blocked)['chunkCommands'][0]
        require(not unticketed['forced'] and 'effectiveGt' not in unticketed and 'entityTickingGt' in unticketed,unticketed)
        changes=data(released)['chunkCommands']
        require([r['request']['x'] for r in changes]==[10,7,8,9,10],changes)
        earlier,later=changes[0],changes[-1]
        require(earlier['gt']<earlier['entityTickingGt']<earlier['effectiveGt'] and
                later['gt']<=later['effectiveGt']<=later['blockTickingGt']<=later['entityTickingGt'],changes)
        require(data(released,'report.json')['status']=='PASS',released)
        return dict(used=[v['handBefore']['id'] for v in clicks],
                    request=earlier['gt'],entityStopped=earlier['entityTickingGt'],unloaded=earlier['effectiveGt'],
                    reloaded=later['effectiveGt'],entityResumed=later['entityTickingGt'])

    @audit('teardownIsolation','fault01 clean01')
    def teardown(failed, normal):
        raw, control = data(failed), data(normal)
        require(raw['spatialSamples']==control['spatialSamples'] and raw['trials'][0]['samples']==control['trials'][0]['samples'],failed)
        require(raw['teardown'][-1]['complete'] is False and not control['teardown'],failed)
        for name in (failed,normal):
            report=data(name,'report.json')
            require(report['complete'] and report['status']=='PASS' and sequence(report['checks'],'status')==['PASS'],name)
        cleanup=data(failed,'report.json')['teardown'][0]
        require(cleanup['status']=='ERROR' and cleanup['diagnostics'][0]['code']=='TEARDOWN_FAILED',cleanup)
        return {'sameSpatialSamples':len(raw['spatialSamples']),'body':'PASS','cleanup':cleanup}

    @audit('actualWindows','clocks01')
    def windows(name):
        trial=data(name)['trials'][0]
        report=data(name,'report.json')
        feedback=[(v['fromGt'],v['gt']) for v in trial['feedback']]
        require(feedback==[(0,3),(6,14),(17,21),(21,21)],feedback)
        readings=[(v['gt'],v['value']) for v in report['metrics']]
        require(readings==[(5,True),(16,False),(17,False),(21,False),(21,False),(23,False),(23,False)],readings)
        outputs=[(v['gt'],v['port'],v['requested']) for v in trial['driveReadbacks']]
        require(outputs==[(0,'echo',0),(4,'line',15),(4,'echo',15),(15,'line',0),(22,'line',15),(23,'line',0),(26,'line',15)],outputs)
        require(all(v['status']=='APPLIED' for v in trial['driveReadbacks']),outputs)
        return {'waits':feedback,'drives':outputs,'reports':readings}

    @audit('rateCut','rates02')
    def rates(name):
        first,last,gap=data(name,'report.json')['metrics']
        for observed,target in ((first,1),(last,0)):
            window=observed['window']
            require((window['fromGt'],window['toGt'],window['phase'],window['windowGt'])==(4,7,'pre',3),window)
            require(observed['value']==target*72000/3 and observed['queries'][0]['firstDelivery']=={'minimum':target,'maximum':target},observed)
        require(gap['reason']=='ZERO_OBSERVATION_WINDOW' and 'value' not in gap,gap)
        return {'window':first['window'],'rates':[first['value'],last['value']],'empty':gap['reason']}

    @audit('coverageIdentity','measure01 cover01')
    def measurement(single, required):
        a,b=[data(n,'report.json') for n in (single,required)]
        require(a['measurementOnly'] and a.get('status') is None and a['metrics'][0]['value']==0,a)
        require(not b['measurementOnly'] and b['status']=='INCONCLUSIVE' and b['uncovered'][0]['tag']=='paper-collected',b)
        return {'quantity':a['metrics'][0]['value'],'required':b['status'],'tag':b['uncovered'][0]['tag']}

    @audit('pairedStations','west01 east01')
    def stations(west,east):
        require(records.read('runs/'+west+'/candidate.rsbp')==records.read('runs/'+east+'/candidate.rsbp'),'different candidate')
        values=[]
        for name in (west,east):
            raw=data(name)
            history=raw['trials'][0]['history']
            require(raw['seed']==0 and history['trialSeed']==340 and raw['trials'][0]['duration']==48,name)
            metric=data(name,'report.json')['metrics'][0]
            values.append({'mount':raw['mounts']['main'],'delivery':metric['queries'][0]['firstDelivery']['minimum'],'rate':metric['value']})
        require(sequence(values,'delivery')==[0,2],values)
        return values

    @audit('initialAndAdjacent','phases01')
    def adjacent(name):
        raw = data(name)
        trial = raw['trials'][0]
        report = data(name,'report.json')
        zero = [p['values']['inB'] for p in trial['samples'] if p['gt']==0]
        require(trial['warmup']==2 and trial['setupSamples'][-1]['values']['inB']==15 and zero==[15,0],zero)
        reads = [(m['gt'],m['value']) for m in report['metrics']]
        require(reads[:2]==[(0,False),(0,False)],reads)
        seq = next(c['matchedSeq'] for c in report['checks'] if any(q['kind']=='atEvent' for q in c.get('queries',[])))
        event = trial['events'][seq-1]
        require(event['stage']=='timeline' and event['gt']==0 and event['afterValues']['inB']==15,event)
        drives = [(r['gt'],r['requested']) for r in trial['driveReadbacks'] if r['stage']=='timeline' and r['port']=='inB']
        require(drives[-2:]==[(1,15),(4,0)],drives)
        return {'prePost':zero,'adjacentHighSeq':seq,'reports':reads,'requests':drives}

    @audit('singleRise','flanks01')
    def flanks(name):
        trial = data(name)['trials'][0]
        require(all(p['values']['tapA']==p['values']['tapB'] for p in trial['samples']),name)
        levels = {}
        for port in ('tapA','tapB'):
            events = [e for e in trial['events'] if e.get('port')==port and e['kind']=='power']
            require(all(e['gt']==8 and e['phase']=='tick' for e in events),events)
            levels[port]=[events[0]['before']]+sequence(events,'after')
        require(levels=={'tapA':[0,15],'tapB':[0,15,0,15]},levels)
        checks=data(name,'report.json')['checks']
        require(sequence(checks,'status')[:2]==['PASS','FAIL'],checks)
        return {'equalSamples':len(trial['samples']),'tick8':levels}

    @audit('spatialEntry','contact01')
    def edges(name):
        t=data(name)['trials'][0]
        h=t['history']
        entered=[e for e in h['facts'] if e['kind']=='entered']
        require(sequence(entered,'gt')==[9,9,19] and sequence(entered,'by')==['point','overlap','point'],entered)
        overlap=entered[1]
        require(overlap['point'][0]==0.8 and overlap['bounds'][::3]==[0.55,1.05],overlap)
        require(entered[2]['before'][1]<93<=entered[2]['point'][1],entered[2])
        arrow=next(e for e in h['facts'] if e.get('alias')=='bolt' and e['kind']=='injected')
        after=next(m for m in h['motion'] if m['at']=='bolt')
        require(arrow['point'][0]<1 and after['position'][0]>=2 and all(e['alias']!='bolt' for e in entered),after)
        require(sum(row['outcome']=='TIMEOUT' for row in t['feedback'])==3,t['feedback'])
        return {'standX':overlap['point'][0],'halfOpenX':overlap['bounds'][::3],'returnedGt':entered[2]['gt'],
                'arrowX':[arrow['point'][0],after['position'][0]]}

    @audit('timedSites','conflict01 offsets01 endsite01 earlysite01')
    def timed(conflict,offset,later,earlier):
        group=data(conflict,'site.json')['conflicts'][0]
        require(len(group['rules'])==3 and all('source' in rule for rule in group['rules']),group)
        separate=data(offset,'site.json')
        require(not separate['conflicts'] and separate['status']=='FAIL',separate)
        decisions=[data(n,'site.json')['status'] for n in (later,earlier)]
        require(decisions==['PASS','FAIL'],decisions)
        entries=data(later)['chunkCommands']
        require(len(entries)==8 and all(row['gt']==4 and row['effectiveGt']>4 for row in entries[:6]),entries)
        require(all(row['gt']==6 and row['gt']<=row['effectiveGt']<=row['entityTickingGt'] for row in entries[6:]),entries)
        return {'intersection':[group['fromGt'],group['untilGt']],'clauses':len(group['rules']),
                'afterMovingLastClause':sequence(separate['chunks'][0]['checks'],'status'),'releaseAtEndAndBefore':decisions,
                'releasedAtGt':entries[0]['effectiveGt'],'activeAgainAtGt':sequence(entries[6:],'entityTickingGt')}

    @audit('decoyLocation','decoy01')
    def decoy(name):
        records=data(name)['portalLinks']
        frame=next(row['to'] for row in records if row['event']=='installed' and row['to']['name']=='landing.gateRight.entry')
        path=[r for r in records if r['event']!='installed']
        require(sequence(path,'event')==['pairing','entered','left','arrived'],path)
        actual=path[-1]['world']
        require(actual==path[0]['selectedPortal'] and actual not in frame['inside'] and len(set(sequence(path,'uuid')))==1,path)
        verdict=data(name,'report.json')
        require(verdict['status']=='FAIL' and 'PORTAL_PAIRING' in sequence(verdict['diagnostics'],'code'),name)
        return {'expected':frame['contact'],'selectedAndReached':actual,'uuid':path[0]['uuid']}

    @audit('fixedPlacement','islands01 islands02')
    def fixed(aligned, shifted):
        require(records.read('runs/'+aligned+'/candidate.rsbp') == records.read('runs/'+shifted+'/candidate.rsbp'), 'different candidate')
        sites = [data(n, 'site.json') for n in (aligned, shifted)]
        actual = [[(row['x'],row['slimeChunk'],len(row['checks'])) for row in s['chunks']] for s in sites]
        require(sequence(sites,'status') == ['PASS','FAIL'],actual)
        require(actual == [[(9,True,1),(10,False,0),(11,True,1)],[(10,False,1),(11,True,1)]],actual)
        return {'sameBlueprintBytes':True,'chunkXSlimeChecks':actual}

    @audit('isolatedWorlds','push01 push02 push03')
    def pistons(*runs):
        rows = []
        for name in runs:
            raw = data(name)
            for trial in raw['trials']:
                points = [p for p in raw['spatialSamples'] if p['trial']==trial['id']]
                def pair(gt, phase):
                    at = {p['pos']['x']:p for p in points if p['gt']==gt and p['phase']==phase}
                    require(at[4]['loaded'] and at[4]['entityTicking'], at[4])
                    return [at[3]['block'],at[4]['entityCounts'].get('minecraft:item',0)]
                acted = bool(trial['driveReadbacks'])
                start, end = pair(0,'pre'), pair(8,'post')
                require(start==['minecraft:air',0] and end==(['minecraft:copper_block',1] if acted else start), (name,start,end))
                require(trial['duration']==8 and trial['warmup']==0, name)
                rows.append(dict(run=name,id=trial['id'],drove=acted,pre0=start,post8=end))
        require(sequence(rows,'drove')==[True,False,False,True,False],rows)
        return rows

    @audit('declaredOrder','north01 south01')
    def actors(*runs):
        outcomes = []
        for name, winner in zip(runs,('north','south')):
            raw = data(name)
            trial = raw['trials'][0]
            takes = trial['slotRequests']
            require(len(raw['cells'])==5, name)
            require(sequence(takes,'gt')==[0,0,0] and sequence(takes,'requestSeq')==sorted(set(sequence(takes,'requestSeq'))), takes)
            require(sequence(takes,'outcome')==['TRANSFERRED','EMPTY','EMPTY'], takes)
            require(takes[0]['name']==winner and takes[-1]['recipient']=='fixture', takes)
            require(sum(p['count'] for p in takes[0]['recipientAfter'] if p['id']=='minecraft:paper')==1,takes[0])
            require(all(p['id']!='minecraft:paper' for p in takes[-1]['after']), takes)
            initial = next(e for e in trial['events'] if e['kind']=='item.initial')
            require(initial['gt']==initial['data']['gt']==0 and initial['data']['phase']=='pre',initial)
            if fresh:
                require(initial['phase']=='tick' and initial['samplePhase']=='pre',initial)
                snapshot = next(e for e in trial['history']['events'] if e['seq']==initial['seq'])
                require((snapshot['gt'],snapshot['phase'])==(0,'pre'),snapshot)
            outcomes.append({'winner':winner,'requests':sequence(takes,'requestSeq'),'initialSeq':initial['seq']})
        return outcomes

    @audit('effectiveWindow','drop01 rejected01')
    def effective(ok, rejected):
        a,b = data(ok,'report.json')['checks']
        require((a['requestGt'],a['effectiveGt'],b['gt'],b['deadlineGt'],b['evaluatedGt'])==(0,9,9,14,14), (a,b))
        failure = data(rejected,'report.json')
        require(sequence(failure['diagnostics'],'code')==['INPUT_NOT_EFFECTIVE'] and len(failure['unexecuted'])==2,failure['diagnostics'])
        return {'requested':a['requestGt'],'effective':a['effectiveGt'],'deadline':b['deadlineGt'],'dependentStepsSkipped':len(failure['unexecuted'])}

    @audit('eventCursor','passage02')
    def events(name):
        trial = data(name)['trials'][0]
        rows = trial['feedback']
        require(rows[0]['gt']==rows[1]['gt'] and rows[0]['matchedSeq']<rows[1]['matchedSeq'], rows[:2])
        require(trial['evaluations'][0]['value'] is True,trial['evaluations'])
        require(rows[2]['matchedSeq']==rows[3]['matchedSeq'] and rows[2]['gt']<rows[6]['gt'], rows[2:7])
        require(rows[7]['outcome']==rows[-1]['outcome']=='TIMEOUT' and rows[7]['eventStartGt']==rows[6]['gt'], rows[6:])
        return [[row['gt'],row['outcome'],row.get('matchedSeq')] for row in rows]

    @audit('layers','shift01')
    def layering(name):
        raw=data(name)
        people={r['name']:r for r in raw['players'] if r['action']=='attach'}
        require(people['guide']['position']==[26.5,92,41.5] and all(v['mode']=='creative' for v in people.values()), people)
        require(not raw['site']['rules']['spawnMobs'],raw['site']['rules'])
        return {key:[v['mode'],v['position']] for key,v in people.items()}

    @audit('boundSlots','rack01 rack02')
    def bins(*runs):
        positions=[]
        for name in runs:
            rows=data(name)['injections']
            require(sequence(rows,'slot')==[4,4,3] and sequence(rows,'count')==[4,2,1],rows)
            require(rows[0]['world']==rows[1]['world'] and rows[2]['entityName']=='cart' and rows[2]['holderUUID'],rows)
            positions.append(rows[0]['world'])
        require(positions[1]['x']-positions[0]['x']==4 and len({data(n,'report.json')['specId'] for n in runs})==1,positions)
        return positions

    @audit('temporarySupport','temporary01 permanent01')
    def support(*runs):
        trials=[data(n)['trials'][0] for n in runs]
        mounts=[trial['supportFixtures'][0] for trial in trials]
        require(sequence(mounts,'status')==['RESTORED','RETAINED'] and sequence(mounts,'canSurviveAfter')==[False,True], mounts)
        require(all(m['before']==m['after'] for m in mounts),mounts)
        samples=[[(p['gt'],p['phase'],p['values']) for p in trial['samples']] for trial in trials]
        require(samples[0]==samples[1],samples)
        return [{'at':m['world'],'status':m['status'],'survivedRemoval':m['canSurviveAfter']} for m in mounts]

    @audit('siteCases','unknown01 assumed01 moved01')
    def assumptions(*runs):
        baseSite,covered,other = [data(n,'site.json') for n in runs]
        require(all(s['status']=='UNKNOWN' for s in (baseSite,covered,other)), 'original site changed')
        a,b = (s['assumptionCase'] for s in (covered,other))
        require(a['applied']==b['unmatched']==[baseSite['unknown'][0]['id']] and a['status']=='PASS' and b['status']=='UNKNOWN', (a,b))
        require(a['id']!=b['id'], 'location did not affect the case')
        return [a,b]

    @audit('portalIdentity','bothways01')
    def portal(name):
        raw = data(name)
        require(len(set(raw['dimensions'].values()))==2 and raw['mounts']['dispatch']==raw['mounts']['landing'],raw['mounts'])
        commands=raw['chunkCommands']
        require(len(commands)==4 and sequence(commands,'forced')==[False,False,True,True],commands)
        require(len(set(sequence(commands[:2],'dimension')))==2
                and sequence(commands[:2],'dimension')==sequence(commands[2:],'dimension'),commands)
        require(all(r['effectiveGt']>r['gt'] for r in commands[:2]),commands)
        require(all(r['entityTickingGt']>=r['effectiveGt'] for r in commands[2:]),commands)
        unloaded=max(sequence(commands[:2],'effectiveGt'))
        resumed=max(sequence(commands[2:],'entityTickingGt'))
        require(sequence(commands[2:],'gt')==[unloaded+1]*2,commands)
        require(sequence(raw['injections'],'gt')==[4,resumed+1,resumed+1],raw['injections'])
        require(len(set(sequence(raw['injections'],'uuid')))==3,raw['injections'])
        require(all(all(k in chunk for k in ('loaded','blockTicking','entityTicking')) for row in raw['chunkActivity'] for chunk in row['chunks']),name)
        output=[]
        for cargo in raw['injections']:
            rows=[p for p in raw['portalLinks'] if p.get('uuid')==cargo['uuid']]
            require(sequence(rows,'event')==['pairing','entered','left','arrived'] and rows[-1]['status']=='PASS',rows)
            transfer = next(t for t in raw['transfers'] if t['uuid']==cargo['uuid'])
            a,b = transfer['before'],transfer['after']
            require(a['uuid']==b['uuid']==cargo['uuid'] and a['dimension']!=b['dimension'],transfer)
            require(a['dimension']==cargo['dimension'] and transfer['gt']==rows[-1]['gt']>cargo['gt'],transfer)
            output.append({'count':cargo['count'],'gt':sequence(rows,'gt'),'uuid':cargo['uuid'],'from':a['dimension'],'to':b['dimension']})
        require(sequence(output,'count')==[3,5,7],output)
        require(output[0]['from']==output[2]['from']==output[1]['to'],output)
        return output

    @audit('longWindow','day01')
    def long_window(name):
        raw = data(name)
        report=data(name,'report.json')
        trial=raw['trials'][0]
        ids=('runId','designId','fixtureId','profileId','specId')
        require(all(report[k]==raw['candidateId' if k=='fixtureId' and k not in raw else k] for k in ids),ids)
        require(report['measurementOnly'] and report.get('status') is None,report.get('status'))
        require(raw['advancedGt']==73200 and len(trial['samples'])==146402,raw['advancedGt'])
        for i,s in enumerate(trial['samples']):
            require((s['gt'],s['phase'])==(i//2-1200,('pre','post')[i%2]),s)
        return {'ids':{k:report[k] for k in ids},'boundaries':len(trial['samples']),'usage':raw['tickUsage']}

if args.groups and (unknown := set(args.groups)-set(results)):
    parser.error('Unknown groups '+str(sorted(unknown)))
args.out.parent.mkdir(parents=True,exist_ok=True)
args.out.write_text(json.dumps(results,ensure_ascii=False,indent=2)+'\n','utf-8')
print('Verified',', '.join(k for k,r in results.items() if 'observed' in r))
if pending := [k for k,r in results.items() if 'missing' in r]:
    print('Missing',pending)
    raise SystemExit(1)
