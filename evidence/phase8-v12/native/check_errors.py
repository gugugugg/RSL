"""Compile invalid requests in independent copies and keep the diagnostics beside each source."""
import argparse
import json
import shutil
import zipfile
from pathlib import Path

from run_native import HERE, extract, invoke, save

CASES = {
    'unknown-setting': ('shift', 'Layers', 'naturalSpawning = false', 'naturalSpwaning = false'),
    'unknown-player-mode': ('shift', 'MissingMode', '', ''),
    'conflicting-baselines': ('shift', 'Layers', 'environment Selected {',
                             'environment NewSeed {\n    world = seed(82)\n}\nenvironment Selected {\n    use NewSeed()'),
    'write-in-timeline': ('site', 'Site', '        wait 4gt', '        dut[0,0,0] = mc.air\n        wait 4gt'),
    'ambiguous-injection': ('rack', 'Ambiguous', '', ''),
    'bad-part': ('transport', 'Transfer', 'mount[dispatch]', 'mount[dispath]'),
    'missing-part': ('transport', 'Transfer', '    mount[landing] = Pos(-14, 100, -14)', ''),
    'wrong-dimension': ('site', 'Site', 'world = empty(mc.nether)', 'world = empty(mc.overworld)'),
    'empty-hold': ('timers', 'Prefix', 'always dut.inA.value for 4gt', 'always dut.inA.value for 0gt'),
    'mixed-phases': ('boundaries', 'InvalidMix', '', ''),
    'zero-full-tick': ('boundaries', 'Phases', 'singleRise(dut.outA,8gt)', 'singleRise(dut.outA,0gt)'),
    'no-support': ('support', 'Temporary', '    supportFace(self[0,0,0], -Y)', ''),
    'inside-support': ('support', 'Temporary', 'Size(1,1,1)', 'Size(1,2,1)')
}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--kit', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('names', nargs='*')
    args = parser.parse_intermixed_args()
    output = args.out.resolve()
    output.mkdir(parents=True)
    expected = json.loads((HERE/'errors.json').read_text('utf-8'))
    results = {}
    with zipfile.ZipFile(HERE/'records.zip') as archive:
        profiles = json.loads((HERE/'profiles.json').read_text('utf-8'))
        for name in args.names or CASES:
            label, test, old, new = CASES[name]
            folder = output/name
            project = folder/'project'
            shutil.copytree(HERE/'projects'/label, project)
            extract(archive, 'profiles/'+profiles[label]+'.json', project/'profiles/lab-fabric.json')
            path = next((project/'src').glob('*.rsl'))
            if old:
                text = path.read_text('utf-8')
                if old not in text:
                    raise ValueError('The source has changed for '+name)
                text = text.replace(old,new,1)
                if name=='inside-support':
                    text=text.replace('self[0,0,0]', 'self[0,1,0]')
                path.write_text(text,'utf-8')
            info = invoke(args.kit.resolve(),folder,'compile','compile','--project',project,'--test',test,
                          '--out',folder/'built')
            results[name] = {k:info[k] for k in ('status','code','message','diagnostics') if k in info}
            wanted = expected[name]['code']
            results[name]['matches'] = (info.get('status') == 'ERROR' and info.get('code') == wanted
                                       and wanted in [item.get('code') for item in info.get('diagnostics',[])])
            print(name,info.get('status'),info.get('code'),'expected',wanted,flush=True)
            save(output/'errors.json',results)
    return int(any(not value['matches'] for value in results.values()))


if __name__ == '__main__':
    raise SystemExit(main())
