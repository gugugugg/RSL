"""Build an in-memory Linux guest from local dependencies. The archive stays on the test host."""
import argparse, json, stat, tarfile, time, shlex, zipfile
from pathlib import Path, PurePosixPath

class Initramfs:
    def __init__(self,stream):
        self.stream=stream
        self.seen=set()
    def pad(self):
        self.stream.write(b'\0'*(-self.stream.tell()%4))
    def file(self,name,payload=b'',mode=stat.S_IFREG|0o644,major=0,minor=0):
        name=str(PurePosixPath(name))
        if name=='.' or name in self.seen:return
        if name.startswith('/') or '..' in PurePosixPath(name).parts:raise ValueError(name)
        parent=str(PurePosixPath(name).parent)
        if parent!='.' and parent not in self.seen:self.file(parent,mode=stat.S_IFDIR|0o755)
        self.seen.add(name)
        data=name.encode()+b'\0'
        fields=(len(self.seen),mode,0,0,1,int(time.time()),len(payload),0,0,major,minor,len(data),0)
        self.stream.write(b'070701'+b''.join(b'%08x'%v for v in fields)+data)
        self.pad()
        self.stream.write(payload)
        self.pad()
    def add(self,source,java=False,libs=False):
        with tarfile.open(source,ignore_zeros=True) as archive:
            for m in archive:
                name=str(PurePosixPath(m.name))
                if libs and not name.startswith('usr/lib/'):continue
                if java:name='java/'+name.partition('/')[2]
                if m.isdir():self.file(name,mode=stat.S_IFDIR|m.mode)
                elif m.isreg():self.file(name,archive.extractfile(m).read(),stat.S_IFREG|m.mode)
                elif m.issym():self.file(name,m.linkname.encode(),stat.S_IFLNK|0o777)
                elif m.islnk():self.file(name,archive.extractfile(m).read(),stat.S_IFREG|m.mode)
                elif m.ischr():self.file(name,mode=stat.S_IFCHR|m.mode,major=m.devmajor,minor=m.devminor)
    def finish(self):
        self.file('TRAILER!!!')
        self.stream.write(b'\0'*(-self.stream.tell()%512))

def prepare(args):
    catalog=json.loads((args.kit/'scripts/engine/engine-26.4.1.json').read_text(encoding='utf8'))
    binary=args.kit/'mods/rsl-fabric-0.1.0.jar'
    with args.image.open('wb') as out:
        c=Initramfs(out)
        c.add(args.os/'guest.tar.gz')
        c.add(args.os/'libgcc.apk',libs=True)
        c.add(args.os/'libstdc++.apk',libs=True)
        c.add(args.os/'jre.tar.gz',java=True)
        c.file('dev/console',mode=stat.S_IFCHR|0o600,major=5,minor=1)
        c.file('dev/null',mode=stat.S_IFCHR|0o666,major=1,minor=3)
        if args.project:
            project = args.project.read_bytes()
            c.file('kit/package.rsproj',project)
            with zipfile.ZipFile(args.project) as z:
                reports = [p for p in z.namelist() if p.startswith('out/runs/') and p.endswith('/report.json')]
                if args.run:
                    reports = [p for p in reports if p.split('/')[2]==args.run]
                if len(reports)!=1:
                    raise ValueError('Select one packaged run with --run')
                result=json.loads(z.read(reports[0]))
            fields={k.upper():result[k] for k in ('runId','candidateId','specId','test')}
            c.file('selection',''.join(f"{k}={shlex.quote(v)}\n" for k,v in fields.items()).encode())
            c.file('engine/engine.json',(args.engine/'engine.json').read_bytes())
            c.file('kit/scripts/engine/engine-26.4.1.json',(args.kit/'scripts/engine/engine-26.4.1.json').read_bytes())
            c.file('repeat.sh',Path(__file__).with_name('repeat.sh').read_bytes().replace(b'\r\n',b'\n'))
        else:
            c.file('kit/examples/twin-pass.rsproj',(args.kit/'examples/twin-pass.rsproj').read_bytes())
        for f in [binary,*sorted((args.kit/'tools/lib').glob('*.jar'))]:
            c.file('kit/'+f.relative_to(args.kit).as_posix(),f.read_bytes())
        names={}
        for field in ('loader','server','fabricLibraries','gameLibraries','mods'):
            names[field]=[]
            for row in catalog[field]:
                f=args.engine/row['file']
                if f.stat().st_size!=row['bytes']:raise ValueError(f)
                c.file('engine/'+f.name,f.read_bytes())
                names[field].append('/engine/'+f.name)
        cp=names['loader']+names['server']+names['fabricLibraries']+names['gameLibraries']
        mods=['/kit/mods/'+binary.name,*names['mods']]
        variables={'SERVER':names['server'][0],'CP':':'.join(cp),'MODS':':'.join(mods),'MAIN':catalog['mainClass']}
        c.file('paths',''.join(f"{k}='{v}'\n" for k,v in variables.items()).encode())
        c.file('init',Path(__file__).with_name('guest-init.sh').read_bytes().replace(b'\r\n',b'\n'),stat.S_IFREG|0o755)
        c.finish()
        print(len(c.seen),'files in guest',args.image,out.tell(),len(cp),'classpath files',len(mods),'mods')

if __name__=='__main__':
    ap=argparse.ArgumentParser()
    for name in ['os','engine','kit','image']:ap.add_argument(name,type=Path)
    ap.add_argument('--project',type=Path,help='Run a packaged project twice via its frozen IDs')
    ap.add_argument('--run',help='Original run to use when the archive has several')
    prepare(ap.parse_args())
