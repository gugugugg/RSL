package dev.rsl.build;

import com.google.gson.*;
import dev.rsl.core.*;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.*;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.Blocks;

import java.io.IOException;
import java.nio.file.*;
import java.util.concurrent.*;

final class BridgeChecks {
    private final JsonArray results = new JsonArray();
    private final Path file;
    private final ServerPlayer player;
    private final ServerLevel level;

    private BridgeChecks(ServerLevel world, ServerPlayer player, Path out) {
        this.level = world;
        this.file = out.resolve("bridge.json");
        this.player = player;
    }

    static CompletableFuture<Void> start(ServerLevel world, ServerPlayer player, Path out) {
        player.snapTo(108.5,120,100.5,180,0);
        player.getInventory().setItem(0,new ItemStack(Items.STONE,2));
        return CompletableFuture.runAsync(() -> {
            try { new BridgeChecks(world,player,out).run(); }
            catch (IOException error) { throw new CompletionException(error); }
        });
    }

    private JsonObject expect(String op,JsonObject answer,String status) throws IOException {
        String actual = answer.get("status").getAsString();
        results.add(Json.obj("operation",op,"expected",status,"actual",actual));
        Json.write(file,results);
        if (!status.equals(actual)) throw new IOException("Bridge "+op+" expected "+status+" got "+actual);
        return answer;
    }

    private void game(String command,String status) throws IOException {
        var reply = level.getServer().submit(() -> BuildMod.execute(player,command)).join();
        expect(command.split(" ")[0],reply,status);
    }
    private void run() throws IOException {
        Path directory = FabricLoader.getInstance().getConfigDir().resolve("rsl/bridge");
        Path view = directory.resolve("viewCheck.json");
        Path build = directory.resolve("buildCheck.json");
        game("connect viewCheck view","CONNECTED");
        var spec = Json.obj("name","stone-2","candidateId","stone-2","target",new Pos(108,120,98),"mode","survival");
        var wrongCandidate = spec.deepCopy();
        wrongCandidate.addProperty("candidateId","same-name-different-layout");
        expect("wrong preview candidate",BuildBridge.call(view,"projection_preview",wrongCandidate),"CANDIDATE_MISMATCH");
        expect("wrong plan candidate",BuildBridge.call(view,"build_plan",wrongCandidate),"CANDIDATE_MISMATCH");
        expect("projection_preview",BuildBridge.call(view,"projection_preview",spec),"PREVIEW");
        var planned = expect("build_plan",BuildBridge.call(view,"build_plan",spec),"PLANNED");
        String id = planned.get("placementId").getAsString();
        var request = Json.obj("placementId",id,"planRevision",1,"count",1);
        var query = directory.resolve("queryCheck.json");
        game("connect queryCheck query "+id,"CONNECTED");
        expect("query progress",BuildBridge.call(query,"build_status",request),"READY");
        expect("query other plan",BuildBridge.call(query,"build_status",Json.obj("placementId","another")),"FORBIDDEN");
        expect("query cannot preview",BuildBridge.call(query,"projection_preview",spec),"FORBIDDEN");
        expect("query cannot plan",BuildBridge.call(query,"build_plan",spec),"FORBIDDEN");
        expect("query cannot build",BuildBridge.call(query,"build_apply",request),"FORBIDDEN");
        game("disconnect queryCheck","REVOKED");
        expect("view cannot build",BuildBridge.call(view,"build_apply",request),"FORBIDDEN");
        game("connect buildCheck build "+id+" 1","CONNECTED");
        var other = request.deepCopy();
        other.addProperty("placementId","another");
        expect("wrong placement",BuildBridge.call(build,"build_apply",other),"FORBIDDEN");
        var stale = request.deepCopy();
        stale.addProperty("planRevision",2);
        expect("wrong revision",BuildBridge.call(build,"build_apply",stale),"STALE_REVISION");
        expect("build_apply",BuildBridge.call(build,"build_apply",request),"APPLIED");
        expect("build_status",BuildBridge.call(view,"build_status",request),"READY");
        var previous = Json.read(build);
        game("disconnect buildCheck","REVOKED");
        expect("revoked grant",BuildBridge.request(previous,"build_resume",request),"SESSION_REVOKED");
        boolean preserved = level.getServer().submit(() -> level.getBlockState(new BlockPos(108,120,98)).is(Blocks.STONE)
                && level.getBlockState(new BlockPos(109,120,98)).isAir() && player.getInventory().countItem(Items.STONE)==1).join();
        if (!preserved || Files.exists(build)) throw new IOException("Revocation did not preserve stock or remove the grant");
        game("connect buildCheck build "+id+" 1","CONNECTED");
        expect("build_resume",BuildBridge.call(build,"build_resume",request),"COMPLETE");
        game("disconnect buildCheck","REVOKED");
        game("disconnect viewCheck","REVOKED");
        boolean completed = level.getServer().submit(() -> level.getBlockState(new BlockPos(109,120,98)).is(Blocks.STONE)
                && player.getInventory().countItem(Items.STONE)==0).join();
        if (!completed) throw new IOException("Resume did not finish the last step");
        Json.write(file,Json.obj("status","PASS","checks",results,"stockBefore",2,"stockAfterRevocation",1,"stockAfterResume",0));
    }
}
