package dev.rsl.build;

import com.google.gson.*;
import com.mojang.authlib.GameProfile;
import dev.rsl.core.Json;
import dev.rsl.core.Blueprint;
import dev.rsl.core.BlueprintIO;
import dev.rsl.core.Pos;
import dev.rsl.core.Semantics;
import dev.rsl.probe.ProbeMod;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.embedded.EmbeddedChannel;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.network.*;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.level.*;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.Container;
import net.minecraft.world.item.*;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** GameTest peers enter directly at PLAY. All command packets traverse vanilla game codecs. */
final class BuildConnections {
    private final ServerLevel world;
    private final Path out;
    private final Path grants = FabricLoader.getInstance().getConfigDir().resolve("rsl/bridge");
    private final JsonArray events = new JsonArray();
    private final BlockPos origin = new BlockPos(96,120,96);
    private Container supply;
    private CompletableFuture<Void> running;
    private String id;
    private Path folder;

    private BuildConnections(ServerLevel level,Path output) { world = level; out = output; }
    static ProbeMod.Step create(ServerLevel level, Path output) {
        var test = new BuildConnections(level,output);
        return () -> {
            if (!level.areEntitiesActuallyLoadedAndTicking(new ChunkPos(6,6))) return false;
            if (test.running == null) {
                test.prepare();
                test.running = CompletableFuture.runAsync(() -> {
                    try { test.run(); }
                    catch (Exception ex) { throw new CompletionException(ex); }
                });
            }
            if (!test.running.isDone()) return false;
            test.running.join();
            return true;
        };
    }

    private void prepare() throws IOException {
        if ("mcp".equals(System.getProperty("rsl.input"))) return;
        BuildMultiplayer.fixture(world,3);
        BuildMultiplayer.fixture(world,2);
        BuildMultiplayer.fixture(world,1);
        var meta=new JsonObject();
        Semantics.stamp(meta);
        var profile=BuildMod.profile(world);
        var parts=new ArrayList<Blueprint.Part>();
        var cells=new ArrayList<Blueprint.Cell>();
        var actors=new ArrayList<JsonObject>();
        for (var part:List.of("east","west")) {
            var end=new Pos(0,0,1);
            parts.add(new Blueprint.Part(part,"minecraft:overworld",Pos.ZERO,Pos.ZERO,end,Pos.ZERO,end));
            cells.add(new Blueprint.Cell(part,Pos.ZERO,"minecraft:repeater",Map.of("delay","3","facing","north"),part,Map.of()));
            actors.add(Json.obj("part",part,"name",part+".post","id","minecraft:armor_stand",
                    "pos",Json.obj("x",.5,"y",0,"z",1.5)));
        }
        var tuning=new Blueprint("adjust-pair","adjust-fixture",profile.id(),"Tuning",parts,cells,List.of(),actors,List.of(),meta);
        dev.rsl.profile.ProfileComparison.stamp(tuning,profile);
        BlueprintIO.write(grants.getParent().resolve("tuning.rsbp"),tuning);
        for (int x=95;x<=100;x++) for (int z=95;z<=100;z++) {
            world.setBlockAndUpdate(new BlockPos(x,119,z),Blocks.STONE.defaultBlockState());
            for (int y=120;y<=123;y++) world.setBlockAndUpdate(new BlockPos(x,y,z),Blocks.AIR.defaultBlockState());
        }
        var box = new BlockPos(99,120,97);
        world.setBlockAndUpdate(box,Blocks.CHEST.defaultBlockState());
        supply = (Container)world.getBlockEntity(box);
        supply.setItem(0,new ItemStack(Items.STONE,3));
    }

    private static void check(boolean ok,String message) {
        if (!ok) throw new IllegalStateException(message);
    }
    private <T> T server(java.util.function.Supplier<T> work) { return world.getServer().submit(work).join(); }

