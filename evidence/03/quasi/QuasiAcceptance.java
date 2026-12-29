import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.authlib.GameProfile;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.gametest.framework.GameTestMainUtil;
import net.minecraft.gametest.framework.TestFunctionLoader;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.*;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.*;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** A vanilla test function. No loader, replacement block behavior or external network connection. */
public final class QuasiAcceptance {
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String TEST = "circuits:quasi_ports";
    private record Point(int x, int y, int z) {
        BlockPos at(BlockPos anchor) { return anchor.offset(x, y, z); }
        static Point of(BlockPos p) { return new Point(p.getX(), p.getY(), p.getZ()); }
    }
    private record Cell(Point pos, String block, Map<String, String> state) {}
    private record Port(Point pos, Point outside, String direction) {}
    private record Circuit(String candidateId, String designId, String name, List<Cell> cells, Map<String, Port> ports) {}

    private record Action(int gt,String click,Map<String,Integer> expect) {}
    private record Run(int warmup,int end,List<Action> actions) {}
    private final Run run;

    private record Placement(BlockPos pos, BlockState state) {
        int order() {
            if (state.is(Blocks.REDSTONE_WIRE)) return 3;
            if (state.getBlock() instanceof BaseTorchBlock) return 2;
            if (state.getBlock() instanceof DiodeBlock) return 1;
            return 0;
        }
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        var pack = Files.createDirectories(Path.of("packs/fixture"));
        var instances = Files.createDirectories(pack.resolve("data/circuits/test_instance"));
        Files.writeString(pack.resolve("pack.mcmeta"), JSON.toJson(Map.of("pack", Map.of(
                "description", "Lever interaction and port timing", "min_format", 129, "max_format", 129))));
        Files.writeString(instances.resolve("quasi_ports.json"), JSON.toJson(Map.of(
                "type", "minecraft:function", "environment", "minecraft:default", "function", TEST,
                "structure", "minecraft:empty", "required", true, "setup_ticks", 1, "max_ticks", Integer.MAX_VALUE)));
        TestFunctionLoader.registerLoader(reg -> reg.accept(
                ResourceKey.create(Registries.TEST_FUNCTION, Identifier.parse(TEST)), QuasiAcceptance::start));
        // GameTestMainUtil owns its universe directory. Always supply a new, unoccupied path.
        Path world = Files.createTempDirectory(Path.of("."), "copy-").resolve("universe");
        GameTestMainUtil.runGameTestServer(new String[]{"--universe", world.toString(), "--tests", TEST,
                "--packs", "packs", "--report", "gametest.xml"}, ignored -> {});
    }

    private static void start(GameTestHelper helper) {
        try {
            new QuasiAcceptance(helper).step();
        } catch (Throwable t) {
            t.printStackTrace();
            helper.fail(t.toString());
        }
    }

    private final GameTestHelper helper;
    private final ServerLevel level;
    private final Map<String, Object> summary = new LinkedHashMap<>();
    private final Map<String, BlockPos> ports = new LinkedHashMap<>(), levers = new LinkedHashMap<>();
    private final Map<String, BlockPos> stands = new HashMap<>();
    private final Map<BlockPos, Placement> placements = new LinkedHashMap<>();
    private final Set<ChunkPos> chunks = new LinkedHashSet<>();
    private final Map<ChunkPos, LevelChunk> original = new LinkedHashMap<>();
    private final List<Map<String, Object>> snapshots = new ArrayList<>();
    private final List<Object> interactions = new ArrayList<>(), chunkHistory = new ArrayList<>();
    private final StringBuilder wave = new StringBuilder("gameTime\tgt");
    private EmbeddedChannel channel;
    private ServerPlayer player;
    private boolean awaitingPlacement;
    private int seq, checks;
    private enum Stage { LOAD, BEFORE, UNLOAD, RELOAD, AFTER }
    private Stage stage = Stage.LOAD;
    private long startGt;
    private Map<String, String> saved;

