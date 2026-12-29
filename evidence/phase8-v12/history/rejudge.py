"""Re-evaluate archived native observations with the selected distribution's MCP client."""
from collections import Counter
from pathlib import Path
from zipfile import ZipFile
import gzip
import json
import os
import sys

from kit import Kit, parser, read, save


def verify(kit, source):
    os.environ.update(kit.env)
    sys.path.insert(0, str(kit.release/'sdk/python'))
    from rsl import Client
    fields = ('runId', 'candidateId', 'specId', 'specRevision', 'test', 'advancedGt',
              'measurementOnly', 'status', 'checks', 'metrics', 'diagnostics',
              'unexecuted', 'uncovered', 'branch')
    rows = []
    with ZipFile(source) as archive, Client(cwd=kit.root, mcp=True) as client:
        names = set(archive.namelist())
        for report in sorted(n for n in names if n.endswith('/report.json') and n.count('/') == 1):
            folder = report.split('/')[0]
            target = kit.root/f'case-{len(rows)}'
            target.mkdir()
            for name in ('scenario.json', 'candidate.rsbp', 'report.json', 'branch.json'):
                if folder+'/'+name in names:
                    (target/name).write_bytes(archive.read(folder+'/'+name))
            if folder+'/observations.json' in names:
                (target/'observations.json').write_bytes(archive.read(folder+'/observations.json'))
            else:
                observed = json.loads(gzip.decompress(archive.read(folder+'/history.rsev')))['observations']
                save(target/'observations.json', observed)
            prior = read(target/'report.json')
            value = client.sim_run(str(target/'candidate.rsbp'), report=str(target/'report.json'))
            different = [key for key in fields if value.get(key) != prior.get(key)]
            if different:
                save(target/'recomputed.json', value)
            row = {k:value[k] for k in fields[:8] if k in value}
            row.update(checks=len(value.get('checks', [])), metrics=len(value.get('metrics', [])),
                       diagnostics=[d['code'] for d in value.get('diagnostics', [])],
                       different=different)
            rows.append(row)
            print(folder, row.get('status', 'MEASURE'), different, flush=True)
    summary = {'archive':source.parent.name+'/'+source.name, 'transport':'mcp',
               'operation':'sim_run(report)', 'fields':fields, 'runs':rows,
               'verdicts':Counter(r.get('status', 'MEASURE') for r in rows)}
    save(kit.root/'rejudge.json', summary)
    assert rows and all(not item['different'] for item in rows)
    print(len(rows), summary['verdicts'])


if __name__ == '__main__':
    options = parser()
    options.add_argument('--archive', type=Path, required=True)
    args = options.parse_args()
    verify(Kit(args), args.archive)
