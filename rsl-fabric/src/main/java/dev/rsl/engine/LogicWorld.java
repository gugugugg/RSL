package dev.rsl.engine;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.rsl.core.*;
import net.minecraft.gametest.framework.GameTestServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.*;
import java.util.Map;

import static dev.rsl.core.Json.obj;

/** A frozen, single-machine trial can leave a vanilla world for a later copy trial. */
final class LogicWorld {
    private static final String MARKER="rsl/logic-save.json";
    private final ServerLevel level;
    private final Path out,root;
    private final JsonObject world,saved,model;
    private final JsonArray rises=new JsonArray();
    final boolean reopen;
    private Boolean high;

    LogicWorld(ServerLevel level,Path out,Blueprint bp,Scenario scenario) throws IOException {
        this.level=level;
        this.out=out;
        String mode=scenario.conditions().get("logicWorld").getAsString();
        reopen=mode.equals("reopen");
        var server=level.getServer();
        root=server.getWorldPath(LevelResource.ROOT).toRealPath();
        var cwd=Path.of("").toRealPath();
        if(!(server instanceof GameTestServer) || System.getProperty("fabric-api.gametest")==null
                || !root.equals(cwd.resolve("world")) || !cwd.getParent().equals(out.toRealPath().getParent().resolve(".engine")))
            throw new IOException("LOGIC_WORLD_ISOLATION");
        var source=scenario.conditions().getAsJsonObject("world");
        var contracts=bp.metadata().getAsJsonArray("logicContracts");
        var supports=bp.metadata().getAsJsonArray("supportFaces");
        if(!Semantics.isV4(Semantics.revision(scenario.dependencies())) || scenario.trials().size()!=1
                || source==null || !(reopen?"copy":"empty").equals(source.get("kind").getAsString())
                || !reopen && !mode.equals("save") || source.has("overlays") || scenario.conditions().has("overlays")
                || bp.metadata().has("deploymentSnapshot") || supports!=null && !supports.isEmpty()
                || !bp.entities().isEmpty() || !bp.blockEntities().isEmpty() || contracts==null || contracts.size()!=1)
            throw new IOException("LOGIC_WORLD requires a single clocked logic machine in an isolated trial");
        model=contracts.get(0).getAsJsonObject();
        var identity=obj("format","rsl.logicSave/1","candidateId",bp.candidateId(),"designId",bp.designId(),
                "profileId",bp.profileId(),"minecraft",server.getServerVersion(),"seed",level.getSeed(),
                "parts",Installation.of(bp,scenario).parts());
        var marker=root.resolve(MARKER);
        if(reopen) {
            world=Json.read(out.resolve("world.json"));
            var baseline=scenario.dependencies().getAsJsonObject("worldBaseline");
            if(!"copy".equals(world.get("kind").getAsString()) || baseline==null ||
                    !baseline.get("revision").equals(world.get("worldRevision")) ||
                    !Path.of(world.get("directory").getAsString()).toRealPath().equals(root) ||
                    !baseline.getAsJsonObject("files").has(MARKER) || !Files.isRegularFile(marker))
                throw new IOException("LOGIC_WORLD_MISSING_SAVE");
            saved=Json.read(marker);
            for(var field:identity.entrySet())if(!field.getValue().equals(saved.get(field.getKey())))
                throw new IOException("LOGIC_WORLD_MISMATCH "+field.getKey());
            if(!saved.has("storage") || !saved.has("drivers") || !saved.has("rises"))
                throw new IOException("LOGIC_WORLD_INCOMPLETE_SAVE");
        } else {
            if(System.getProperty("rsl.world")!=null || Files.exists(marker))throw new IOException("LOGIC_WORLD_NOT_EMPTY");
            world=obj("kind","empty");
            saved=identity;
            saved.addProperty("runId",System.getProperty("rsl.runId",out.getFileName().toString()));
            saved.addProperty("specId",scenario.specId());
            saved.addProperty("planId",scenario.planId());
            saved.addProperty("trial",scenario.trials().getFirst().id());
        }
    }

    void attach(NativeWorlds worlds) throws IOException {
        for(var layout:worlds.levels.values())layout.reopen(saved.getAsJsonObject("drivers"));
    }

    void verifyStart(LogicTrace trace,String phase) throws IOException {
        if(reopen && !trace.storage(phase).equals(saved.get("storage")))
            throw new IOException("LOGIC_WORLD_STORAGE_MISMATCH "+phase);
    }

    // Store the actual edge inputs for an independent replay of the saved bank.
    void sample(Map<String,Integer> values) throws IOException {
        if(reopen)return;
        var clock=values.get(model.get("clock").getAsString());
        if(clock==null)throw new IOException("LOGIC_WORLD_MISSING_CLOCK");
        if(Boolean.FALSE.equals(high) && clock!=0) {
            var inputs=new JsonObject();
            for(var pin:model.getAsJsonArray("inputs")) {
                String name=pin.getAsString();
                var value=values.get(name);
                if(value==null)throw new IOException("LOGIC_WORLD_MISSING_INPUT "+name);
                inputs.addProperty(name,value!=0);
            }
            rises.add(inputs);
        }
        high=clock!=0;
    }

    void finish(LogicTrace trace,int gt,Map<String,Integer> drivers) throws IOException {
        if(reopen)return;
        saved.addProperty("gt",gt);
        saved.addProperty("nativeTime",level.getGameTime());
        saved.add("drivers",Json.GSON.toJsonTree(drivers));
        saved.add("storage",trace.storage("timelineEnd"));
        saved.add("rises",rises);
        if(!level.getServer().saveEverything(true,true,true) || !Files.isRegularFile(root.resolve("level.dat")))
            throw new IOException("LOGIC_WORLD_SAVE_FAILED");
        var marker=root.resolve(MARKER);
        Files.createDirectories(marker.getParent());
        Files.writeString(marker,Json.GSON.toJson(saved),StandardOpenOption.CREATE_NEW);
        Json.write(out.resolve("logic-world.json"),obj("directory",root.toString(),"saved",saved));
    }

    JsonObject report() {
        world.add("logicWorld",obj("mode",reopen?"reopen":"save",
                "installation",reopen?"reused":"installed","saved",saved));
        return world;
    }
}
