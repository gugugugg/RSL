package dev.rsl.engine;

import com.google.gson.JsonObject;
import dev.rsl.core.Blueprint;
import dev.rsl.core.BlueprintIO;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import dev.rsl.probe.ProbeMod;
import dev.rsl.profile.TargetProfile;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.portal.PortalShape;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

import static dev.rsl.engine.NativeBlocks.*;

/** Test a pair of compiled frames. Vanilla fire, portal detection, POI lookup and entity movement do the transport. */
public final class PortalRelay implements ProbeMod.Step {
    private enum Stage { INSTALL, LAUNCH, OBSERVE, UNLOAD, RELOAD }
    private record Placement(String mechanism, String from, String to, Map<String, Pos> mounts,
                             Map<String, Integer> rotations, int arrivalWindowGt) {}
    private record Gate(String id, ServerLevel level, Pos mount, Pos offset, List<Blueprint.Cell> cells,
                        Set<ChunkPos> chunks) {
        BlockPos at(Pos local) { return blockPos(local.add(offset)); }
        BlockPos entry() { return at(new Pos(1, 1, 1)); }
        String dimension() { return level.dimension().identifier().toString(); }
        boolean frameContains(BlockPos p) {
            var q = pos(p).sub(offset);
            return q.z() == 1 && q.x() >= 1 && q.x() <= 2 && q.y() >= 1 && q.y() <= 3;
        }
        void force(boolean value) {
            for (var c : chunks) {
                level.setChunkForced(c.x(), c.z(), value);
                if (value) level.getChunk(c.x(), c.z());
            }
        }
        boolean ready() {
            return chunks.stream().allMatch(c -> level.isPositionTickingWithEntitiesLoaded(c.pack())
                    && level.areEntitiesActuallyLoadedAndTicking(c));
        }
        boolean unloaded() {
            return chunks.stream().noneMatch(c -> level.getChunkSource().hasChunk(c.x(), c.z())
                    || level.areEntitiesActuallyLoadedAndTicking(c));
        }
    }

    private final Path out;
    private final Placement placement;
    private final Blueprint bp;
    private final List<Gate> gates;
    private final Map<String, Object> report = new LinkedHashMap<>();
    private final List<JsonObject> events = new ArrayList<>();
    private final List<JsonObject> transfers = new ArrayList<>();
    private final List<JsonObject> loading = new ArrayList<>();
    private Stage stage = Stage.INSTALL;
    private int pass, direction, launched, entered, departed, gt = -1;
    private ItemEntity subject;
    private Gate from, to;

    public static ProbeMod.Step create(ServerLevel level, Path out, Path input) throws IOException {
        return new PortalRelay(level, out, input);
    }

    private PortalRelay(ServerLevel world, Path out, Path input) throws IOException {
        this.out = out;
        bp = BlueprintIO.read(input.resolve("candidate.rsbp"));
        placement = Json.read(input.resolve("placement.json"), Placement.class);
        var profile = TargetProfile.read(input.resolve("profile.json"));
        if (!profile.id().equals(bp.profileId()) || !profile.minecraft().equals(world.getServer().getServerVersion()))
            throw new IOException("Portal target profile mismatch");
        report.put("profileCheck",ProfileCheck.verify(profile,world,bp,null,out));
        if (!placement.mechanism.equals("PortalLink") || !placement.from.startsWith("sender.")
                || !placement.to.startsWith("receiver.")) throw new IOException("Expected sender to receiver PortalLink");
        var links = bp.metadata().getAsJsonArray("connections");
        if (links == null || links.asList().stream().map(e -> e.getAsJsonObject()).noneMatch(link ->
                placement.from.equals(link.get("from").getAsString()) && placement.to.equals(link.get("to").getAsString())
                        && placement.mechanism.equals(link.get("using").getAsString()))) {
            throw new IOException("Requested PortalLink is absent from candidate " + bp.candidateId());
        }
        var nether = world.getServer().getLevel(Level.NETHER);
        if (nether == null) throw new IOException("Nether unavailable");
        gates = List.of(gate("sender", world.getServer().overworld()), gate("receiver", nether));
        for (var gate : gates) gate.force(true);
        report.put("runId", System.getProperty("rsl.runId", out.getFileName().toString()));
        report.put("designId", bp.designId());
        report.put("candidateId", bp.candidateId());
        report.put("profileId", bp.profileId());
        report.put("placement", placement);
        report.put("parts", bp.parts());
        report.put("metadata", bp.metadata());
        report.put("chunks", loading);
        report.put("events", events);
        report.put("transfers", transfers);
    }

