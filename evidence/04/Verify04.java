import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.route.*;
import dev.rsl.sim.Judge;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Read-only verification of captured trials. Writes only the derived report. */
class Verify04 {
    static Path results;
    static String str(JsonObject object,String key) {return object.get(key).getAsString();}
    static int number(JsonObject object,String key) {return object.get(key).getAsInt();}
    static void check(boolean ok,Object detail) {if(!ok)throw new IllegalStateException(detail.toString());}
    static List<String[]> rows(Path dir,String name)throws Exception {
        return Files.readAllLines(dir.resolve(name+".tsv")).stream().skip(1).map(line->line.split("\t",-1)).toList();
    }
    static Pos xyz(String[] row,int offset) {
        return new Pos(Integer.parseInt(row[offset]),Integer.parseInt(row[offset+1]),Integer.parseInt(row[offset+2]));
    }
    static Blueprint recorded(Path bp)throws Exception {
        Blueprint loaded=BlueprintIO.read(bp);
        Layout.Review verified=Layout.recheck(loaded);
        check(verified.valid(),verified.detail());
        return loaded;
    }
    static JsonObject inspect(String run,Blueprint bp,String fault,boolean child)throws Exception {
        Path dir=results.resolve(run), fixture=results.resolve("fixtures").resolve(run);
        var summary=Json.read(dir.resolve("summary.json"));
        var actual=Json.read(dir.resolve("execution.json"));
        var binding=Json.read(fixture.resolve("binding.json"));
        var spec=Json.read(fixture.resolve("spec.json"),Scenario.class);
        check(spec.equals(RouteBlueprint.specification(bp,run))&&spec.specId().equals(str(binding,"specId")),"Unbound scenario "+run);
        check(bp.candidateId().equals(str(summary,"candidateId"))&&bp.candidateId().equals(str(binding,"candidateId"))
                &&bp.profileId().equals(str(binding,"profileId"))&&bp.designId().equals(str(binding,"designId")),"Identity "+run);
        check(run.equals(str(actual,"runId"))&&run.equals(str(summary,"runId"))&&str(actual,"mode").equals("route")
                &&number(actual,"seed")==number(spec.conditions(),"seed"),"Runtime "+run);
        int window=number(spec.conditions(),"resetGt"), deadline=number(spec.conditions(),"deadlineGt");
        int vectors=spec.trials().size(),expectedFailures=child?0:18;
        check(vectors==36&&deadline==4&&window==8,"Wrong acceptance window");
        check(number(summary,"simulationTicks")==vectors*2*window&&number(summary,"priorWork")==number(binding.getAsJsonObject("budget"),"used")
                &&number(summary,"workAfterSimulation")==number(summary,"priorWork")+vectors*2*window
                &&number(summary,"workAfterSimulation")<=number(summary,"workLimit"),"Work "+run);

        Map<Pos,Blueprint.Cell> byPos=new HashMap<>();
        for(var cell:bp.cells())check(byPos.putIfAbsent(cell.pos(),cell)==null&&cell.origin()!=null,"Cell "+cell.pos());
        var installed=new HashSet<Pos>();
        int fixed=0;
        for(String[] row:rows(dir,"installation")) {
            Pos point=xyz(row,0);
            var cell=byPos.get(point);
            check(installed.add(point)&&cell!=null&&cell.material()&&row[5].startsWith("Block{"+cell.block()+"}"),"Install "+point);
            if(cell.block().equals("minecraft:repeater")) {
                for(String key:List.of("facing","delay"))check(row[5].contains(key+"="+cell.state().get(key)),"Repeater "+point);
            }
            if(row[4].equals("1"))fixed++;
        }
        check(installed.size()==bp.cells().stream().filter(Blueprint.Cell::material).count()
                &&installed.size()==number(summary,"blocks"),"Incomplete installation");
        var reserved=new TreeSet<Pos>();
        for(String[] row:rows(fixture,"sweep")) {
            Pos point=xyz(row,0);
            check(byPos.get(point).block().equals(Blueprint.RESERVED)&&!installed.contains(point),"Sweep "+point);
            reserved.add(point);
        }
        var cross=new HashSet<String>();
        for(String[] row:rows(fixture,"crossings")) {
            Pos bottom=new Pos(Integer.parseInt(row[0]),Integer.parseInt(row[2]),Integer.parseInt(row[1]));
            Pos top=new Pos(bottom.x(),Integer.parseInt(row[4]),bottom.z());
            check(top.y()-bottom.y()>=3&&installed.contains(bottom)&&installed.contains(top)
                    &&!byPos.get(bottom).block().endsWith("stone")&&!byPos.get(top).block().endsWith("stone"),"Crossing "+bottom);
            cross.add(row[3]+"/"+row[5]);
        }
        var sectionReserved=new TreeSet<Pos>();
        for(String[] row:rows(fixture,"sections"))if(row[3].equals("reserve"))sectionReserved.add(xyz(row,0));
        check(cross.size()==64&&reserved.size()==16&&sectionReserved.equals(reserved),"Cross-section "+run);

        int start=number(summary,"startGameTime"),samples=0;
        var waves=rows(dir,"waveform").iterator();
        var mismatches=new TreeSet<String>();
        int firstTick=-1;
        String firstPhase="";
        for(int index=0;index<vectors;index++) {
            var trial=spec.trials().get(index);
            var actions=trial.actions();
            var disturbance=actions.stream().filter(a->a.kind().equals("disturb")).findFirst();
            check(trial.warmup()==window&&trial.duration()==window&&trial.checks().size()==16,trial.id());
            int origin=start+(index*2+1)*window;
            for(int gt=0;gt<=window;gt++)for(String phase:List.of("pre","post")) {
                boolean baseline=gt==0&&phase.equals("pre");
                boolean external=disturbance.isPresent()&&(!baseline||disturbance.get().data().get("carry").getAsBoolean());
                for(var expectation:trial.checks()) {
                    var expected=expectation.expression();
                    String[] row=waves.next();
                    String net=row[6];
                    check(row[0].equals(run)&&(row[1]+"/"+row[2]).equals(trial.id())&&Integer.parseInt(row[3])==origin+gt
                            &&Integer.parseInt(row[4])==gt&&row[5].equals(phase)
                            &&str(expected,"input").equals(net+"in")&&str(expected,"output").equals(net+"out"),Arrays.toString(row));
                    int strength=baseline?0:number(expected,"inputStrength");
                    int rise=number(expected,"riseGt");
                    check(row[7].equals(Boolean.toString(strength>0))&&row[10].equals(Boolean.toString(external)),"Fixture failure "+Arrays.toString(row));
                    boolean output=rise>=0&&gt>=rise;
                    if(Integer.parseInt(row[8])!=strength||(Integer.parseInt(row[9])>0)!=output) {
                        check(!child&&net.equals(fault)&&external,"Unexpected mismatch "+Arrays.toString(row));
                        if(firstTick<0) {firstTick=gt;firstPhase=phase;}
                        mismatches.add(trial.id()+"/"+net);
                    }
                    samples++;
                }
            }
        }
        check(!waves.hasNext()&&samples==10368,"Wave coverage "+run);
        var failed=new TreeSet<String>();
        var all=new HashSet<String>();
        for(String[] row:rows(dir,"assertions")) {
            String id=row[1]+"/"+row[2]+"/"+row[3];
            check(row[0].equals(run)&&all.add(id),"Assertion "+id);
            if(row[15].equals("FAIL"))failed.add(id);else check(row[15].equals("PASS"),id);
        }
        check(failed.equals(mismatches)&&failed.size()==expectedFailures&&all.size()==576
                &&number(summary,"failedAssertions")==expectedFailures&&number(summary,"assertions")==576
                &&str(summary,"result").equals(child?"PASS":"FAIL"),"Assertion disagreement "+run);
        var feedback=rows(dir,"feedback");
        check(feedback.size()==(child?0:1),"Feedback count "+run);
        Pos observed=null;
        if(!child) {
            String[] row=feedback.getFirst();
            observed=xyz(row,2);
            Pos source=xyz(row,5);
            check(source.equals(Json.GSON.fromJson(spec.conditions().get("interference"),Pos.class))
                    &&row[1].equals(fault)&&row[8].equals(bp.candidateId())&&firstTick==0&&firstPhase.equals("post"),"Feedback "+run);
            check(source.y()==observed.y()&&Math.abs(source.x()-observed.x())+Math.abs(source.z()-observed.z())==1
                    &&byPos.get(observed).block().equals("minecraft:redstone_wire"),"Fault position "+run);
            boolean contact=false;
            for(String[] wire:rows(dir,"interference-wave")) {
                if(!wire[1].equals("interference")||!wire[2].equals("all-low")||!wire[4].equals("0"))continue;
                if(wire[5].equals("pre"))check(wire[10].equals("0"),"Wire not reset "+run);
                if(wire[5].equals("post")&&wire[6].equals(fault)&&xyz(wire,7).equals(observed)&&wire[10].equals("15"))contact=true;
            }
            check(contact,"Unproven contact "+run);
        }
        return Json.obj("runId",run,"candidateId",bp.candidateId(),"specId",spec.specId(),"minecraft",actual.get("minecraft"),
                "blocks",installed.size(),"fixed",fixed,"crossings",cross.size(),"reserved",reserved.size(),
                "cases",vectors,"checkedSamples",samples,"assertions",all.size(),"failed",failed.size(),
                "firstViolationGt",firstTick<0?null:firstTick,"phase",firstPhase,"contact",observed,"failedChecks",failed,
                "ticks",summary.get("simulationTicks"),"workAfterSimulation",summary.get("workAfterSimulation"));
    }

