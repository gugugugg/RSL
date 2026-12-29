import com.google.gson.*;
import dev.rsl.compiler.RslCompiler;
import dev.rsl.core.*;
import dev.rsl.profile.TargetProfile;
import dev.rsl.project.Project;
import dev.rsl.route.*;
import dev.rsl.tools.Compile;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.route.Layout.Status.*;

/** Source-to-archive cases and the lower-level layout contracts used by the compiler. */
class PlacementCases {
    static Path out;
    static TargetProfile profile;
    static RslCompiler program;
    static Blueprint driver,sink,lane;
    static final List<String> rows=new ArrayList<>(List.of("case\tresult\twork\tcandidates\tdetail"));
    static final List<JsonObject> notes=new ArrayList<>();
    static void require(boolean value,Object detail) {if(!value)throw new IllegalStateException(detail.toString());}
    static Pos p(int x,int y,int z){return new Pos(x,y,z);}
    static JsonObject info(Blueprint bp){return bp.metadata().getAsJsonObject("layout");}
    static Blueprint archive(String label,Blueprint bp)throws Exception {
        Path path=out.resolve(label+".rsbp");
        BlueprintIO.write(path,bp);
        Blueprint read=BlueprintIO.read(path);
        require(read.equals(bp),"Archive round-trip "+label);
        var review=Layout.recheck(read);
        require(review.valid(),label+" "+review.detail());
        notes.add(Json.obj("case",label,"candidateId",read.candidateId(),"review",review,"layout",info(read)));
        return read;
    }
    static Blueprint sourceCase(String label)throws Exception {
        var budget=new WorkBudget();
        String module=label.equals("Media")?"demo.media.":"demo.placements.";
        var bp=archive(label,program.compile(module+label,Map.of(),budget).blueprint());
        JsonObject data=info(bp);
        rows.add(label+"\t"+data.get("outcome").getAsString()+"\t"+budget.used()+"\t"+data.get("physicalCandidates").getAsInt()
                +"\t"+data.get("priority").getAsString()+" "+data.get("estimates"));
        return bp;
    }
    static Blueprint check(String label,Layout.Result result,Layout.Status wanted)throws Exception {
        require(result.status()==wanted,label+" "+result.status()+" "+result.detail()+" "+result.diagnostics());
        rows.add(label+"\t"+result.status()+"\t"+result.work().used()+"\t"+result.alternatives().size()+"\t"+result.detail());
        notes.add(Json.obj("case",label,"status",result.status(),"work",result.work(),"diagnostics",result.diagnostics()));
        return result.blueprint()==null?null:archive(label,result.blueprint());
    }
    static void rejectMissing(Blueprint original,Pos here,String label) {
        var copy=new Blueprint(original.candidateId(),original.designId(),original.profileId(),original.name(),original.parts(),
                original.cells().stream().filter(c->!c.pos().equals(here)).toList(),original.ports(),
                original.entities(),original.blockEntities(),original.metadata());
        var review=Layout.recheck(copy);
        require(!review.valid(),label+" accepted");
        rows.add(label+"\tREJECTED\t-\t0\t"+review.detail());
    }
    static Layout fresh(){return new Layout("Bench","layout-cases",profile.id()).profile(profile);}
    static Layout line(int length) {
        return fresh().fixed("tx",driver,Pos.ZERO).fixed("rx",sink,p(length,0,0)).connect("tx.pin","rx.pin",null);
    }
    static Layout ranked() {
        return fresh().fixed("left",lane,Pos.ZERO).flexible("right",lane,p(6,0,0),p(4,0,0),p(12,0,0))
                .connect("left.dst","right.src",null).expose("left.src","src").expose("right.dst","dst")
                .requireLatency("src","dst",20).prefer("volume","materials");
    }
    static void placement()throws Exception {
        var manual=sourceCase("ManualGrid");
        for(var e:Map.of(p(1,0,2),"minecraft:gold_block",p(2,0,2),"minecraft:diamond_block",
                p(6,1,0),Blueprint.AIR,p(8,1,1),"minecraft:piston").entrySet())
            require(manual.cell("main",e.getKey()).orElseThrow().block().equals(e.getValue()),e);
        for(int y=0;y<5;y++) {
            require(manual.cell("main",p(4,y,0)).orElseThrow().block().equals("minecraft:stone"),"Wall "+y);
            require(manual.cell("main",p(5,y,0)).orElseThrow().block().equals(Blueprint.RESERVED),"Sweep "+y);
        }
        require(manual.cell("main",p(8,1,0)).isEmpty(),"Piston stroke blocked");
        var owned=manual.cells().stream().filter(c->c.owner().equals("connect[tx.pin]")).toList();
        require(owned.stream().anyMatch(c->c.pos().z()!=0)&&owned.stream().allMatch(c->
                c.origin().file().endsWith("placements.rsl")&&c.origin().chain().contains("connect tx.pin -> rx.pin")),"Generated route origin");
        var listing=new ArrayList<String>(List.of("x\ty\tz\tblock\towner\tfile\tline\tchain"));
        for(var c:manual.cells())listing.add(c.pos().key().replace(',','\t')+"\t"+c.block()+"\t"+c.owner()+"\t"+
                c.origin().file()+"\t"+c.origin().line()+"\t"+String.join(" / ",c.origin().chain()));
        Files.write(out.resolve("manual-cells.tsv"),listing);
        rejectMissing(manual,p(5,1,0),"RemovedReserve");
        var upright=sourceCase("Upright");
        var part=upright.part("main");
        var obj=upright.entities().getFirst();
        require(part.min().equals(p(0,1,0))&&part.max().equals(p(1,1,0))
                &&obj.getAsJsonObject("pos").get("y").getAsDouble()==1.25
                &&obj.getAsJsonObject("nbt").getAsJsonObject("velocity").get("y").getAsDouble()==-1,"Upright entity envelope");
        var relative=sourceCase("Relative");
        require(relative.port("dst").pos().equals(p(2,1,11))&&relative.port("dst").face().equals("+Z"),"Relative pose");
        var mirror=sourceCase("Mirrored");
        require(mirror.port("src").pos().equals(p(3,1,0))&&mirror.port("dst").pos().equals(p(-7,1,0))
                &&mirror.port("dst").face().equals("-X"),"Mirror and tail anchor");
        var dock=sourceCase("Docked");
        require(dock.port("dst").pos().equals(p(2,1,9))&&info(dock).getAsJsonObject("placements")
                .getAsJsonObject("right").get("yaw").getAsInt()==90,"Dock rotation");
        var where=sourceCase("Where");
        require(where.port("dst").pos().x()==8&&info(where).get("physicalCandidates").getAsInt()==2
                &&info(where).getAsJsonObject("scales").get("materials").getAsInt()==12,"Whole bounds and weighted cost");
        var trade=sourceCase("Tradeoffs");
        require(info(trade).getAsJsonArray("ranking").size()==4,"Expected four nondominated tradeoffs");
        var x=ranked().solve(new WorkBudget());
        var winner=check("Priority",x,STATIC_OK);
        require(x.alternatives().size()==9&&winner.port("dst").pos().x()==7,"Anchor range and ranking");
        var fixed=check("FixedSix",fresh().fixed("left",lane,Pos.ZERO).fixed("right",lane,p(6,0,0))
                .connect("left.dst","right.src",null).solve(new WorkBudget()),STATIC_OK);
        rejectMissing(fixed,p(4,0,0),"MissingFloor");
        rejectMissing(fixed,p(4,1,0),"BrokenWire");
        check("AnchorTwelveUnderFourteen",fresh().fixed("left",lane,Pos.ZERO).fixed("right",lane,p(12,0,0))
                .bounds(Pos.ZERO,p(14,2,0)).solve(new WorkBudget()),NO_SOLUTION);
        var alternative=check("RetryImplementation",fresh().fixed("tx",driver,Pos.ZERO).fixed("rx",lane,p(8,0,0))
                .implementation("rx",sink).bounds(Pos.ZERO,p(8,1,0)).connect("tx.pin","rx.pin",null)
                .solve(new WorkBudget()),STATIC_OK);
        require(info(alternative).getAsJsonObject("placements").getAsJsonObject("rx").get("implementation").getAsInt()==1,"Alternative not selected");
        var sites=line(10).require("loaded",true).site("unloaded",Map.of("loaded",false),Set.of())
                .site("occupied",Map.of("loaded",true),Set.of(Pos.ZERO)).site("clear",Map.of("loaded",true),Set.of())
                .site("unknown",Map.of(),Set.of()).prefer("volume");
        var list=sites.solve(new WorkBudget());
        check("SiteFacts",list,STATIC_OK);
        require(list.alternatives().size()==2&&list.diagnostics().size()>=2,"Site filtering");
        var pending=list.alternatives().stream().filter(bp->info(bp).get("site").getAsString().equals("unknown")).findFirst().orElseThrow();
        require(info(pending).getAsJsonArray("unknown").contains(new JsonPrimitive("site.loaded"))&&
                info(pending).getAsJsonObject("measurements").isEmpty(),"Site facts must remain unknown");
        archive("UnknownSite",pending);
    }