    private QuasiAcceptance(GameTestHelper helper) throws IOException {
        this.helper = helper;
        level = helper.getLevel();
        var server = level.getServer();

        var input=JSON.fromJson(Files.readString(Path.of("circuit.json")),Circuit.class);
        run=JSON.fromJson(Files.readString(Path.of("test.json")),Run.class);

        summary.put("minecraft", server.getServerVersion());
        summary.put("server", server.getClass().getName());
        summary.put("serverModCheck", server.getModdedStatus().fullDescription());
        summary.put("published", server.isPublished());
        summary.put("packs", server.getPackRepository().getSelectedIds());
        summary.put("enabledFeatures", FeatureFlags.REGISTRY.toNames(level.enabledFeatures())
                .stream().map(Identifier::toString).sorted().toList());
        summary.put("redstoneExperiments", level.enabledFeatures().contains(FeatureFlags.REDSTONE_EXPERIMENTS));
        summary.put("classpath", System.getProperty("java.class.path").split(java.io.File.pathSeparator));
        summary.put("interaction", "offline ServerPlayer, EmbeddedChannel, ServerboundUseItemOnPacket");

        summary.put("circuit",Map.of("name",input.name,"candidateId",input.candidateId,"designId",input.designId));
        check(!server.isPublished() && !server.isDedicatedServer(), "Expected the unpublished GameTest server");
        BlockPos origin=new BlockPos(1028,128,1028);
        capture(input,origin);
        for(String name:levers.keySet()) {
            var lever=levers.get(name);
            var normal=lever.subtract(ports.get(name));
            stands.put(name,lever.offset(normal.multiply(2)));
        }
        
        for(var name:List.of("p","q")) {
            ports.put(name+".direct",ports.get(name));
            ports.put(name+".above",ports.get(name));
            ports.put(name+".head",ports.get(name));
        }
        for(String name:ports.keySet())wave.append('\t').append(name);
        wave.append('\n');

        for (BlockPos p : new LinkedHashSet<>(stands.values())) place(p.below(), Blocks.STONE.defaultBlockState());
        for (BlockPos p : levers.values()) {
            place(p.below(), Blocks.STONE.defaultBlockState());
            place(p, Blocks.LEVER.defaultBlockState().setValue(LeverBlock.FACE, AttachFace.FLOOR)
                    .setValue(LeverBlock.FACING, Direction.NORTH));
        }
        summary.put("portPositions", positions(ports));
        summary.put("leverPositions", positions(levers));

        summary.put("origin",Point.of(origin));
        summary.put("machineCells",input.cells.size());

        summary.put("totalWithFixtures", placements.size());
        force(true);
    }

    private static Map<String, Point> positions(Map<String, BlockPos> ps) {
        var data = new LinkedHashMap<String, Point>();
        ps.forEach((name, pos) -> data.put(name, Point.of(pos)));
        return data;
    }

    private void capture(Circuit circuit, BlockPos origin) {
        for (Cell cell : circuit.cells) {
            BlockState state = BuiltInRegistries.BLOCK.getOptional(Identifier.parse(cell.block)).orElseThrow().defaultBlockState();
            for (var e : cell.state.entrySet()) {
                var prop = state.getBlock().getStateDefinition().getProperty(e.getKey());
                state = set(state, prop, e.getValue());
            }
            if (state.is(Blocks.REDSTONE_WIRE)) {
                for (var side : RedstoneWireBlock.PROPERTY_BY_DIRECTION.values()) state = state.setValue(side, RedstoneSide.SIDE);
            }
            place(cell.pos.at(origin), state);
        }
        circuit.ports.forEach((name, port) -> {
            ports.put(name, port.pos.at(origin));
            if (port.direction.equals("input")) levers.put(name, port.outside.at(origin));
        });
    }

    private static <T extends Comparable<T>> BlockState set(BlockState s, Property<T> prop, String value) {
        return s.setValue(prop, prop.getValue(value).orElseThrow());
    }

    private void place(BlockPos p, BlockState state) {
        check(placements.putIfAbsent(p, new Placement(p, state)) == null, "Overlapping fixture at " + p);
        chunks.add(ChunkPos.unpack(ChunkPos.pack(p)));
    }

    private void install() {
        var order = placements.values().stream().sorted(Comparator.comparingInt(Placement::order)).toList();
        for (var it : order) {
            check(level.getBlockState(it.pos).isAir(), "Occupied " + it.pos);
            level.setBlockAndUpdate(it.pos, it.state);
        }
        for (var it : order) {
            if (it.state.is(Blocks.REDSTONE_WIRE)) {
                var state = Block.updateFromNeighbourShapes(level.getBlockState(it.pos), level, it.pos);
                level.setBlockAndUpdate(it.pos, state);
            }
        }
        verifyInstallation();
    }

    private void verifyInstallation() {
        for (var it : placements.values()) {
            var actual = level.getBlockState(it.pos);
            check(actual.is(it.state.getBlock()) && actual.canSurvive(level, it.pos), "Lost block at " + it.pos);
            for (var prop : actual.getProperties()) {
                if (Set.of("facing", "delay", "mode", "face").contains(prop.getName()))
                    check(actual.getValue(prop).equals(it.state.getValue(prop)), "Changed " + prop + " at " + it.pos);
            }
        }
    }

