"""Use the packaged profile for the two-way portal and independent natural collection trials."""
import shutil

from kit import HERE, Kit, parser, save
from native import catchment, execute, read_observations


def inspect_paths(record):
    observed = read_observations(record)
    anchors = observed['mounts']
    levels = observed['dimensions']
    assert record['status'] == 'PASS' and anchors['dispatch'] == anchors['landing']
    assert levels['dispatch'] != levels['landing']
    portals = observed['portalLinks']
    installed = [row for row in portals if row['event'] == 'installed']
    assert {p['from']['dimension'] for p in installed} == set(levels.values())
    for link in installed:
        assert link['from']['dimension'] != link['to']['dimension']
        assert link['from']['contact'] == link['to']['contact']
        assert link['connection']['using'] == 'PortalLink'
    commands = observed['chunkCommands']
    assert [r['forced'] for r in commands] == [False, False, True, True]
    removed = max(row['effectiveGt'] for row in commands[:2])
    active = max(row['entityTickingGt'] for row in commands[2:])
    assert all(r['effectiveGt'] > r['gt'] for r in commands[:2])
    assert all(r['gt'] == removed+1 for r in commands[2:])
    arrivals = []
    for stack in observed['injections']:
        key = stack['uuid']
        rows = [p for p in portals if p.get('uuid') == key]
        assert [r['event'] for r in rows] == ['pairing','entered','left','arrived']
        actual = next(t for t in observed['transfers'] if t['uuid'] == key)
        before, after = actual['before'], actual['after']
        assert before['uuid'] == after['uuid'] == key
        assert before['dimension'] == stack['dimension'] != after['dimension']
        portal = next(p['to'] for p in installed if p['to']['dimension'] == after['dimension'])
        assert rows[0]['bothFramesActive'] and rows[0]['selectedPortal'] in portal['inside']
        assert after['world'] == rows[-1]['world'] and after['world'] in portal['inside']
        assert rows[-1]['dimension'] == after['dimension']
        assert rows[-1]['status'] == 'PASS' and actual['gt'] == rows[-1]['gt'] > stack['gt']
        arrivals.append(dict(uuid=key, item=stack['id'], count=stack['count'], selected=rows[0]['selectedPortal'],
                             injected=stack['gt'], arrived=actual['gt'], before=before, after=after))
    assert [r['count'] for r in arrivals] == [3,5,7]
    assert [r['injected'] for r in arrivals] == [4,active+1,active+1]
    assert len({r['uuid'] for r in arrivals}) == 3
    assert arrivals[1]['after']['dimension'] == arrivals[2]['before']['dimension']
    return dict(runId=record['runId'], mounts=anchors, dimensions=levels, installed=installed,
                chunks=commands, unloaded=removed, resumed=active, arrivals=arrivals)


def main():
    kit = Kit(parser().parse_args())
    project = kit.root/'returning'
    shutil.copytree(HERE.parent/'native/projects/returning', project)
    template = kit.release/'examples/validation'
    shutil.copy2(template/'rsl.lock', project/'rsl.lock')
    (project/'profiles').mkdir()
    shutil.copy2(template/'profiles/lab-fabric.json', project/'profiles/lab-fabric.json')
    relay = execute(kit, 'returning', 'BothWays')
    summary = {'portal':inspect_paths(relay)}
    save(kit.root/'summary.json', summary)
    runs = catchment(kit)
    summary['catchment'] = [r['runId'] for r in runs]
    save(kit.root/'summary.json', summary)


if __name__ == '__main__':
    main()
