package dev.rsl.probe;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoRemovePacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.WorldgenRandom;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Records only successful additions nested in the native per-chunk natural spawn pass. */
public final class SpawnProbe implements ProbeMod.Step {
    enum Arm { REAL, VIRTUAL, LOADED_ONLY }
    private static final ChunkPos CENTER = new ChunkPos(20, 20);
    private static final double XZ = 328.5;
    private final int y;
    private static final int RADIUS = 5;
    private static final int CHUNKS = (2 * RADIUS + 1) * (2 * RADIUS + 1);
    private static final int WARMUP = 120;
    private static SpawnProbe active;
    private final ServerLevel level;
    private final Arm arm;
    private final Path out;
    private final int window = Integer.getInteger("rsl.window", 1200);
    private final ServerPlayer target;
    private final ServerPlayer connected;
    private final StringBuilder log = new StringBuilder(
            "gt\tgameTime\treadyChunks\teligibleCenter\ttargetAtCenter\tspawnableChunks\tchunkPasses\tmonsterPasses"
            + "\tlocalCapLookups\ttargetInCap\totherInCap\tnewEntities\tnewSlimes\tinPlace\n");
    private final StringBuilder births = new StringBuilder(
            "gt\tgameTime\tentity\tuuid\tx\ty\tz\tchunkX\tchunkZ\tslimeChunk\tfromChunkX\tfromChunkZ\ttargetInCap\n");
    private final Map<String, Integer> counts = new TreeMap<>();
    private final Map<ChunkPos, int[]> footprint = new LinkedHashMap<>();
    private final Map<String, Object> result = new LinkedHashMap<>();
    private long startTime;
    private long startNanos;
    private int warmup;
    private int ticks;
    private int readyTicks, eligibleTicks, targetTicks, positionTicks, ticksWithCap, ticksWithNaturalPass;
    private int minSpawnable = Integer.MAX_VALUE, maxSpawnable;
    private int passes, monsters, queries, matches, others, added, slimes, validSlimes;
    private long totalPasses, totalMonsters, totalQueries, totalMatches, totalOthers;
    private ChunkPos inChunk;
    private boolean matchedThisPass;

