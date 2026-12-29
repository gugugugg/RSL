"""Run the recovery variants with explicit weather and frozen time in a new project copy."""
from kit import Kit, parser, save
from native import recovery, transfer


def main():
    kit = Kit(parser().parse_args())
    path = kit.project('quay')/'src/pier.rsl'
    source = path.read_text(encoding='utf8')
    site = 'environment Dock {'
    assert source.count(site) == 1
    path.write_text(source.replace(site, site+'''
    weather = "clear"
    weatherCycle = false
    time = 6000
    daylightCycle = false'''),encoding='utf8')
    results = {}
    for section in (recovery,transfer):
        rows = section(kit)
        results[section.__name__] = [{k:r.get(k) for k in ('runId','report','status','level')} for r in rows]
        save(kit.root/'summary.json',results)


if __name__ == '__main__':
    main()

