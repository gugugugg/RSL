package check;

import com.google.gson.*;
import com.mojang.authlib.GameProfile;
import dev.rsl.build.BuildLedger;
import dev.rsl.build.BuildMod;
import dev.rsl.core.*;
import io.netty.channel.ChannelFutureListener;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.level.*;
import net.minecraft.server.network.*;
import net.minecraft.server.permissions.*;
import net.minecraft.world.Container;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.file.*;
import java.util.*;

public final class Multipart {
    private record Site(String id,ServerLevel level,int x,String block,String facing,int slot,String item,int count) {
        BlockPos address() { return new BlockPos(x,78,163); }
        Pos pos() { return new Pos(x,78,163); }
        String dimension() { return level.dimension().identifier().toString(); }
    }

    private static final Path OUT = Path.of(System.getProperty("rsl.root"));
    private static final Pos LOCAL = new Pos(2,0,0);
    private static final Pos ANCHOR = new Pos(1,0,0);
    private final JsonArray history = new JsonArray();
    private final JsonArray readbacks = new JsonArray();
    private ServerPlayer player;
    private Site surface, lower, relocated;
    private String original, moved;
    private int clock;

    @GameTest(maxTicks=12000)
    public void containers(GameTestHelper helper) {
        var main = helper.getLevel().getServer().overworld();
        var nether = main.getServer().getLevel(Level.NETHER);
        surface = new Site("surface",main,162,"minecraft:chest","south",2,"minecraft:slime_ball",16);
        lower = new Site("lower",nether,162,"minecraft:barrel","east",8,"minecraft:redstone",11);
        relocated = new Site("lower",nether,166,"minecraft:barrel","west",8,"minecraft:redstone",11);
        for (var level : List.of(main,nether)) {
            level.setChunkForced(10,10,true);
            level.getChunk(10,10);
        }
        helper.onEachTick(() -> {
            for (var level : List.of(main,nether))
                if (!level.isLoaded(surface.address())) return;
            try {
                switch (++clock) {
                    case 1 -> prepare();
                    case 3 -> start();
                    case 13 -> {
                        sample(original,surface,"surface built");
                        travel(nether);
                    }
                    case 15 -> second();
                    case 25 -> {
                        sample(original,lower,"lower built");
                        move();
                    }
                    case 35 -> {
                        sample(moved,relocated,"lower moved");
                        verify(lower);
                        travel(main);
                    }
                    case 38 -> {
                        sample(moved,surface,"surface unchanged");
                        verify(lower);
                        verify(relocated);
                        check(main.getBlockState(relocated.address()).isAir(),"Unexpected placement in overworld");
                        Json.write(OUT.resolve("summary.json"),Json.obj("status","PASS","minecraft",main.getServer().getServerVersion(),
                                "run","rsl_multipart_test:multipart_containers","player",player.getUUID(),
                                "candidateId","supply-pair","original",original,"moved",moved,
                                "originalCommitted",receipts(original),"newCommitted",receipts(moved),
                                "stalePlacementRejected",true,"oldContainerRetained",true,"readbacks",readbacks));
                        helper.succeed();
                    }
                }
            } catch (Exception e) {
                e.printStackTrace();
                helper.fail(e.toString());
            }
        });
    }

