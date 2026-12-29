package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.compiler.RslCompiler;
import dev.rsl.core.*;
import dev.rsl.lang.SyntaxError;
import dev.rsl.profile.TargetProfile;
import dev.rsl.route.WorkBudget;
import dev.rsl.space.*;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Compile the fixture sources with the supplied delivery, and re-open the emitted artifacts. */
public final class CheckSpace {
    static Path cases,results;
    static TargetProfile profile;
    static final JsonArray rows=new JsonArray();
    static final JsonArray poses=new JsonArray();
    static final JsonArray errors=new JsonArray();

    static void require(boolean valid,String detail) {
        if(!valid)throw new AssertionError(detail);
    }
    static String source(String name)throws Exception { return Files.readString(cases.resolve(name+".rsl")); }
    static RslCompiler compiler(String name,String src) {
        String policy=Set.of("repeat","patches").contains(name)?"replace":"strict";
        var target=profile;
        if (name.equals("unknown")) {
            var catalog=profile.snapshot().getAsJsonObject("catalog");
            fields(fields(fields(catalog,"blocks"),"minecraft:observer"),"rules").addProperty("transform","UNSUPPORTED");
            target=TargetProfile.capture(Json.GSON.fromJson(catalog,TargetProfile.Catalog.class));
        }
        return new RslCompiler(Map.of("src/"+name+".rsl",src),target,"",policy);
    }
    static JsonObject fields(JsonObject obj,String key) {return obj.getAsJsonObject(key);}
    static boolean same(Blueprint a,Blueprint b) {
        return a.cells().equals(b.cells()) && a.ports().equals(b.ports()) && a.parts().equals(b.parts())
                && a.entities().equals(b.entities()) && a.blockEntities().equals(b.blockEntities());
    }
    static Blueprint compile(String name,RslCompiler compiler,String entry)throws Exception {
        var output=compiler.compile(entry);
        var original=output.blueprint();
        var checkpoint=output.ir().get("structure");
        for(String stage:List.of("logic","layout","physical")) {
            checkpoint=RslCompiler.resume(JsonParser.parseString(Json.GSON.toJson(checkpoint)).getAsJsonObject(),stage,new WorkBudget());
            require(stage.equals(checkpoint.get("stage").getAsString()),"checkpoint "+stage);
        }
        var recovered=RslCompiler.materialize(checkpoint);
        require(same(original,recovered),"resumed physical content differs");
        for(String field:List.of("partBindings","spaceUsage","obligations","traceData","requires"))
            require(Objects.equals(original.metadata().get(field),recovered.metadata().get(field)),"inconsistent "+field);
        var path=results.resolve(name+".rsbp");
        BlueprintIO.write(path,original);
        var read=BlueprintIO.read(path);
        require(original.equals(read),"archive mismatch "+path);
        return read;
    }
    static Blueprint.Cell at(Blueprint bp,int x,int y,int z){
        return bp.cell("main",new Pos(x,y,z)).orElseThrow();
    }
    static boolean obligation(Blueprint bp,String name,String state) {
        for(var val:bp.metadata().getAsJsonArray("obligations")){
            var row=val.getAsJsonObject();
            if(name.equals(row.get("operation").getAsString()) && state.equals(row.get("status").getAsString()))return true;
        }
        return false;
    }
    static JsonObject named(List<JsonObject> values,String name){
        return values.stream().filter(v->v.get("name").getAsString().equals(name)).findFirst().orElseThrow();
    }
    static Set<String> parts(Blueprint bp) {
        var ids=new TreeSet<String>();
        for(var p:bp.parts())ids.add(p.id());
        return ids;
    }
    static void observe(String name,Blueprint bp,RslCompiler compiler,JsonObject row)throws Exception {
        var section=bp.parts().getFirst();
        var meta=bp.metadata();
        require(meta.has("partBindings") && meta.has("spaceUsage"),"missing assembly");
        row.add("parts",Json.GSON.toJsonTree(bp.parts()));
        row.addProperty("cells",bp.cells().size());
        row.addProperty("entities",bp.entities().size());
        row.addProperty("holders",bp.blockEntities().size());
        row.addProperty("candidateId",bp.candidateId());
        row.addProperty("designId",bp.designId());
        row.addProperty("resumed",true);
        row.addProperty("readBack",true);
        switch(name) {
            case "header" -> {
                var tested=compiler.compileTest("Configured","PulseRack",Map.of(),new WorkBudget(),Map.of(),Map.of()).output();
                var variant=tested.blueprint();
                var resumed=RslCompiler.materialize(RslCompiler.resume(tested.ir().get("structure"),"physical",new WorkBudget()));
                require(same(variant,resumed) && !variant.designId().equals(bp.designId()),"test header did not become a build parameter");
                var initial=at(bp,-9,3,-7).state();
                var selected=at(variant,-9,3,-7).state();
                var reference=at(variant,11,4,11).state();
                require("1".equals(initial.get("delay")) && "3".equals(selected.get("delay"))
                                && "4".equals(reference.get("delay")) && reference.equals(at(bp,11,4,11).state()),
                        "test header did not select the delayed lane");
                row.add("header",obj("test","Configured","designId",variant.designId(),"candidateId",variant.candidateId(),
                        "before",initial,"actual",selected,"reference",reference,"parameters",variant.metadata().get("parameters")));
            }
            case "fixture" -> {
                require(!meta.has("supportFaces"),"nested declarations do not supply machine support");
                for(String test:List.of("Single","Automatic")){
                    var trial=compiler.compileTest(test,null,Map.of(),new WorkBudget(),Map.of(),Map.of());
                    var out=trial.output();
                    var other=RslCompiler.materialize(RslCompiler.resume(out.ir().get("structure"),"physical",new WorkBudget()));
                    var allowed=out.blueprint().metadata().getAsJsonArray("supportFaces");
                    require(same(out.blueprint(),other) && allowed.size()==1 && allowed.equals(other.metadata().get("supportFaces")),
                            "support declaration did not survive checkpoint");
                    var face=allowed.get(0).getAsJsonObject();
                    require(face.get("face").getAsString().equals("-Y") && face.get("part").getAsString().equals("main")
                                    && face.get("pos").equals(Json.GSON.toJsonTree(Pos.ZERO))
                                    && face.get("outside").equals(Json.GSON.toJsonTree(new Pos(0,-1,0)))
                                    && fields(face,"source").get("line").getAsInt()>0,"fixture incorrectly authorized");
                    require(out.blueprint().cell("main",new Pos(0,-1,0)).isEmpty(),"fixture leaked into design");
                    row.add(test,face);
                }
            }
            case "six","dosing" -> {
                String bench=name.equals("six")?"Timing":"Dosing";
                var trial=compiler.compileTest(bench,"PulseRack",Map.of(),new WorkBudget(),Map.of(),Map.of());
                var tested=trial.output().blueprint();
                require(same(bp,tested),"test changed installed content");
                var plan=Json.GSON.toJsonTree(trial.scenario());
                if(name.equals("dosing")){
                    require(plan.toString().contains("diamond"),"missing injection");
                    require(!bp.blockEntities().toString().contains("diamond"),"injected item in initial inventory");
                }
                Json.write(results.resolve(name+"-scenario.json"),plan);
                row.addProperty("testbench",bench);
                row.addProperty("initialContentsUnchanged",true);
            }
            case "idpass","idpair" -> {
                require(at(bp,1,0,0).block().equals("minecraft:stone"),"wrong instance through alias");
                if(name.equals("idpair"))require(!at(bp,1,0,0).owner().equals(at(bp,2,0,0).owner()),"two bodies share identity");
            }
            case "idwrap" -> require(bp.port("done").pos().equals(new Pos(-3,1,0)),"wrapper lost visible port");
            case "selectanchor" -> {
                require(at(bp,-4,1,0).block().equals("minecraft:stone"),"default anchor");
                require(at(bp,3,1,0).block().equals("minecraft:gold_block"),"explicit anchor");
            }
            case "negbox" -> {
                var claims=fields(fields(meta,"spaceUsage"),"main").getAsJsonArray("entities");
                require(claims.size()==2,"two boxes");
                var occupied=new HashSet<Pos>();
                for(var sample:claims) {
                    var region=Json.GSON.fromJson(sample.getAsJsonObject().get("cells"),Region.class);
                    require(region.size()==1,"upper boundary included");
                    occupied.add(region.min());
                }
                require(occupied.equals(Set.of(new Pos(-1,-1,-1),new Pos(3,-1,-1))),"mirror half open");
                row.add("boxes",claims);
            }
            case "rootmotion" -> {
                require(bp.entities().size()==1 && at(bp,2,0,0).owner().equals("insert"),
                        "automatic post overlaps the handwritten entity or its travel path");
                row.add("spaceUsage",fields(fields(meta,"spaceUsage"),"main"));
            }
            case "solverload" -> {
                require(bp.blockEntities().size()==1,"solver duplicated or omitted the fixed holder");
                var holder=bp.blockEntities().getFirst();
                var slot=holder.getAsJsonArray("inventory").get(0).getAsJsonObject();
                require(slot.get("id").getAsString().equals("minecraft:emerald") && slot.get("count").getAsInt()==8
                        && slot.get("slot").getAsInt()==17,"parent inventory omitted from fixed solver fragment");
                require(fields(holder,"inventorySource").get("path").getAsString().equals("rack")
                        && fields(holder,"nbt").get("facing").getAsString().equals("north")
                        && fields(holder,"nbt").get("CustomName").getAsString().equals("Seed"),"holder data changed");
                row.add("holder",holder);
            }
            case "combined" -> {
                require(at(bp,1,0,0).owner().equals("insert"),"unused hole not selected");
                require(at(bp,3,1,0).block().equals("minecraft:rail") && at(bp,5,0,0).block().equals("minecraft:piston"),
                        "cart or piston lost");
                var volume=fields(fields(meta,"spaceUsage"),"main");
                require(volume.getAsJsonArray("entities").size()==1 && volume.getAsJsonArray("mechanical").size()==1,
                        "machine motion metadata");
                row.add("spaceUsage",volume);
            }
            case "worldmat" -> {
                var other=compiler.compile("PulseRack",Map.of("material","minecraft:gold_block")).blueprint();
                require(!bp.designId().equals(other.designId()) && !bp.candidateId().equals(other.candidateId())
                        && at(bp,0,0,0).block().equals("minecraft:stone")
                        && at(other,0,0,0).block().equals("minecraft:gold_block"),"material specialization");
                row.addProperty("newDesign",other.designId());
                row.addProperty("newCandidate",other.candidateId());
            }
            case "bindok","refill" -> {
                var slot=bp.blockEntities().getFirst().getAsJsonArray("inventory").get(0).getAsJsonObject();
                require(slot.get("slot").getAsInt()==(name.equals("bindok")?14:7),"lost holder");
                if(name.equals("bindok")) {
                    require(at(bp,0,0,0).state().get("facing").equals("south"),"lost patch");
                    require(meta.getAsJsonArray("obligations").asList().stream().anyMatch(e->
                            "bind".equals(e.getAsJsonObject().get("operation").getAsString())),"lost binding");
                }
            }
            case "slatx","slatz" -> {
                boolean east=name.equals("slatx");
                Pos expected=new Pos(-5,0,east?-2:-3);
                require(section.min().equals(expected) && section.max().equals(new Pos(east?-4:-5,0,-2)),"swapped extent");
                require(fields(fields(meta,"partBindings"),"main").get("origin").equals(Json.GSON.toJsonTree(expected.scale(-1))),"wrong origin");
                var pose=SpaceIndex.of(bp).resolve("piece",null).transform();
                require(pose.at(Pos.ZERO).equals(new Pos(-5,0,-2)),"anchor moved");
                row.add("pose",Json.GSON.toJsonTree(pose));
                row.add("binding",fields(fields(meta,"partBindings"),"main"));
            }
            case "neutral" -> {
                var standalone=compiler.compile("Grounded").blueprint();
                var free=fields(fields(standalone.metadata(),"partBindings"),"main");
                require(!free.get("dimensionBound").getAsBoolean(),"unbound body pinned offline");
                require(section.dimension().equals("minecraft:the_nether") &&
                        fields(fields(meta,"partBindings"),"lower").get("dimensionBound").getAsBoolean(),"did not inherit Nether");
                row.add("offline",free);
            }
            case "nether" -> {
                var info=fields(fields(meta,"partBindings"),"main");
                require(!info.get("dimensionBound").getAsBoolean() && info.getAsJsonArray("allowedDimensions")
                        .equals(Json.GSON.toJsonTree(List.of("minecraft:the_nether"))),"site restriction lost");
                row.add("binding",info);
            }
            case "extra" -> require(parts(bp).equals(Set.of("main","west","east")),"missing default partition");
            case "padding" -> require(at(bp,0,0,0).material() && bp.cells().stream().filter(c->c.block().equals(Blueprint.RESERVED)).count()==8,
                    "inexact reservation");
            case "reopen" -> {
                var trial=compiler.compileTest("Reopen","PulseRack",Map.of(),new WorkBudget(),Map.of(),Map.of());
                require(same(bp,trial.output().blueprint()) && bp.entities().isEmpty() && bp.blockEntities().size()==1,
                        "temporary contents changed the design");
                var a=bp.cell("lower",new Pos(-5,1,0)).orElseThrow();
                var b=bp.cell("lower",new Pos(-5,1,2)).orElseThrow();
                require("west".equals(a.state().get("facing")) && "2".equals(a.state().get("delay"))
                        && "false".equals(a.state().get("locked")) && "false".equals(a.state().get("powered"))
                        && "true".equals(b.state().get("powered")),"repeater default or override");
                var trials=trial.scenario().trials();
                require(trials.size()==2 && trials.get(0).actions().size()==2 && trials.get(1).actions().isEmpty(),"reset separation");
                Json.write(results.resolve("reopen-scenario.json"),trial.scenario());
                row.add("facingAndDelay",Json.GSON.toJsonTree(a.state()));
                row.add("powered",Json.GSON.toJsonTree(b.state()));
            }
            case "world","worldops" -> {
                var lookups=new JsonArray();
                for(String test:List.of("Coordinates","Moved")) {
                    var trial=compiler.compileTest(test,"PulseRack",Map.of(),new WorkBudget(),Map.of(),Map.of());
                    require(same(bp,trial.output().blueprint()) && bp.designId().equals(trial.output().blueprint().designId()),
                            "mount changed the design");
                    var binding=trial.scenario().dependencies().getAsJsonArray("worldQueries");
                    require(binding.size()==1,"one world position expected");
                    var point=binding.get(0).getAsJsonObject();
                    int x=test.equals("Coordinates")?-33:-12;
                    require(point.get("world").equals(Json.GSON.toJsonTree(new Pos(x,74,19))),"wrong world point");
                    require(point.get("position").equals(Json.GSON.toJsonTree(new Pos(-1,0,2))),"wrong machine position");
                    lookups.add(point);
                    Json.write(results.resolve(name+"-"+test+".json"),trial.scenario());
                }
                var conditions=meta.getAsJsonArray("requires").get(0).getAsJsonObject().getAsJsonArray("predicates");
                require(conditions.size()>=3,"world constraints missing");
                for(int i=0;i<3;i++) {
                    var condition=conditions.get(i).getAsJsonArray().get(0).getAsJsonObject();
                    require(condition.get("localPoint").equals(Json.GSON.toJsonTree(new Pos(-2,0,0))),"wrong local point");
                    require(condition.get("partitionPoint").equals(Json.GSON.toJsonTree(new Pos(-1,0,2))),"wrong projected point");
                }
                if(name.equals("worldops")){
                    var resultsByOffset=new JsonArray();
                    for(int x:List.of(-32,-11,6)){
                        var pose=Transform.placement(Pos.ZERO,new Pos(x,74,17),null,null,null);
                        var outcomes=new JsonArray();
                        for(int i=0;i<conditions.size();i++) {
                            var term=conditions.get(i).getAsJsonArray().get(0).getAsJsonObject();
                            var mounted=WorldCondition.check(term,pose);
                            require(mounted.matches()==(x<0 || i>0 && i<4),"incorrect bound site result "+x+"/"+i);
                            var deployment=term.deepCopy();
                            WorldCondition.project(deployment,pose);
                            require(WorldCondition.check(deployment,Transform.IDENTITY).equals(mounted),"deployment translated twice");
                            outcomes.add(Json.GSON.toJsonTree(mounted));
                        }
                        resultsByOffset.add(obj("offsetX",x,"conditions",outcomes));
                    }
                    row.add("siteChecks",resultsByOffset);
                }
                row.add("worldQueries",lookups);
            }
            case "worldmulti" -> {
                var trial=compiler.compileTest("Grid","PulseRack",Map.of(),new WorkBudget(),Map.of(),Map.of());
                var dependencies=trial.scenario().dependencies();
                var points=dependencies.getAsJsonArray("worldQueries");
                var expected=Map.of("east",new Pos(201,80,-80),"west",new Pos(-199,80,80),
                        "south",new Pos(99,65,-39),"north",new Pos(-101,65,41));
                require(points.size()==4,"one point per partition");
                for(var value:points) {
                    var item=value.getAsJsonObject();
                    require(item.get("world").equals(Json.GSON.toJsonTree(expected.get(item.get("part").getAsString()))),
                            "inconsistent view of mounted partition");
                }
                var chain=dependencies.getAsJsonArray("fixedPlacements");
                require(chain.size()==4,"fixed path lost or sibling partition included");
                for(var value:chain)require(value.getAsJsonObject().get("part").getAsString().equals("east"),"crossed into wrong dimension");
                row.add("worldQueries",points);
                Json.write(results.resolve("worldmulti-scenario.json"),trial.scenario());
            }
            case "unknown" -> {
                require(obligation(bp,"transform","UNKNOWN"),"unknown adapter marked verified");
                var checks=meta.getAsJsonArray("pendingChecks");
                require(checks.asList().stream().map(JsonElement::getAsJsonObject).anyMatch(item ->
                        item.get("operation").getAsString().equals("transform") &&
                        item.get("scope").getAsString().equals("IMPLEMENTATION") &&
                        item.get("owner").getAsString().equals("lamp")),"unknown adapter lost implementation owner");
                row.add("pending",checks);
            }
            case "earlyload" -> {
                var holder=bp.blockEntities().getFirst();
                require(holder.get("pos").equals(Json.GSON.toJsonTree(new Pos(-5,1,0))),"inventory failed to follow holder");
                var item=holder.getAsJsonArray("inventory").get(0).getAsJsonObject();
                require(item.get("slot").getAsInt()==14 && item.get("count").getAsInt()==16 && item.get("id").getAsString().equals("minecraft:redstone"),"old name lost inventory");
            }
            case "aliascart","itercart" -> {
                var seen=new HashSet<String>();
                var slots=new TreeMap<Integer,Integer>();
                for(var entity:bp.entities()){
                    require(seen.add(entity.get("name").getAsString()),"duplicate cart name");
                    require(entity.getAsJsonArray("inventory").size()==1,"cart slot count");
                    var item=entity.getAsJsonArray("inventory").get(0).getAsJsonObject();
                    slots.put(item.get("slot").getAsInt(),item.get("count").getAsInt());
                }
                require(slots.equals(name.equals("itercart")?Map.of(0,1,1,2,2,3,3,4):Map.of(2,6)),"iteration/alias changed inventory");
                row.add("names",Json.GSON.toJsonTree(seen.stream().sorted().toList()));
            }
            case "autoanchor" -> require(at(bp,-9,1,0).block().equals("minecraft:glass"),"translated region placement");
            case "replacement","replacefree" -> require(at(bp,0,0,0).block().equals("minecraft:iron_block")
                && at(bp,0,0,0).owner().equals("b") && at(bp,-1,0,0).owner().equals("b")
                && at(bp,1,0,0).owner().equals("a"),"replacement did not preserve owner");
            case "axis" -> {
                require(at(bp,1,2,3).block().equals("minecraft:stone"),"single anchor");
                var axes=SpaceIndex.of(bp).resolve("left",null).transform();
                require(axes.direction("+Y").equals("+Z") && axes.direction("+Z").equals("+Y"),"vertical forward default up");
            }
            case "region" -> {
                for(int x:new int[]{-3,-1,1,3})require(at(bp,x,0,0).block().equals("minecraft:stone"),"range "+x);
                require(at(bp,-1,1,0).block().equals("minecraft:gold_block"),"Pos + Vec");
                for(int x:new int[]{-2,0,2})require(at(bp,x,2,0).block().equals(Blueprint.AIR),"difference "+x);
            }
            case "hole" -> require(at(bp,0,0,0).block().equals("minecraft:gold_block"),"undefined hole");
            case "patchpose","patchsolver" -> {
                var installed=at(bp,3,1,-9);
                require("3".equals(installed.state().get("delay")) && "west".equals(installed.state().get("facing"))
                                && "patch".equals(installed.sources().get("delay").reason()),"lost edits on sideways placement");
                row.add("repeater",Json.GSON.toJsonTree(installed));
            }
            case "recoverbase" -> require(at(bp,-7,0,5).block().equals("minecraft:stone") &&
                            at(bp,-7,1,5).block().equals("minecraft:redstone_wire"),"support in parent");
            case "lateral","late","recoverpose","recoverfixed","recoverchoice","recoveraxis" -> {
                var repeater=at(bp,-7,1,5);
                require("west".equals(repeater.state().get("facing")) && "2".equals(repeater.state().get("delay")),"orientation or delay");
            }
            case "pairport","samecontact" -> {
                if(name.equals("samecontact"))require(bp.port("direct").pos().equals(bp.port("pass").pos()),"contact location");
                require(bp.port("direct").face().equals("+X") && bp.port("pass").face().equals("-Z"),"declared / exposed face");
                row.add("ports",Json.GSON.toJsonTree(bp.ports()));
            }
            case "group" -> {
                require(at(bp,11,65,20).state().get("shape").equals("ascending_north"),"rail rise");
                require(at(bp,11,65,17).state().get("type").equals("right") && at(bp,11,65,16).state().get("type").equals("left"),"chest handedness");
                require(at(bp,11,66,18).state().get("type").equals("sticky"),"head type");
                require(at(bp,11,65,13).state().get("level").equals("2"),"fluid level");
            }
            case "typed" -> {
                require(at(bp,-2,0,2).state().get("axis").equals("z"),"typed axis");
                require(at(bp,-2,0,1).state().get("level").equals("3"),"typed fluid");
                var holder=bp.blockEntities().getFirst();
                require(holder.getAsJsonObject("nbt").get("facing").getAsString().equals("north"),"typed NBT direction");
                require(holder.getAsJsonArray("inventory").get(0).getAsJsonObject().get("count").getAsInt()==4,"typed stack");
            }
            case "patches" -> {
                for(int x=-4;x<=0;x++)require(at(bp,x,0,0).block().equals(x%2==0?"minecraft:glass":"minecraft:stone"),"replace "+x);
                require(at(bp,0,1,0).block().equals(Blueprint.AIR) && at(bp,1,1,0).block().equals(Blueprint.RESERVED),"air / reserved");
            }
            case "shared","sharedfree","movesearch","airfree","sharedreserved" -> {
                if(name.equals("movesearch")) {
                    var chosen=SpaceIndex.of(bp).resolve("b",null).transform();
                    require(chosen.at(Pos.ZERO).equals(Pos.ZERO),"solver missed shared owner");
                    row.add("placement",Json.GSON.toJsonTree(chosen));
                }
                if(name.equals("airfree"))require(at(bp,0,0,0).block().equals(Blueprint.AIR),"merged clear cells lost");
                if(name.equals("sharedreserved"))require(at(bp,0,0,0).block().equals(Blueprint.RESERVED)
                        && obligation(bp,"sharedRegion","UNKNOWN"),"reservation was treated as free space");
                var share=meta.getAsJsonArray("shared").get(0).getAsJsonObject();
                require(share.getAsJsonArray("owners").size()==2,"shared ownership");
                row.add("shared",share);
            }
            case "merged" -> require(at(bp,-5,1,0).block().equals(Blueprint.AIR),"air merge");
            case "bound" -> {
                var holder=bp.blockEntities().getFirst();
                require(at(bp,-7,1,-2).state().get("facing").equals("north"),"patch not installed");
                require(holder.get("pos").equals(Json.GSON.toJsonTree(new Pos(-7,1,-2))),"holder position");
                require(holder.getAsJsonArray("inventory").get(0).getAsJsonObject().get("slot").getAsInt()==12,"slot identity");
            }
            case "cargo","tailcart" -> {
                require(bp.entities().size()==4 && bp.blockEntities().size()==2,"instance identity");
                for(String prefix:List.of("east","west")) {
                    var cart=named(bp.entities(),prefix+".cart");
                    var goods=named(bp.entities(),prefix+".goods");
                    require(cart.getAsJsonArray("inventory").size()==(name.equals("cargo")?2:1),"cart inventory");
                    require(!goods.has("inventory") && fields(fields(goods,"nbt"),"Item").get("count").getAsInt()==3,"dropped item counted twice");
                }
                var actual=new JsonArray();
                for(var check:meta.getAsJsonArray("obligations"))if(check.getAsJsonObject().get("operation").getAsString().equals("keepExisting")){
                    var data=check.getAsJsonObject();
                    require(data.has("part") && data.has("pos") && data.has("slot") && data.get("status").getAsString().equals("UNKNOWN"),"keepExisting obligation");
                    actual.add(obj("part",data.get("part"),"pos",data.get("pos"),"slot",data.get("slot"),"entity",data.get("entityName")));
                }
                require(actual.size()==(name.equals("cargo")?2:4),"missing keepExisting binding");
                row.add("keepExisting",actual);
            }
            case "halfopen" -> {
                var cell=new Pos(-1,-1,-1);
                require(section.min().equals(cell) && section.max().equals(cell),"negative half-open shape");
                require(obligation(bp,"entityShape","UNKNOWN"),"conservative shape marked verified");
            }
            case "wagon" -> require(bp.cells().isEmpty() && !bp.entities().isEmpty(),"pure entity");
            case "motionpath" -> {
                require(section.runMin().equals(new Pos(-4,0,1)) && section.runMax().equals(new Pos(-1,2,1)),"travel + clearance");
                row.add("spaceUsage",meta.get("spaceUsage"));
            }
            case "motor","motorfree" -> {
                require(obligation(bp,"sharedRegion","UNKNOWN"),"guard must remain unproved");
                if(name.equals("motorfree")) {
                    var motion=fields(meta,"layout").getAsJsonArray("sharedMotion");
                    require(motion.size()==1,"shared stroke was not resolved");
                    row.add("sharedMotion",motion);
                }
            }
            case "map" -> require(parts(bp).equals(Set.of("east","west")),"mapped names");
            case "bundled" -> {
                require(parts(bp).equals(Set.of("east","west","north","south")),"forwarding added or lost a partition");
                var index=SpaceIndex.of(bp);
                var needs=meta.getAsJsonArray("requires");
                var links=meta.getAsJsonArray("connections");
                require(needs.size()==4 && links.size()==2,"missing requirement or pairing");
                for(String copy:List.of("red","blue")){
                    String instance=copy+".relay.core";
                    String from=copy.equals("red")?"east":"west",to=copy.equals("red")?"south":"north";
                    require(index.identity(from).equals(new SpaceIndex.Identity(instance,"dispatch"))
                                    && index.identity(to).equals(new SpaceIndex.Identity(instance,"landing")),
                            "source identity "+copy);
                    require(index.anchor(from,"left").equals(new Pos(1,1,1))
                                    && index.anchor(to,"right").equals(new Pos(2,1,1)),
                            "forwarded anchors "+copy);
                    for(String id:List.of(from,to)){
                        String local=id.equals(from)?"dispatch":"landing",dimension=id.equals(from)?"minecraft:overworld":"minecraft:the_nether";
                        var binding=fields(fields(meta,"partBindings"),id);
                        require(binding.get("dimension").getAsString().equals(dimension),"wrong dimension "+id);
                        int conditions=0;
                        for(var item:needs){
                            var req=item.getAsJsonObject();
                            if(!req.get("part").getAsString().equals(id))continue;
                            require(req.get("instance").getAsString().equals(instance)
                                            && req.get("localPart").getAsString().equals(local)
                                            && req.get("predicates").toString().contains(dimension)
                                            && fields(req,"source").get("line").getAsInt()>0,"requirement owner "+id);
                            conditions++;
                        }
                        require(conditions==1,"missing requirement "+id);
                    }
                    boolean paired=false;
                    for(var item:links){
                        var link=item.getAsJsonObject();
                        if(!link.get("part").getAsString().equals(from))continue;
                        paired=link.get("toPart").getAsString().equals(to)
                                && link.get("from").getAsString().equals(instance+".dispatch.gateLeft.exit")
                                && link.get("to").getAsString().equals(instance+".landing.gateRight.entry")
                                && link.get("using").getAsString().equals("PortalLink")
                                && fields(link,"source").get("line").getAsInt()>0;
                    }
                    require(paired,"broken pair "+copy);
                }
                row.add("connections",links);
                row.add("requires",needs);
                row.add("bindings",meta.get("partBindings"));
            }
            case "retained" -> {
                require(at(bp,0,0,0).block().equals("minecraft:iron_block"),"replacement was not applied");
                var binding=fields(fields(meta,"partBindings"),"main");
                require(binding.getAsJsonArray("allowedDimensions").size()==1
                                && binding.getAsJsonArray("allowedDimensions").get(0).getAsString().equals("minecraft:the_nether"),
                        "lost original dimension restriction");
                require(meta.getAsJsonArray("requires").get(0).getAsJsonObject().get("instance").getAsString().equals("old"),
                        "lost original owner");
                row.add("requires",meta.get("requires"));
                row.add("allowedDimensions",binding.get("allowedDimensions"));
            }
            case "four" -> {
                require(parts(bp).equals(Set.of("east","west","north","south")),"independent partitions");
                var index=SpaceIndex.of(bp);
                require(index.anchor("east","plug").equals(new Pos(3,1,2)),"lost named anchor");
                require(index.identity("east").equals(new SpaceIndex.Identity("left.core","home"))
                        && index.identity("west").equals(new SpaceIndex.Identity("right.core","home")),
                        "forwarded local identities lost");
                row.add("bindings",meta.get("partBindings"));
                require(index.resolve("left.core","home").destinationPart().equals("east"),"lost left destination");
                require(index.resolve("right.core","home").destinationPart().equals("west"),"lost right destination");
            }
            case "mapped","mappednet" -> {
                require(parts(bp).equals(Set.of("north","south","hub")),"merged names");
                require(bp.ports().stream().allMatch(p->p.part().equals("hub")),"port partition");
                require(SpaceIndex.of(bp).identity("hub").equals(new SpaceIndex.Identity("","hub")),
                        "an into remapping transferred ownership");
                require(meta.getAsJsonArray("requires").size()==2,"requirements not inherited");
                if(name.equals("mapped")){
                    require(bp.port("a").pos().equals(new Pos(-7,3,-1)) && bp.port("b").pos().equals(new Pos(14,3,0)),"multiple projection");
                } else {
                    require(bp.port("a").pos().equals(new Pos(-6,3,0)) && bp.port("b").pos().equals(new Pos(4,3,0)),"wired projection");
                    require(bp.cells().stream().anyMatch(c->c.part().equals("hub") && c.owner().contains("connect[")),"missing routed cells");
                }
                row.add("ports",Json.GSON.toJsonTree(bp.ports()));
            }
            case "cascade16" -> require(section.max().x()==15 && at(bp,15,1,0).material(),"last cell 15");
        }
    }