    private Gate gate(String name, ServerLevel level) throws IOException {
        var part = bp.part(name);
        if (!Identifier.parse(part.dimension()).equals(level.dimension().identifier())
                || placement.rotations.get(name) != 0) throw new IOException("Expected unrotated gate in " + level.dimension());
        var mount = placement.mounts.get(name);
        var offset = mount.sub(part.anchor());
        var cells = bp.cells().stream().filter(c -> c.part().equals(name)).toList();
        var chunks = new LinkedHashSet<ChunkPos>();
        for (var c : cells) chunks.add(ChunkPos.unpack(ChunkPos.pack(blockPos(c.pos().add(offset)))));
        if (cells.stream().filter(c -> c.block().equals("minecraft:obsidian")).count() != 14
                || cells.stream().anyMatch(c -> c.material() && !c.block().equals("minecraft:obsidian"))) {
            throw new IOException("Expected a compiled obsidian frame in " + name);
        }
        return new Gate(name, level, mount, offset, cells, chunks);
    }

    private void build(Gate gate) throws IOException {
        for (var c : gate.cells) {
            if (!c.block().equals(Blueprint.RESERVED)) gate.level.setBlockAndUpdate(gate.at(c.pos()), decode(c));
        }
        var entry = gate.entry();
        var shape = PortalShape.findEmptyPortalShape(gate.level, entry, Direction.Axis.X);
        if (shape.isEmpty()) throw new IOException("Frame not ignitable in " + gate.id + " at " + entry);
        gate.level.setBlockAndUpdate(entry, BaseFireBlock.getState(gate.level, entry));
        verifyFrame(gate);
    }

    private void verifyFrame(Gate gate) throws IOException {
        for (var c : gate.cells) {
            var p = gate.at(c.pos());
            var b = gate.level.getBlockState(p);
            if (c.material() ? !b.is(Blocks.OBSIDIAN)
                    : gate.frameContains(p) ? !b.is(Blocks.NETHER_PORTAL) : !b.isAir()) {
                throw new IOException("Frame or clearance changed at " + gate.id + " " + p + " " + b);
            }
        }
        if (!PortalShape.findAnyShape(gate.level, gate.entry(), Direction.Axis.X).isComplete()) {
            throw new IOException("Inactive portal " + gate.id);
        }
    }

    private void recordLoading(String action) {
        for (var g : gates) for (var c : g.chunks) {
            loading.add(Json.obj("gt", gt, "action", action, "part", g.id, "dimension", g.dimension(),
                    "x", c.x(), "z", c.z(), "forced", g.level.getForceLoadedChunks().contains(c.pack()),
                    "loaded", g.level.getChunkSource().hasChunk(c.x(), c.z()),
                    "blockTicking", g.level.isPositionTickingWithEntitiesLoaded(c.pack()),
                    "entityTicking", g.level.areEntitiesActuallyLoadedAndTicking(c)));
        }
    }

    private void launch() throws IOException {
        from = gates.get(direction);
        to = gates.get(1 - direction);
        for (var g : gates) verifyFrame(g);
        var p = from.entry();
        double x = p.getX() + 0.5, y = p.getY() + 0.5, z = p.getZ() + 0.5;
        double scale = DimensionType.getTeleportationScale(from.level.dimensionType(), to.level.dimensionType());
        var border = to.level.getWorldBorder();
        var search = border.clampToBounds(x * scale, y, z * scale);
        var match = to.level.getPortalForcer().findClosestPortalPosition(search, to.level.dimension() == Level.NETHER, border)
                .orElseThrow(() -> new IOException("No active portal near " + search + " in " + to.id));
        if (!to.frameContains(match)) throw new IOException("Unintended portal selected at " + match);
        subject = new ItemEntity(from.level, x, y, z, new ItemStack(Items.EMERALD, 3), 0, 0, 0);
        if (!from.level.addFreshEntity(subject)) throw new IOException("Failed to inject item");
        launched = gt;
        entered = departed = -1;
        var event = observe("injected", from, subject);
        event.add("search", Json.GSON.toJsonTree(pos(search)));
        event.add("selectedPortal", Json.GSON.toJsonTree(pos(match)));
        stage = Stage.OBSERVE;
    }