    SpawnProbe(ServerLevel level, ServerPlayer connected, Arm arm, Path out) {
        this.level = level;
        this.connected = connected;
        this.arm = arm;
        this.out = out;
        var server = level.getServer();
        if (connected == null) server.getPlayerList().setSimulationDistance(6);
        var rules = level.getGameRules();
        rules.set(GameRules.SPAWN_MOBS, false, server);
        rules.set(GameRules.SPECTATORS_GENERATE_CHUNKS, false, server);
        rules.set(GameRules.ADVANCE_TIME, false, server);
        rules.set(GameRules.ADVANCE_WEATHER, false, server);
        rules.set(GameRules.RANDOM_TICK_SPEED, 0, server);
        server.setDifficulty(Difficulty.HARD, true);
        level.getChunkSource().setSpawnSettings(true);
        int center = CENTER.x();
        RslTests.force(level, center - RADIUS, center + RADIUS);
        for (int x = center - RADIUS; x <= center + RADIUS; x++) {
            for (int z = center - RADIUS; z <= center + RADIUS; z++) {
                footprint.put(new ChunkPos(x, z), new int[2]);
            }
        }
        int surface = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, 328, 328);
        y = surface + 40;
        result.put("surfaceY", surface);
        result.put("ground", level.getBlockState(new BlockPos(328, surface - 1, 328)).toString());
        var pad = BlockPos.containing(XZ, y - 1, XZ);
        if (!level.getBlockState(pad.above()).isAir() || !level.getBlockState(pad.above(2)).isAir()) {
            throw new IllegalStateException("Occupied AFK platform");
        }
        level.setBlockAndUpdate(pad, Blocks.GLASS.defaultBlockState());
        if (connected != null) {
            connected.setGameMode(arm == Arm.REAL ? GameType.SURVIVAL : GameType.SPECTATOR);
            connected.teleportTo(XZ, y, XZ);
        }
        target = switch (arm) {
            case REAL -> connected;
            case VIRTUAL -> AfkPlayer.attach(level, XZ, y, XZ);
            case LOADED_ONLY -> null;
        };
    }

    public static void begin(ServerLevel world, ChunkPos pos, List<MobCategory> categories) {
        dev.rsl.engine.NativeRun.spawnPass(world,pos);
        var a = active;
        if (a == null || a.level != world) return;
        a.inChunk = pos;
        a.matchedThisPass = false;
        a.passes++;
        a.footprint.computeIfAbsent(pos, key -> new int[2])[0]++;
        if (categories.contains(MobCategory.MONSTER)) a.monsters++;
    }

    public static void end(ServerLevel world) {
        dev.rsl.engine.NativeRun.spawnPass(null,null);
        if (active != null && active.level == world) active.inChunk = null;
    }

    public static void players(ChunkPos pos, List<ServerPlayer> nearby) {
        dev.rsl.engine.NativeRun.spawnPlayers(pos,nearby);
        var a = active;
        if (a == null || a.inChunk == null || !a.inChunk.equals(pos)) return;
        a.queries++;
        for (var player : nearby) {
            if (player == a.target) {
                a.matches++;
                if (!a.matchedThisPass) a.footprint.get(pos)[1]++;
                a.matchedThisPass = true;
            } else a.others++;
        }
    }

    private boolean slimeChunk(ChunkPos c) {
        return WorldgenRandom.seedSlimeChunk(c.x(), c.z(), level.getSeed(), 987234911L).nextInt(10) == 0;
    }

    public static void added(ServerLevel world, Entity entity) {
        var a = active;
        if (a == null || a.level != world || a.inChunk == null) return;
        var type = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
        a.counts.merge(type, 1, Integer::sum);
        a.added++;
        var pos = entity.chunkPosition();
        boolean slimeChunk = a.slimeChunk(pos);
        if ("minecraft:slime".equals(type)) {
            a.slimes++;
            if (slimeChunk && entity.getY() < 40 && a.matchedThisPass) a.validSlimes++;
        }
        a.births.append(a.ticks).append('\t').append(world.getGameTime()).append('\t').append(type)
                .append('\t').append(entity.getUUID()).append('\t').append(entity.getX()).append('\t').append(entity.getY())
                .append('\t').append(entity.getZ()).append('\t').append(pos.x()).append('\t').append(pos.z())
                .append('\t').append(slimeChunk).append('\t').append(a.inChunk.x()).append('\t').append(a.inChunk.z())
                .append('\t').append(a.matchedThisPass).append('\n');
    }

    private int readyChunks() {
        int ready = 0;
        for (int x = CENTER.x() - RADIUS; x <= CENTER.x() + RADIUS; x++) {
            for (int z = CENTER.z() - RADIUS; z <= CENTER.z() + RADIUS; z++) {
                if (level.areEntitiesActuallyLoadedAndTicking(new ChunkPos(x, z))) ready++;
            }
        }
        return ready;
    }

    @Override
    public boolean advance() throws IOException {
        if (active == null) {
            if (++warmup < WARMUP) return false;
            if (readyChunks() != CHUNKS) return false;
            startTime = level.getGameTime();
            startNanos = System.nanoTime();
            result.put("runId", ProbeMod.ID);
            result.put("arm", arm);
            result.put("seed", level.getSeed());
            result.put("clientConnected", connected != null && connected.connection.isAcceptingMessages());
            result.put("connectedGameMode", connected == null ? "none" : connected.gameMode().getName());
            result.put("target", target == null ? "none" : target.getUUID().toString());
            result.put("targetGameMode", target == null ? "none" : target.gameMode().getName());
            result.put("targetIsConnectedPlayer", target != null && target == connected);
            result.put("targetRegisteredInLevel", target != null && level.players().contains(target));
            result.put("viewDistance", level.getServer().getPlayerList().getViewDistance());
            result.put("simulationDistance", level.getServer().getPlayerList().getSimulationDistance());
            result.put("difficulty", level.getDifficulty().name());
            result.put("center", List.of(XZ, y, XZ));
            result.put("warmup", warmup);
            result.put("startGameTime", startTime);
            result.put("forcedChunks", level.getForceLoadedChunks().size());
            level.getGameRules().set(GameRules.SPAWN_MOBS, true, level.getServer());
            active = this;
            return false;
        }
        long now = level.getGameTime();
        if (now != startTime + ticks + 1) throw new IOException("Discontinuous natural spawn measurement");
        var near = level.getChunkSource().chunkMap.getPlayersCloseForSpawning(CENTER);
        boolean targetPresent = target != null && near.contains(target);
        int ready = readyChunks();
        boolean inPlace = target == null || (target.isAlive() && target.distanceToSqr(XZ, y, XZ) < 0.000001);
        var state = level.getChunkSource().getLastSpawnState();
        int spawnable = state == null ? -1 : state.getSpawnableChunkCount();
        minSpawnable = Math.min(minSpawnable, spawnable);
        maxSpawnable = Math.max(maxSpawnable, spawnable);
        if (ready == CHUNKS) readyTicks++;
        if (!near.isEmpty()) eligibleTicks++;
        if (targetPresent) targetTicks++;
        if (inPlace) positionTicks++;
        if (matches > 0) ticksWithCap++;
        if (passes > 0) ticksWithNaturalPass++;
        totalPasses += passes;
        totalMonsters += monsters;
        totalQueries += queries;
        totalMatches += matches;
        totalOthers += others;
        log.append(ticks).append('\t').append(now).append('\t').append(ready).append('\t').append(near.size())
                .append('\t').append(targetPresent).append('\t').append(spawnable).append('\t').append(passes)
                .append('\t').append(monsters).append('\t').append(queries).append('\t').append(matches)
                .append('\t').append(others).append('\t').append(added).append('\t').append(slimes)
                .append('\t').append(inPlace).append('\n');
        passes = monsters = queries = matches = others = added = slimes = 0;
        if (++ticks < window) return false;
        active = null;
        result.put("ticks", ticks);
        result.put("elapsedMs", (System.nanoTime() - startNanos) / 1e6);
        result.put("observationChunks", CHUNKS);
        result.put("allChunksTicking", readyTicks);
        result.put("eligibleTicks", eligibleTicks);
        result.put("targetTicks", targetTicks);
        result.put("inPlaceTicks", positionTicks);
        result.put("spawnableChunks", List.of(minSpawnable, maxSpawnable));
        result.put("ticksWithNaturalPass", ticksWithNaturalPass);
        result.put("ticksWithTargetInLocalCap", ticksWithCap);
        result.put("chunkPasses", totalPasses);
        result.put("monsterPasses", totalMonsters);
        result.put("localCapLookups", totalQueries);
        result.put("targetInLocalCap", totalMatches);
        result.put("otherInLocalCap", totalOthers);
        result.put("naturalBirths", counts);
        result.put("slimesInSlimeChunksWithTarget", validSlimes);
        ProbeMod.write(out.resolve("summary.json"), result);
        Files.writeString(out.resolve("ticks.tsv"), log);
        Files.writeString(out.resolve("natural.tsv"), births);
        var area = new StringBuilder("chunkX\tchunkZ\tslimeChunk\tnaturalPasses\tpassesWithTarget\n");
        footprint.forEach((p, counters) -> area.append(p.x()).append('\t').append(p.z()).append('\t')
                .append(slimeChunk(p)).append('\t').append(counters[0]).append('\t').append(counters[1]).append('\n'));
        Files.writeString(out.resolve("chunks.tsv"), area);
        level.getGameRules().set(GameRules.SPAWN_MOBS, false, level.getServer());
        if (arm == Arm.VIRTUAL) {
            level.removePlayerImmediately(target, Entity.RemovalReason.DISCARDED);
            level.getServer().getPlayerList().broadcastAll(new ClientboundPlayerInfoRemovePacket(List.of(target.getUUID())));
        }
        return true;
    }
}
