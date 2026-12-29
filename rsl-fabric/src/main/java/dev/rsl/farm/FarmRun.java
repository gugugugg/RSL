package dev.rsl.farm;

import com.google.gson.JsonObject;
import dev.rsl.core.Json;
import dev.rsl.probe.AfkPlayer;
import dev.rsl.probe.ProbeMod;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.Difficulty;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.cubemob.AbstractCubeMob;
import net.minecraft.world.entity.monster.cubemob.Slime;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static dev.rsl.core.Json.obj;

/** Read-only event hooks follow native mobs. Only the test's declared inputs modify the isolated world. */
public final class FarmRun implements ProbeMod.Step {
    private static FarmRun active;
    private final ServerLevel level;
    private final FarmSite site;
    private final String mode;
    private final Path out;
    private final boolean natural;
    private final int window;
    private final long trialSeed;
    private final ServerPlayer connected;
    private final List<JsonObject> events = new ArrayList<>();
    private final List<Sample> samples = new ArrayList<>();
    private final Map<String, Slime> mobs = new LinkedHashMap<>();
    private final Map<String, BlockPos> last = new HashMap<>();
    private final Set<String> entered = new HashSet<>();
    private final Map<String, Integer> previous = new HashMap<>();
    private final Vec3 afk;
    private ServerPlayer target;
    private ItemEntity foreign;
    private ChunkPos pass;
    private Slime dying, parent;
    private boolean matched;
    private int warmup, lookups, others, passes;
    private long t0, nanos;
    private record Sample(int gt, int floor, int hoppers, int box, int mixed, int mixedBox, int filtered,
                          int foreign, int eligible, int passes, int targetInCap, int othersInCap, boolean atStation) {}

    public static ProbeMod.Step create(ServerLevel level, Path out, String mode, Path input) throws Exception {
        return new FarmRun(level, out, mode, input);
    }

    private FarmRun(ServerLevel world, Path out, String mode, Path input) throws Exception {
        this.level = world;
        this.out = out;
        this.mode = mode;
        natural = !Set.of("farm", "farm-leak", "farm-zero").contains(mode);
        var options = Files.exists(input.resolve("farm.json")) ? Json.read(input.resolve("farm.json")) : new JsonObject();
        trialSeed = options.has("trialSeed") ? options.get("trialSeed").getAsLong() : 1;
        window = natural ? (options.has("window") ? options.get("window").getAsInt() : Integer.getInteger("rsl.window", 3600)) : 2400;
        var server = level.getServer();
        var rules = level.getGameRules();
        rules.set(GameRules.SPAWN_MOBS, false, server);
        rules.set(GameRules.MOB_DROPS, !mode.equals("farm-zero"), server);
        rules.set(GameRules.RANDOM_TICK_SPEED, 0, server);
        rules.set(GameRules.ADVANCE_WEATHER, false, server);
        rules.set(GameRules.ADVANCE_TIME, false, server);
        rules.set(GameRules.SPECTATORS_GENERATE_CHUNKS, false, server);
        server.setDifficulty(Difficulty.HARD, true);
        level.getChunkSource().setSpawnSettings(true);
        connected = server.getPlayerList().getPlayers().stream().findFirst().orElse(null);
        if (connected == null) server.getPlayerList().setSimulationDistance(6);
        site = new FarmSite(level, input);
        int offset = options.has("afkX") ? options.get("afkX").getAsInt() : 8;
        afk = Vec3.atBottomCenterOf(site.at(offset,46,8));
    }

    private int gt() { return Math.toIntExact(level.getGameTime() - t0); }

    private void event(String kind, Entity entity, JsonObject data) {
        data.addProperty("seq", events.size()+1);
        data.addProperty("gt", gt());
        data.addProperty("kind", kind);
        if (entity != null) {
            data.addProperty("uuid", entity.getStringUUID());
            data.addProperty("x", entity.getX());
            data.addProperty("y", entity.getY());
            data.addProperty("z", entity.getZ());
        }
        events.add(data);
    }

    private void track(Slime mob, String kind, JsonObject data) {
        mobs.put(mob.getStringUUID(), mob);
        data.addProperty("size", mob.getSize());
        event(kind, mob, data);
    }

    public static void spawnPass(ServerLevel world, ChunkPos pos) {
        var r = active;
        if (r == null || r.level != world) return;
        r.pass = pos;
        r.matched = false;
        if (pos != null && pos.equals(r.site.center)) r.passes++;
    }

    public static void nearby(ChunkPos pos, List<ServerPlayer> near) {
        var r = active;
        if (r == null || !pos.equals(r.pass)) return;
        for (var player : near) {
            if (player == r.target) {
                r.matched = true;
                if (pos.equals(r.site.center)) r.lookups++;
            } else r.others++;
        }
    }

