package dev.rsl.engine;

import com.google.gson.JsonObject;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import dev.rsl.core.Scenario;
import dev.rsl.profile.TargetProfile;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.RedstoneSide;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

import java.io.IOException;
import java.util.*;

import static dev.rsl.engine.NativeBlocks.*;

/** Resolve physical cells, external drive positions and the loaded footprint once per candidate. */
final class NativeLayout {
    record Port(String part, String direction, String type, String face, Pos local, Pos world, Pos drive) {}
    record PowerFixture(String port, Pos world, String actualState, int signal) {}
    record Cell(String part, Pos local, Pos world, String block, String owner, String actualState, boolean canSurvive) {}
    static final class OccupiedSite extends IOException {
        final JsonObject conflict;
        OccupiedSite(JsonObject conflict) {
            super("Occupied test site at " + conflict.get("dimension") + " " + conflict.get("world")
                    + " by " + conflict.get("actualBlock"));
            this.conflict=conflict;
        }
    }
    record Chunk(String dimension,int x, int z, boolean forced, boolean blockTicking, boolean entityTicking, boolean loaded) {}
    private record Placement(BlockPos point, BlockState state, Blueprint.Cell cell) {
        int order() {
            if (state.is(Blocks.REDSTONE_WIRE)) return 3;
            if (state.getBlock() instanceof BaseTorchBlock) return 2;
            if (state.getBlock() instanceof DiodeBlock) return 1;
            return 0;
        }
    }

    final Map<String, Pos> mounts = new LinkedHashMap<>();
    final Map<String, Port> ports = new LinkedHashMap<>();
    final Map<String, BlockPos> contacts = new LinkedHashMap<>();
    private final Map<BlockPos,String> owners=new LinkedHashMap<>();
    private final Map<BlockPos,String> contactOwners=new HashMap<>();
    final Map<BlockPos, String> probes = new HashMap<>();
    final Map<String, BlockPos> drivers = new LinkedHashMap<>();
    final Set<String> powerInputs = new LinkedHashSet<>();
    final List<Cell> cells = new ArrayList<>();
    final List<JsonObject> initialStateChanges = new ArrayList<>();
    final InitialContents contents;
    final NativeSupports supports;
    final NativeSpace space;
    final List<List<JsonObject>> installedContents = new ArrayList<>();
    final List<JsonObject> chunkActivity = new ArrayList<>();
    final String chunkMode;
    private List<Chunk> previousChunks = List.of();
    private static final Set<String> SETTINGS = Set.of("facing", "delay", "mode", "axis");
    final ServerLevel level;
    final String dimension;
    private final ArrayList<Placement> placements=new ArrayList<>();
    private final List<Placement> storage = new ArrayList<>();
    private final Set<BlockPos> occupied=owners.keySet();
    private final List<BlockPos> clearance=new ArrayList<>();
    private final JsonObject deployment;
    private final Set<BlockPos> portalCells=new LinkedHashSet<>();
    final Set<ChunkPos> chunks = new LinkedHashSet<>();
    private final Set<ChunkPos> baselineForced = new HashSet<>();
    private final BoundingBox bounds;

