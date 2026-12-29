package dev.rsl.build;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import dev.rsl.core.*;
import dev.rsl.probe.ProbeMod;
import io.netty.channel.ChannelFutureListener;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.level.*;
import net.minecraft.server.network.*;
import net.minecraft.world.Container;
import net.minecraft.world.item.*;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/** Isolated GameTest fixture. Both ServerPlayers have server-side inventories and no connected client. */
public final class BuildMultiplayer {
    private final ServerLevel world;
    private final Path output;
    private final JsonArray records = new JsonArray();
    private final BlockPos origin = new BlockPos(96,120,96);
    private CompletableFuture<Void> bridge;

    private BuildMultiplayer(ServerLevel level,Path output) { this.world = level; this.output = output; }
    public static ProbeMod.Step create(ServerLevel level,Path output) {
        var test = new BuildMultiplayer(level,output);
        level.setChunkForced(6,6,true);
        level.getChunk(6,6);
        String input = System.getProperty("rsl.input","");
        if (input.equals("circuits")) return new ConstructionProbe(level,output);
        if (input.equals("portal")) return new PortalBuildProbe(level,output);
        if (Set.of("yard","spill","spill-live","freight").contains(input)) return new WorksiteProbe(level,output,input);
        if (Set.of("interrupt","reconnect","restore").contains(input)) return new RecoveryProbe(level,output,input);
        if (input.equals("connections") || input.equals("mcp")) return BuildConnections.create(level,output);
        if (input.startsWith("copy:") || input.startsWith("copy-"))
            return test.replayCopy(UUID.fromString(input.substring(5)).toString());
        return () -> {
            if (test.bridge == null) {
                if (!level.areEntitiesActuallyLoadedAndTicking(new net.minecraft.world.level.ChunkPos(6,6))) return false;
                test.run();
                return false;
            }
            if (!test.bridge.isDone()) return false;
            test.bridge.join();
            return true;
        };
    }