    public static void added(ServerLevel world, Entity entity) {
        var r = active;
        if (r == null || r.level != world) return;
        if (entity instanceof Slime mob && mob.getType() == EntityTypes.SLIME) {
            if (r.parent != null) {
                r.track(mob, "split", obj("parent", r.parent.getStringUUID()));
            } else if (r.pass != null) {
                var dest = mob.chunkPosition();
                var local = mob.blockPosition().subtract(r.site.origin);
                boolean platform = local.getY() == 6 && local.getX() >= 4 && local.getX() <= 11
                        && local.getZ() >= 4 && local.getZ() <= 11;
                var data = obj("fromX", r.pass.x(), "fromZ", r.pass.z(), "chunkX", dest.x(), "chunkZ", dest.z(),
                        "targetInPass", r.matched, "size", mob.getSize(), "platform", platform);
                if (platform) r.track(mob, "natural", data);
                else r.event("offsite", mob, data);
            }
        } else if (entity instanceof ItemEntity drop && drop.getItem().is(Items.SLIME_BALL)) {
            if (r.dying != null) {
                r.event("drop", drop, obj("mob", r.dying.getStringUUID(), "count", drop.getItem().getCount()));
            } else if (r.natural && r.site.volume.contains(entity.position())) {
                r.event("unattributed", drop, obj("count", drop.getItem().getCount()));
            }
        }
    }

    public static void split(AbstractCubeMob mob, boolean begin) {
        var r = active;
        if (r == null || mob.level() != r.level || !(mob instanceof Slime slime)) return;
        if (r.mobs.containsKey(mob.getStringUUID())) r.parent = begin ? slime : null;
    }

    public static void death(ServerLevel world, LivingEntity mob, DamageSource damage, boolean begin) {
        var r = active;
        if (r == null || world != r.level || !(mob instanceof Slime slime)
                || !r.mobs.containsKey(slime.getStringUUID())) return;
        if (begin) {
            r.dying = slime;
            r.observe(slime);
            r.event("death", slime, obj("cause", damage.getMsgId(), "inside", r.inside(slime), "size", slime.getSize()));
        } else {
            r.event("settled", slime, obj());
            r.dying = null;
        }
    }

    private boolean inside(Slime mob) {
        return site.volume.contains(mob.position()) && mob.getY() < site.origin.getY()+3;
    }

    private void observe(Slime mob) {
        var id = mob.getStringUUID();
        var pos = mob.blockPosition();
        if (!pos.equals(last.put(id,pos))) event("move", mob, obj());
        if (inside(mob) && entered.add(id)) event("entered", mob, obj());
    }

    private void install() {
        site.install(mode.equals("farm-leak"));
        if (natural) {
            level.setBlockAndUpdate(BlockPos.containing(afk).below(), Blocks.GLASS.defaultBlockState());
            if (connected != null) {
                connected.setGameMode(mode.equals("farm-real") ? GameType.SURVIVAL : GameType.SPECTATOR);
                connected.teleportTo(afk.x,afk.y,afk.z);
            }
            target = switch (mode) {
                case "farm-real" -> Objects.requireNonNull(connected);
                case "farm-natural", "farm-virtual" -> AfkPlayer.attach(level,afk.x,afk.y,afk.z);
                case "farm-empty", "farm-loaded" -> null;
                default -> throw new IllegalArgumentException("Unexpected farm mode " + mode);
            };
        } else {
            site.filter.setItem(0, new ItemStack(Items.SLIME_BALL,1));
            for (int slot=1; slot<5; slot++) site.filter.setItem(slot, new ItemStack(Items.DIRT,64));
        }
    }

    private ItemEntity feed(int x, int z, ItemStack stack, String purpose) {
        var p = site.at(x,2,z);
        var drop = new ItemEntity(level,p.getX()+0.5,p.getY()+0.2,p.getZ()+0.5,stack,0,0,0);
        if (!level.addFreshEntity(drop)) throw new IllegalStateException("Failed to inject " + purpose);
        event("feed",drop,obj("purpose",purpose,"count",stack.getCount()));
        return drop;
    }

    private void inject() {
        if (gt() == 0) {
            feed(12,7,new ItemStack(Items.SLIME_BALL,8),"collection");
            feed(16,5,new ItemStack(Items.SLIME_BALL,8),"filter");
            foreign = feed(16,5,new ItemStack(Items.COBBLESTONE,3),"reject");
            site.mix.setItem(0,new ItemStack(Items.SLIME_BALL,16));
            event("stock",null,obj("count",site.mix.countItem(Items.SLIME_BALL)));
            var remainder = HopperBlockEntity.addItem(null, site.mix, new ItemStack(Items.SLIME_BALL,8), Direction.UP);
            event("merge",null,obj("count",8-remainder.getCount(),"combined",site.mix.getItem(0).getCount()));
        }
        if (gt() >= 400 && gt() < 800 && gt()%50 == 0) {
            var slime = new Slime(EntityTypes.SLIME,level);
            int size = gt()==400 ? 2 : 1;
            slime.setSize(size,true);
            slime.setPersistenceRequired();
            var p = site.at(4,6,4+(gt()-400)/50);
            slime.setPos(p.getX()+0.4,p.getY()+0.05,p.getZ()+0.5);
            slime.setDeltaMovement(-0.56,0,0);
            if (!level.addFreshEntity(slime)) throw new IllegalStateException("Injection failed");
            track(slime,"inject",obj("vx",-0.56));
        }
    }