    NativeLayout(ServerLevel level, Blueprint bp, Scenario scenario, TargetProfile profile,dev.rsl.core.Installation installation) throws IOException {
        this.level = level;
        dimension=level.dimension().identifier().toString();
        deployment=bp.metadata().getAsJsonObject("deploymentSnapshot");
        if(deployment!=null && (!deployment.equals(scenario.dependencies().get("deploymentSnapshot"))
                || !scenario.conditions().has("world")
                || !"copy".equals(scenario.conditions().getAsJsonObject("world").get("kind").getAsString())))
            throw new IOException("DEPLOYMENT_CONDITIONS_CHANGED "+deployment.get("deploymentId"));
        chunkMode = scenario.conditions().has("chunks") ? scenario.conditions().get("chunks").getAsString() : "loaded";
        if (!Set.of("native", "loaded", "scripted").contains(chunkMode))
            throw new IOException("Unknown chunk loading policy " + chunkMode);
        var offsets = new HashMap<String, Pos>();
        for (var part : bp.parts()) {
            if (!level.dimension().identifier().equals(Identifier.parse(part.dimension()))) {
                throw new IOException("Expected dimension " + part.dimension() + " for " + part.id());
            }
            Pos mount = scenario.mount(part.id());
            if (deployment!=null && !mount.equals(part.anchor())) throw new IOException("DEPLOYMENT_MOVED "+part.id());
            mounts.put(part.id(), mount);
            offsets.put(part.id(), installation.offset(part.id()));
        }
        contents = new InitialContents(level, bp, offsets);
        // The frozen block ID and properties alone determine the requested
        // state. Placement and survival are still checked at every position.
        record Material(String block,Map<String,String> state) {}
        var palette=new HashMap<Material,BlockState>();
        for (var cell : bp.cells()) {
            var p = blockPos(cell.pos().add(offsets.get(cell.part())));
            if(owners.putIfAbsent(p,cell.part())!=null)throw new IOException("Overlapping cells at "+p);
            if (deployment!=null && Blueprint.AIR.equals(cell.block())) portalCells.add(p);
            if(!cell.material()) {
                if(scenario.conditions().has("logicWorld"))clearance.add(p);
                continue;
            }
            var requested=palette.computeIfAbsent(new Material(cell.block(),cell.state()),key->{
                profile.block(key.block(),key.state());
                return decode(key.block(),key.state());
            });
            var placement=new Placement(p,requested,cell);
            placements.add(placement);
            if(placement.state().getBlock() instanceof CopperBulbBlock)storage.add(placement);
        }
        placements.sort(Comparator.comparingInt(Placement::order));
        for (var port : bp.ports()) {
            var offset = offsets.get(port.part());
            var world = port.pos().add(offset);
            Pos drive = null;
            if (dev.rsl.core.Installation.electricalInput(port)) {
                drive = port.outside().add(offset);
                BlockPos p = blockPos(drive);
                if(owners.putIfAbsent(p,port.part())!=null)
                    throw new IOException("Driver for "+port.name()+" overlaps "+p);
                drivers.put(port.name(), p);
                if (port.type().equals("Signal<Power>")) powerInputs.add(port.name());
            }
            if(port.readonly())probes.putIfAbsent(blockPos(world),port.name());
            else probes.put(blockPos(world),port.name());
            ports.put(port.name(), new Port(port.part(), port.direction(), port.type(), port.face(), port.pos(), world, drive));
        }
        var trace=bp.metadata().getAsJsonObject("traceData");
        if(trace!=null && trace.has("ports"))for(var element:trace.getAsJsonArray("ports")) {
            var row=element.getAsJsonObject();
            if(!row.has("part") || !row.has("name") || !row.has("pos"))continue;
            String part=row.get("part").getAsString(), name=row.get("name").getAsString();
            if(!offsets.containsKey(part))continue;
            var p=blockPos(Json.GSON.fromJson(row.get("pos"),Pos.class).add(offsets.get(part)));
            contacts.put(name,p);
            if(!owners.containsKey(p))contactOwners.putIfAbsent(p,part);
            probes.putIfAbsent(p,name);
        }
        var footprint = new ArrayList<>(occupied);
        supports=new NativeSupports(level,bp,installation,occupied,drivers.values(),footprint);
        footprint.addAll(contents.positions());
        footprint.addAll(probes.keySet());
        space = new NativeSpace(level, offsets, bp, scenario, footprint);
        if (footprint.isEmpty() && bp.metadata().has("environmentOnly")
                && bp.metadata().get("environmentOnly").getAsBoolean()) {
            mounts.values().forEach(m -> footprint.add(blockPos(m)));
        }
        bounds = BoundingBox.encapsulatingPositions(occupied.isEmpty() ? footprint : occupied)
                .orElseThrow(() -> new IOException("Empty circuit"));
        for (var p : footprint) chunks.add(ChunkPos.unpack(ChunkPos.pack(p)));
        for (var part : bp.parts()) {
            var lo = part.min().add(offsets.get(part.id()));
            var hi = part.max().add(offsets.get(part.id()));
            for (int x = lo.x() >> 4; x <= hi.x() >> 4; x++)
                for (int z = lo.z() >> 4; z <= hi.z() >> 4; z++) chunks.add(new ChunkPos(x,z));
        }
        for (var c : chunks) if (level.getForceLoadedChunks().contains(c.pack())) baselineForced.add(c);
        prepare();
    }