    private final class Peer {
        final GameProfile profile;
        final ServerPlayer player;
        final Connection connection = new Connection(PacketFlow.SERVERBOUND);
        final EmbeddedChannel channel;
        final Queue<JsonObject> replies = new ArrayDeque<>();
        int logins;
        int commands;
        int teleportId;

        Peer(GameProfile profile, double x) {
            this.profile = profile;
            channel = new EmbeddedChannel(new ChannelInitializer<Channel>() {
                @Override protected void initChannel(Channel ch) {
                    var pipe = ch.pipeline();
                    Connection.configureInMemoryPipeline(pipe,PacketFlow.SERVERBOUND);
                    pipe.replace("decoder","inbound_config",new UnconfiguredPipelineHandler.Inbound());
                    pipe.addLast(new ChannelOutboundHandlerAdapter() {
                        @Override public void write(ChannelHandlerContext ctx,Object msg,ChannelPromise promise) throws Exception {
                            if (msg instanceof ClientboundLoginPacket) logins++;
                            if (msg instanceof ClientboundPlayerPositionPacket move) teleportId=move.id();
                            if (msg instanceof ClientboundSystemChatPacket chat) {
                                String text = chat.content().getString();
                                if (text.startsWith("[RSL] ")) replies.add(JsonParser.parseString(text.substring(6)).getAsJsonObject());
                            }
                            super.write(ctx,msg,promise);
                        }
                    });
                    connection.configurePacketHandler(pipe);
                }
            });
            var server = world.getServer();
            connection.setupOutboundProtocol(GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(server.registryAccess())));
            player = new ServerPlayer(server,world,profile,ClientInformation.createDefault());
            player.snapTo(x,120,98.5,180,0);
            server.getPlayerList().placeNewPlayer(connection,player,CommonListenerCookie.createInitial(profile,false));
            player.setGameMode(GameType.SURVIVAL);
            channel.runPendingTasks();
            channel.releaseOutbound();
            check(logins==1 && online(),"Login failed for "+player.getPlainTextName());
        }

        boolean online() {
            return connection.isConnected() && world.getServer().getPlayerList().getPlayer(player.getUUID())==player
                    && world.getPlayerByUUID(player.getUUID())==player && !player.isRemoved();
        }