    private JsonObject observe(String event, Gate gate, ItemEntity item) {
        var value = Json.obj("gt", gt, "nativeTime", gate.level.getGameTime(), "afterReload", pass == 1,
                "event", event, "part", gate.id, "dimension", gate.dimension(), "uuid", item.getUUID(),
                "item", BuiltInRegistries.ITEM.getKey(item.getItem().getItem()).toString(), "count", item.getItem().getCount(),
                "position", List.of(item.getX(), item.getY(), item.getZ()), "cell", pos(item.blockPosition()));
        events.add(value);
        return value;
    }

    private void observeTransfer() throws IOException {
        if (entered < 0 && subject.portalProcess != null) {
            var entry = subject.portalProcess.getEntryPosition();
            if (!from.frameContains(entry) || !subject.portalProcess.isSamePortal((NetherPortalBlock) Blocks.NETHER_PORTAL))
                throw new IOException("Item entered another portal at " + entry);
            entered = gt;
            observe("entered", from, subject).add("portalCell", Json.GSON.toJsonTree(pos(entry)));
        }
        if (departed < 0 && subject.isRemoved()) {
            if (subject.getRemovalReason() != Entity.RemovalReason.CHANGED_DIMENSION)
                throw new IOException("Item was removed by " + subject.getRemovalReason());
            departed = gt;
            observe("left", from, subject).addProperty("reason", subject.getRemovalReason().name());
        }
        int deadline = (entered < 0 ? launched : entered) + placement.arrivalWindowGt;
        var arrival = to.level.getEntity(subject.getUUID());
        if (arrival == null) {
            if (gt >= deadline) throw new IOException("No arrival by " + deadline + " for " + subject.getUUID());
            return;
        }
        if (entered < 0 || departed < entered || from.level.getEntity(subject.getUUID()) != null
                || !(arrival instanceof ItemEntity item) || !item.getItem().is(Items.EMERALD)
                || item.getItem().getCount() != 3 || !to.frameContains(item.blockPosition()) || gt > deadline) {
            throw new IOException("Transfer inconsistent at " + gt + " for " + arrival);
        }
        observe("arrived", to, item);
        transfers.add(Json.obj("afterReload", pass == 1, "from", from.id, "to", to.id,
                "uuid", item.getUUID(), "enteredGt", entered, "leftGt", departed, "arrivedGt", gt,
                "elapsedGt", gt - entered, "arrival", pos(item.blockPosition()),
                "exitOffset", pos(item.blockPosition()).sub(to.mount)));
        item.discard();
        if (direction == 0) {
            direction = 1;
            stage = Stage.LAUNCH;
        } else if (pass == 0) {
            for (var g : gates) g.force(false);
            recordLoading("released");
            stage = Stage.UNLOAD;
        }
    }

    private void save(String status) throws IOException {
        report.put("status", status);
        Json.write(out.resolve("relay.json"), report);
    }

    @Override public boolean advance() throws Exception {
        gt++;
        try {
            switch (stage) {
                case INSTALL -> {
                    if (!gates.stream().allMatch(Gate::ready)) return false;
                    recordLoading("ready");
                    for (var g : gates) build(g);
                    stage = Stage.LAUNCH;
                }
                case LAUNCH -> launch();
                case OBSERVE -> {
                    observeTransfer();
                    if (transfers.size() == 4) {
                        save("PASS");
                        return true;
                    }
                }
                case UNLOAD -> {
                    if (!gates.stream().allMatch(Gate::unloaded)) return false;
                    recordLoading("unloaded");
                    save("RELOADING");
                    for (var g : gates) g.force(true);
                    stage = Stage.RELOAD;
                }
                case RELOAD -> {
                    if (!gates.stream().allMatch(Gate::ready)) return false;
                    recordLoading("reloaded");
                    pass = 1;
                    direction = 0;
                    stage = Stage.LAUNCH;
                }
            }
            if (stage == Stage.UNLOAD) save("WAITING_FOR_UNLOAD");
            return false;
        } catch (Exception failure) {
            report.put("error", failure.toString());
            save("FAIL");
            throw failure;
        }
    }
}
