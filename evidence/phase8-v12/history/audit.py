"""Check joint histories and frozen statistics through the packaged command line."""
from kit import Kit, parser, save


def move(count=1, to='A', origin='mix', gt=None):
    row = {'kind':'move', 'to':to, 'item':'minecraft:nautilus_shell', 'count':count, 'from':origin}
    if gt is not None:
        row['gt'] = gt
    return row


def shipment(old, new, transfers, checks):
    intake = [{'kind':'initial', 'count':old}, {'kind':'inject', 'count':new, 'batch':'tide'}]
    for event in intake:
        event.update(to='mix', item='minecraft:nautilus_shell')
    return {'events':intake+transfers,
            'queries':[{'id':k, 'batch':'tide', 'targets':list(k)} for k in ('A', 'B', 'AB')],
            'checks':checks}


def count(key='A', n=1, **options):
    return {'query':key, 'op':'==', 'value':n, **options}


def flow(kit):
    total = {'left':{'left':{'query':'A'}, 'op':'+', 'right':{'query':'B'}}, 'op':'==', 'right':1}
    furnace = {'kind':'convert', 'from':'kiln#0', 'to':'kiln#2', 'item':'minecraft:raw_copper',
               'count':1, 'outputItem':'minecraft:copper_ingot', 'outCount':1}
    def smelt(operation):
        return {'events':[{'kind':'inject','item':'minecraft:raw_copper','count':1,'batch':'ore','to':'kiln#0'},
                          operation, {'kind':'move','from':'kiln#2','to':'A#0','item':'minecraft:copper_ingot','count':1}],
                'queries':[{'id':'A','batch':'ore','targets':['A#0']}], 'checks':[count()]}
    cases = {
        'complete': shipment(16, 8, [move(24)], [count(n=8)]),
        'partial': shipment(16, 8, [move(8)], [count(n=8)]),
        'joint': shipment(1, 1, [move(), move(to='B')],
                          [count(), count('B'), count('AB'), {'all':[count(), count('B')]}, total]),
        'serial': shipment(1, 2, [move(), move(), move()], [count(mode='eventually')]),
        'singleSample': shipment(1, 2, [move(gt=2), move(gt=2), move(gt=2)],
                                 [count(mode='eventually'), count(mode='eventually', phase='event')]),
        'contradiction': shipment(1, 2, [move(4)], []),
        'returns': shipment(0, 1, [move(), move(origin='A', to='B'), move(origin='B')],
                            [count(), count('B'), count('AB')]),
        'cooking': smelt({**furnace,'mapping':'inherit'}),
        'missingConversion': smelt(furnace)
    }
    result = {k:kit.api(k, 'logistics_review', v) for k, v in cases.items()}
    assert [r['status'] for r in result.values()] == [
        'PASS', 'INCONCLUSIVE', 'FAIL', 'PASS', 'FAIL', 'ERROR', 'PASS', 'PASS', 'INCONCLUSIVE']
    assert [c['status'] for c in result['joint']['checks']] == [
        'INCONCLUSIVE', 'INCONCLUSIVE', 'PASS', 'FAIL', 'PASS']
    assert [c['status'] for c in result['singleSample']['checks']] == ['FAIL', 'PASS']
    full = result['complete']
    assert (full['queries'][0]['intake'], full['net'], full['queries'][0]['minimum']) == (24, 8, 8)
    uncertain = result['partial']['queries'][0]
    assert (uncertain['minimum'], uncertain['maximum']) == (0, 8)
    limited = shipment(0, 8, [move(8,gt=500)], [count(n=8,mode='eventually',fromGt=0,deadlineGt=1200)])
    limit = result['limit'] = kit.api('limit', 'logistics_review', limited)
    assert limit['status']=='PASS' and limit['checks'][0]['matchedGt']==500
    def cart(sent):
        hold = 'entity:minecart#1'
        stock = [{'kind':'initial', 'to':hold, 'item':'minecraft:nautilus_shell','count':16},
                 {'kind':'drop','batch':'natural','to':hold,'item':'minecraft:nautilus_shell','count':8}]
        return {'events':stock+[move(sent,origin=hold)],
                'queries':[{'id':'A','targets':['A'],'batch':'natural'}], 'checks':[count(n=8)]}
    for n in (24,8):
        label = 'cart'+str(n)
        result[label]=kit.api(label, 'logistics_review', cart(n))
    full,partial = result['cart24'],result['cart8']
    assert (full['net'],full['queries'][0]['intake'],full['queries'][0]['firstDelivery'])==(
            8,24,{'minimum':8,'maximum':8})
    assert partial['queries'][0]['firstDelivery']==partial['queries'][0]['inTransit']=={'minimum':0,'maximum':8}
    first = cart(8)
    first['events'][2].update(batch='natural',count=5)
    first['checks'][0]['value']=5
    ending=result['outbound']=kit.api('outbound','logistics_review',first)
    assert ending['queries'][0]['inTransit']=={'minimum':3,'maximum':3}
    next_window = cart(3)
    next_window['events'][1].update(kind='initial',batch='carry',count=3)
    next_window['events'][2].update(batch='carry')
    next_window['queries'].append({'id':'carry','targets':['A'],'batch':'carry'})
    next_window['checks']=[count(n=0),count('carry',3)]
    arrival=result['carry']=kit.api('carry','logistics_review',next_window)
    assert arrival['status']=='PASS' and arrival['net']==0
    for case,second,status in [('held',False,'PASS'),('additional',True,'FAIL'),('lostCut',False,'INCONCLUSIVE')]:
        observation=shipment(0,2,[move(gt=1)]+([move(gt=2)] if second else []),
                             [count(mode='always',fromGt=0,deadlineGt=4)])
        observation['events'][0]['gt']=observation['events'][1]['gt']=0
        observation['samples']=[dict(gt=gt,seq=2+(gt>=1)+(second and gt>=2),phase='post')
                                for gt in range(5) if gt!=3 or case!='lostCut']
        response=result[case]=kit.api(case,'logistics_review',observation)
        assert response['status']==status
        if second:
            assert response['checks'][0]['firstViolationGt']==2
    return result


