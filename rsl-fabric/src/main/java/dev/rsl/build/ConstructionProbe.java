package dev.rsl.build;

import com.google.gson.*;
import com.mojang.authlib.GameProfile;
import dev.rsl.core.*;
import dev.rsl.probe.ProbeMod;
import io.netty.channel.ChannelFutureListener;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.*;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.*;
import net.minecraft.server.level.*;
import net.minecraft.server.network.*;
import net.minecraft.server.players.NameAndId;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.storage.LevelResource;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.engine.NativeBlocks.blockPos;

/** GameTest builder. The separate, loader-free process never receives a placement function. */
final class ConstructionProbe implements ProbeMod.Step {
    final ServerLevel level;
    final Path output;
    final JsonObject installations = new JsonObject();
    final Set<ChunkPos> chunks = new LinkedHashSet<>();
    final Map<String,BlockPos> inputs = new LinkedHashMap<>();
    ServerPlayer actor;
    int age;

    ConstructionProbe(ServerLevel level, Path output) {
        this.level = level;
        this.output = output;
        for (int x = 64; x <= 67; x++) {
            chunks.add(new ChunkPos(x,64));
            level.setChunkForced(x,64,true);
            level.getChunk(x,64);
        }
    }

    static ServerPlayer player(ServerLevel level, UUID id, String name, BlockPos at, boolean creative) {
        var gp = new GameProfile(id,name);
        var player = new ServerPlayer(level.getServer(),level,gp,ClientInformation.createDefault());
        new ServerGamePacketListenerImpl(level.getServer(),new Connection(PacketFlow.SERVERBOUND),player,
                CommonListenerCookie.createInitial(gp,false)) {
            @Override public void send(Packet<?> packet,ChannelFutureListener callback) {}
        };
        player.snapTo(at.getX()+.5,at.getY(),at.getZ()+.5,180,0);
        level.addNewPlayer(player);
        if (creative) level.getServer().getPlayerList().op(new NameAndId(gp),
                Optional.of(net.minecraft.server.permissions.LevelBasedPermissionSet.GAMEMASTER),Optional.empty());
        player.setGameMode(creative ? GameType.CREATIVE : GameType.SURVIVAL);
        return player;
    }
    static JsonObject command(ServerPlayer actor, String command, String... accepted) {
        JsonObject result = BuildMod.execute(actor,command);
        if (!Arrays.asList(accepted).contains(result.get("status").getAsString()))
            throw new IllegalStateException(command + " expected " + Arrays.toString(accepted)+" got "+result.toString().substring(0,Math.min(700,result.toString().length())));
        return result;
    }
    private void build(String name,String label,Pos mount) throws IOException {
        var folder = FabricLoader.getInstance().getConfigDir().resolve("rsl");
        Blueprint bp = BlueprintIO.read(folder.resolve(name+".rsbp"));
        var answer = command(actor,"plan "+name+" "+mount.key().replace(',',' ')+" creative","PLANNED");
        var id = answer.get("placementId").getAsString();
        Json.write(output.resolve(label+"-preview.json"),answer);
        var first = command(actor,"apply "+id+" 1 17","APPLIED");
        var done = command(actor,"resume "+id+" 1 "+bp.cells().size(),"COMPLETE");
        var design = Json.read(level.getServer().getWorldPath(LevelResource.ROOT).resolve("rsl/build/"+id+"/plan.json"), BuildSession.Plan.class);
        var transform = design.design.mounts().get("main").transform();
        var cells = new JsonArray();
        for (var cell : bp.cells()) if (cell.material())
            cells.add(Json.obj("pos",cell.pos(),"block",cell.block(),"state",cell.state()));
        var ports = new JsonObject();
        for (var port : bp.ports()) {
            ports.add(port.name(),Json.obj("pos",port.pos(),"outside",port.outside(),"direction",port.direction()));
            if (port.direction().equals("input")) inputs.put(port.name(),blockPos(transform.at(port.outside())));
        }
        installations.add(label,Json.obj("candidateId",bp.candidateId(),"designId",bp.designId(),
                "name",bp.name(),"cells",cells,"ports",ports,"deploymentId",id,"mount",mount,
                "worldId",design.worldId,"planRevision",design.planRevision,
                "firstBatch",first.get("changed"),"secondBatch",done.get("changed")));
    }
    private void controls() {
        var stands = new LinkedHashSet<BlockPos>();
        stands.add(inputs.get("a").south(2));
        stands.add(inputs.get("b").south(2));
        stands.add(inputs.get("clk").east(2));
        for (var p : stands) {
            if (!level.getBlockState(p.below()).isAir()) throw new IllegalStateException("Occupied stand "+p);
            level.setBlockAndUpdate(p.below(), Blocks.STONE.defaultBlockState());
        }
        for (var p : inputs.values()) {
            if (!level.getBlockState(p.below()).isAir() || !level.getBlockState(p).isAir())
                throw new IllegalStateException("Occupied external input "+p);
            level.setBlockAndUpdate(p.below(), Blocks.STONE.defaultBlockState());
            level.setBlockAndUpdate(p, Blocks.LEVER.defaultBlockState().setValue(LeverBlock.FACE, AttachFace.FLOOR)
                    .setValue(LeverBlock.FACING, Direction.NORTH));
        }
    }
    public boolean advance() throws Exception {
        if (!chunks.stream().allMatch(level::areEntitiesActuallyLoadedAndTicking)) return false;
        if (actor==null) {
            actor = player(level,UUID.randomUUID(),"RslOperator",new BlockPos(1024,132,1024),true);
            build("HalfAdder","adder",new Pos(1026,128,1024));
            build("Counter","counter",new Pos(1056,128,1024));
            controls();
            return false;
        }
        if (++age<24) return false;
        for (var e : installations.entrySet()) {
            var installation = e.getValue().getAsJsonObject();
            var status=command(actor,"status "+installation.get("deploymentId").getAsString(),"READY");
            Json.write(output.resolve(e.getKey()+"-installed.json"),status);
            if (!status.getAsJsonArray("diff").isEmpty()) throw new IOException("Installation diverged in "+e.getKey());
            installation.add("observed",status.get("counts"));
        }
        Json.write(output.resolve("circuits.json"),installations);
        for (var chunk:chunks) level.setChunkForced(chunk.x(),chunk.z(),false);
        level.setChunkForced(6,6,false);
        level.getServer().saveEverything(true,true,true);
        var mods=new TreeMap<String,String>();
        FabricLoader.getInstance().getAllMods().forEach(m->mods.put(m.getMetadata().getId(),m.getMetadata().getVersion().getFriendlyString()));
        Json.write(output.resolve("loaded-mods.json"),mods);
        Json.write(output.resolve("handoff.json"),Json.obj("path",level.getServer().getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize().toString(),
                "gameTime",level.getGameTime(),"operator",actor.getUUID(),"operatorKind","GameTest ServerPlayer",
                "externalControls",inputs.keySet(),"verificationDelayGt",age,"worldSaved",true,
                "minecraft",mods.get("minecraft"),"rsl",mods.get("rsl_probe"),"fabricLoader",mods.get("fabricloader")));
        return true;
    }
}