    void prepare() {
        for (var c : chunks) {
            level.setChunkForced(c.x(), c.z(), true);
            level.getChunk(c.x(), c.z());
        }
    }

    boolean tracks(BlockPos p) { return occupied.contains(p) || probes.containsKey(p); }

    String owner(BlockPos point) {
        String part=owners.get(point);
        return part!=null?part:contactOwners.get(point);
    }

    List<Chunk> readyChunks(boolean installing) {
        // Re-read every flag on every boundary. Only a change needs another
        // snapshot, and scripted chunk requests may grow the footprint.
        var forcedChunks=level.getForceLoadedChunks();
        var result=chunks.size()==previousChunks.size()?previousChunks:new ArrayList<Chunk>(chunks.size());
        int index=0;
        for (var c : chunks) {
            boolean forced = forcedChunks.contains(c.pack());
            boolean scheduled = level.isPositionTickingWithEntitiesLoaded(c.pack());
            boolean entities = level.areEntitiesActuallyLoadedAndTicking(c);
            if ((installing || chunkMode.equals("loaded")) && (!forced || !scheduled || !entities)) return List.of();
            boolean loaded=level.getChunkSource().hasChunk(c.x(),c.z());
            if(result==previousChunks) {
                var old=previousChunks.get(index);
                if(old.x==c.x() && old.z==c.z() && old.forced==forced && old.blockTicking==scheduled
                        && old.entityTicking==entities && old.loaded==loaded) {
                    index++;
                    continue;
                }
                result=new ArrayList<>(chunks.size());
                result.addAll(previousChunks.subList(0,index));
            }
            result.add(new Chunk(dimension,c.x(),c.z(),forced,scheduled,entities,loaded));
        }
        return result;
    }

    void startChunks() {
        previousChunks = List.of();
        if (chunkMode.equals("native")) for (var c : chunks) {
            if (!baselineForced.contains(c)) level.setChunkForced(c.x(), c.z(), false);
        }
    }

    void observe(String trial, int gt, String phase) {
        var state = readyChunks(false);
        if (state.equals(previousChunks)) return;
        chunkActivity.add(Json.obj("trial", trial, "gt", gt, "phase", phase,
                "dimension", level.dimension().identifier().toString(), "chunks", state));
        previousChunks = state;
    }

    void clear() {
        contents.clear();
        for (var p : occupied) {
            level.setBlock(p, Blocks.AIR.defaultBlockState(), Block.UPDATE_SKIP_ALL_SIDEEFFECTS);
        }
        if (!occupied.isEmpty()) {
            level.getBlockTicks().clearArea(bounds);
            level.getFluidTicks().clearArea(bounds);
        }
    }

    /** Compare only requested properties. Omitted defaults may be derived from neighbours. */
    void recordInitialState(String trial,String phase) {
        for(var placement:placements) {
            var cell=placement.cell();
            if(cell.sources().size()==1 && cell.sources().containsKey("block"))continue;
            var actual=level.getBlockState(placement.point());
            for(var property:placement.state().getProperties()) {
                String key=property.getName();
                var source=cell.sources().get(key);
                if(source==null)continue;
                String value=actual.is(placement.state().getBlock())?propertyName(actual,property):null;
                String requested=cell.state().get(key);
                if(Objects.equals(value,requested))continue;
                var row=Json.obj("trial",trial,"phase",phase,"part",cell.part(),"local",cell.pos(),
                        "world",pos(placement.point()),"owner",cell.owner(),"block",cell.block(),
                        "property",key,"requested",requested,"actual",value,"actualState",actual.toString(),"source",source);
                initialStateChanges.add(row);
            }
        }
    }