    static double[] vector(Pos x,Pos y,Pos z,double a,double b,double c) {
        return new double[]{x.x()*a+y.x()*b+z.x()*c,x.y()*a+y.y()*b+z.y()*c,x.z()*a+y.z()*b+z.z()*c};
    }
    static void close(double[] a,double[] b,String name){
        for(int i=0;i<3;i++)require(Math.abs(a[i]-b[i])<1e-9,name+" "+Arrays.toString(a)+" / "+Arrays.toString(b));
    }
    static double[] point(JsonObject v) {
        return new double[]{v.get("x").getAsDouble(),v.get("y").getAsDouble(),v.get("z").getAsDouble()};
    }
    static void rotations()throws Exception {
        String base=source("turn");
        int start=base.indexOf("    place Plate()");
        var prefix=base.substring(0,start);
        var program=new StringBuilder(prefix);
        var choices=new ArrayList<String[]>();
        String[] axes={"+X","-X","+Y","-Y","+Z","-Z"};
        int id=0;
        for(String up:axes)for(String forward:axes) {
            if(Pos.dir(up).dot(Pos.dir(forward))!=0)continue;
            for(String mirror:List.of("","X","Y","Z")) {
                program.append("    place Plate() as arm").append(id).append(" at (").append(-8-id*32)
                       .append(",6,-15) up ").append(up).append(" forward ").append(forward);
                if(!mirror.isEmpty())program.append(" mirror ").append(mirror);
                program.append('\n');
                choices.add(new String[]{up,forward,mirror});
                id++;
            }
        }
        program.append("}\n");
        Files.writeString(results.resolve("orientations.rsl"),program);
        var bp=compile("orientations",compiler("orientations",program.toString()),"PulseRack");
        require(choices.size()==96 && bp.cells().size()==384 && bp.entities().size()==96,"orientation sample counts");
        var index=SpaceIndex.of(bp);
        Transform mount=Transform.placement(new Pos(-3,1,2),new Pos(-500,70,21),"+Y","+X","Z");
        for(int i=0;i<choices.size();i++) {
            var choice=choices.get(i);
            String up=choice[0],forward=choice[1],mirror=choice[2],path="arm"+i+".leaf";
            var y=Pos.dir(up);
            var z=Pos.dir(forward);
            var x=y.cross(z);
            switch(mirror) {
                case "X" -> x=x.scale(-1);
                case "Y" -> y=y.scale(-1);
                case "Z" -> z=z.scale(-1);
            }
            var pin=new Pos(-8-i*32,6,-15);
            var binding=index.resolve(path,"main");
            var combined=binding.transform();
            var samples=List.of(new Pos(2,0,1),new Pos(3,0,1),new Pos(3,1,2),new Pos(-1,2,-3));
            var blocks=List.of("minecraft:stone","minecraft:glass","minecraft:gold_block","minecraft:oak_log");
            for(int j=0;j<samples.size();j++) {
                var p=samples.get(j);
                // Explicit inner x' = 5-z, y' = y-2, z' = 9-x. Subtract Plate's nonzero pin once.
                var expected=pin.add(x.scale(8-p.z())).add(y.scale(p.y()-7)).add(z.scale(-p.x()));
                var world=index.world(path,"main",p,mount);
                require(combined.at(p).equals(expected) && world.equals(mount.at(expected)),path+" forward "+p);
                require(index.local(path,"main",world,mount).equals(p),path+" reverse "+p);
                require(bp.cell("main",expected).orElseThrow().block().equals(blocks.get(j)),path+" physical "+p);
            }
            var cart=named(bp.entities(),path+".cart");
            var found=point(cart.getAsJsonObject("pos"));
            var offset=vector(x,y,z,13,-6,2.75);
            close(found,new double[]{pin.x()+.5+offset[0],pin.y()+.5+offset[1],pin.z()+.5+offset[2]},"point");
            var velocity=point(fields(fields(cart,"nbt"),"velocity"));
            close(velocity,vector(x,y,z,-3,-2,-1),"velocity");
            var world=mount.point(found[0],found[1],found[2]);
            var inverse=mount.compose(combined).inverse();
            close(inverse.point(world[0],world[1],world[2]),new double[]{-2.25,1.5,-4.5},"point inverse");
            double yaw=Math.toRadians(fields(cart,"nbt").get("yaw").getAsDouble());
            double pitch=Math.toRadians(fields(cart,"nbt").get("pitch").getAsDouble());
            close(new double[]{-Math.sin(yaw)*Math.cos(pitch),-Math.sin(pitch),Math.cos(yaw)*Math.cos(pitch)},
                    vector(x,y,z,-1,0,0),"yaw and pitch");
            poses.add(obj("path",path,"up",up,"forward",forward,"mirror",mirror,"transform",combined,
                    "point",found,"velocity",velocity,"world",world,"verifiedCells",samples.size()));
        }
        var file=results.resolve("turn.rsbp").toString();
        var deploy=obj("anchor","offset","at",List.of(-500,70,21),"up","+Y","forward","+X","mirror","Z");
        var first=SpaceTools.call(obj("blueprint",file,"instance","arm.leaf","partId","main","local",List.of(3,0,1),"mount",deploy));
        var back=SpaceTools.call(obj("blueprint",file,"instance","arm.leaf","partId","main","world",first.get("world"),"mount",deploy));
        require(first.get("local").equals(back.get("local")) && fields(first,"cell").get("block").getAsString().equals("minecraft:glass"),"space_resolve roundtrip");
        Json.write(results.resolve("roundtrip.json"),obj("toWorld",first,"toLocal",back));
    }