    private void force(boolean enabled) {
        for (var c : chunks) {
            level.setChunkForced(c.x(), c.z(), enabled);
            if (enabled) level.getChunk(c.x(), c.z());
        }
    }

    private boolean ready() {
        return chunks.stream().allMatch(c -> level.isPositionTickingWithEntitiesLoaded(c.pack())
                && level.areEntitiesActuallyLoadedAndTicking(c)
                && level.getChunkSource().getChunkNow(c.x(), c.z()) != null);
    }

    private void chunks(String label) {
        for (ChunkPos c : chunks) {
            var live = level.getChunkSource().getChunkNow(c.x(), c.z());
            chunkHistory.add(Map.of("stage", label, "gameTime", level.getGameTime(), "x", c.x(), "z", c.z(),
                    "forced", level.getForceLoadedChunks().contains(c.pack()),
                    "ticking", level.isPositionTickingWithEntitiesLoaded(c.pack()),
                    "entities", level.areEntitiesActuallyLoadedAndTicking(c),
                    "present", live != null, "sameObject", live != null && original.get(c) == live,
                    "objectId", System.identityHashCode(live)));
        }
    }

    private void join(String firstStand) {
        var profile = new GameProfile(UUID.randomUUID(), "CircuitTester");
        var cookie = CommonListenerCookie.createInitial(profile, false);
        var server = level.getServer();
        player = new ServerPlayer(server, level, profile, cookie.clientInformation());
        var pos = stands.get(firstStand);
        player.setPos(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5);
        var connection = new Connection(PacketFlow.SERVERBOUND);
        channel = new EmbeddedChannel(connection);
        server.getPlayerList().placeNewPlayer(connection, player, cookie);
        player.connection.tick();
        acknowledgePosition();
        new ServerboundPlayerLoadedPacket().handle(player.connection);
        player.setGameMode(GameType.SURVIVAL);
        summary.put("playerMode", player.gameMode().name());
        check(player.connection.hasClientLoaded(), "Player load acknowledgement failed");
    }

    private void acknowledgePosition() {
        // The vanilla server batches outbound packets until the end of the current world tick.
        channel.flushOutbound();
        channel.runPendingTasks();
        Object message;
        boolean acknowledged = false;
        while ((message = channel.readOutbound()) != null) {
            if (message instanceof ClientboundPlayerPositionPacket position) {
                new ServerboundAcceptTeleportationPacket(position.id(), player.getX(), player.getY(), player.getZ(),
                        player.getYRot(), player.getXRot()).handle(player.connection);
                acknowledged = true;
            }
        }
        check(acknowledged, "No position packet for the offline player");
    }

    private void leave() {
        level.getServer().getPlayerList().remove(player);
        channel.finishAndReleaseAll();
        player = null;
    }

    private void approach(String name) {
        BlockPos stand = stands.get(name);
        if (!player.blockPosition().equals(stand)) {
            player.connection.teleport(stand.getX() + 0.5, stand.getY(), stand.getZ() + 0.5, 0, 0);
            awaitingPlacement = true;
        }
    }

