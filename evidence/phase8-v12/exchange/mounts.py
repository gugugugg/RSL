"""Read a historical partition by its original table, even if a new public name suggests a different answer."""
from pathlib import Path
import sys,os,json,shutil,zipfile
kit,x=(Path(v).resolve() for v in sys.argv[1:])
project=x/'channel'
os.environ.update(RSL_HOME=str(kit),RSL_STATE_HOME=str(x/'state'),RSL_LIBRARY=str(kit/'library'))
sys.path.insert(0,str(kit/'sdk/python'))
from rsl import Client
def save(name,value):
    (x/(name+'.json')).write_text(json.dumps(value,ensure_ascii=False,indent=2)+'\n','utf8')
    return value
def version(old,name,include_table):
    dst=x/name
    dst.mkdir()
    file=dst/'candidate.rsbp'
    with zipfile.ZipFile(old) as src,zipfile.ZipFile(file,'w',compression=zipfile.ZIP_DEFLATED) as target:
        for entry in src.namelist():
            b=src.read(entry)
            if entry=='manifest.json':
                header=json.loads(b)
                meta=header['metadata']
                assert meta['language']=='1.0'
                header['semanticRevision']=meta['semanticRevision']='rsl-1.0-draft.1'
                meta['lock']['semanticRevision']=meta['semanticRevision']
                if include_table:
                    for row in meta['partTable']:
                        row.pop('publicName',None)
                else:del meta['partTable']
                b=json.dumps(header).encode('utf8')
            target.writestr(entry,b)
    shutil.copyfile(old.parent/'profile.json',dst/'profile.json')
    return file
shutil.copytree(kit/'examples/relay',project,ignore=shutil.ignore_patterns('out','.rsl'))
source=next((project/'src').glob('*.rsl'))
with Client([kit/'rsl.bat'],mcp=True,cwd=x) as c:
    # Keep both source spans stable while swapping the names of two distinct mounts.
    # The public names have equal lengths. Each partition's dimension and source identify it.
    text=source.read_text('utf8').replace('sender','dockAA').replace('receiver','dockBB')
    source.write_text(text,'utf8')
    one=save('named',c.design_compile(project=project))
    first=version(Path(one['blueprint']),'from-table',True)
    absent=version(Path(one['blueprint']),'lost',False)
    source.write_text(text.replace('dockAA','dockCC').replace('dockBB','dockAA').replace('dockCC','dockBB'),'utf8')
    two=save('swapped',c.design_compile(project=project))
    answers={}
    for label,file in [('table',first),('missing',absent)]:
        visible=save(label+'-info',c.blueprint_read(file,project=project))
        assert visible['candidateId']==one['candidateId']
        assert ('partTable' in visible['metadata']) == (label=='table')
        r=save(label+'-reuse',c.reuse_check(two['blueprint'],parent=file,project=project))
        answers[label]=r['mountMigration']
        print(label,r['mountMigration'])
        assert not r['evidenceReuse']['allowed']
    assert answers['table']['status']=='MAPPED'
    assert answers['table']['mapping']=={'dockAA':'dockBB','dockBB':'dockAA'}
    assert answers['missing']['status']=='UNRESOLVED' and not answers['missing']['mapping']
    assert 'MISSING_PART_TABLE original' in answers['missing']['missing']
    save('verification',dict(status='PASS',language='1.0',control='historical revision and table fields on disposable copies',
         previous=one['candidateId'],current=two['candidateId'],mapping=answers,readableWithoutTable=True,evidenceReuse=False))