    private void prepare() throws Exception {
        for (var level : List.of(surface.level,lower.level)) {
            for(int x=160;x<=168;x++) for(int z=161;z<=166;z++) {
                level.setBlockAndUpdate(new BlockPos(x,77,z),Blocks.STONE.defaultBlockState());
                for(int y=78;y<=81;y++) level.setBlockAndUpdate(new BlockPos(x,y,z),Blocks.AIR.defaultBlockState());
            }
        }
        var server = surface.level.getServer();
        var profile = new GameProfile(UUID.randomUUID(),"RslPair");
        player = new ServerPlayer(server,surface.level,profile,ClientInformation.createDefault());
        new ServerGamePacketListenerImpl(server,new Connection(PacketFlow.SERVERBOUND),player,
                CommonListenerCookie.createInitial(profile,false)) {
            @Override public void send(Packet<?> packet,ChannelFutureListener callback) {}
        };
        player.snapTo(162.5,78,165.5);
        surface.level.addNewPlayer(player);
        server.getPlayerList().op(player.nameAndId(),Optional.of(LevelBasedPermissionSet.GAMEMASTER),Optional.empty());
        player.setGameMode(GameType.CREATIVE);
        check(player.isCreative() && player.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER),"Creative operator required");
        var parts = new ArrayList<Blueprint.Part>();
        var cells = new ArrayList<Blueprint.Cell>();
        var containers = new ArrayList<JsonObject>();
        for (var site : List.of(surface,lower)) {
            parts.add(new Blueprint.Part(site.id,site.dimension(),ANCHOR,ANCHOR,LOCAL,ANCHOR,LOCAL));
            cells.add(new Blueprint.Cell(site.id,LOCAL,site.block,Map.of("facing",site.facing),"supply",Map.of()));
            var stack = Json.obj("slot",site.slot,"id",site.item,"count",site.count,"components",new JsonObject());
            containers.add(Json.obj("part",site.id,"pos",LOCAL,"id",site.block,"inventory",List.of(stack)));
        }
        var candidate = new Blueprint("supply-pair","a07-multipart","fixture","SupplyPair",parts,cells,
                List.of(),List.of(),containers,new JsonObject());
        Json.write(OUT.resolve("candidate.json"),candidate);
        BlueprintIO.write(FabricLoader.getInstance().getConfigDir().resolve("rsl/supply-pair.rsbp"),candidate);
    }

    private void travel(ServerLevel level) {
        check(player.teleportTo(level,162.5,78,165.5,Set.of(),180,0,false) && player.level()==level,
                "Player did not change dimension");
    }

    private JsonObject command(String operation,String expected) throws Exception {
        var result = BuildMod.execute(player,operation);
        history.add(Json.obj("tick",clock,"dimension",player.level().dimension().identifier().toString(),
                "command",operation,"result",result));
        Json.write(OUT.resolve("commands.json"),history);
        check(expected.equals(result.get("status").getAsString()),operation+" expected "+expected+" got "+result);
        return result;
    }

    private static void check(boolean ok,String message) {
        if (!ok) throw new IllegalStateException(message);
    }

    private static boolean equal(JsonElement element,Pos pos) {
        return Json.GSON.toJsonTree(pos).equals(element);
    }

    private void start() throws Exception {
        var plan = command("plan supply-pair 161 78 163 creative","PLANNED");
        original=plan.get("placementId").getAsString();
        checkMounts(plan,surface,lower);
        localHint(plan,surface);
        compare(original,surface,"MISSING");
        check(command("apply "+original+" 1 4","APPLIED").get("changed").getAsInt()==2,"Surface block and slot expected");
        check(lower.level.getBlockState(lower.address()).isAir(),"Remote edit");
    }

    private void second() throws Exception {
        compare(original,lower,"MISSING");
        command("refresh "+original+" 1","REVISED");
        localHint(command("next "+original,"READY"),lower);
        command("apply "+original+" 1 4","STALE_REVISION");
        check(command("apply "+original+" 2 4","APPLIED").get("changed").getAsInt()==2,"Lower block and slot expected");
        check(receipts(original)==4,"Expected four settled actions");
    }

    private void move() throws Exception {
        var next = command("move "+original+" 2 lower 167 78 163 +Y +Z X","PLANNED");
        moved=next.get("placementId").getAsString();
        check(!original.equals(moved),"New placement required");
        checkMounts(next,surface,relocated);
        localHint(next,relocated);
        command("resume "+original+" 2 4","STALE_PLACEMENT");
        compare(moved,relocated,"MISSING");
        verify(lower);
        check(command("apply "+moved+" 1 4","APPLIED").get("changed").getAsInt()==2,"Moved block and slot expected");
        check(receipts(moved)==2,"Moved plan touched more than one part");
    }

    private static void localHint(JsonObject report,Site local) {
        var next=report.getAsJsonObject("next");
        check(next.get("part").getAsString().equals(local.id) && next.get("dimension").getAsString().equals(local.dimension())
                && equal(next.get("world"),local.pos()) && next.get("difference").getAsString().equals("MISSING"),
                "Wrong local construction hint "+next);
    }

    private void checkMounts(JsonObject result,Site... parts) {
        var mounts = result.getAsJsonObject("mounts");
        check(mounts.size()==2,"Two parts expected");
        for (var site : parts) {
            var m = mounts.getAsJsonObject(site.id);
            var target = new Pos(site==relocated?167:161,78,163);
            check(m.get("dimension").getAsString().equals(site.dimension()) && equal(m.get("anchor"),ANCHOR)
                    && equal(m.get("target"),target),"Unexpected mount for "+site.id);
        }
    }

    private JsonObject compare(String placement,Site local,String expected) throws Exception {
        var page = command("diff "+placement+" 1","DIFF");
        JsonObject active = null;
        int remote = 0;
        for (var element : page.getAsJsonArray("cells")) {
            var cell = element.getAsJsonObject();
            if (!local.id.equals(cell.get("part").getAsString())) {
                check(cell.get("difference").getAsString().equals("UNKNOWN"),"Remote state reported as visible");
                remote++;
                continue;
            }
            check(equal(cell.get("world"),local.pos()) && cell.get("block").getAsString().equals(local.block)
                    && cell.getAsJsonObject("state").get("facing").getAsString().equals(local.facing)
                    && cell.get("difference").getAsString().equals(expected),"Placement or difference mismatch "+cell);
            active=cell;
        }
        check(remote==1 && active!=null,"Expected one visible and one remote part");
        return active;
    }

    private Path folder(String placement) {
        return surface.level.getServer().getWorldPath(LevelResource.ROOT).resolve("rsl/build").resolve(placement);
    }

    private int receipts(String placement) throws Exception {
        var ledger=new BuildLedger(folder(placement).resolve("ledger"));
        check(ledger.pending()==null,"Unsettled action");
        Json.write(OUT.resolve(placement.equals(original)?"original-ledger.json":"moved-ledger.json"),ledger.completed());
        return ledger.completed().size();
    }

    private void sample(String placement,Site site,String label) throws Exception {
        verify(site);
        var cell = compare(placement,site,"MATCH");
        var status=command("status "+placement,"READY");
        var counts=status.getAsJsonObject("counts");
        check(counts.get("MATCH").getAsInt()==2 && counts.get("UNKNOWN").getAsInt()==2,"Wrong counts "+counts);
        check(status.getAsJsonObject("next").get("difference").getAsString().equals("UNKNOWN"),"Remote hint lost");
        var plan = Json.read(folder(placement).resolve("plan.json"));
        var steps = plan.getAsJsonObject("design").getAsJsonArray("steps");
        var step=steps.asList().stream().map(JsonElement::getAsJsonObject).filter(s ->
                s.get("part").getAsString().equals(site.id) && s.get("kind").getAsString().equals("SLOT")).findFirst().orElseThrow();
        var slot = command("inspect "+placement+" "+step.get("index").getAsInt(),"DETAIL").getAsJsonObject("actual");
        var stack=slot.getAsJsonObject("stack");
        check(slot.get("slot").getAsInt()==site.slot && stack.get("id").getAsString().equals(site.item)
                && stack.get("count").getAsInt()==site.count,"Incorrect slot readback "+slot);
        readbacks.add(Json.obj("stage",label,"tick",clock,"placementId",placement,"planRevision",plan.get("planRevision"),
                "partId",site.id,"dimension",site.dimension(),"world",site.pos(),"physical",site.level.getBlockState(site.address()).toString(),
                "slot",slot,"difference",cell.get("difference"),"counts",counts));
        Json.write(OUT.resolve("readbacks.json"),readbacks);
    }

    private void verify(Site site) {
        var state=site.level.getBlockState(site.address());
        var facing=site==surface ? BlockStateProperties.HORIZONTAL_FACING : BlockStateProperties.FACING;
        check(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString().equals(site.block)
                && state.getValue(facing).getName().equals(site.facing),"Physical state mismatch "+state);
        var box=(Container)site.level.getBlockEntity(site.address());
        var stack=box.getItem(site.slot);
        check(stack.getCount()==site.count && BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().equals(site.item),
                "Actual inventory mismatch "+stack);
        for (int i=0;i<box.getContainerSize();i++)
            check(i==site.slot || box.getItem(i).isEmpty(),"Unexpected occupied slot "+i);
    }
}