    void observeStorage(com.google.gson.JsonArray rows,String phase) {
        for(var p:storage) {
            var actual=level.getBlockState(p.point());
            var row=Json.obj("phase",phase,"part",p.cell().part(),"local",p.cell().pos(),"world",pos(p.point()),
                    "source",p.cell().sources().get("block"),"installedLit",p.cell().state().get("lit"),
                    "block",actual.toString());
            if(actual.is(p.state().getBlock()))
                row.addProperty("observedLit",actual.getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.LIT));
            rows.add(row);
        }
    }

    /** After the last startup readback only the storage locations, actual
     * cells and occupied coordinates are needed for observation. */
    void finishInstallation() {
        placements.clear();
        placements.trimToSize();
    }

    private static <T extends Comparable<T>> String propertyName(BlockState state,Property<T> property) {
        return property.getName(state.getValue(property));
    }

    List<PowerFixture> install(Set<String> powerDrivers) throws IOException {
        var retained=contents.before();
        supports.install();
        if (deployment!=null) {
            for (var placement:placements) {
                var actual=level.getBlockState(placement.point);
                if (actual.isAir()) continue;
                if (!actual.is(placement.state.getBlock()))
                    throw new IOException("DEPLOYMENT_CONFLICT "+placement.point+" "+actual+" / "+placement.state);
                for (var property:actual.getProperties()) {
                    String key=property.getName();
                    if (!dev.rsl.build.BuildPlan.stableSetting(placement.cell.block(),key)) continue;
                    if(!actual.getValue(property).equals(placement.state.getValue(property)))
                        throw new IOException("DEPLOYMENT_STATE "+placement.point+" "+actual+" / "+placement.state);
                }
                retained.add(placement.point);
            }
            retainPortals(retained);
        }
        for (var p : occupied) {
            var actual=level.getBlockState(p);
            if (actual.isAir() || retained.contains(p)) continue;
            var conflict=Json.obj("partId",owners.get(p),"dimension",level.dimension().identifier().toString(),
                    "world",pos(p),"role","clearance","actualBlock",BuiltInRegistries.BLOCK.getKey(actual.getBlock()).toString(),
                    "actualState",actual.toString());
            for (var cell:placements) if (cell.point.equals(p)) {
                conflict.addProperty("role","cell");
                conflict.addProperty("requestedBlock",cell.cell.block());
                conflict.addProperty("owner",cell.cell.owner());
                conflict.add("machinePos",Json.GSON.toJsonTree(cell.cell.pos()));
                conflict.add("source",Json.GSON.toJsonTree(cell.cell.origin()));
                break;
            }
            for (var driver:drivers.entrySet()) if (driver.getValue().equals(p)) {
                conflict.addProperty("role","driver");
                conflict.addProperty("port",driver.getKey());
                break;
            }
            throw new OccupiedSite(conflict);
        }
        for (var placement : placements) {
            if (deployment!=null && retained.contains(placement.point)) continue;
            var state = placement.state;
            if (state == Blocks.REDSTONE_WIRE.defaultBlockState()) {
                // Start with connected dust. A lone dot would stay disconnected from an external driver.
                state = state.setValue(RedstoneWireBlock.NORTH, RedstoneSide.SIDE)
                        .setValue(RedstoneWireBlock.EAST, RedstoneSide.SIDE)
                        .setValue(RedstoneWireBlock.SOUTH, RedstoneSide.SIDE)
                        .setValue(RedstoneWireBlock.WEST, RedstoneSide.SIDE);
            }
            if (state.getBlock() instanceof DoorBlock || state.getBlock() instanceof BedBlock)
                level.setBlock(placement.point, state, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
            else level.setBlockAndUpdate(placement.point, state);
        }
        for (var placement : placements) {
            if (deployment!=null && retained.contains(placement.point)) continue;
            if (placement.state.getBlock() instanceof DoorBlock || placement.state.getBlock() instanceof BedBlock)
                level.updateNeighborsAt(placement.point, placement.state.getBlock());
            if (placement.state.is(Blocks.REDSTONE_WIRE)) {
                var p = placement.point;
                level.setBlockAndUpdate(p, Block.updateFromNeighbourShapes(level.getBlockState(p), level, p));
            }
        }
        installedContents.add(contents.install());
        readCells(false);
        return powerFixtures(powerDrivers);
    }

    /** Attach probes to an existing machine without placing blocks or updating neighbours. */
    void reopen(JsonObject savedDrivers) throws IOException {
        readCells(true);
        for(var driver:drivers.entrySet()) {
            var power=savedDrivers.get(driver.getKey());
            if(power==null)throw new IOException("LOGIC_WORLD_DRIVER "+driver.getKey());
            var actual=level.getBlockState(driver.getValue());
            if(power.getAsInt()==0?!actual.isAir():power.getAsInt()!=15 || !actual.is(Blocks.REDSTONE_BLOCK))
                throw new IOException("LOGIC_WORLD_DRIVER "+driver.getKey());
        }
        for(var p:clearance)if(!level.getBlockState(p).isAir())
            throw new IOException("LOGIC_WORLD_CLEARANCE "+p+" "+level.getBlockState(p));
        installedContents.add(List.of());
    }

    private void readCells(boolean reopen) throws IOException {
        boolean initial = cells.isEmpty();
        var stateNames=new IdentityHashMap<BlockState,String>();
        int index = 0;
        for (var placement : placements) {
            var p = placement.point;
            var cell = placement.cell;
            var actual = level.getBlockState(p);
            boolean canSurvive = actual.canSurvive(level, p);
            if (!actual.is(placement.state.getBlock()) || !canSurvive) {
                throw new IOException("Installation failed: " + cell.owner() + " at " + p + " is " + actual);
            }
            for (var property : actual.getProperties()) {
                if ((SETTINGS.contains(property.getName()) ||
                        reopen && dev.rsl.build.BuildPlan.stableSetting(cell.block(),property.getName()))
                        && !actual.getValue(property).equals(placement.state.getValue(property))) {
                    throw new IOException("Setting changed at " + p + ": " + placement.state + " -> " + actual);
                }
            }
            var observed = new Cell(cell.part(), cell.pos(), pos(p), cell.block(), cell.owner(),
                    stateNames.computeIfAbsent(actual,BlockState::toString), canSurvive);
            if (initial) cells.add(observed);
            else if (!cells.get(index).equals(observed)) {
                throw new IOException("Trial reset mismatch at " + p + ": " + cells.get(index).actualState + " -> " + actual);
            }
            index++;
        }
    }

    private List<PowerFixture> powerFixtures(Set<String> powerDrivers) throws IOException {
        // Check the machine without external supports. A new target resets nonzero POWER on placement.
        for (String name : powerDrivers) {
            var p = drivers.get(name);
            if (probes.containsKey(p) || !level.getBlockState(p).isAir())
                throw new IOException("Occupied power fixture for " + name + " at " + p);
            level.setBlockAndUpdate(p, Blocks.TARGET.defaultBlockState());
        }
        var fixtures = new ArrayList<PowerFixture>();
        for (String name : powerDrivers) {
            var p = drivers.get(name);
            var state = level.getBlockState(p);
            if (!state.is(Blocks.TARGET))
                throw new IOException("Power fixture failed for " + name + " at " + p + ": " + state);
            fixtures.add(new PowerFixture(name, pos(p), state.toString(), state.getOwnSignal(level, p)));
        }
        return fixtures;
    }

    private void retainPortals(Set<BlockPos> retained) {
        if (!deployment.has("portalLinks") || deployment.get("portalLinks").isJsonNull())return;
        var queue=new ArrayDeque<BlockPos>();
        for (var element:deployment.getAsJsonArray("portalLinks")) for (var key:List.of("from","to")) {
            var endpoint=element.getAsJsonObject().getAsJsonObject(key);
            if (level.dimension().identifier().toString().equals(endpoint.get("dimension").getAsString()))
                queue.add(blockPos(Json.GSON.fromJson(endpoint.get("position"),Pos.class)));
        }
        while(!queue.isEmpty()) {
            var p=queue.removeFirst();
            if (!portalCells.contains(p) || !level.getBlockState(p).is(Blocks.NETHER_PORTAL) || !retained.add(p)) continue;
            var axis=level.getBlockState(p).getValue(NetherPortalBlock.AXIS);
            for (var dir:net.minecraft.core.Direction.values())
                if (dir.getAxis().isVertical() || dir.getAxis()==axis) queue.addLast(p.relative(dir));
        }
    }
}
