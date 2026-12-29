package dev.rsl.client;

import com.google.gson.*;
import com.mojang.blaze3d.platform.InputConstants;
import dev.rsl.core.*;
import dev.rsl.profile.ProfileComparison;
import dev.rsl.profile.ProfileExporter;
import dev.rsl.space.Transform;
import net.fabricmc.fabric.api.client.gametest.v1.context.*;
import net.fabricmc.fabric.api.client.gametest.v1.screenshot.TestScreenshotOptions;
import net.minecraft.core.BlockPos;
import java.nio.file.*;
import java.util.*;

/** In the isolated Fabric client, aim with the game crosshair and type the actual player commands. */
final class ProjectionReview {
    private static final String DIM="minecraft:overworld";
    private static void check(boolean condition,String reason) {
        if (!condition) throw new AssertionError(reason);
    }
    private static void type(ClientGameTestContext context,String cmd) {
        context.getInput().pressKey(InputConstants.KEY_T);
        context.getInput().typeChars(cmd);
        context.getInput().pressKey(InputConstants.KEY_RETURN);
        context.waitTicks(5);
    }
    private static void capture(ClientGameTestContext context,Path out,String label) {
        context.runOnClient(mc->mc.gui.hud.getChat().clearMessages(false));
        context.waitTicks(4);
        context.takeScreenshot(TestScreenshotOptions.of(label).disableCounterPrefix().withDestinationDir(out));
    }
    private static Blueprint.Cell cell(String part,Pos p,String block,Map<String,String> state,String owner) {
        return new Blueprint.Cell(part,p,block,state,owner,Map.of("block",
                new Blueprint.Source("projection.rsl",14,3,6,12,owner,"fixture",List.of("panel","panel.child"))));
    }
    private static void fixture(TestSingleplayerContext world,Path path,Path out) throws Exception {
        var profile=world.getServer().computeOnServer(s->ProfileExporter.export(s.overworld(),out.resolve("profile.json")));
        var cells=new ArrayList<Blueprint.Cell>();
        var parts=new ArrayList<Blueprint.Part>();
        for (String id:List.of("main","bank")) {
            var hi=new Pos(7,1,7);
            parts.add(new Blueprint.Part(id,DIM,Pos.ZERO,Pos.ZERO,hi,Pos.ZERO,hi));
            for (int x=0;x<8;x++) for (int z=0;z<8;z++)
                cells.add(cell(id,new Pos(x,0,z),"minecraft:stone",Map.of(),"panel.base"));
            cells.add(cell(id,new Pos(2,1,2),"minecraft:repeater",
                    Map.of("delay","3","facing","north","powered","false","locked","false"),"panel.child"));
            cells.add(cell(id,new Pos(4,1,2),Blueprint.RESERVED,Map.of(),"panel.reserve"));
            cells.add(cell(id,new Pos(0,1,1),Blueprint.AIR,Map.of(),"outside"));
        }
        cells.add(cell("main",new Pos(900,0,0),"minecraft:stone",Map.of(),"remote"));
        parts.set(0,new Blueprint.Part("main",DIM,Pos.ZERO,Pos.ZERO,new Pos(900,1,7),Pos.ZERO,new Pos(900,1,7)));
        var t=Transform.placement(new Pos(0,0,1),new Pos(2,1,2),"+Y","-X",null);
        var meta=Json.obj("anchors",Json.obj("",Json.obj("named",Json.obj("left",Pos.ZERO,"right",new Pos(1,0,0)))),
                "instancePlacements",List.of(Json.obj("instance","panel.child","part","main",
                        "transform",Transform.placement(Pos.ZERO,Pos.ZERO,"+Y","+Z",null),"worldTransform",t)),
                "tests",List.of("Bench"),"dependencies",List.of("minecraft"));
        Semantics.stamp(meta);
        var bp=new Blueprint("placement-fixture","projection-panels",profile.id(),"双面板",parts,cells,List.of(),List.of(),List.of(),meta);
        ProfileComparison.stamp(bp,profile);
        Files.createDirectories(path.getParent());
        BlueprintIO.write(path,bp);
        var unknown=List.of(cell("main",Pos.ZERO,"fixture:socket",Map.of(),"aux"),cell("main",new Pos(1,0,0),"fixture:sensor",Map.of(),"aux"));
        BlueprintIO.write(path.resolveSibling("missing.rsbp"),new Blueprint("unknown-fixture","absent-module",profile.id(),
                "缺少两个模块",List.of(parts.getFirst()),unknown,List.of(),List.of(),List.of(),meta.deepCopy()));
        var hi=new Pos(1,0,1);
        var split=List.of(new Blueprint.Part("main",DIM,Pos.ZERO,Pos.ZERO,hi,Pos.ZERO,hi),
                new Blueprint.Part("lower","minecraft:the_nether",Pos.ZERO,Pos.ZERO,hi,Pos.ZERO,hi));
        var markers=new ArrayList<Blueprint.Cell>();
        for (var p:split) for (int i=0;i<2;i++) for (int j=0;j<2;j++)
            markers.add(cell(p.id(),new Pos(i,0,j),p.id().equals("main")?"minecraft:gold_block":"minecraft:lapis_block",Map.of(),"surface"));
        var marking=new Blueprint("two-dimensions","matched-address",profile.id(),"同格异维",
                split,markers,List.of(),List.of(),List.of(),new JsonObject());
        Semantics.stamp(marking.metadata());
        ProfileComparison.stamp(marking,profile);
        BlueprintIO.write(path.resolveSibling("split.rsbp"),marking);
    }
    private static JsonArray choices(ClientGameTestContext context,Path path) throws Exception {
        var rows=new JsonArray();
        if(!Files.exists(path.resolveSibling("CableA.rsbp")))return rows;
        for(var name:List.of("CableA","CableB")) {
            var bp=BlueprintIO.read(path.resolveSibling(name+".rsbp"));
            type(context,"/rsl load "+name+".rsbp");
            type(context,"/rsl origin 2 83 2");
            type(context,"/rsl info");
            var info=context.computeOnClient(mc->{
                var loaded=RslClient.blueprint;
                check(loaded.candidateId().equals(bp.candidateId()) && loaded.parts().equals(bp.parts())
                        && loaded.cells().equals(bp.cells()) && loaded.entities().isEmpty()
                        && loaded.blockEntities().size()==1 && loaded.metadata().getAsJsonArray("tests").size()==2
                        && RslClient.missing.isEmpty(),"Candidate projection contains stale machine or trial contents");
                var mapped=new LinkedHashMap<String,String>();
                for(var cell:loaded.cells())mapped.put(RslClient.worldPos(cell).key(),cell.block());
                var registry=dev.rsl.build.BuildPlan.registry(loaded);
                check(registry.items().equals(Set.of("minecraft:paper")),"Fixture supplies in registry");
                return Json.obj("candidateId",loaded.candidateId(),"designId",loaded.designId(),"parts",loaded.parts(),
                        "tests",loaded.metadata().get("tests"),"registry",registry,"world",mapped,
                        "initial",loaded.blockEntities());
            });
            rows.add(info);
        }
        var a=rows.get(0).getAsJsonObject();
        var b=rows.get(1).getAsJsonObject();
        check(a.get("designId").equals(b.get("designId")) && !a.get("candidateId").equals(b.get("candidateId"))
                && !a.get("world").equals(b.get("world")),"Route did not change on candidate switch");
        return rows;
    }
    private static void cross(ClientGameTestContext context,TestSingleplayerContext world,Path out) throws Exception {
        var server=world.getServer();
        server.runCommand("tp @a 0.5 80 0.5");
        server.runCommand("gamemode creative @a");
        context.waitTicks(10);
        type(context,"/rsl load split.rsbp");
        context.getInput().lookAt(new BlockPos(0,79,0));
        context.waitTicks(3);
        type(context,"/rsl aim");
        type(context,"/rsl lock");
        server.runCommand("gamemode spectator @a");
        server.runCommand("execute in minecraft:the_nether run tp @a 0.5 83 0.5");
        context.waitFor(mc->mc.level!=null && mc.level.dimension().identifier().toString().equals("minecraft:the_nether"));
        context.waitTicks(25);
        server.runCommand("execute in minecraft:the_nether run fill -4 80 -4 9 90 9 minecraft:air");
        server.runCommand("execute in minecraft:the_nether run fill -4 79 -4 9 79 9 minecraft:smooth_stone");
        server.runCommand("execute in minecraft:the_nether run tp @a 0.5 80 0.5");
        server.runCommand("gamemode creative @a");
        context.waitTicks(10);
        type(context,"/rsl part lower");
        context.getInput().lookAt(new BlockPos(0,79,0));
        context.waitTicks(3);
        type(context,"/rsl aim");
        type(context,"/rsl lock");
        type(context,"/rsl parts all");
        context.runOnClient(mc->check(RslClient.isLocked("main") && RslClient.isLocked("lower")
                && RslClient.target.equals(new Pos(0,80,0)),"Missing Nether placement "+RslClient.target));
        type(context,"/rsl deploy creative");
        context.waitFor(mc->!BuildGuide.deployment().isBlank());
        String key=context.computeOnClient(mc->BuildGuide.deployment());
        server.runCommand("gamemode spectator @a");
        var observations=new JsonArray();
        for (String part:List.of("lower","main")) {
            var dim=part.equals("main")?DIM:"minecraft:the_nether";
            server.runCommand("execute in "+dim+" run tp @a 4 84 5");
            context.waitFor(mc->mc.level!=null && mc.level.dimension().identifier().toString().equals(dim));
            context.waitTicks(18);
            context.getInput().lookAt(new BlockPos(0,80,0));
            context.waitTicks(4);
            var seen=context.computeOnClient(mc->{
                check(BuildGuide.deployment().equals(key) && RslClient.part.id().equals(part),"Lost deployment after travel");
                for(var c:RslClient.blueprint.cells())
                    check(RslClient.displayed(c)==c.part().equals(part)
                            && RslClient.worldPos(c).equals(c.pos().add(0,80,0)),"Wrong dimension or coordinates "+part);
                return Json.obj("dimension",dim,"part",part,"deploymentId",key,
                        "location",RslClient.target,"difference",BuildGuide.testDifference(part,new Pos(0,80,0)));
            });
            check(!seen.get("difference").getAsString().isBlank(),"No fresh differences after crossing");
            observations.add(seen);
            capture(context,out,"cross-"+part);
        }
        var status=server.computeOnServer(s->dev.rsl.build.BuildMod.execute(s.getPlayerList().getPlayers().getFirst(),"status "+key));
        Json.write(out.resolve("cross-dimension.json"),Json.obj("observations",observations,"final",status));
    }
    static void run(ClientGameTestContext context,TestSingleplayerContext world,Path path,Path out) throws Exception {
        var server=world.getServer();
        server.runCommand("gamemode creative @a");
        server.runCommand("fill -3 80 -4 24 91 12 minecraft:air");
        server.runCommand("fill -3 79 -4 24 79 12 minecraft:smooth_stone");
        server.runCommand("tp @a 0.5 80 0.5");
        context.waitTicks(12);
        fixture(world,path,out);
        var designs=choices(context,path);
        type(context,"/rsl load placement.rsbp");
        context.getInput().lookAt(new BlockPos(0,79,0));
        context.waitTicks(4);
        type(context,"/rsl aim left");
        type(context,"/rsl orient +Y +X none");
        type(context,"/rsl lock");
        context.runOnClient(mc->check(RslClient.isLocked("main") && RslClient.target.equals(new Pos(0,80,0)),"First aim "+RslClient.target));
        server.runCommand("tp @a 18.5 80 0.5");
        context.waitTicks(10);
        type(context,"/rsl part bank");
        context.getInput().lookAt(new BlockPos(18,79,0));
        context.waitTicks(4);
        type(context,"/rsl aim right");
        type(context,"/rsl orient +Y +Z X");
        type(context,"/rsl nudge 0 0 1");
        type(context,"/rsl lock");
        type(context,"/rsl nudge 1 0 0");
        type(context,"/rsl parts all");
        context.runOnClient(mc->check(RslClient.isLocked("bank") && RslClient.target.equals(new Pos(18,80,1))
                && RslClient.anchor().equals(new Pos(1,0,0)) && RslClient.mirror.equals("X"),"Second aim/lock "+RslClient.target));
        server.runCommand("setblock 2 80 -2 stone");
        server.runCommand("setblock 2 81 -2 repeater[delay=1,facing=west]");
        server.runCommand("setblock 2 81 -4 gold_block");
        server.runCommand("setblock 12 80 1 gold_block");
        server.runCommand("setblock 1 81 0 red_wool");
        type(context,"/rsl deploy creative");
        context.waitFor(mc->!BuildGuide.deployment().isBlank());
        var id=context.computeOnClient(mc->BuildGuide.deployment());
        var status=server.computeOnServer(s->dev.rsl.build.BuildMod.execute(s.getPlayerList().getPlayers().getFirst(),"status "+id));
        Json.write(out.resolve("deployment.json"),status);
        context.waitFor(mc->BuildGuide.testDifference("main",new Pos(2,81,-2)).equals("STATE_DIFFERENT"));
        server.runCommand("gamemode spectator @a");
        server.runCommand("tp @a 10 91 16");
        context.waitTicks(15);
        context.getInput().lookAt(new BlockPos(9,80,3));
        context.waitTicks(4);
        var result=context.computeOnClient(mc->{
            var seen=new LinkedHashMap<String,Integer>();
            for (var c:RslClient.blueprint.cells()) {
                var p=RslClient.worldPos(c);
                var mount=Json.GSON.fromJson(status.getAsJsonObject("mounts").get(c.part()),dev.rsl.build.BuildPlan.Mount.class);
                check(p.equals(mount.transform().at(c.pos())),"Projection does not match server "+c);
                seen.merge(BuildGuide.testDifference(c.part(),p),1,Integer::sum);
            }
            check(!seen.containsKey("") && seen.keySet().containsAll(List.of("UNKNOWN","MATCH","MISSING","OCCUPIED","STATE_DIFFERENT")),"Partial page "+seen);
            return Json.obj("deploymentId",id,"pages",Math.ceilDiv(RslClient.blueprint.cells().size(),64),
                    "counts",seen,"client","FabricClientGameTest","mounts",status.get("mounts"),"anchors",status.get("overview"));
        });
        capture(context,out,"locked-panels");
        type(context,"/rsl differences");
        type(context,"/rsl slice 81");
        type(context,"/rsl isolate panel");
        type(context,"/rsl part main");
        server.runCommand("tp @a 4.5 84 -0.5");
        context.waitTicks(10);
        context.getInput().lookAt(new BlockPos(2,81,-2));
        context.waitTicks(3);
        type(context,"/rsl select");
        var local=context.computeOnClient(mc->{
            var cell=RslClient.blueprint.cells().stream().filter(c->c.part().equals("main") && c.owner().equals("panel.child")).findFirst().orElseThrow();
            check(RslClient.displayed(cell) && ProjectionDetails.local(cell).equals(new Pos(0,0,1)),"Missing child or wrong local transform");
            check(RslClient.blueprint.cells().stream().filter(c->c.owner().equals("outside")).noneMatch(RslClient::displayed),"Outside owner");
            check(cell.equals(RslClient.selected) && RslClient.worldPos(cell).equals(new Pos(2,81,-2)),"Selected a different world cell");
            var details=ProjectionDetails.selection(cell);
            check(details.contains("west") && details.contains("\"delay\":\"3\"") && details.contains("\"delay\":\"1\""),
                    "Missing actual settings "+details);
            return Json.obj("detail",details,"world",RslClient.worldPos(cell),"partition",cell.pos(),"source",cell.origin());
        });
        result.add("instance",local);
        capture(context,out,"slice-subtree");
        type(context,"/rsl slice all");
        type(context,"/rsl isolate all");
        var conflicts=new LinkedHashSet<String>();
        for(int i=0;i<5;i++) {
            type(context,"/rsl conflict");
            conflicts.add(context.computeOnClient(mc->RslClient.selected.part()+"@"+RslClient.eventWorld.key()));
        }
        check(conflicts.size()==5,"Conflict paging "+conflicts);
        result.add("conflicts",Json.GSON.toJsonTree(conflicts));
        server.runCommand("setblock 2 81 -2 repeater[delay=3,facing=west]");
        type(context,"/rsl refresh");
        context.waitFor(mc->BuildGuide.testDifference("main",new Pos(2,81,-2)).equals("MATCH"));
        context.runOnClient(mc->check(RslClient.blueprint.cells().stream().filter(c->c.part().equals("main")
                && c.owner().equals("panel.child")).noneMatch(RslClient::displayed),"Matched cell did not disappear"));
        result.addProperty("afterRepair","MATCH_HIDDEN");
        server.runCommand("tp @a 5 85 8");
        context.waitTicks(10);
        String file=Files.isRegularFile(path.resolveSibling("omitted.rsbp"))?"omitted":"missing";
        var expected=BlueprintIO.read(path.resolveSibling(file+".rsbp"));
        server.runCommand("setblock 0 82 0 minecraft:emerald_block");
        type(context,"/rsl load "+file+".rsbp");
        type(context,"/rsl origin 0 82 0");
        context.getInput().lookAt(new BlockPos(0,82,0));
        context.waitTicks(5);
        var missing=context.computeOnClient(mc->{
            var cells=RslClient.blueprint.cells();
            var unknown=cells.stream().filter(c->c.material() && !RslClient.states.containsKey(c)).toList();
            check(RslClient.blueprint.candidateId().equals(expected.candidateId()) && cells.equals(expected.cells())
                            && unknown.size()==2 && unknown.stream().allMatch(RslClient::displayed)
                            && cells.containsAll(RslClient.states.keySet())
                            && RslClient.states.keySet().stream().allMatch(c->c.block().startsWith("minecraft:"))
                            && RslClient.missing.size()>=2,"Unresolved blocks were hidden or reused");
            return RslClient.missing;
        });
        capture(context,out,"unavailable-dependencies");
        var outline=server.computeOnServer(s->dev.rsl.build.BuildMod.execute(s.getPlayerList().getPlayers().getFirst(),
                "preview "+file+" 0 82 0 creative"));
        var blocked=server.computeOnServer(s->dev.rsl.build.BuildMod.execute(s.getPlayerList().getPlayers().getFirst(),
                "plan "+file+" 0 82 0 creative"));
        check("OUTLINE".equals(outline.get("status").getAsString()) && outline.getAsJsonArray("outline").size()==expected.cells().size()
                && outline.getAsJsonArray("missing").size()>=2 && "MISSING_DEPENDENCIES".equals(blocked.get("status").getAsString()),
                "Missing dependency preview "+outline+" / "+blocked);
        check(server.computeOnServer(s->s.overworld().getBlockState(new BlockPos(0,82,0))
                .is(net.minecraft.world.level.block.Blocks.EMERALD_BLOCK)),"Viewing an unavailable dependency cleared its site");
        result.add("preserved",Json.obj("at",new Pos(0,82,0),"block","minecraft:emerald_block"));
        result.add("outline",outline);
        result.add("blocked",blocked);
        result.add("missing",Json.GSON.toJsonTree(missing));
        result.add("routes",designs);
        cross(context,world,out);
        result.addProperty("status","PASS");
        Json.write(out.resolve("placement-review.json"),result);
    }
}
