package dev.rsl.client;

import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import java.nio.file.*;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.screenshot.TestScreenshotOptions;
import net.minecraft.core.BlockPos;
import com.mojang.blaze3d.platform.InputConstants;

public final class ProjectionTest implements FabricClientGameTest {
    @Override public void runTest(ClientGameTestContext context) {
        if(!"preview".equals(System.getProperty("rsl.mode")) && !"construction-preview".equals(System.getProperty("rsl.mode"))) return;
        Path input=Path.of(System.getProperty("rsl.input")).toAbsolutePath();
        Path out=Path.of(System.getProperty("rsl.root"),System.getProperty("rsl.runId")).toAbsolutePath();
        try {
            Files.createDirectories(out);
            try(var world=context.worldBuilder().create()) {
                context.waitTicks(20);
                if(Boolean.getBoolean("rsl.placementReview")) {
                    ProjectionReview.run(context,world,input,out);
                    return;
                }
                context.takeScreenshot(TestScreenshotOptions.of("initial-world").disableCounterPrefix().withDestinationDir(out));
                world.getServer().runCommand("fill -3 79 -3 12 92 14 minecraft:air");
                world.getServer().runCommand("gamemode spectator @a");
                world.getServer().runCommand("tp @a 5 85 7");
                context.waitTicks(40);
                context.runOnClient(mc -> { RslClient.load(input); RslClient.setTarget(new Pos(0,80,0)); });
                context.waitTicks(15);
                context.getInput().lookAt(new BlockPos(3,81,2));
                context.waitTicks(5);
                context.getInput().pressKey(InputConstants.KEY_K);
                context.waitTicks(10);
                var result=context.computeOnClient(mc -> {
                    var c=RslClient.selected;
                    if(c==null || !RslClient.worldPos(c).equals(new Pos(3,81,2))) throw new AssertionError("输出格未被准星选中："+(c==null?"none":RslClient.worldPos(c)));
                    if(mc.getPerTickGizmos().isEmpty()) throw new AssertionError("客户端没有投影图元");
                    return Json.obj("candidateId",RslClient.blueprint.candidateId(), "input",input.toString(), "part",RslClient.part.id(),"anchor",RslClient.part.anchor(),"target",RslClient.target,
                       "local",c.pos(),"world",RslClient.worldPos(c),"block",c.block(),"sources",c.sources(),"gizmoCount",mc.getPerTickGizmos().size());
                });
                context.runOnClient(mc -> mc.gui.hud.getChat().clearMessages(false));
                context.getInput().lookAt(new BlockPos(1,81,1));
                context.waitTicks(5);
                context.takeScreenshot(TestScreenshotOptions.of("projection-selected").disableCounterPrefix().withDestinationDir(out));
                context.getInput().lookAt(new BlockPos(2,81,2));
                context.waitTicks(5); context.getInput().pressKey(InputConstants.KEY_K); context.waitTicks(5);
                context.runOnClient(mc -> {
                    if(RslClient.selected==null || !RslClient.worldPos(RslClient.selected).equals(new Pos(2,81,2))) throw new AssertionError("上游中继器未被准星选中");
                    mc.gui.hud.getChat().clearMessages(false);
                });
                context.getInput().lookAt(new BlockPos(1,81,1)); context.waitTicks(5);
                context.takeScreenshot(TestScreenshotOptions.of("projection-upstream").disableCounterPrefix().withDestinationDir(out));
                Path revised=input.resolveSibling("repaired.rsbp");
                if(Files.isRegularFile(revised)) {
                    context.runOnClient(mc -> { RslClient.load(revised); RslClient.setTarget(new Pos(0,80,0)); mc.gui.hud.getChat().clearMessages(false); });
                    context.waitTicks(10);
                    String revisedId=context.computeOnClient(mc -> RslClient.blueprint.candidateId());
                    result.addProperty("revisedCandidateId", revisedId);
                    context.takeScreenshot(TestScreenshotOptions.of("projection-repaired").disableCounterPrefix().withDestinationDir(out));
                }
                if(Boolean.getBoolean("rsl.buildReview")) exerciseBuild(context,world,input,out);
                if(Boolean.getBoolean("rsl.crossReview")) exerciseCrossDimension(context,world,input,out);
                Json.write(out.resolve("projection.json"),result);
                try(var screenshots=Files.list(out)) {
                    for(var image:screenshots.filter(p->p.getFileName().toString().endsWith(".png")).toList()) {
                        var bitmap=javax.imageio.ImageIO.read(image.toFile());
                        boolean nonBlack=false;
                        for(int y=0;y<bitmap.getHeight() && !nonBlack;y++) for(int x=0;x<bitmap.getWidth();x++) if((bitmap.getRGB(x,y)&0xffffff)!=0) { nonBlack=true; break; }
                        if(!nonBlack) throw new AssertionError("截图全黑，无法验收画面："+image);
                    }
                }
            }
        } catch(Exception e) { throw new RuntimeException("Projection client test failed",e); }
    }
    private static void exerciseCrossDimension(ClientGameTestContext context,net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext world,Path input,Path out) throws Exception {
        var bp=dev.rsl.core.BlueprintIO.read(input); var main=bp.parts().getFirst();
        var aux=new dev.rsl.core.Blueprint.Part("aux","minecraft:the_nether",main.anchor(),main.min().add(6,0,0),main.max().add(6,0,0),main.runMin().add(6,0,0),main.runMax().add(6,0,0));
        var cells=new java.util.ArrayList<>(bp.cells());
        for(var c:bp.cells()) if(c.part().equals(main.id())) cells.add(new dev.rsl.core.Blueprint.Cell("aux",c.pos().add(6,0,0),c.block(),c.state(),c.owner(),c.sources()));
        var fixture=new dev.rsl.core.Blueprint("ui-crossdim-fixture",bp.designId(),bp.profileId(),"UI cross-dimension fixture",java.util.List.of(main,aux),cells,bp.ports(),bp.entities(),bp.blockEntities(),bp.metadata());
        context.runOnClient(mc -> { Path dir=RslClient.root(mc); Files.createDirectories(dir); Path file=dir.resolve("ui-crossdim.rsbp"); dev.rsl.core.BlueprintIO.write(file,fixture); RslClient.load(file); });
        var plan=world.getServer().computeOnServer(server -> { var p=server.getPlayerList().getPlayers().getFirst(); var result=dev.rsl.build.BuildMod.execute(p,"plan ui-crossdim 4 80 4 creative +Y -X X 1 0 0"); p.sendSystemMessage(net.minecraft.network.chat.Component.literal("[RSL] "+result)); return result; });
        Json.write(out.resolve("cross-plan.json"),plan); if(!"PLANNED".equals(plan.get("status").getAsString())) throw new AssertionError("跨维度计划失败："+plan);
        String id=plan.get("placementId").getAsString(); context.waitFor(mc -> RslClient.mountedCount()==2,ClientGameTestContext.NO_TIMEOUT); clientCommand(context,"/rsl parts all");
        var a=fixture.cells().stream().filter(c->c.part().equals("main")&&c.pos().equals(new Pos(0,0,0))).findFirst().orElseThrow();
        var b=fixture.cells().stream().filter(c->c.part().equals("aux")&&c.pos().equals(new Pos(6,0,0))).findFirst().orElseThrow();
        context.runOnClient(mc -> { if(!RslClient.displayed(a)||RslClient.displayed(b)) throw new AssertionError("主世界跨维度过滤错误"); });
        var before=world.getServer().computeOnServer(server -> { var player=server.getPlayerList().getPlayers().getFirst(); var d=dev.rsl.build.BuildMod.execute(player,"diff "+id+" 1"); player.sendSystemMessage(net.minecraft.network.chat.Component.literal("[RSL] "+d)); return d; });
        Json.write(out.resolve("cross-overworld-diff.json"),before);
        if(before.getAsJsonArray("cells").asList().stream().map(e->e.getAsJsonObject()).noneMatch(r->r.get("part").getAsString().equals("aux")&&r.get("difference").getAsString().equals("UNKNOWN"))) throw new AssertionError("异维度未标为 UNKNOWN");
        world.getServer().runCommand("tp @a 8 87 8"); context.waitTicks(10); context.getInput().lookAt(new BlockPos(3,81,3)); context.waitTicks(5); context.runOnClient(mc -> mc.gui.hud.getChat().clearMessages(false));
        context.takeScreenshot(TestScreenshotOptions.of("cross-overworld").disableCounterPrefix().withDestinationDir(out));
        world.getServer().runCommand("execute in minecraft:the_nether run forceload add -16 -16 16 16");
        world.getServer().runCommand("execute in minecraft:the_nether run fill -4 78 -10 12 92 10 minecraft:air");
        world.getServer().runCommand("execute in minecraft:the_nether run tp @a 8 87 8");
        context.waitFor(mc -> mc.level!=null && mc.level.dimension().identifier().toString().equals("minecraft:the_nether"),ClientGameTestContext.NO_TIMEOUT); context.waitTicks(20);
        context.runOnClient(mc -> { if(RslClient.displayed(a)||!RslClient.displayed(b)) throw new AssertionError("下界跨维度过滤错误"); });
        var after=world.getServer().computeOnServer(server -> { var player=server.getPlayerList().getPlayers().getFirst(); var d=dev.rsl.build.BuildMod.execute(player,"diff "+id+" 1"); player.sendSystemMessage(net.minecraft.network.chat.Component.literal("[RSL] "+d)); return d; });
        Json.write(out.resolve("cross-nether-diff.json"),after);
        if(after.getAsJsonArray("cells").asList().stream().map(e->e.getAsJsonObject()).noneMatch(r->r.get("part").getAsString().equals("main")&&r.get("difference").getAsString().equals("UNKNOWN"))) throw new AssertionError("主世界未标为 UNKNOWN");
        context.getInput().lookAt(new BlockPos(3,81,-3)); context.waitTicks(8); context.runOnClient(mc -> mc.gui.hud.getChat().clearMessages(false));
        context.takeScreenshot(TestScreenshotOptions.of("cross-nether").disableCounterPrefix().withDestinationDir(out));
    }
    private static void clientCommand(ClientGameTestContext context,String command) {
        context.getInput().pressKey(InputConstants.KEY_T); context.getInput().typeChars(command); context.getInput().pressKey(InputConstants.KEY_RETURN); context.waitTicks(4);
    }
    private static void exerciseBuild(ClientGameTestContext context,net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext world,Path input,Path out) throws Exception {
        var bp=dev.rsl.core.BlueprintIO.read(input); var main=bp.parts().getFirst();
        var aux=new dev.rsl.core.Blueprint.Part("aux",main.dimension(),main.anchor(),main.min().add(6,0,0),main.max().add(6,0,0),main.runMin().add(6,0,0),main.runMax().add(6,0,0));
        var cells=new java.util.ArrayList<>(bp.cells());
        for(var c:bp.cells()) if(c.part().equals(main.id())) cells.add(new dev.rsl.core.Blueprint.Cell("aux",c.pos().add(6,0,0),c.block(),c.state(),c.owner(),c.sources()));
        var fixture=new dev.rsl.core.Blueprint("ui-multipart-fixture",bp.designId(),bp.profileId(),"UI multipart fixture",java.util.List.of(main,aux),cells,bp.ports(),bp.entities(),bp.blockEntities(),bp.metadata());
        Path path=context.computeOnClient(mc -> { Path dir=RslClient.root(mc); Files.createDirectories(dir); Path file=dir.resolve("ui-multipart.rsbp"); dev.rsl.core.BlueprintIO.write(file,fixture); RslClient.load(file); return file; });
        var plan=world.getServer().computeOnServer(server -> { var p=server.getPlayerList().getPlayers().getFirst(); var result=dev.rsl.build.BuildMod.execute(p,"plan ui-multipart 4 80 4 creative +Y -X X 1 0 0"); p.sendSystemMessage(net.minecraft.network.chat.Component.literal("[RSL] "+result)); return result; });
        Json.write(out.resolve("build-plan.json"),plan);
        if(!"PLANNED".equals(plan.get("status").getAsString())) throw new AssertionError("多分区计划失败："+plan);
        String id=plan.get("placementId").getAsString();
        context.waitFor(mc -> RslClient.mountedCount()==2,ClientGameTestContext.NO_TIMEOUT);
        clientCommand(context,"/rsl parts all");
        context.runOnClient(mc -> {
            if(!RslClient.showAllParts || !RslClient.transform.at(new Pos(1,0,0)).equals(new Pos(4,80,4))) throw new AssertionError("旋转镜像或显式锚点不匹配");
            var a=fixture.cells().stream().filter(c->c.part().equals("main")&&c.pos().equals(new Pos(0,0,0))).findFirst().orElseThrow();
            var b=fixture.cells().stream().filter(c->c.part().equals("aux")&&c.pos().equals(new Pos(6,0,0))).findFirst().orElseThrow();
            if(!RslClient.displayed(a)||!RslClient.displayed(b)||RslClient.worldPos(a).equals(RslClient.worldPos(b))) throw new AssertionError("两分区未同时显示");
        });
        world.getServer().runCommand("tp @a 8 87 8"); context.waitTicks(15); context.getInput().lookAt(new BlockPos(3,81,0)); context.waitTicks(5);
        context.runOnClient(mc -> mc.gui.hud.getChat().clearMessages(false));
        context.takeScreenshot(TestScreenshotOptions.of("build-multipart").disableCounterPrefix().withDestinationDir(out));
        clientCommand(context,"/rsl lock");
        context.runOnClient(mc -> { if(!RslClient.isLocked("main")) throw new AssertionError("锁定失败"); Pos before=RslClient.target; try { RslClient.setTarget(before.add(1,0,0)); throw new AssertionError("锁定分区被移动"); } catch(IllegalArgumentException expected) { if(!RslClient.target.equals(before)) throw new AssertionError("锁定后落点变化"); } });
        clientCommand(context,"/rsl lock");
        Pos originalTarget=context.computeOnClient(mc -> RslClient.target);
        clientCommand(context,"/rsl nudge 1 0 0");
        context.runOnClient(mc -> { if(!RslClient.target.equals(originalTarget.add(1,0,0))) throw new AssertionError("锚点微调失败"); });
        clientCommand(context,"/rsl nudge -1 0 0");
        context.runOnClient(mc -> { if(!RslClient.target.equals(originalTarget)) throw new AssertionError("锚点微调回退失败"); });
        var diff=world.getServer().computeOnServer(server -> {
            var p=server.getPlayerList().getPlayers().getFirst(); var first=dev.rsl.build.BuildMod.execute(p,"diff "+id+" 1");
            var rows=first.getAsJsonArray("cells"); com.google.gson.JsonObject firstStone=null,secondStone=null,repeater=null;
            for(var e:rows) { var row=e.getAsJsonObject(); if(!"main".equals(row.get("part").getAsString())) continue; String block=row.get("block").getAsString(); if(block.equals("minecraft:stone")) { if(firstStone==null) firstStone=row; else if(secondStone==null) secondStone=row; } if(repeater==null && block.equals("minecraft:repeater")) repeater=row; }
            if(firstStone==null||secondStone==null||repeater==null) throw new AssertionError("差异夹具缺少方块");
            Pos a=Json.GSON.fromJson(firstStone.get("world"),Pos.class),b=Json.GSON.fromJson(secondStone.get("world"),Pos.class),c=Json.GSON.fromJson(repeater.get("world"),Pos.class);
            p.level().setBlock(new BlockPos(a.x(),a.y(),a.z()),net.minecraft.world.level.block.Blocks.STONE.defaultBlockState(),3);
            p.level().setBlock(new BlockPos(b.x(),b.y(),b.z()),net.minecraft.world.level.block.Blocks.GOLD_BLOCK.defaultBlockState(),3);
            var state=dev.rsl.engine.NativeBlocks.decode("minecraft:repeater",Json.GSON.fromJson(repeater.get("state"),new com.google.gson.reflect.TypeToken<java.util.Map<String,String>>(){}.getType()));
            var delay=net.minecraft.world.level.block.RepeaterBlock.DELAY; state=state.setValue(delay,state.getValue(delay)%4+1);
            p.level().setBlock(new BlockPos(c.x(),c.y(),c.z()),state,3);
            var actual=dev.rsl.build.BuildMod.execute(p,"diff "+id+" 1"); p.sendSystemMessage(net.minecraft.network.chat.Component.literal("[RSL] "+actual)); return actual;
        });
        Json.write(out.resolve("build-diff.json"),diff);
        var statuses=new java.util.HashSet<String>(); for(var e:diff.getAsJsonArray("cells")) statuses.add(e.getAsJsonObject().get("difference").getAsString());
        if(!statuses.containsAll(java.util.Set.of("MATCH","MISSING","OCCUPIED","STATE_DIFFERENT"))) throw new AssertionError("现场差异不完整："+statuses);
        var row=diff.getAsJsonArray("cells").get(0).getAsJsonObject(); Pos first=Json.GSON.fromJson(row.get("world"),Pos.class); String firstPart=row.get("part").getAsString(), firstStatus=row.get("difference").getAsString();
        context.waitFor(mc -> BuildGuide.testDifference(firstPart,first).equals(firstStatus),ClientGameTestContext.NO_TIMEOUT);
        context.waitTicks(6); context.runOnClient(mc -> mc.gui.hud.getChat().clearMessages(false));
        context.takeScreenshot(TestScreenshotOptions.of("build-differences").disableCounterPrefix().withDestinationDir(out));
        clientCommand(context,"/rsl slice 81"); context.runOnClient(mc -> { if(!Integer.valueOf(81).equals(RslClient.sliceY)) throw new AssertionError("切片失败"); });
        context.runOnClient(mc -> mc.gui.hud.getChat().clearMessages(false)); context.waitTicks(3);
        context.takeScreenshot(TestScreenshotOptions.of("build-slice").disableCounterPrefix().withDestinationDir(out));
        clientCommand(context,"/rsl slice all"); clientCommand(context,"/rsl conflict");
        context.runOnClient(mc -> { if(RslClient.eventWorld==null || RslClient.selected==null || !java.util.Set.of("OCCUPIED","STATE_DIFFERENT","UNKNOWN").contains(BuildGuide.testDifference(RslClient.selected.part(),RslClient.eventWorld))) throw new AssertionError("未定位到现场冲突"); mc.gui.hud.getChat().clearMessages(false); }); context.waitTicks(3);
        context.takeScreenshot(TestScreenshotOptions.of("build-conflict").disableCounterPrefix().withDestinationDir(out));
    }
}