    static JsonObject verifyRepair(Path parentFile,Blueprint parent,String scene,String fault)throws Exception {
        String repeat=scene+"-repaired";
        Path branch=results.resolve("repairs/"+scene),path=branch.resolve("candidate.rsbp");
        var child=recorded(path);
        check(!child.candidateId().equals(parent.candidateId())&&parent.ports().equals(child.ports()),"Not an independent child");
        var before=inspect(scene,parent,fault,false);
        var after=inspect(repeat,child,fault,true);
        Path a=results.resolve("fixtures/"+scene),b=results.resolve("fixtures/"+repeat);
        for(String file:List.of("spec.json","ports.tsv","interference.tsv","sweep.tsv")) {
            check(Files.mismatch(a.resolve(file),b.resolve(file))==-1,"Changed contract "+file);
        }
        var prior=new HashMap<Pos,String>();
        var current=new HashMap<Pos,String>();
        for(String[] row:rows(a,"blocks"))prior.put(xyz(row,0),String.join("\t",row));
        for(String[] row:rows(b,"blocks"))current.put(xyz(row,0),String.join("\t",row));
        Set<Pos> changed=new TreeSet<>(prior.keySet());
        changed.addAll(current.keySet());
        changed.removeIf(p->Objects.equals(prior.get(p),current.get(p)));
        var reported=new TreeSet<Pos>();
        for(String[] row:rows(b,"changes")) {
            Pos pos=xyz(row,0);
            check(reported.add(pos)&&row[5].equals(fault),"Wrong edit "+pos);
            for(var map:List.of(prior,current))if(map.containsKey(pos)) {
                check(map.get(pos).endsWith("\t"+fault+"\t0"),"Collateral edit "+pos);
            }
        }
        check(changed.size()==22&&reported.equals(changed),"Unreported cells "+scene);
        var reuse=Json.obj();
        try(var original=new ZipFile(parentFile.toFile());var replacement=new ZipFile(path.toFile())) {
            for(String dir:List.of("origins/","blocks/")) {
                int count=0,same=0;
                for(var entry:original.stream().filter(e->e.getName().startsWith(dir)&&!e.isDirectory()).toList()) {
                    count++;
                    var other=replacement.getEntry(entry.getName());
                    if(other!=null&&Arrays.equals(original.getInputStream(entry).readAllBytes(),replacement.getInputStream(other).readAllBytes()))same++;
                }
                check(same>0&&same==count-1,"Unnecessary section replacement "+dir+" "+same+"/"+count);
                reuse.add(dir,Json.obj("identical",same,"total",count));
            }
        }
        var full=Json.read(branch.resolve("full-comparison.json"));
        var through=Json.read(branch.resolve("through-retest.json"));
        check(str(full,"candidateId").equals(child.candidateId())&&str(full,"parentId").equals(parent.candidateId())
                &&str(full,"specId").equals(str(before,"specId"))&&number(full,"unchangedNets")==15
                &&full.get("samePorts").getAsBoolean()&&number(full,"changedCells")==changed.size()
                &&number(through,"used")==number(after,"workAfterSimulation")
                &&number(through,"used")+number(full,"fullSearchWork")==number(full.getAsJsonObject("total"),"used"),"Comparison "+scene);
        return Json.obj("net",fault,"parent",before,"child",after,"sameSpecBytes",true,"edits",changed,
                "reusedSections",reuse,"comparison",full);
    }
    public static void main(String[] args)throws Exception {
        results=Path.of(args[0]);
        var parentFile=results.resolve("crossbar/candidate.rsbp");
        var parent=recorded(parentFile);
        var alternate=recorded(results.resolve("margin11/candidate.rsbp"));
        check(!alternate.cells().equals(parent.cells()),"No layout change");
        var first=verifyRepair(parentFile,parent,"array16","X0");
        var second=verifyRepair(parentFile,parent,"alternate16","X4");
        var cascade=recorded(results.resolve("cascade/candidate.rsbp"));
        var cascadeSpec=Json.read(results.resolve("cascade/scenario.json"),Scenario.class);
        var measured=Json.read(results.resolve("cascade-native/observations.json"));
        var report=new Judge(cascade,cascadeSpec,measured).evaluate();
        check(str(report,"status").equals("PASS"),report);
        Json.write(args.length>1?Path.of(args[1]):results.resolve("verification.json"),Json.obj("X0",first,"X4",second,"cascade",report,
                "otherLayout",Json.obj("candidateId",alternate.candidateId(),"static",Layout.recheck(alternate))));
        System.out.println("Verified X0, X4, all 41,472 port samples, installation, unchanged sections, variants and Cascade.");
    }
}
