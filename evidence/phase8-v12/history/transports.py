"""Use the distribution's own Python client over both local protocols."""
from kit import HERE, Kit, parser, save
from audit import count, move, shipment
import os
import sys
import time


def exercise(kit):
    os.environ.update(kit.env)
    sys.path.insert(0, str(kit.release/'sdk/python'))
    from rsl import Client
    archive = HERE/'records'
    base = archive/'Crown/history.rsev'
    request = shipment(1,1,[move(), move(to='B')],[count(), count('B'), {'all':[count(),count('B')]}])
    plan = {'frozen':[{'id':'Mixed'},{'id':'Partial'}], 'metric':'firstDelivery',
            'item':'minecraft:prismarine_shard'}
    samples = [{'id':slot['id'], 'report':str(archive/slot['id'])} for slot in plan['frozen']]
    summaries = []
    for mcp in (False, True):
        name = 'mcp' if mcp else 'serve'
        with Client(cwd=kit.root, mcp=mcp, journal=kit.logs/(name+'.jsonl')) as client:
            cut = client.history_show(base,2,phase='pre',trial='default')
            same = client.history_compare(base,archive/'restore/history.rsev')
            diff = client.history_compare(base,archive/'diverged/history.rsev')
            prefix = client.history_compare(base,archive/'branch/history.rsev',at=2,trial='default')
            ordered = client.history_compare(base,archive/'diverged/history.rsev',at=6,trial='default')
            fallback = client.history_restore(base,2,offline=True)
            ledger = client.logistics_review(**request)
            stats = client.farm_statistics(plan,samples)
            if 'jobId' in fallback and 'level' not in fallback:
                job = fallback['jobId']
                while not client.job_status(job)['done']:
                    time.sleep(0.2)
                fallback = client.job_result(job)['result']
        result = {'counts':sorted(slot['count'] for slot in
                                  cut['trials'][0]['history']['boundaries'][0]['inventory']),
                  'same':same['identical'], 'divergeGt':diff['firstDifference']['gt'],
                  'prefixAgrees':prefix['identical'], 'ordered':ordered['firstDifference']['phase'],
                  'recovery':fallback['level'], 'missing':fallback['missing'],
                  'checks':[c['status'] for c in ledger['checks']],
                  'valid':stats['valid'], 'mean':stats['distribution']['mean']}
        assert result['counts'] == [1,5,15] and result['same'] and result['divergeGt'] == 6
        assert result['prefixAgrees'] and result['ordered']=='tick'
        assert result['recovery'] == 'L1' and result['missing']
        assert result['checks'] == ['INCONCLUSIVE','INCONCLUSIVE','FAIL']
        assert result['valid'] == 2 and result['mean'] == {'minimum':4,'maximum':8}
        summaries.append(result)
        print(name, result)
    assert summaries[0] == summaries[1]
    save(kit.root/'transports.json', summaries)


if __name__ == '__main__':
    exercise(Kit(parser().parse_args()))