def sample(name, value):
    return {'id':name, 'runId':'lab-'+name, 'value':value}


def statistics(kit):
    data = [sample('A1',12), sample('B1',8), sample('A2',[0,20]), sample('B2',12)]
    pairs = [{'id':str(i), 'left':f'A{i}', 'right':f'B{i}'} for i in [1, 2]]
    paired = {'pairs':pairs, 'minimum':1, 'metric':'count', 'threshold':{'op':'>','value':0}}
    single = {'frozen':[{'id':'east'}, {'id':'west'}]}
    zeros = [sample('east', 0), sample('west', 20)]
    cases = {
        'paired': (paired, data),
        'permuted': (paired, data[::-1]),
        'missing': (paired, data[:3]),
        'median': (single, zeros),
        'sameRun': (single, zeros+zeros),
        'conflict': (single, zeros+[sample('west', 49)]),
        'predefinedMinimum': ({**paired,'requireAll':False}, data[:3])
    }
    result = {k:kit.api(k, 'farm_statistics', {'plan':plan, 'samples':rows})
              for k,(plan, rows) in cases.items()}
    assert [x.get('status') for x in result.values()] == [
        'INCONCLUSIVE', 'INCONCLUSIVE', 'INCONCLUSIVE', None, None, 'INCONCLUSIVE', 'PASS']
    assert result['median']['measurementOnly'] and result['sameRun']['measurementOnly']
    assert result['paired']['distribution'] == result['permuted']['distribution']
    assert result['paired']['distribution']['mean'] == {'minimum':-4, 'maximum':6}
    assert result['median']['distribution']['median']['minimum'] == 0
    assert result['sameRun']['valid'] == 2
    def check(label,plan,rows,expected):
        out=result[label]=kit.api(label,'farm_statistics',{'plan':plan,'samples':rows})
        assert out.get('status')==expected,(label,out)
        return out
    three={**paired,'minimum':2,'pairs':pairs+[{'id':'3','left':'A3','right':'B3'}]}
    rows=[sample(k,n) for k,n in zip(('A1','B1','A2','B2','A3','B3'),(10,5,11,3,1,8))]
    all_valid=check('three',three,rows,'PASS')
    assert all_valid['valid']==3 and all_valid['distribution']['mean']=={'minimum':2,'maximum':2}
    check('repeatPair',{**paired,'pairs':[pairs[0],pairs[0]]},[], 'ERROR')
    empty=check('empty',single,[],'INCONCLUSIVE')
    assert empty['distribution']=={'n':0}
    for status in ('ERROR','FAIL'):
        check('missingAnd'+status,paired,[dict(data[0],status=status),data[1]],status)
    seeds=check('seeds',single,[dict(zeros[0],worldSeed=0),dict(zeros[1],worldSeed=42)],None)
    assert set(seeds['worlds'])=={'0','42'} and 'mean' not in seeds['distribution']
    window={'frozen':[{'id':'journey'}],'metric':'rate','threshold':{'op':'>=','value':0},
            'windowGt':72000,'observer':'pilot'}
    trip=[dict(sample('journey',0),windowGt=72000,completedGt=72000,arm='natural',participatedGt=100,
          afkGt=100,participationEvidenceGt=72000,participationPeriods=[
              dict(name='pilot',fromGt=1,toGt=100,status='PARTICIPATED',atStation=True),
              dict(name='pilot',fromGt=101,toGt=72000,status='INELIGIBLE',atStation=False)])]
    allowed=check('journey',window,trip,'PASS')
    assert allowed['distribution']['zeroSamples']==1
    check('unknownParticipation',window,[dict(trip[0],participationEvidenceGt=100)],'INCONCLUSIVE')
    for owner,status in [('site','FAIL'),('machine','FAIL'),('script','ERROR')]:
        commitment=dict(window,requireAfk=True,requireParticipation=True,responsibility=owner)
        issue=check('promised-'+owner,commitment,trip,status)['samples'][0]['raw']
        assert issue['value']==0 and issue['windowGt']==72000
        assert issue['condition']['machineViolation']==(owner=='machine')
        assert issue['condition']['periods']==trip[0]['participationPeriods'][1:]
    return result


if __name__ == '__main__':
    kit = Kit(parser().parse_args())
    save(kit.root/'audit.json', {'histories':flow(kit), 'statistics':statistics(kit)})
    print(kit.root)