    static Blueprint customPort(Blueprint bp) {
        var ports=bp.ports().stream().map(p->new Blueprint.Port(p.name(),p.direction(),"Inspection",p.part(),p.pos(),p.face(),p.owner())).toList();
        return new Blueprint(bp.candidateId(),bp.designId(),bp.profileId(),bp.name(),bp.parts(),
                bp.cells().stream().filter(c->c.pos().y()==0).toList(),ports,List.of(),List.of(),Json.obj());
    }
    static void media()throws Exception {
        var channels=sourceCase("Media");
        var plans=info(channels).getAsJsonObject("media");
        var names=new TreeSet<String>();
        for(var entry:plans.entrySet())names.add(entry.getValue().getAsJsonObject().get("implementation").getAsString());
        require(names.equals(Set.of("rail","passage","piston-push","water-channel","hopper","aligned-space")),names);
        require(channels.cell("main",p(1,1,0)).orElseThrow().state().get("facing").equals("east"),"Hopper direction");
        rejectMissing(channels,p(2,0,2),"MissingRailSupport");
        var rack=fresh().fixed("a",customPort(driver),Pos.ZERO).fixed("b",customPort(sink),p(3,0,0))
                .connectUsing("a.pin","b.pin",null,"InspectionLink");
        var missing=rack.solve(new WorkBudget());
        check("Unregistered",missing,NO_SOLUTION);
        require(missing.detail().contains("InspectionLink"),"Missing connector diagnostic");
        rack.register("InspectionLink",req->{
            Pos first=req.from().outside(),last=req.to().outside();
            require(first.add(1,0,0).equals(last),"Expected a two-cell inspection gap");
            return new Connectors.Plan("inspection-gap",List.of(Connectors.Piece.clearance(first),Connectors.Piece.clearance(last)),
                    List.of("check optical alignment after installation"),0);
        });
        check("Registered",rack.solve(new WorkBudget()),STATIC_OK);
    }
    static void limits()throws Exception {
        var result=line(20).solve(new WorkBudget(5));
        check("NoCandidate",result,BUDGET_EXHAUSTED);
        require(result.blueprint()==null&&result.work().used()==5,"First-candidate limit");
        var cancellation=new WorkBudget();
        cancellation.onProgress(progress->{if(progress.counts().getOrDefault(WorkBudget.Kind.CANDIDATE,0L)>0)cancellation.cancel();});
        var stopped=ranked().solve(cancellation);
        check("CancelledWithCandidate",stopped,CANCELLED);
        require(stopped.alternatives().size()==1,"Lost first candidate");
        var candidateCap=new WorkBudget(new WorkBudget.Limits(10000,0,0,2,0,0,0));
        var retained=ranked().solve(candidateCap);
        check("CandidateLimit",retained,BUDGET_EXHAUSTED);
        require(retained.alternatives().size()==2,"Candidate budget");
        var limits=new WorkBudget.Limits(500,0,100,5,10,64,20);
        var spent=new WorkBudget(limits);
        check("BeforePause",line(10).solve(spent),STATIC_OK);
        spent.tick(40);
        spent.model(12);
        Path checkpoint=out.resolve("pause.json");
        Json.write(checkpoint,spent.progress());
        var resumed=new WorkBudget(Json.read(checkpoint,WorkBudget.Progress.class));
        require(spent.progress().equals(resumed.progress()),"Lost budget checkpoint");
        check("AfterResume",line(20).solve(resumed),STATIC_OK);
        resumed.tick(24);
        resumed.model(8);
        for(var kind:List.of(WorkBudget.Kind.MODEL,WorkBudget.Kind.SIMULATION)) {
            try {resumed.spend(kind,"limited continuation");throw new IllegalStateException("Reset "+kind);}
            catch(WorkBudget.Stop stop) {rows.add(kind+"AfterResume\tBUDGET_EXHAUSTED\t"+resumed.used()+"\t-\t"+stop.getMessage());}
        }
        Json.write(out.resolve("resume.json"),resumed.progress());
        check("NoSolution",fresh().fixed("tx",driver,Pos.ZERO).fixed("rx",sink,p(20,0,0))
                .connect("tx.pin","rx.pin",null,new Layout.Timing(0,0)).solve(new WorkBudget()),NO_SOLUTION);
        check("Stalled",line(10).bounds(Pos.ZERO,p(10,2,0)).sweep(p(5,0,0),p(5,2,0)).solve(new WorkBudget(10000)),SEARCH_STALLED);
    }
    static void signals()throws Exception {
        var branches=line(10).fixed("rx2",sink,p(10,0,4)).connect("tx.pin","rx2.pin",null,new Layout.Timing(0,2,4,1,0,2));
        var outputs=check("Fanout",branches.solve(new WorkBudget()),STATIC_OK);
        for(String name:List.of("rx.pin","rx2.pin")) {
            var link=info(outputs).getAsJsonObject("timing").getAsJsonObject(name);
            require(link.get("power").getAsInt()>0&&link.get("fanout").getAsInt()==2&&link.get("skewGt").getAsInt()==0,"Branch "+name);
        }
        check("FanoutCap",line(10).fixed("rx2",sink,p(10,0,4))
                .connect("tx.pin","rx2.pin",null,new Layout.Timing(0,2,4,1,0,1)).solve(new WorkBudget()),NO_SOLUTION);
        check("SkewConflict",fresh().fixed("tx",driver,Pos.ZERO).fixed("rx",sink,p(10,0,0)).fixed("rx2",sink,p(10,0,4))
                .connect("tx.pin","rx.pin",null,new Layout.Timing(0,0,4,1,0,2))
                .connect("tx.pin","rx2.pin",null,new Layout.Timing(2,2,4,1,0,2))
                .bounds(Pos.ZERO,p(10,3,4)).solve(new WorkBudget(20000)),SEARCH_STALLED);
        var timed=check("PulseAndStrength",fresh().fixed("tx",driver,Pos.ZERO).fixed("rx",sink,p(20,0,0))
                .connect("tx.pin","rx.pin",null,new Layout.Timing(2,2,2,5,0,1)).solve(new WorkBudget(20000)),STATIC_OK);
        var info=info(timed).getAsJsonObject("timing").getAsJsonObject("rx.pin");
        require(info.get("minimumPulseGt").getAsInt()==2&&info.get("power").getAsInt()>=5,"Timing contract");
        // A constrained corridor forces a neighboring net to move when the first route needs isolation.
        var repair=fresh().fixed("a",driver,Pos.ZERO).fixed("b",sink,p(12,0,0))
                .fixed("c",driver,p(0,0,2)).fixed("d",sink,p(12,0,2))
                .connect("a.pin","b.pin",null,new Layout.Timing(0,0))
                .connect("c.pin","d.pin",null,new Layout.Timing(0,0))
                .bounds(Pos.ZERO,p(12,1,3)).spec("two-lanes");
        var work=new WorkBudget(100000);
        var parent=check("Corridor",repair.solve(work),STATIC_OK);
        var contact=new Layout.Feedback(parent.candidateId(),"two-lanes","synthetic-corridor","a.pin",0,
                Layout.Failure.CROSSTALK,p(6,1,0),p(6,1,-1),0,true,true);
        var limited=repair.repair(parent,contact,Set.of("a.pin"),work);
        check("FrozenNeighbor",limited,SEARCH_STALLED);
        var child=check("ExpandAuthorized",repair.repair(parent,contact,Set.of("a.pin","c.pin"),work),STATIC_OK);
        require(child.cell("main",p(6,1,0)).isEmpty()&&info(child).getAsJsonObject("repair").getAsJsonArray("rerouted").size()==2,
                "Scope expansion");
    }
    static void current(Path captured,Path tmp)throws Exception {
        for(String name:List.of("crossbar","cascade")) {
            var project=Project.open(Path.of("examples",name));
            var product=Compile.build(project,null,name.equals("cascade")?"CascadeTiming":null,Map.of(),
                    tmp.resolve(name),Map.of(),null,null);
            var archived=BlueprintIO.read(captured.resolve(name+"/candidate.rsbp"));
            var read=BlueprintIO.read(product.path());
            require(Layout.recheck(read).valid(),name+" current physical check");
            require(archived.cells().size()==read.cells().size()&&archived.parts().equals(read.parts()),name+" changed bounds");
            for(var c:archived.cells()) {
                var newer=read.cell(c.part(),c.pos()).orElseThrow();
                require(newer.block().equals(c.block())&&newer.state().equals(c.state()),name+" changed state "+c.pos());
            }
            require(read.ports().equals(archived.ports()),"Changed port binding "+name);
            if(name.equals("crossbar"))for(String scene:List.of("array16","alternate16")) {
                Path dir=tmp.resolve(scene);
                RouteBlueprint.exportFixture(read,scene,dir);
                for(String file:List.of("spec.json","blocks.tsv","ports.tsv","sweep.tsv","interference.tsv")) {
                    require(Files.mismatch(captured.resolve("fixtures/"+scene+"/"+file),dir.resolve(file))==-1,"Fixture "+file);
                }
            }
            notes.add(Json.obj("case","recompiled-"+name,"recorded",archived.candidateId(),"current",read.candidateId(),
                    "equalPartBounds",true,"equalPorts",true,"equalPhysicalCells",read.cells().size()));
        }
    }
    public static void main(String[] args)throws Exception {
        Path root=Path.of(args[0]);
        out=Files.createDirectories(args.length>2?Path.of(args[2]):root.resolve("checks"));
        profile=TargetProfile.read(Path.of("examples/cascade/profiles/lab-fabric.json"));
        program=new RslCompiler(Map.of("placements.rsl",Files.readString(Path.of("evidence/04/placements.rsl")),
                "media.rsl",Files.readString(Path.of("evidence/04/media.rsl"))),profile);
        driver=program.compile("demo.placements.Launcher").blueprint();
        sink=program.compile("demo.placements.Receiver").blueprint();
        lane=program.compile("demo.placements.Lane").blueprint();
        placement();
        media();
        limits();
        signals();
        current(root,Path.of(args[1]));
        Files.write(out.resolve("cases.tsv"),rows);
        Json.write(out.resolve("reviews.json"),notes);
        rows.forEach(System.out::println);
    }
}