    static void checkCase(String spec,JsonElement expected,boolean positive) {
        var pair=spec.split(":");
        String name=pair[0],entry=pair.length==2?pair[1]:"PulseRack";
        var row=obj("case",spec,"expected",expected);
        try {
            var engine=compiler(name,source(name));
            if(!positive){
                if(entry.startsWith("test/"))
                    engine.compileTest(entry.substring(5),null,Map.of(),new WorkBudget(),Map.of(),Map.of());
                else engine.compile(entry);
                throw new AssertionError("accepted an invalid case");
            }
            var bp=compile(name,engine,entry);
            require(bp.cells().size()==expected.getAsInt(),"cell count "+bp.cells().size()+" expected "+expected);
            observe(name,bp,engine,row);
            row.addProperty("status","PASS");
        } catch(SyntaxError failure) {
            String[] target=expected.getAsString().split("/",3);
            row.addProperty("diagnostic",failure.code());
            row.addProperty("stage",failure.stage());
            row.addProperty("message",failure.getMessage());
            row.add("source",Json.GSON.toJsonTree(failure.span()));
            if(!positive && failure.stage().equals(target[0]) && failure.code().equals(target[1]) &&
                    (target.length<3 || failure.getMessage().contains(target[2])) && failure.span().line()>0 && failure.span().column()>0)
                row.addProperty("status","PASS");
            else fail(row,failure);
        } catch(Throwable failure) {fail(row,failure);}
        rows.add(row);
    }
    static void fail(JsonObject row,Throwable failure) {
        row.addProperty("status","FAIL");
        row.addProperty("detail",failure.toString());
        errors.add(row.deepCopy());
        System.err.println(row);
        failure.printStackTrace(System.err);
    }
    public static void main(String[] args)throws Exception {
        cases=Path.of(args[0]);results=Files.createDirectories(Path.of(args[2]));
        profile=TargetProfile.read(Path.of(args[1]));
        var inputs=Json.read(cases.resolve("expect.json"));
        require(profile.snapshot().equals(Json.read(Path.of(args[1]))),"catalog round trip changed");
        var summary=obj("profile",profile.id(),"minecraft",profile.minecraft(),"status","PASS");
        if(args.length>3) {
            var old=Path.of(args[3]);
            var legacy=TargetProfile.read(old);
            require(legacy.snapshot().equals(Json.read(old)),"legacy catalog changed");
            summary.addProperty("legacyProfile",legacy.id());
        }
        for(String group:List.of("positive","negative"))
            for(var entry:inputs.getAsJsonObject(group).entrySet())
                checkCase(entry.getKey(),entry.getValue(),group.equals("positive"));
        try {rotations();}catch(Throwable failed){fail(obj("case","orientations"),failed);}
        summary.addProperty("cases",rows.size());
        summary.addProperty("poses",poses.size());
        summary.addProperty("roundTripCells",poses.size()*4);
        summary.addProperty("failures",errors.size());
        if(!errors.isEmpty())summary.addProperty("status","FAIL");
        System.out.println(summary);
        Json.write(results.resolve("results.json"),obj("summary",summary,"cases",rows,"orientations",poses,"errors",errors));
        if(!errors.isEmpty())System.exit(1);
    }
}
