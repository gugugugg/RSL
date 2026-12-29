"""A frozen two-direction, two-load campaign on an independently supplied copy of a world."""
from kit import Kit, read, save, parser
from native import execute, read_observations
from pathlib import Path
import shutil


def roster():
    frozen = [{'id':f'{direction}{units}', 'direction':direction, 'ordinal':order,
               'trialSeed':340+order, 'windowGt':48}
              for order,units in enumerate((2,4)) for direction in ('east','west')]
    pairs = [{'id':f'load{n}', 'left':f'east{n}', 'right':f'west{n}'} for n in (2,4)]
    return {'frozen':frozen,'metric':'rate','sourceMetric':'firstDelivery',
            'orientation':{'part':'main','local':{'x':0,'y':0,'z':0},'property':'facing'},
            'item':'minecraft:copper_ingot','windowGt':48,'compareBy':['direction'],
            'threshold':{'op':'==','value':0},'pairs':pairs}


def aggregate(k, plan, runs):
    samples = []
    for slot,r in zip(plan['frozen'],runs,strict=True):
        row = {key:slot[key] for key in ('id','direction','ordinal')}
        samples.append(dict(row,report=r['report']))
    result = k.api('scan','farm_statistics',{'plan':plan,'samples':samples})
    assert result['status']=='PASS' and result['valid']==2
    for slot,r,point in zip(plan['frozen'],runs,result['samples'],strict=True):
        raw = read_observations(r)
        history = raw['trials'][0]['history']
        count = (2,4)[slot['ordinal']]
        assert history['completedGt']==48 and history['trialSeed']==slot['trialSeed']
        assert history['wallMillis']>0 and not history['gaps']
        assert point['measurement']=={'minimum':count*1500,'maximum':count*1500}
        assert slot['direction'] in str(raw['cells'])
    assert len({p['raw']['siteRevision'] for p in result['samples']})==1
    return result


def main():
    args = parser()
    args.add_argument('--world', type=Path, required=True, help='completed, closed test world with level.dat')
    options = args.parse_args()
    k = Kit(options)
    src = options.world.resolve()
    assert (src/'level.dat').is_file()
    shutil.copytree(src,k.project('winch')/'quarry')
    plan = roster()
    save(k.root/'plan.json',plan)
    runs = []
    for slot in plan['frozen']:
        params = {'side':1 if slot['direction']=='east' else -1, 'units':(2,4)[slot['ordinal']],
                  'series':slot['trialSeed']}
        runs.append(execute(k,'winch','Dispatch',slot['id'],params))
    aggregate(k,plan,runs)


if __name__=='__main__':
    main()
