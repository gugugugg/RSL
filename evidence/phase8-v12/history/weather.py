"""Repeat Crown once without setting weather. Preserve the level selected by the engine."""
from pathlib import Path
from kit import Kit, parser, save
from native import execute


def main():
    kit = Kit(parser().parse_args())
    source = execute(kit,'quay','Crown')
    parent = Path(source['report']).parent
    assert source['status']=='PASS' and (parent/'history/0/pre-2.rssp').is_file()
    kit.command('show','history','show',parent,'--at','2',project='quay')
    child = kit.command('restore','history','restore',parent,'--at','2',project='quay',native=True)
    res = kit.command('compare-restore','history','compare',parent,child['report'],project='quay')
    b = child['branch']
    assert child['status']=='PASS' and res['identical'] and b['comparison']=='MATCH'
    assert b['mode'] in ('L2','L3') and (b['mode']=='L3')==b['checkpoint']['applied']
    if b['mode']=='L2':
        assert 'weather' in b['reason']
    save(kit.root/'summary.json', {'parent':source['runId'], 'child':child['runId'],
          'level':b['mode'], 'applied':b['checkpoint']['applied'], 'reason':b.get('reason')})


if __name__=='__main__':
    main()