    private void use(String name) {
        BlockPos lever = levers.get(name);
        check(!awaitingPlacement && player.blockPosition().equals(stands.get(name)), "Player not at " + name);
        check(player.gameMode() == GameType.SURVIVAL && player.getMainHandItem().isEmpty(),
                "Expected empty-handed survival interaction");
        Vec3 eye = player.getEyePosition();
        Vec3 delta = Vec3.atBottomCenterOf(lever).add(0, 0.2, 0).subtract(eye);
        float yaw = (float)Math.toDegrees(Math.atan2(-delta.x, delta.z));
        float pitch = (float)Math.toDegrees(Math.atan2(-delta.y, delta.horizontalDistance()));
        new ServerboundMovePlayerPacket.Rot(yaw, pitch, true, false).handle(player.connection);
        // Cast from the accepted movement packet. The interpolated head pose can lag the view by a tick.
        Vec3 view = Vec3.directionFromRotation(player.getXRot(), player.getYRot());
        Vec3 end = eye.add(view.scale(player.blockInteractionRange()));
        var hit = level.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
        check(hit.getType() == HitResult.Type.BLOCK && lever.equals(hit.getBlockPos()),
                "Line of sight to " + name + " hit " + hit.getBlockPos() + " from " + eye);
        boolean was = level.getBlockState(lever).getValue(LeverBlock.POWERED);
        check(player.connection.hasClientLoaded() && player.isWithinBlockInteractionRange(lever, 0)
                        && level.mayInteract(player, lever) && !level.getServer().isUnderSpawnProtection(level, lever, player),
                "Lever is out of reach or protected at " + lever);
        new ServerboundUseItemOnPacket(InteractionHand.MAIN_HAND, hit, ++seq).handle(player.connection);
        boolean now = level.getBlockState(lever).getValue(LeverBlock.POWERED);
        interactions.add(Map.of("sequence", seq, "gameTime", level.getGameTime(), "port", name,
                "player", player.getUUID().toString(), "eye", List.of(eye.x, eye.y, eye.z),
                "distance", eye.distanceTo(hit.getLocation()), "hit", Point.of(hit.getBlockPos()),
                "before", was, "after", now, "dust", power(name)));
        check(was != now && power(name) == (now ? 15 : 0), "Lever use failed for " + name);
    }

    
    private int power(String name) {
        var pos=ports.get(name);
        var state=level.getBlockState(pos);
        if(name.endsWith(".direct"))return level.hasNeighborSignal(pos)?15:0;
        if(name.endsWith(".above"))return level.hasNeighborSignal(pos.above())?15:0;
        if(name.endsWith(".head"))return level.getBlockState(pos.relative(
                placements.get(pos).state.getValue(net.minecraft.world.level.block.piston.PistonBaseBlock.FACING))).is(Blocks.PISTON_HEAD)?15:0;
        if(state.is(Blocks.MOVING_PISTON))return -1;
        if(state.is(Blocks.PISTON))return state.getValue(net.minecraft.world.level.block.piston.PistonBaseBlock.EXTENDED)?15:0;
        return state.getValue(RedstoneWireBlock.POWER);
    }
    private void step() {
        try {
            long now = level.getGameTime();
            // Embedded connections have no network event loop advancing the game packet listener.
            if (player != null) {
                check(ready(), "A circuit chunk stopped ticking during observation");
                player.connection.tick();
                if (awaitingPlacement) {
                    acknowledgePosition();
                    awaitingPlacement = false;
                }
            }
            switch (stage) {
                case LOAD -> {
                    if (ready()) {
                        install();
                        for (var c : chunks) original.put(c, level.getChunk(c.x(), c.z()));
                        chunks("installed");

                        join(levers.keySet().iterator().next());
                        stage=Stage.BEFORE;
                        startGt=now+run.warmup;
                    }
                }
                case BEFORE -> {
                    int t=(int)(now-startGt);
                    for(var a:run.actions) {
                        if(a.click!=null) {
                            if(a.gt-1==t)approach(a.click);
                            if(a.gt==t)use(a.click);
                        }
                    }
                    wave.append(now).append('\t').append(t);
                    for(String port:ports.keySet())wave.append('\t').append(power(port));
                    wave.append('\n');
                    for(var a:run.actions)if(a.gt==t && a.expect!=null) {
                        var actual=new LinkedHashMap<String,Integer>();
                        for(var entry:a.expect.entrySet())actual.put(entry.getKey(),power(entry.getKey())>0?1:0);
                        boolean pass=actual.equals(a.expect);
                        snapshots.add(Map.of("gt",t,"expected",a.expect,"actual",actual,"pass",pass));
                        if(pass)checks++;
                    }
                    if(t==run.end) {
                        verifyInstallation();
                        boolean pass=checks==snapshots.size() && checks>0;
                        finish(pass?"PASS":"FAIL");
                        leave();
                        force(false);
                        if(!pass)helper.fail("Mismatched expected outputs");
                        else helper.succeed();
                        return;
                    }
                }
                default->throw new IllegalStateException();
            }

            helper.runAfterDelay(1, this::step);
        } catch (Throwable t) {
            t.printStackTrace();
            summary.put("error", t.toString());
            try { finish("FAIL"); } catch (IOException e) { e.printStackTrace(); }
            helper.fail(t.toString());
        }
    }
    private static void check(boolean condition, String reason) {
        if (!condition) throw new IllegalStateException(reason);
    }
    private static void write(String name, Object data) throws IOException {
        Files.writeString(Path.of(name), JSON.toJson(data) + "\n");
    }
    private void finish(String result) throws IOException {
        summary.put("result", result);
        summary.put("checks", checks);
        summary.put("clicks", interactions.size());
        summary.put("snapshots", snapshots);
        summary.put("chunks", chunkHistory);
        write("interactions.json", interactions);
        Files.writeString(Path.of("waveform.tsv"), wave);
        write("summary.json", summary);
    }
}
