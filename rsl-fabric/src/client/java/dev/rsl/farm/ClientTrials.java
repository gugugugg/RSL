package dev.rsl.farm;

import com.google.gson.JsonObject;
import dev.rsl.core.Json;
import dev.rsl.core.Scenario;
import dev.rsl.engine.NativeRun;
import dev.rsl.probe.ProbeMod;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.gui.screens.worldselection.PresetEditor;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.flat.FlatLayerInfo;
import net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Execute the normal frozen candidate in isolated single-player worlds with or without a live actor. */
final class ClientTrials {
    private ClientTrials() {}
    private record Run(ProbeMod.Experiment experiment,TrialParticipant binding) {}

    static void run(ClientGameTestContext context,Path manifest) {
        try {
            var jobs=Json.read(manifest).getAsJsonArray("runs");
            for(var e:jobs)if(!execute(context,e.getAsJsonObject()))return;
        } catch(IOException ex) { throw new IllegalStateException("Client trial inputs",ex); }
    }

    private static void empty(WorldCreationUiState ui,long seed) {
        ui.setSeed(Long.toString(seed));
        ui.setGenerateStructures(false);
        ui.setGameMode(WorldCreationUiState.SelectedGameMode.CREATIVE);
        var settings=ui.getSettings();
        var biome=settings.worldgenLoadContext().lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS);
        var flat=new FlatLevelGeneratorSettings(Optional.empty(),biome,List.of());
        flat.getLayersInfo().add(new FlatLayerInfo(1,Blocks.AIR));
        flat.updateLayers();
        ui.setSettings(settings.withDimensions(PresetEditor.flatWorldConfigurator(flat)));
    }
    private static boolean execute(ClientGameTestContext context,JsonObject job) throws IOException {
        var dir=Path.of(job.get("directory").getAsString());
        var plan=Json.read(dir.resolve("scenario.json"),Scenario.class);
        if(!plan.conditions().getAsJsonObject("world").get("kind").getAsString().equals("empty"))
            throw new IOException("Client trial requires an empty world");
        String actor=job.has("actor")?job.get("actor").getAsString():null;
        if(actor!=null && !plan.conditions().has("player."+actor))throw new IOException("Unknown actor "+actor);
        long seed=job.get("levelSeed").getAsLong();
        String previous=System.getProperty("rsl.runId");
        System.setProperty("rsl.runId",dir.getFileName().toString());
        try(var world=context.worldBuilder().adjustSettings(ui->empty(ui,seed)).create()) {
            var server=world.getServer();
            var session=server.computeOnServer(s->{
                var player=s.getPlayerList().getPlayers().getFirst();
                TrialParticipant binding=null;
                try {
                    if(s.overworld().getSeed()!=seed)throw new IOException("Wrong client world seed");
                    binding=TrialParticipant.open(player,actor);
                    var step=NativeRun.create(s.overworld(),dir,dir);
                    return new Run(ProbeMod.start(s.overworld(),step,dir),binding);
                } catch(Exception ex) {
                    if(binding!=null)binding.close();
                    if(ex instanceof IOException && String.valueOf(ex.getMessage()).startsWith("RECOMPILE_REQUIRED")
                            && Files.isRegularFile(dir.resolve("active-profile.json")))return null;
                    throw new IllegalStateException("Client trial setup",ex);
                }
            });
            if(session==null)return false;
            server.waitFor(s->session.experiment.finished,ClientGameTestContext.NO_TIMEOUT);
            var receipt=server.computeOnServer(s->{
                var player=s.getPlayerList().getPlayers().getFirst();
                var result=obj("connected",player.connection.isAcceptingMessages(),"clientId",player.getUUID(),
                        "mode",player.gameMode().getName(),"attached",session.binding.attached(),
                        "actor",actor,"trial",plan.trials().getFirst().id(),"levelSeed",s.overworld().getSeed(),
                        "candidateInput","candidate.rsbp","specId",plan.specId(),"runId",dir.getFileName().toString());
                session.binding.close();
                return result;
            });
            Json.write(dir.resolve("client.json"),receipt);
            if(session.experiment.error!=null)throw new IllegalStateException(session.experiment.error);
            if(actor!=null && !session.binding.attached())throw new IOException("Actor did not attach "+actor);
            return true;
        } finally {
            if(previous==null)System.clearProperty("rsl.runId");else System.setProperty("rsl.runId",previous);
        }
    }
}