    private int count(String location, Container inventory) {
        int now = inventory.countItem(Items.SLIME_BALL);
        int before = previous.getOrDefault(location,0);
        if (before != now) {
            event("inventory",null,obj("container",location,"before",before,"after",now));
            previous.put(location,now);
        }
        return now;
    }

    private void sample() {
        int inTransit = 0;
        for (var e : site.collectors.entrySet()) inTransit += count(e.getKey(), e.getValue());
        int floor = 0;
        for (var drop : level.getEntitiesOfClass(ItemEntity.class,site.volume)) {
            if (drop.getItem().is(Items.SLIME_BALL) && site.volume.contains(drop.position())) floor += drop.getItem().getCount();
        }
        int eligible = 0;
        if (natural) eligible = level.getChunkSource().chunkMap.getPlayersCloseForSpawning(site.center).size();
        samples.add(new Sample(gt(), floor, inTransit, count("box",site.output),count("mixed",site.mix),
                count("mixedBox",site.mixOut), count("filter",site.filter),
                foreign == null || !foreign.isAlive() ? 0 : foreign.getItem().getCount(),
                eligible,passes,lookups,others,target != null && target.isAlive() && target.position().distanceToSqr(afk)<1e-6));
        passes = lookups = others = 0;
    }

    @Override
    public boolean advance() throws Exception {
        if (active == null) {
            if (!level.areEntitiesActuallyLoadedAndTicking(site.center)
                    || !level.areEntitiesActuallyLoadedAndTicking(new ChunkPos(site.center.x()+1,site.center.z()))) return false;
            if (warmup++ == 0) install();
            if (warmup <= 120) return false;
            t0 = level.getGameTime();
            nanos = System.nanoTime();
            active = this;
            level.getRandom().setSeed(trialSeed);
            level.getGameRules().set(GameRules.SPAWN_MOBS,natural,level.getServer());
            event("baseline",null,obj("output",site.output.countItem(Items.SLIME_BALL),
                    "hoppers",site.collectors.values().stream().mapToInt(c -> c.countItem(Items.SLIME_BALL)).sum(),
                    "floor",level.getEntitiesOfClass(ItemEntity.class,site.volume).stream()
                    .filter(e -> e.getItem().is(Items.SLIME_BALL)).mapToInt(e -> e.getItem().getCount()).sum()));
        }
        if (gt() != samples.size() || !level.areEntitiesActuallyLoadedAndTicking(site.center))
            throw new IllegalStateException("Lost farm tick or chunk at " + gt());
        if (!natural) inject();
        for (var mob : mobs.values()) if (mob.isAlive()) observe(mob);
        sample();
        if (gt() < window) return false;
        active = null;
        level.getGameRules().set(GameRules.SPAWN_MOBS,false,level.getServer());
        var summary = obj("mode",mode,"source","RSL","candidateId",site.candidateId,"designId",site.designId,
                "profileId",site.profileId,"runId",System.getProperty("rsl.runId"),"minecraft",level.getServer().getServerVersion(),
                "levelSeed",level.getSeed(),"trialSeed",trialSeed,"window",window,"start",t0,"warmup",warmup,
                "elapsedMs",(System.nanoTime()-nanos)/1e6,"chunkX",site.center.x(),"chunkZ",site.center.z(),
                "originY",site.origin.getY(),"cellCount",site.cells.size(),"afk",List.of(afk.x,afk.y,afk.z),
                "target",target==null?"none":target.getStringUUID(),"client",connected!=null,
                "clientId",connected==null?"none":connected.getStringUUID(),
                "clientConnected",connected!=null && connected.connection.isAcceptingMessages(),
                "targetRegistered",target!=null && level.players().contains(target),
                "clientMode",connected==null?"none":connected.gameMode().getName(),
                "targetMode",target==null?"none":target.gameMode().getName(),
                "fault",mode.equals("farm-leak")?"west hopper lock":"none",
                "measurementOnly",natural,"events",events,"samples",samples);
        Json.write(out.resolve("farm.json"),summary);
        if (target != null && target != connected) level.removePlayerImmediately(target,Entity.RemovalReason.DISCARDED);
        return true;
    }
}
