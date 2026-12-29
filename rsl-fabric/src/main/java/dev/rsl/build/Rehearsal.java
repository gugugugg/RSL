package dev.rsl.build;

import com.google.gson.*;
import dev.rsl.build.BuildPlan.Step;
import dev.rsl.core.*;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.material.Fluids;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static dev.rsl.build.BuildSession.require;
import static dev.rsl.engine.NativeBlocks.blockPos;

/** Only a checked copy may issue a receipt, after observing updates outside the immediate placement call. */
final class Rehearsal {
    private static final boolean COPY = Boolean.getBoolean("rsl.rehearsal");
    private static final Map<MinecraftServer,Map<String,Watch>> active=new HashMap<>();
    private static Path receipt(BuildSession s) {
        return FabricLoader.getInstance().getConfigDir().resolve("rsl/rehearsals").resolve(s.plan.placementId + ".json");
    }
    private static JsonObject key(BuildSession s) {
        var id=Json.obj("placementId",s.plan.placementId,"worldId",s.plan.worldId,"planRevision",s.plan.planRevision,
                "plan",s.plan.design,"mode",s.plan.mode,"initial",s.plan.initial,"clear",s.plan.clear);
        if (s.plan.supply!=null) id.add("supply",Json.GSON.toJsonTree(s.plan.supply));
        return id;
    }
    static void opening(BuildSession session,int count) throws IOException {
        if (!COPY) {
            var file=receipt(session);
            require(Files.isRegularFile(file),"REHEARSE","Rehearse on a world copy with the same deployment and batches");
            var proof=Json.read(file);
            require(key(session).equals(proof.get("input")) && proof.has("status") && "VERIFIED".equals(proof.get("status").getAsString()),
                    "REHEARSE","Plan, site or revision changed; repeat the rehearsal");
            int n=session.ledger.completed().size();
            if (n<proof.getAsJsonArray("order").size()) {
                var batches=proof.getAsJsonArray("batches").asList().stream().map(JsonElement::getAsJsonObject)
                        .filter(b->b.get("after").getAsInt()==n).toList();
                require(batches.stream().anyMatch(b->b.get("count").getAsInt()==count
                                && b.get("dimension").getAsString().equals(session.site.level.dimension().identifier().toString())),
                        "REHEARSE","Batch or dimension differs from the rehearsal at operation "+n);
            }
            return;
        }
        var report=System.getProperty("rsl.world");
        require(report!=null,"REHEARSE","Load the offline world copy with -Drsl.world=<copy report>");
        var copied=Json.read(Path.of(report));
        var working=session.site.level.getServer().getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT);
        require(Set.of("copy","backup").contains(copied.get("kind").getAsString())
                && copied.has("directory") && Files.isSameFile(working,Path.of(copied.get("directory").getAsString())),
                "REHEARSE","The active world does not match the copied world in the rehearsal report");
        var jobs=active.computeIfAbsent(session.site.level.getServer(),k->new HashMap<>());
        var w=jobs.get(session.plan.placementId);
        if (w==null || w.session.plan.planRevision!=session.plan.planRevision) {
            w=new Watch(session);
            jobs.put(session.plan.placementId,w);
            Files.deleteIfExists(receipt(session));
        }
        require(w.failure==null,"REHEARSAL_FAILED",String.valueOf(w.failure));
        w.session=session;
        w.batches.add(Json.obj("after",session.ledger.completed().size(),"count",count,
                "dimension",session.site.level.dimension().identifier().toString(),"gt",session.site.level.getGameTime()));
    }
    static void before(BuildSession s,Step step) throws IOException {
        if (s.plan.design.steps().stream().noneMatch(Step::hazardous)) return;
        if (COPY) {
            var watch=active.get(s.site.level.getServer()).get(s.plan.placementId);
            watch.cause=step.index();
            return;
        }
        var order=Json.read(receipt(s)).getAsJsonArray("order");
        int i=s.ledger.completed().size();
        require(i<order.size() && order.get(i).getAsInt()==step.index(),"REHEARSE","Different action at "+step.location());
    }
    static boolean record(BuildSession session) {
        if (!COPY || session.plan.design.steps().stream().noneMatch(Step::hazardous)) return false;
        if (session.ledger.pending()!=null || !session.actor.equals(session.plan.owner)) return false;
        var job=active.get(session.site.level.getServer()).get(session.plan.placementId);
        job.finalTick=session.site.level.getServer().getTickCount()+job.settleTicks;
        return true;
    }
    static JsonObject status(BuildSession s) {
        var job=active.getOrDefault(s.site.level.getServer(),Map.of()).get(s.plan.placementId);
        if (job!=null && job.session.plan.planRevision==s.plan.planRevision) {
            if (job.failure!=null) return job.failure;
            return Json.obj("status",job.verified?"VERIFIED":job.finalTick>=0?"OBSERVING":"IN_PROGRESS",
                    "lastStep",job.cause,"ticks",job.observed);
        }
        var file=receipt(s);
        try {
            if (Files.isRegularFile(file)) {
                var proof=Json.read(file);
                if (key(s).equals(proof.get("input"))) return Json.obj("status",proof.get("status"),"batches",proof.get("batches"));
            }
        } catch (IOException e) { return Json.obj("status","UNREADABLE","error",e.getMessage()); }
        return Json.obj("status","REQUIRED");
    }
    static void stop(MinecraftServer server) { active.remove(server); }
    static void tick(MinecraftServer server) {
        for (var job:active.getOrDefault(server,Map.of()).values()) {
            if (job.failure!=null || job.verified) continue;
            try { job.observe(server.getTickCount()); }
            catch (IOException | RuntimeException e) { job.fail("OBSERVATION_FAILED",null,e.toString()); }
        }
    }
    private static final class Watch {
        BuildSession session;
        final JsonArray batches=new JsonArray();
        final Set<String> plannedFluid=new HashSet<>(),priorFluid=new HashSet<>();
        int finalTick=-1,cause,observed,settleTicks=4;
        JsonObject failure;
        boolean verified;
        Watch(BuildSession session) {
            this.session=session;
            for (var s:session.plan.design.steps()) if (s.fluid() || "true".equals(s.state().get("waterlogged"))) {
                var site=session.site.at(s.dimension());
                plannedFluid.add(s.location());
                var fluid=s.block().equals("minecraft:lava")?Fluids.LAVA:Fluids.WATER;
                settleTicks=Math.max(settleTicks,2*fluid.getTickDelay(site.level)+2);
                for (var direction:Direction.values()) {
                    var pos=blockPos(s.pos()).relative(direction);
                    if (site.level.isLoaded(pos) && !site.level.getFluidState(pos).isEmpty())
                        priorFluid.add(s.dimension()+"@"+dev.rsl.engine.NativeBlocks.pos(pos).key());
                }
            }
        }
        void fail(String code,Step step,String message) {
            failure=Json.obj("status","FAILED","reason",code,"step",cause,"affected",step==null?null:step.index(),
                    "location",step==null?null:step.location(),"detail",message,"gt",session.site.level.getGameTime());
        }
        void observe(int tick) throws IOException {
            observed++;
            for (var s:session.plan.design.steps()) {
                var site=session.site.at(s.dimension());
                if (!s.hazardous() || !site.readable(s.dimension(),s.pos())) continue;
                var at=blockPos(s.pos());
                if (s.travel()!=null) {
                    var state=site.level.getBlockState(at);
                    if (state.hasProperty(PistonBaseBlock.EXTENDED) && state.getValue(PistonBaseBlock.EXTENDED)
                            && !"true".equals(s.state().get("extended"))) {
                        fail("EARLY_EXTENSION",s,s.travel().key()); return;
                    }
                }
                if (plannedFluid.contains(s.location())) for (var direction:Direction.values()) {
                    var pos=at.relative(direction);
                    var local=dev.rsl.engine.NativeBlocks.pos(pos);
                    String addr=s.dimension()+"@"+local.key();
                    if (plannedFluid.contains(addr) || priorFluid.contains(addr)) continue;
                    if (!site.readable(s.dimension(),local)) { fail("UNAVAILABLE",s,addr); return; }
                    if (!site.level.getFluidState(pos).isEmpty()) { fail("FLUID_LEAK",s,addr); return; }
                }
            }
            if (finalTick<0 || tick<finalTick) return;
            var observedSteps=new JsonArray();
            for (var step:session.plan.design.steps()) {
                var actual=session.site.inspect(step);
                var state=session.site.difference(step,actual);
                if (!state.equals("MATCH")) { fail(state,step,actual.toString()); return; }
                observedSteps.add(Json.obj("step",step.index(),"part",step.part(),"dimension",step.dimension(),
                        "world",step.pos(),"actual",actual));
            }
            var plan=Json.read(session.directory.resolve("plan.json"),BuildSession.Plan.class);
            if (plan.archived || plan.planRevision!=session.plan.planRevision) { fail("STALE_REVISION",null,"Plan changed"); return; }
            var path=receipt(session);
            Files.createDirectories(path.getParent());
            BuildLedger.write(path,Json.obj("status","VERIFIED","input",key(session),"batches",batches,
                    "order",session.ledger.completed().keySet(),"observed",session.ledger.completed(),
                    "settlingTicks",settleTicks,"readback",observedSteps));
            verified=true;
        }
    }
}
