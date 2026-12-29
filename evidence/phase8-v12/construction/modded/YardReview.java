package dev.rsl.build;

import com.google.gson.*;
import dev.rsl.core.Json;
import dev.rsl.yard.YardDevices;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.*;
import net.minecraft.world.*;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.*;
import java.nio.file.*;
import java.util.*;

import static dev.rsl.build.ConstructionProbe.*;

/** Runs only in the independent fixture JAR. The second and third launches read the original save. */
public final class YardReview {
    private static final BlockPos SOURCE=new BlockPos(103,147,100);
    private static final BlockPos TEST=SOURCE.east(),STORE=SOURCE.east(3);
    private static Identifier id(String name){return Identifier.fromNamespaceAndPath("rsl_yard",name);}
    private static void check(boolean ok,String reason) { if(!ok) throw new IllegalStateException(reason); }
    private static void exercise(ServerLevel level, Path out) throws Exception {
        var phase=System.getProperty("rslYard.phase");
        var device=BuiltInRegistries.BLOCK.getOptional(id("emitter")).orElseThrow();
        var spacer=BuiltInRegistries.BLOCK.getOptional(id("spacer")).orElseThrow();
        var gauge=BuiltInRegistries.ITEM.getOptional(id("gauge")).orElseThrow();
        var numbers=Json.obj("rsl_yard:emitter",BuiltInRegistries.BLOCK.getId(device),
                "rsl_yard:spacer",BuiltInRegistries.BLOCK.getId(spacer),"rsl_yard:gauge",BuiltInRegistries.ITEM.getId(gauge));
        var report=Json.obj("phase",phase,"rawRegistrationNumbers",numbers,
                "stackLimit",gauge.getDefaultInstance().getMaxStackSize(),"profileId",BuildMod.profile(level).id());
        Json.write(out.resolve("registry.json"),report);
        if (phase.equals("warm")) return;
        var actor=player(level,new UUID(2413,418),"Workshop",SOURCE.south(2),true);
        var marker=level.getServer().getWorldPath(LevelResource.ROOT).resolve("rsl/yard-deployment.json");
        String key;
        if (phase.equals("original")) {
            check(level.getBlockState(SOURCE).isAir() && level.getBlockState(STORE).isAir(),"Dirty initial site");
            var plan=command(actor,"plan Bench 103 147 100 creative","PLANNED");
            key=plan.get("placementId").getAsString()+" 1";
            var installed=command(actor,"apply "+key+" 4","COMPLETE");
            report.add("installed",installed);
            Json.write(marker,Json.obj("key",key));
        } else {
            key=Json.read(marker).get("key").getAsString();
        }
        check(level.getBlockState(SOURCE).is(device) && level.getBlockState(SOURCE).getValue(YardDevices.ENABLED)
                && level.getBlockState(TEST).is(spacer) && level.getBestNeighborSignal(TEST)==12,"Wrong switch state");
        var stock=(Container)level.getBlockEntity(STORE);
        check(stock.getItem(8).is(gauge) && stock.getItem(8).getCount()==12,"Initial inventory changed");
        report.addProperty("levelBefore",level.getBestNeighborSignal(TEST));
        report.addProperty("stockBefore",stock.getItem(8).getCount());
        report.addProperty("preexisting",!phase.equals("original"));
        if (phase.equals("changed")) {
            var prior=command(actor,"apply "+key+" 4","RECOMPILE_REQUIRED");
            var plan=command(actor,"plan Bench 103 147 100 creative","RECOMPILE_REQUIRED");
            var preview=command(actor,"preview Bench 103 147 100 creative","RECOMPILE_REQUIRED");
            check(prior.toString().contains("rsl_yard:gauge") && !plan.has("deploymentId"),"Wrong item compatibility");
            var history=command(actor,"status "+key.split(" ")[0],"READY").getAsJsonObject("delivery");
            check(history.getAsJsonArray("priorProfileReadings").size()==2
                    && history.getAsJsonArray("readings").isEmpty()
                    && history.get("function").getAsString().equals("NOT_RUN")
                    && history.get("startup").getAsString().equals("NOT_RUN"),"Stale readings reused with new rules");
            report.add("existing",prior);
            report.add("history",history);
            report.add("new",plan);
            report.add("preview",preview);
        } else {
            var before=command(actor,"status "+key.split(" ")[0],"READY");
            check(before.getAsJsonArray("diff").isEmpty(),"Unexpected site difference after installation");
            report.add("readback",before);
            report.add("startup",command(actor,"verify "+key+" startup 1 enabled true switch-on","OBSERVED_MATCH"));
            report.add("function",command(actor,"verify "+key+" function 2 signal 12 receiving-block","OBSERVED_MATCH"));
            if (phase.equals("copy")) {
                var hit=new BlockHitResult(Vec3.atCenterOf(SOURCE),Direction.SOUTH,SOURCE,false);
                var interactions=new JsonArray();
                for(int target:List.of(0,12)) {
                    actor.gameMode.useItemOn(actor,level,actor.getMainHandItem(),InteractionHand.MAIN_HAND,hit);
                    int output=level.getBestNeighborSignal(TEST);
                    var status=command(actor,"status "+key.split(" ")[0],"READY");
                    check(output==target,"Click did not change modded sender");
                    check(status.getAsJsonArray("diff").isEmpty()==(target==12),"Lost enabled-state difference");
                    interactions.add(Json.obj("gt",level.getGameTime(),"power",output,
                            "enabled",level.getBlockState(SOURCE).getValue(YardDevices.ENABLED),"counts",status.get("counts")));
                }
                report.add("clicks",interactions);
            }
        }
        report.addProperty("stockAfter",stock.getItem(8).getCount());
        report.addProperty("levelAfter",level.getBestNeighborSignal(TEST));
        check(stock.getItem(8).is(gauge) && stock.getItem(8).getCount()==12 && level.getBestNeighborSignal(TEST)==12,
                "Unexpected final inventory or output");
        Json.write(out.resolve("retained.json"),report);
    }

    @GameTest(maxTicks=Integer.MAX_VALUE)
    public void observedMachine(GameTestHelper helper) {
        var level=helper.getLevel();
        Path out=Path.of(System.getProperty("rsl.root")).resolve("result");
        level.setChunkForced(6,6,true);
        level.getChunk(6,6);
        helper.startSequence().thenWaitUntil(()->helper.assertTrue(
                level.areEntitiesActuallyLoadedAndTicking(new net.minecraft.world.level.ChunkPos(6,6)),"Waiting for world"))
                .thenExecute(()->{
                    try {exercise(level,out);}
                    catch(Exception e) {throw new IllegalStateException(e);}
                }).thenSucceed();
    }
}