    private ProbeMod.Step replayCopy(String placement) {
        return new ProbeMod.Step() {
            private ServerPlayer player;
            private final BlockPos target = new BlockPos(105,120,98);
            private final Path dir = directory(placement);
            private int observedTicks;

            public boolean advance() throws Exception {
                if (!world.areEntitiesActuallyLoadedAndTicking(new net.minecraft.world.level.ChunkPos(6,6))) return false;
                if (player == null) {
                    var plan = Json.read(dir.resolve("plan.json"),BuildSession.Plan.class);
                    check(plan.design.candidateId().equals("risky") && world.getBlockState(target.below()).is(Blocks.STONE)
                            && world.getBlockState(target).isAir(),"Wrong copied test site");
                    player = attach(plan.owner,"RslBuilderA",105.5);
                    player.snapTo(105.5,120,100.5,180,0);
                    player.getInventory().setItem(0,new ItemStack(Items.PISTON));
                    var result = call(player,"apply "+placement+" 1","COMPLETE");
                    check(result.has("rehearsal")==Boolean.getBoolean("rsl.rehearsal"),"Wrong process role");
                    check(player.getInventory().getItem(0).isEmpty(),"Piston not consumed");
                    return false;
                }
                if (++observedTicks <= 20) {
                    check(world.getBlockState(target).is(Blocks.PISTON),"Piston detached after construction");
                    if (observedTicks < 20) return false;
                    Json.write(output.resolve("placed.json"),Json.obj("placementId",placement,
                            "block",world.getBlockState(target).toString(),"ticks",observedTicks,
                            "role",Boolean.getBoolean("rsl.rehearsal") ? "COPY_REHEARSAL" : "COPY_CONFIRM",
                            "completed",new BuildLedger(dir.resolve("ledger")).completed()));
                    if (Boolean.getBoolean("rsl.rehearsal")) return true;
                    player.getInventory().setItem(0,new ItemStack(Items.IRON_PICKAXE));
                    call(player,"undo "+placement+" 1","MINING");
                    return false;
                }
                if (!world.getBlockState(target).isAir()) return false;
                var drops = world.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,
                        new net.minecraft.world.phys.AABB(target).inflate(2));
                int recovered = drops.stream().filter(e -> e.getItem().is(Items.PISTON)).mapToInt(e -> e.getItem().getCount()).sum();
                int damage = player.getInventory().getItem(0).getDamageValue();
                var ledger = new BuildLedger(dir.resolve("ledger"));
                check(recovered==1 && damage==1 && ledger.completed().isEmpty() && ledger.pending()==null,
                        "Undo did not balance the tool, real drops and journal");
                Json.write(output.resolve("dismantled.json"),Json.obj("placementId",placement,"worldAir",true,
                        "pistonDrops",recovered,"pickaxeDamage",damage,"miningTicks",observedTicks-20,
                        "receipt",Json.read(dir.resolve("ledger/0000000000000002.json"))));
                return true;
            }
        };
    }

    static Path fixture(ServerLevel level,int count) throws IOException {
        String id = "stone-" + count;
        var high = new Pos(count-1,0,0);
        var part = new Blueprint.Part("main","minecraft:overworld",Pos.ZERO,Pos.ZERO,high,Pos.ZERO,high);
        var cells = new ArrayList<Blueprint.Cell>();
        for (int i=0;i<count;i++) cells.add(new Blueprint.Cell("main",new Pos(i,0,0),"minecraft:stone",
                Map.of(),"platform",Map.of("block",new Blueprint.Source("platform.rsl",1,1,0,1,"platform","fixture",List.of()))));
        var metadata=new JsonObject();
        Semantics.stamp(metadata);
        var bp = new Blueprint(id,"a07-platform",BuildMod.profile(level).id(),"Platform",List.of(part),cells,List.of(),List.of(),List.of(),metadata);
        dev.rsl.profile.ProfileComparison.stamp(bp,BuildMod.profile(level));
        Path path = FabricLoader.getInstance().getConfigDir().resolve("rsl/"+id+".rsbp");
        BlueprintIO.write(path,bp);
        return path;
    }

    private ServerPlayer attach(UUID id,String name,double x) {
        var gp = new GameProfile(id,name);
        var player = new ServerPlayer(world.getServer(),world,gp,ClientInformation.createDefault());
        new ServerGamePacketListenerImpl(world.getServer(),new Connection(PacketFlow.SERVERBOUND),player,
                CommonListenerCookie.createInitial(gp,false)) {
            @Override public void send(Packet<?> packet,ChannelFutureListener callback) {}
        };
        player.snapTo(x,120,98.5,180,0);
        world.addNewPlayer(player);
        player.setGameMode(GameType.SURVIVAL);
        return player;
    }

    private JsonObject call(ServerPlayer p,String command,String status) throws IOException {
        var reply = BuildMod.execute(p,command);
        records.add(Json.obj("player",p.getUUID(),"command",command,"result",reply));
        Json.write(output.resolve("commands.json"),records);
        if (!status.equals(reply.get("status").getAsString())) throw new IOException(command + " expected " + status + " got " + reply);
        return reply;
    }
    private static void check(boolean result,String message) throws IOException {
        if (!result) throw new IOException(message);
    }
    private Path directory(String id) {
        return world.getServer().getWorldPath(LevelResource.ROOT).resolve("rsl/build").resolve(id);
    }

    private void run() throws Exception {
        fixture(world,1); fixture(world,2);
        for (int x=96;x<=110;x++) for (int z=96;z<=100;z++) {
            world.setBlockAndUpdate(new BlockPos(x,119,z),Blocks.STONE.defaultBlockState());
            for (int y=120;y<=123;y++) world.setBlockAndUpdate(new BlockPos(x,y,z),Blocks.AIR.defaultBlockState());
        }
        ServerPlayer a = attach(UUID.randomUUID(),"RslBuilderA",96.5);
        ServerPlayer b = attach(UUID.randomUUID(),"RslBuilderB",97.5);
        var box = new BlockPos(99,120,97);
        world.setBlockAndUpdate(box,Blocks.CHEST.defaultBlockState());
        var supply = (Container)world.getBlockEntity(box);
        supply.setItem(0,new ItemStack(Items.STONE,2));
        String id = call(a,"plan stone-2 96 120 96 survival","PLANNED").get("placementId").getAsString();
        call(b,"apply "+id+" 1","FORBIDDEN");
        call(a,"supply "+id+" 1 99 120 97","REVISED");
        call(a,"apply "+id+" 1","STALE_REVISION");
        call(a,"grant "+id+" 2 "+b.getUUID()+" build *","GRANTED");
        call(a,"grant "+id+" 2 "+b.getUUID()+" view *","GRANTED");
        call(b,"apply "+id+" 2","MISSING_MATERIAL");
        call(a,"grant "+id+" 2 "+b.getUUID()+" stock *","GRANTED");
        call(a,"claim "+id+" 2 1","CLAIMED");
        call(b,"claim "+id+" 2 1","ALREADY_CLAIMED");
        call(b,"apply "+id+" 2","APPLIED");
        check(supply.getItem(0).getCount()==1 && world.getBlockState(origin).isAir()
                && world.getBlockState(origin.east()).is(Blocks.STONE),"Double reservation or missing second block");
        call(a,"revoke "+id+" 2 "+b.getUUID()+" build *","REVOKED");
        call(b,"resume "+id+" 2","FORBIDDEN");
        check(supply.getItem(0).getCount()==1,"Debited after revoke");
        call(a,"apply "+id+" 2","COMPLETE");
        call(a,"resume "+id+" 2","COMPLETE");
        check(supply.getItem(0).isEmpty() && world.getBlockState(origin).is(Blocks.STONE),"Final stock mismatch");
        var completed = new BuildLedger(directory(id).resolve("ledger")).completed();
        check(completed.size()==2,"Expected two distinct committed operations");
        Json.write(output.resolve("shared.json"),completed);
        var archived=BlueprintIO.read(directory(id).resolve("candidate.rsbp"));
        var recorded=Json.read(directory(id).resolve("plan.json"),BuildSession.Plan.class);
        var reopened=call(a,"status "+id,"READY");
        var mismatch=BuildMod.execute(a,"status "+id,"stone-1");
        check(id.equals(recorded.deploymentId) && id.equals(reopened.get("deploymentId").getAsString())
                && archived.candidateId().equals(recorded.design.candidateId())
                && archived.candidateId().equals(reopened.get("candidateId").getAsString())
                && completed.values().stream().allMatch(row->id.equals(row.deploymentId())
                    && archived.candidateId().equals(row.candidateId()))
                && "CANDIDATE_MISMATCH".equals(mismatch.get("status").getAsString()),"Deployment identity mismatch");
        Json.write(output.resolve("deployment.json"),Json.obj("deploymentId",id,"candidateId",archived.candidateId(),
                "planRevision",recorded.planRevision,"worldId",recorded.worldId,"design",recorded.design,
                "statusRead",reopened,"otherCandidate",mismatch,"completed",completed));
        var cases = new JsonArray();
        for (int n=0;n<4;n++) {
            int x=101+n*2;
            a.snapTo(x+0.5,120,98.5,180,0);
            a.getInventory().setItem(0,new ItemStack(Items.STONE,2));
            String cid = call(a,"plan stone-1 "+x+" 120 96 survival","PLANNED").get("placementId").getAsString();
            var dir = directory(cid);
            var plan = Json.read(dir.resolve("plan.json"),BuildSession.Plan.class);
            var ledger = new BuildLedger(dir.resolve("ledger"),cid,plan.design.candidateId());
            var entry = completed.get(1).intent();
            var step = plan.design.steps().getFirst();
            var session = new BuildSession(a,dir,null,plan);
            var stock = Stock.held(session.site);
            ledger.begin(new BuildLedger.Intent(cid,1,1,a.getUUID().toString(),"survival","APPLY",step.location(),
                    entry.before(),entry.expected(),stock.snapshot(0),stock.snapshot(1)));
            var p = new BlockPos(x,120,96);
            if ((n & 1) != 0) world.setBlockAndUpdate(p,Blocks.STONE.defaultBlockState());
            if ((n & 2) != 0) a.getInventory().getItem(0).shrink(1);
            String expected = n==1 || n==2 ? "RECONCILE" : "COMPLETE";
            call(a,"resume "+cid+" 1",expected);
            call(a,"resume "+cid+" 1",expected);
            int remaining = a.getInventory().getItem(0).getCount();
            boolean placed = world.getBlockState(p).is(Blocks.STONE);
            check(remaining==(n==1?2:1) && placed==(n!=2),"Recovery replayed a one-sided change");
            cases.add(Json.obj("forcedPlacement",(n&1)!=0,"forcedDebit",(n&2)!=0,
                    "status",expected,"afterRepeatedResume",Json.obj("placed",placed,"remaining",remaining)));
            if (n==1 || n==2) {
                call(a,"settle "+cid+" 1 1 "+(n==1?"debit":"place"),"SETTLED");
                check(a.getInventory().getItem(0).getCount()==1 && world.getBlockState(p).is(Blocks.STONE),
                        "Explicit correction did not settle both sides");
            }
        }
        Json.write(output.resolve("recovery.json"),cases);
        String other = call(a,"plan stone-1 4320 120 4320 survival","PLANNED").get("placementId").getAsString();
        var unknown = call(a,"diff "+other+" 1","DIFF");
        check(unknown.getAsJsonArray("cells").get(0).getAsJsonObject().get("difference").getAsString().equals("UNKNOWN"),
                "Unloaded target was inspected as loaded");
        call(a,"apply "+other+" 1","UNAVAILABLE");
        Json.write(output.resolve("build.json"),Json.obj("status","PASS","players",List.of(a.getUUID(),b.getUUID()),
                "clientConnections",0,"sharedStockBefore",2,"sharedStockAfter",supply.getItem(0).getCount(),
                "committedSteps",completed.size(),"recovery",cases,"unloaded","UNAVAILABLE"));
        BuildSiteChecks.test(world,a,output);
        bridge = BridgeChecks.start(world,a,output);
    }
}