        void stand(int x,int z) {
            server(()->{
                player.connection.teleport(x+.5,120,z+.5,180,0);
                player.connection.tick();
                channel.flushOutbound();
                channel.runPendingTasks();
                new ServerboundAcceptTeleportationPacket(teleportId,player.getX(),player.getY(),player.getZ(),
                        player.getYRot(),player.getXRot()).handle(player.connection);
                new ServerboundPlayerLoadedPacket().handle(player.connection);
                check(player.connection.hasClientLoaded(),"Client did not acknowledge loading");
                return null;
            });
        }
        void use(BlockPos at, double top) {
            server(()->{
                var point=net.minecraft.world.phys.Vec3.atBottomCenterOf(at).add(0,top-.0001,0);
                player.connection.tick();
                var delta=point.subtract(player.getEyePosition());
                float yaw=(float)Math.toDegrees(Math.atan2(-delta.x,delta.z));
                float pitch=(float)-Math.toDegrees(Math.atan2(delta.y,delta.horizontalDistance()));
                new ServerboundMovePlayerPacket.Rot(yaw,pitch,true,false).handle(player.connection);
                var hit=world.clip(new net.minecraft.world.level.ClipContext(player.getEyePosition(),point,
                        net.minecraft.world.level.ClipContext.Block.OUTLINE,net.minecraft.world.level.ClipContext.Fluid.NONE,player));
                check(hit.getBlockPos().equals(at) && hit.getDirection()==net.minecraft.core.Direction.UP && player.isWithinBlockInteractionRange(at,0),
                        "Cannot reach advised face "+hit);
                var codec=GameProtocols.SERVERBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(world.registryAccess()),player.connection).codec();
                var bytes=Unpooled.buffer();
                codec.encode(bytes,new ServerboundUseItemOnPacket(net.minecraft.world.InteractionHand.MAIN_HAND,hit,1));
                channel.writeInbound(bytes);
                channel.runPendingTasks();
                return null;
            });
        }
        void place(BlockPos target) {
            use(target.below(),1);
            check(server(()->world.getBlockState(target).is(Blocks.STONE) && player.getMainHandItem().isEmpty()),
                    "Player use did not place and consume stone at "+target+" "+server(()->world.getBlockState(target)+" hand="+player.getMainHandItem()
                    +" at="+player.position()+" ready="+player.connection.hasClientLoaded()+" canUse="+world.mayInteract(player,target)));
        }

        JsonObject command(String operation, String expected) throws IOException {
            server(() -> {
                check(online(),"Command while offline");
                // Bridge actions also send their own status notifications to the player.
                channel.flushOutbound();
                replies.clear();
                var codec = GameProtocols.SERVERBOUND_TEMPLATE.bind(
                        RegistryFriendlyByteBuf.decorator(world.registryAccess()),player.connection).codec();
                var bytes = Unpooled.buffer();
                codec.encode(bytes,new ServerboundChatCommandPacket("rslbuild "+operation));
                channel.writeInbound(bytes);
                channel.runPendingTasks();
                commands++;
                return null;
            });
            var reply = server(() -> {
                channel.flushOutbound();
                channel.releaseOutbound();
                return replies.poll();
            });
            check(reply!=null,"No response for "+operation.split(" ")[0]);
            record(player.getPlainTextName(),operation.split(" ")[0],reply,expected);
            return reply;
        }

        void close() {
            server(() -> {
                channel.close().syncUninterruptibly();
                connection.handleDisconnection();
                channel.finishAndReleaseAll();
                check(!connection.isConnected() && player.isRemoved()
                        && world.getServer().getPlayerList().getPlayer(player.getUUID())==null
                        && world.getPlayerByUUID(player.getUUID())==null,"Player still present after network close");
                return null;
            });
        }
    }

    private void record(String actor,String action,JsonObject result,String expected) throws IOException {
        String status = result.get("status").getAsString();
        events.add(Json.obj("actor",actor,"action",action,"expected",expected,"actual",status,"changed",result.get("changed")));
        Json.write(out.resolve("events.json"),events);
        check(status.equals(expected),action+" expected "+expected+" got "+status);
    }
    private void site(int done) throws IOException {
        var ledger = new BuildLedger(folder.resolve("ledger"));
        var completed = ledger.completed();
        check(completed.size()==done && ledger.pending()==null,"Unexpected journal after "+done+" placements");
        server(() -> {
            check(supply.getItem(0).getCount()==3-done,"Material imbalance after "+done+" placements");
            for (int i=0;i<3;i++) check(world.getBlockState(origin.east(i)).is(i<done ? Blocks.STONE : Blocks.AIR),
                    "Placement mismatch after "+done+" placements");
            return null;
        });
        events.add(Json.obj("committed",done,"remainingStock",3-done,"placed",done));
        Json.write(out.resolve("events.json"),events);
    }

    private void run() throws Exception {
        var owner = server(() -> new Peer(new GameProfile(UUID.randomUUID(),"RslOwner"),96.5));
        var worker = server(() -> new Peer(new GameProfile(UUID.randomUUID(),"RslWorker"),97.5));
        check(server(() -> owner.online() && worker.online() && owner.channel != worker.channel),"Missing independent peers");
        if ("mcp".equals(System.getProperty("rsl.input"))) {
            try { external(owner,worker); } finally { worker.close(); owner.close(); }
            return;
        }
        id = owner.command("plan stone-3 96 120 96 survival","PLANNED").get("placementId").getAsString();
        folder = world.getServer().getWorldPath(LevelResource.ROOT).resolve("rsl/build").resolve(id);
        worker.command("apply "+id+" 1","FORBIDDEN");
        owner.command("supply "+id+" 1 99 120 97","REVISED");
        String rev = id+" 2";
        for (String role : List.of("view","build","stock"))
            owner.command("grant "+rev+" "+worker.player.getUUID()+" "+role+" *","GRANTED");
        worker.command("claim "+rev+" 1","CLAIMED");
        owner.command("claim "+rev+" 1","ALREADY_CLAIMED");
        owner.command("connect ownerNet build "+rev,"CONNECTED");
        worker.command("connect workerNet build "+rev,"CONNECTED");
        var request = Json.obj("placementId",id,"planRevision",2,"count",1);
        var ownerFile = grants.resolve("ownerNet.json");
        var workerFile = grants.resolve("workerNet.json");
        var previous = Json.read(workerFile);
        record("worker","build_apply",BuildBridge.call(workerFile,"build_apply",request),"APPLIED");
        site(1);
        worker.close();
        check(Files.notExists(workerFile) && Files.isRegularFile(ownerFile) && server(owner::online),
                "Disconnect did not revoke just the worker");
        record("old worker","after disconnect",BuildBridge.request(previous,"build_resume",request),"SESSION_REVOKED");
        site(1);
        var back = server(() -> new Peer(worker.profile,97.5));
        check(back.player!=worker.player && back.channel!=worker.channel && back.player.getUUID().equals(worker.player.getUUID()),
                "Did not create a new connection for the original player");
        var saved = Json.read(folder.resolve("plan.json"),BuildSession.Plan.class);
        var response = back.command("status "+id,"READY");
        check(saved.placementId.equals(response.get("placementId").getAsString())
                && saved.planRevision==2 && response.get("planRevision").getAsInt()==2,"Wrong plan after reconnect");
        back.command("connect workerNet build "+rev,"CONNECTED");
        record("old worker","after reconnect",BuildBridge.request(previous,"build_resume",request),"SESSION_REVOKED");
        record("new worker","build_resume",BuildBridge.call(workerFile,"build_resume",request),"APPLIED");
        site(2);
        var contested = race(ownerFile,request,workerFile,request);
        int total=0;
        for (int i=0;i<2;i++) {
            var reply = contested.get(i);
            record(i==0?"owner":"new worker","simultaneous resume",reply,"COMPLETE");
            total += reply.get("changed").getAsInt();
        }
        check(total==1,"Both requests must share the final placement");
        site(3);
        Json.write(out.resolve("shared.json"),new BuildLedger(folder.resolve("ledger")).completed());
        independentPlans(owner,back);
        assisted(owner,back);
        tune(owner,back);
        back.close();
        owner.close();
        check(Files.notExists(workerFile) && Files.notExists(ownerFile),"Leaked grants");
        Json.write(out.resolve("connections.json"),Json.obj("status","PASS","transport","Netty EmbeddedChannel PLAY",
                "players",List.of(owner.player.getUUID(),worker.player.getUUID()),"connections",owner.logins+worker.logins+back.logins,
                "commands",owner.commands+worker.commands+back.commands,"reconnectedPlayer",back.player.getUUID(),
                "disconnectCleanedGrant",true,"planRevision",2,"placementId",id,"stockBefore",3,"stockAfter",0,
                "raceRequests",2,"racePlaced",1,"finalCommitted",3,"competingPlans","PASS"));
    }

    private void external(Peer owner,Peer worker) throws Exception {
        var exchange=Files.createDirectories(Path.of(System.getProperty("rsl.root")).resolve("mcp"));
        var file=grants.getParent().resolve("twin-fail.rsbp");
        var candidate=dev.rsl.core.BlueprintIO.read(file);
        server(()->{
            world.getServer().getPlayerList().op(new net.minecraft.server.players.NameAndId(owner.profile),
                    Optional.of(net.minecraft.server.permissions.LevelBasedPermissionSet.GAMEMASTER),Optional.empty());
            owner.player.setGameMode(GameType.CREATIVE);
            return null;
        });
        owner.command("connect ownerView view","CONNECTED");
        worker.command("connect workerView view","CONNECTED");
        var info=Json.obj("name","twin-fail","mode","creative","candidateId",candidate.candidateId(),
                "target",Json.obj("x",100,"y",150,"z",100),"ownerView",grants.resolve("ownerView.json").toAbsolutePath().toString(),
                "workerView",grants.resolve("workerView.json").toAbsolutePath().toString());
        var response=exchange(exchange,1,info);
        id=UUID.fromString(response.get("placementId").getAsString()).toString();
        int rev=response.get("planRevision").getAsInt();
        info.addProperty("placementId",id);
        info.addProperty("planRevision",rev);
        String plan=id+" "+rev;
        folder=world.getServer().getWorldPath(LevelResource.ROOT).resolve("rsl/build").resolve(id);
        var saved=Json.read(folder.resolve("plan.json"),BuildSession.Plan.class);
        check(saved.planRevision==rev && saved.owner.equals(owner.player.getUUID())
                && candidate.candidateId().equals(saved.design.candidateId()),"Unexpected external deployment");
        exchange(exchange,2,info);
        owner.command("grant "+plan+" "+worker.player.getUUID()+" view *","GRANTED");
        exchange(exchange,3,info);
        check(new BuildLedger(folder.resolve("ledger")).completed().isEmpty(),"Viewers changed the world");
        owner.command("connect ownerBuild build "+plan,"CONNECTED");
        info.addProperty("ownerBuild",grants.resolve("ownerBuild.json").toAbsolutePath().toString());
        exchange(exchange,4,info);
        var committed=new BuildLedger(folder.resolve("ledger")).completed();
        check(!committed.isEmpty(),"External client did not commit an action");
        owner.command("disconnect ownerBuild","REVOKED");
        owner.command("revoke "+plan+" "+worker.player.getUUID()+" view *","REVOKED");
        exchange(exchange,5,info);
        var latest=new BuildLedger(folder.resolve("ledger"));
        check(latest.completed().equals(committed) && latest.pending()==null,"Action after revocation");
        Json.write(out.resolve("mcp.json"),Json.obj("status","PASS","transport","Netty EmbeddedChannel PLAY",
                "deployment",id,"candidate",candidate.candidateId(),"committed",committed,"roles",events));
    }

    private JsonObject exchange(Path exchange,int phase,JsonObject info) throws Exception {
        var answer=exchange.resolve("out-"+phase+".json");
        try (var watcher=FileSystems.getDefault().newWatchService()) {
            exchange.register(watcher,StandardWatchEventKinds.ENTRY_CREATE,StandardWatchEventKinds.ENTRY_MODIFY);
            info.addProperty("phase",phase);
            BuildLedger.write(exchange.resolve("in-"+phase+".json"),info);
            while(!Files.isRegularFile(answer)) {
                var key=watcher.take();
                key.pollEvents();
                if (!key.reset()) throw new IOException("External exchange directory removed");
            }
            var result=Json.read(answer);
            if (result.has("error")) throw new IOException("External phase "+phase+" stopped");
            return result;
        }
    }
    private void assisted(Peer owner,Peer worker) throws Exception {
        server(()->{
            for(int x=101;x<=108;x++) for(int z=100;z<=104;z++)
                world.setBlockAndUpdate(new BlockPos(x,119,z),Blocks.STONE.defaultBlockState());
            return null;
        });
        owner.stand(102,102);
        worker.stand(103,102);
        server(()->{
            for(var peer:List.of(owner,worker)) {
                var bag=peer.player.getInventory();
                bag.setItem(bag.getSelectedSlot(),new ItemStack(Items.STONE));
            }
            return null;
        });
        var plan=owner.command("plan stone-2 102 120 100 assist","PLANNED");
        String id=plan.get("placementId").getAsString();
        owner.command("grant "+id+" 1 "+worker.player.getUUID()+" view *","GRANTED");
        owner.command("apply "+id+" 1 2","ASSIST_ONLY");
        var trace=new JsonArray();
        int n=0;
        for(var peer:List.of(owner,worker)) {
            var hint=peer.command("next "+id,"READY").getAsJsonObject("next");
            var target=dev.rsl.engine.NativeBlocks.blockPos(Json.GSON.fromJson(hint.get("world"),dev.rsl.core.Pos.class));
            check(target.equals(new BlockPos(102+n,120,100)),"Wrong recommendation "+hint);
            peer.place(target);
            var after=peer.command("status "+id,"READY");
            check(after.getAsJsonObject("counts").get("MATCH").getAsInt()==++n,"Observed progress did not advance");
            trace.add(Json.obj("player",peer.player.getUUID(),"hint",hint,"interaction","ServerboundUseItemOnPacket",
                    "used",1,"after",after.get("counts")));
        }
        var next=owner.command("plan stone-1 104 120 100 survival","PLANNED").get("placementId").getAsString();
        owner.command("resume "+next+" 1","MISSING_MATERIAL");
        owner.stand(104,102);
        server(()->{owner.player.getInventory().setItem(1,new ItemStack(Items.STONE));return null;});
        owner.command("refresh "+next+" 1","REVISED");
        owner.command("apply "+next+" 1","STALE_REVISION");
        var resumed=owner.command("resume "+next+" 2","COMPLETE");
        check(server(()->owner.player.getInventory().countItem(Items.STONE)==0 && world.getBlockState(new BlockPos(104,120,100)).is(Blocks.STONE)),
                "Replenishment was not balanced");
        Json.write(out.resolve("assist.json"),Json.obj("mode","assist","deployment",id,"steps",trace,"autoAfterReplenishment",resumed));
    }

    private List<JsonObject> race(Path first,JsonObject a,Path second,JsonObject b) throws Exception {
        var gate = new CountDownLatch(2);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var races = new ArrayList<Future<JsonObject>>();
            for (var entry : List.of(Map.entry(first,a),Map.entry(second,b))) races.add(threads.submit(() -> {
                gate.countDown();
                gate.await();
                return BuildBridge.call(entry.getKey(),"build_resume",entry.getValue());
            }));
            return List.of(races.get(0).get(),races.get(1).get());
        }
    }

    private void tune(Peer owner,Peer worker) throws Exception {
        server(()->{
            for(int x:List.of(105,107))
                world.setBlockAndUpdate(new BlockPos(x,120,100),Blocks.REPEATER.defaultBlockState());
            return null;
        });
        owner.stand(105,103);
        worker.stand(107,103);
        var first=owner.command("plan tuning - - - assist east=105,120,100 west=107,120,100","PLANNED");
        String id=first.get("placementId").getAsString();
        owner.command("grant "+id+" 1 "+worker.player.getUUID()+" view west","GRANTED");
        var history=new JsonArray();
        int revision=1;
        for(var peer:List.of(owner,worker)) {
            int x=peer==owner?105:107;
            var hint=peer.command("next "+id,"READY").getAsJsonObject("next");
            check(hint.get("interactions").getAsInt()==2 && hint.has("stand") && hint.has("orientation")
                    && hint.has("item") && hint.has("face"),"Missing tuning details "+hint);
            var at=new BlockPos(x,120,100);
            peer.use(at,.125);
            var pending=peer.command("next "+id,"READY").getAsJsonObject("next");
            check(pending.get("step").equals(hint.get("step")) && pending.get("interactions").getAsInt()==1,
                    "One click counted as two "+pending);
            peer.use(at,.125);
            check(server(()->world.getBlockState(at).getValue(net.minecraft.world.level.block.RepeaterBlock.DELAY)==3),
                    "Repeater still mismatched");
            history.add(Json.obj("player",peer.player.getUUID(),"start",hint,"afterOne",pending,
                    "method","ServerboundUseItemOnPacket","afterTwo",3));
        }
        for(var peer:List.of(owner,worker)) {
            var hint=peer.command("next "+id,"READY").getAsJsonObject("next");
            var target=dev.rsl.engine.NativeBlocks.blockPos(Json.GSON.fromJson(hint.get("world"),Pos.class));
            server(()->{
                var bag=peer.player.getInventory();
                bag.setItem(bag.getSelectedSlot(),new ItemStack(Items.ARMOR_STAND));
                return null;
            });
            peer.use(target.below(),1);
            var needed=peer.command("next "+id,"READY").getAsJsonObject("next");
            check(needed.get("difference").getAsString().equals("BIND_REQUIRED"),"Entity was not observed "+needed);
            var row=peer.command("inspect "+id+" "+hint.get("step"),"DETAIL");
            var uuid=row.getAsJsonObject("actual").getAsJsonArray("unbound").get(0).getAsString();
            var bound=owner.command("bind "+id+" "+revision+++" "+hint.get("step")+" "+uuid,"REVISED");
            check(server(()->peer.player.getMainHandItem().isEmpty()),"Assisted entity did not consume item");
            history.add(Json.obj("player",peer.player.getUUID(),"hint",hint,"afterUse",needed,
                    "method","ServerboundUseItemOnPacket","uuid",uuid,"bound",bound));
            if (peer==owner) {
                worker.command("next "+id,"FORBIDDEN");
                owner.command("grant "+id+" "+revision+" "+worker.player.getUUID()+" view west","GRANTED");
            }
        }
        var done=owner.command("status "+id,"READY");
        check(done.getAsJsonObject("counts").get("MATCH").getAsInt()==4,"Two players did not complete tuning");
        Json.write(out.resolve("tuning.json"),Json.obj("mode","assist","history",history,"final",done));
    }

    private void independentPlans(Peer owner, Peer worker) throws Exception {
        server(() -> { supply.setItem(0,new ItemStack(Items.STONE)); return null; });
        var requests = new ArrayList<JsonObject>();
        for (int i=0;i<2;i++) {
            Peer peer = i==0 ? owner : worker;
            var plan = peer.command("plan stone-1 "+(96+i)+" 120 97 survival","PLANNED");
            String placement = plan.get("placementId").getAsString();
            peer.command("supply "+placement+" 1 99 120 97","REVISED");
            peer.command("connect race"+i+" build "+placement+" 2","CONNECTED");
            requests.add(Json.obj("placementId",placement,"planRevision",2,"count",1));
        }
        var replies = race(grants.resolve("race0.json"),requests.get(0),grants.resolve("race1.json"),requests.get(1));
        var report = new JsonArray();
        int placed = 0;
        for (int i=0;i<2;i++) {
            var location = origin.south().east(i);
            String placement = requests.get(i).get("placementId").getAsString();
            var ledger = new BuildLedger(folder.getParent().resolve(placement).resolve("ledger"));
            boolean done = server(() -> world.getBlockState(location).is(Blocks.STONE));
            check(ledger.pending()==null && ledger.completed().size()==(done?1:0),"Unbalanced receipts");
            record(i==0?"owner":"new worker","different targets, last stone",replies.get(i),done?"COMPLETE":"MISSING_MATERIAL");
            if (done) placed++;
            report.add(Json.obj("placementId",placement,"target",location.toShortString(),
                    "status",replies.get(i).get("status"),"placed",done,"committed",ledger.completed().size()));
        }
        check(placed==1 && server(() -> supply.getItem(0).isEmpty()
                && owner.player.getInventory().countItem(Items.STONE)==0
                && worker.player.getInventory().countItem(Items.STONE)==0),"Single remaining stone was lost or duplicated");
        Json.write(out.resolve("competition.json"),Json.obj("stockBefore",1,"stockAfter",0,"placed",placed,"plans",report));
    }
}
