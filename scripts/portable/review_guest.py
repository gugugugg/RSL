"""Compare serialized observations from the disconnected guest with the exact archive shipped to it."""
import argparse, base64, io, json, re, sys, tarfile
from pathlib import Path
from zipfile import ZipFile, Path as ZipPath
from xml.etree import ElementTree
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from observations import read_original

def loads(b):
    return json.loads(b.decode('utf-8-sig'))
def save(path,obj):
    path.write_text(json.dumps(obj,ensure_ascii=False,indent=2)+'\n',encoding='utf8')
def verify(log,archive,dest):
    text=log.read_bytes().decode('utf-8','replace').replace('\r','')
    # BusyBox ls can use terminal colours on a serial console.
    text=re.sub(r'\x1b\[[0-9;]*m','',text)
    assert 'RSL_GUEST_BOOT' in text and 'RSL_GUEST_PASS' in text and 'RSL_GUEST_FAILURE' not in text
    assert text.split('NETWORK\n')[1].split('\nMOUNTS')[0].strip()=='lo'
    mounts=text.split('\nMOUNTS\n',1)[1].split('\nEND_MOUNTS',1)[0].strip().splitlines()
    assert {line.split()[2] for line in mounts}<={'rootfs','proc','sysfs','devtmpfs','devpts'}
    start,data=text.split('RSL_PORTABLE_EVIDENCE_BEGIN\n',1)
    data,end=data.split('RSL_PORTABLE_EVIDENCE_END\n',1)
    data=base64.b64decode(''.join(data.split()),validate=True)
    with tarfile.open(fileobj=io.BytesIO(data),mode='r:gz') as package:
        files={f.name:package.extractfile(f).read() for f in package if f.isfile()}
    with ZipFile(archive) as z:
        bundle=loads(z.read('bundle.json'))
        report, = (name for name in z.namelist() if name.startswith('out/runs/') and name.endswith('/report.json'))
        windows=loads(z.read(report))
        former=read_original(ZipPath(z, report).parent)
    restored=loads(files['import.json'])
    assert restored['missingDependencies']==restored['missingFiles']==[]
    build=loads(files['compile.json'])
    assert build['status']=='STATIC_OK' and build['cells']==16
    assert loads(files['diff.json'])=={'changes':[]}
    assert loads(files['old.json'])==windows
    now=loads(files['verdict.json'])
    execution=loads(files['actual/execution.json'])
    raw=loads(files['actual/observations.json'])
    assert execution['runId']==now['runId']==raw['runId']!=windows['runId']
    assert execution['minecraft']=='26.4.1' and execution['mode']=='execute'
    for key in ('designId','specId','profileId','candidateId'):
        assert windows[key]==now[key]==raw[key]==restored[key]==bundle[key],key
        if key!='candidateId':assert build[key]==windows[key]
    assert now['status']==windows['status']=='PASS'
    assert now['planId']==windows['planId']==raw['planId']
    assert raw['profileCheck']['status']=='COMPATIBLE'
    edges=now['observedEdges']
    assert edges==windows['observedEdges']
    assert {key.replace('.', '/'):v for key,v in edges.items()}=={'default/outA/firstRise':8,'default/outB/firstRise':8}
    assert now['assertions']==windows['assertions']==7 and now['checks']==windows['checks']
    assert len(former['trials'])==len(raw['trials'])==1
    a,b=former['trials'][0],raw['trials'][0]
    assert len(b['samples'])==50 and len(b['events'])==16
    for key in ('samples','events'):assert a[key]==b[key],key
    xml=ElementTree.fromstring(files['gametest.xml'])
    assert len(xml.findall('.//testcase')) and not xml.findall('.//failure') and not xml.findall('.//error')
    dest.mkdir(parents=True,exist_ok=False)
    for name,contents in files.items():
        if name in ['jvm.log','import.json','compile.json','diff.json','old.json','gametest.xml','verdict.json',
                    'actual/observations.json','actual/site.json','actual/execution.json','actual/profile-check.json']:
            (dest/Path(name).name).write_bytes(contents)
    (dest/'guest.txt').write_text(start+'[archived data extracted alongside this log]\n'+end,encoding='utf8')
    result=dict(status='PASS',scope='QEMU guest on same physical host',guest=next(line for line in text.splitlines() if line.startswith('Linux ')),
                network=['lo'],mounts=mounts,archivedRun=windows['runId'],newRun=now['runId'],candidateId=now['candidateId'],
                specId=now['specId'],planId=now['planId'],designId=now['designId'],profileId=now['profileId'],
                guestProfile=raw['profileCheck']['running'],recompiled=build['candidateId'],differentCells=0,
                native=now['status'],samples=50,events=16,assertions=7,observedEdges=now['observedEdges'])
    save(dest/'verification.json',result)
    print('Native guest PASS',now['candidateId'],now['runId'])
if __name__=='__main__':
    parser=argparse.ArgumentParser()
    for k in ['log','archive','out']:parser.add_argument(k,type=Path)
    a=parser.parse_args()
    verify(a.log,a.archive,a.out)
