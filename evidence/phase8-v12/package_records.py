"""Pack sources or the small phase-8 evidence set from a repository checkout."""
from pathlib import Path
import argparse,zipfile,json,re
folder=Path(__file__).resolve().parent
repo=folder.parents[1]
def files(root):
    return {p for p in root.rglob('*') if p.is_file() and not p.is_symlink() and
            set(p.relative_to(root).parts).isdisjoint({'.rsl','__pycache__','out','.gradle','.lab','.git','.engine','node_modules','saves','world','worlds'})}
def source():
    required={'rsl-core','rsl-compiler','rsl-fabric','rsl-sim','rsl-tools'}
    found=set()
    for module in required:
        ref=repo/module
        found.update(files(ref/'src'))
        found.update(p for p in ref.glob('*')if p.is_file() and p.suffix in {'.gradle','.md'})
    for sub in ['examples','scripts','sdk','gradle','library','docs','evidence/phase8-v12/portable']:
        found.update(files(repo/sub))
    for n in ['settings.gradle','build.gradle','gradlew.bat','gradlew','gradle.properties','rsl.bat','.gitignore','README.md',
              'RSL-总体设计方案-v1.2.md','RSL-v1.2-核心文法.md','RSL-v1.2-开发任务清单.md',
              'evidence/phase8-v12/space/catalog/profile.json']:
        found.add(repo/n)
    for doc in repo.glob('RSL-v1.2-第三至第八阶段*.md'):found.add(doc)
    assert {p for m in required for p in (repo/m/'src').rglob('*.java')} <= found
    return repo,found
def evidence():
    others=files(folder)-{folder/'源码快照.zip',folder/'复核材料.zip'}
    return folder,others
def archive(mode,dest):
    assert not dest.exists(),dest
    base,items=(source if mode=='source' else evidence)()
    dest.parent.mkdir(exist_ok=True,parents=True)
    with zipfile.ZipFile(dest,'x',zipfile.ZIP_DEFLATED,compresslevel=6)as z:
        for p in sorted(items):
            assert p.is_file(),p
            name=p.relative_to(base).as_posix()
            assert p.suffix.lower() not in {'.env','.pem','.key','.jks','.dll','.exe','.dat','.mca','.mcc','.so','.class','.pyc'},name
            assert p.suffix.lower()!='.jar' or name=='gradle/wrapper/gradle-wrapper.jar',name
            assert not re.search(r'(?:^|/)(?:credentials|access_tokens|session|session_token|grant|launcher_accounts|local\.properties|playerdata|level\.dat)(?:[./]|$)',name,re.I),name
            z.write(p,name)
    with zipfile.ZipFile(dest) as z:
        assert len(z.infolist())==len(items)
        for p in items:
            k=p.relative_to(base).as_posix()
            assert p.read_bytes()==z.read(k),k
    print(mode,len(items),dest.stat().st_size,dest,flush=True)
if __name__=='__main__':
    a=argparse.ArgumentParser()
    a.add_argument('kind',choices=['source','evidence'])
    a.add_argument('destination',type=Path)
    args=a.parse_args()
    archive(args.kind,args.destination.resolve())
