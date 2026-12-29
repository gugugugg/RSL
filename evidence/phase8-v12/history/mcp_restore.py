"""Run a fresh Crown and use MCP for recovery, a same-cut fork and one incomplete snapshot."""
from pathlib import Path
import os
import sys
import time

from kit import Kit, parser, read, save
from native import execute


def complete(client, project, job):
    key = job['jobId']
    while not client.job_status(key, project=project)['done']:
        time.sleep(0.5)
    final = client.job_result(key, project=project)
    if 'result' not in final:
        raise RuntimeError(final)
    return final['result']


def reproduce(kit):
    project = kit.project('quay')
    path = project/'src/pier.rsl'
    site = 'environment Dock {'
    text = path.read_text(encoding='utf8')
    assert text.count(site) == 1
    path.write_text(text.replace(site, site+'''
    weather = "clear"
    weatherCycle = false
    time = 6000
    daylightCycle = false'''), encoding='utf8')
    base = execute(kit, 'quay', 'Crown')
    assert base['status'] == 'PASS'
    parent = base['runId']
    directory = Path(base['report']).parent
    snapshot = read(directory/'history/0/pre-2.rssp')
    world = snapshot['worlds']['main']
    assert len(world['entities']) == 1 and world['entities'][0]['type'] == 'minecraft:item'
    ticks = world.pop('blockTicks')
    assert [t['remaining'] for t in ticks] == [4, 4] and ticks[0]['order'] < ticks[1]['order']
    save(kit.root/'missing.rssp', snapshot)
    os.environ.update(kit.env)
    sys.path.insert(0, str(kit.release/'sdk/python'))
    from rsl import Client
    runs = {parent}
    summary = {'parent':parent, 'at':2, 'phase':'pre', 'ticks':ticks, 'children':[]}
    with Client(cwd=kit.root, mcp=True) as client:
        cut = client.history_show(parent, 2, phase='pre', project=project)
        state = cut['trials'][0]['history']
        assert any(s.get('available') and s['gt'] == 2 for s in state['snapshots'])
        summary['inventory'] = state['boundaries'][0]['inventory']
        assert sorted(s['count'] for s in summary['inventory']) == [1, 5, 15]
        options = dict(project=project, offline=True)
        for case in ('restore', 'branch', 'missing'):
            if case == 'branch':
                job = client.sim_branch(parent, 2, [{'port':'two','value':True}], **options)
            elif case == 'missing':
                job = client.history_restore(parent, 2, snapshot=kit.root/'missing.rssp', **options)
            else:
                job = client.history_restore(parent, 2, **options)
            child = complete(client, project, job)
            save(kit.logs/(case+'.json'), child)
            key = child['runId']
            print(case, key, child.get('status'), child.get('level'), flush=True)
            assert key not in runs
            runs.add(key)
            branch = child['branch']
            assert branch['parentRunId'] == parent and branch['comparison'] == 'MATCH'
            assert child['level'] == ('L2' if case == 'missing' else 'L3')
            assert branch['checkpoint']['applied'] == (case != 'missing')
            before = client.history_compare(parent, key, at=2, trial='default', project=project)
            full = client.history_compare(parent, key, project=project)
            save(kit.logs/('compare-'+case+'.json'), full)
            assert before['identical']
            if case == 'branch':
                change = full['firstDifference']
                assert child['status'] == 'FAIL' and not full['identical']
                assert (change['gt'], change['phase']) == (2, 'action')
            else:
                assert child['status'] == 'PASS' and full['identical']
                assert child['specRevision'] == base['specRevision'] and child['specId'] == base['specId']
            if case == 'missing':
                assert 'blockTicks' in branch['reason']
            summary['children'].append(dict(case=case, runId=key, level=child['level'],
                status=child['status'], samePrefix=before['identical'], sameTrace=full['identical'],
                applied=branch['checkpoint']['applied'], reason=branch.get('reason'),
                firstDifference=full.get('firstDifference')))
            save(kit.root/'summary.json', summary)


if __name__ == '__main__':
    reproduce(Kit(parser().parse_args()))
