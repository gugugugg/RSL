package dev.rsl.build;

import com.google.gson.*;
import dev.rsl.core.*;
import net.minecraft.core.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.phys.AABB;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.engine.NativeBlocks.*;
import static dev.rsl.build.BuildSession.require;

/** Read-only observer. Players ignite the frames and send the subjects through vanilla portals. */
final class DeploymentLinks {
    record Point(String name,String part,String dimension,Pos position) {}
    record Link(Point from,Point to) {}
    record Gate(Point point,ServerLevel level,Set<BlockPos> inside,String state) {
        boolean active() { return state.equals("ACTIVE"); }
        JsonObject description() {
            return Json.obj("port",point,"state",state,"inside",inside.stream().map(dev.rsl.engine.NativeBlocks::pos).toList());
        }
    }
    private record Tracking(Link link,Entity entity,long gt,JsonObject entry) {}
    private static final Map<MinecraftServer,Map<String,DeploymentLinks>> watches=new HashMap<>();
    private final BuildSession session;
    private final Map<Point,Gate> gates=new HashMap<>();
    private final Map<UUID,Tracking> travelling=new LinkedHashMap<>();
    private final JsonArray records;
    private final Path archive;
    private boolean handled;

    static List<Link> resolve(Blueprint bp,BuildPlan plan) {
        var links=new ArrayList<Link>();
        if (!bp.metadata().has("connections")) return links;
        var ports=new HashMap<String,Pos>();
        for (var p:bp.ports()) ports.put(p.name(),p.pos());
        var trace=bp.metadata().getAsJsonObject("traceData");
        if (trace!=null && trace.has("ports")) for (var x:trace.getAsJsonArray("ports")) {
            var p=x.getAsJsonObject();
            if (p.has("name") && p.has("pos")) ports.put(p.get("name").getAsString(),Json.GSON.fromJson(p.get("pos"),Pos.class));
        }
        for (var x:bp.metadata().getAsJsonArray("connections")) {
            var c=x.getAsJsonObject();
            if (!c.has("using") || !c.get("using").getAsString().equals("PortalLink")) continue;
            links.add(new Link(contact(plan,c,"from","part",ports),contact(plan,c,"to","toPart",ports)));
        }
        return links;
    }
    private static Point contact(BuildPlan plan,JsonObject row,String key,String region,Map<String,Pos> ports) {
        String name=row.get(key).getAsString(), part=row.get(region).getAsString();
        var m=plan.mounts().get(part);
        require(m!=null && ports.containsKey(name),"MISSING_CONTACT","Missing physical port "+name);
        return new Point(name,part,m.dimension(),m.transform().at(ports.get(name)));
    }
    DeploymentLinks(BuildSession session) throws IOException {
        this.session=session;
        archive=session.directory.resolve("transfers-"+session.plan.planRevision+".json");
        records=Files.isRegularFile(archive)?Json.read(archive).getAsJsonArray("observations"):new JsonArray();
    }
    private Gate gate(Point point) { return gates.computeIfAbsent(point,this::read); }
    private Gate read(Point p) {
        var site=session.site.at(p.dimension());
        var level=site.level;
        if (!site.readable(p.dimension(),p.position())) return new Gate(p,level,Set.of(),"UNKNOWN");
        var at=blockPos(p.position());
        var center=level.getBlockState(at);
        if (!center.is(Blocks.NETHER_PORTAL)) return new Gate(p,level,Set.of(),"NOT_ACTIVE");
        var axis=center.getValue(NetherPortalBlock.AXIS);
        var horizontal=axis==Direction.Axis.X?Direction.EAST:Direction.SOUTH;
        var planned=new HashMap<Pos,BuildPlan.Step>();
        for (var step:session.plan.design.steps()) if (p.part().equals(step.part())) planned.put(step.pos(),step);
        var inside=new LinkedHashSet<BlockPos>();
        var queue=new ArrayDeque<BlockPos>();
        queue.add(at);
        while(!queue.isEmpty()) {
            var next=queue.remove();
            if (!site.readable(p.dimension(),pos(next))) return new Gate(p,level,Set.of(),"UNKNOWN");
            var actual=level.getBlockState(next);
            var step=planned.get(pos(next));
            if (actual.is(Blocks.NETHER_PORTAL) && actual.getValue(NetherPortalBlock.AXIS)==axis) {
                if (!inside.add(next)) continue;
                for(var d:List.of(horizontal,horizontal.getOpposite(),Direction.UP,Direction.DOWN)) queue.add(next.relative(d));
            } else if (step==null || !step.block().equals("minecraft:obsidian") || !actual.is(Blocks.OBSIDIAN)) {
                return new Gate(p,level,Set.of(),"FRAME_CONFLICT");
            }
        }
        return new Gate(p,level,inside,"ACTIVE");
    }
    boolean interior(BuildPlan.Step s) {
        for (var link:session.plan.portalLinks) for (var point:List.of(link.from,link.to))
            if (s.part().equals(point.part()) && gate(point).inside.contains(blockPos(s.pos()))) return true;
        return false;
    }
    private JsonObject pairing(Link link,double x,double y,double z) {
        var src=gate(link.from); var dst=gate(link.to);
        var row=Json.obj("from",src.description(),"to",dst.description(),"status","UNAVAILABLE");
        if (!src.active() || !dst.active() || src.level==dst.level) return row;
        double scale=DimensionType.getTeleportationScale(src.level.dimensionType(),dst.level.dimensionType());
        var border=dst.level.getWorldBorder();
        var search=border.clampToBounds(x*scale,y,z*scale);
        var chosen=dst.level.getPortalForcer().findClosestPortalPosition(search,dst.level.dimension()==Level.NETHER,border);
        row.add("search",Json.GSON.toJsonTree(pos(search)));
        chosen.ifPresent(at->row.add("selected",Json.GSON.toJsonTree(pos(at))));
        row.addProperty("status",chosen.filter(dst.inside::contains).isPresent()?"PAIRED":"MISPAIRED");
        return row;
    }
    JsonObject report() {
        var pairs=new JsonArray();
        boolean ready=!session.plan.portalLinks.isEmpty(), delivered=ready;
        for (var l:session.plan.portalLinks) {
            if (!session.allowed("view",l.from.part()) || !session.allowed("view",l.to.part())) continue;
            var p=l.from.position();
            var pair=pairing(l,p.x()+.5,p.y(),p.z()+.5);
            ready&="PAIRED".equals(pair.get("status").getAsString());
            delivered&=records.asList().stream().map(JsonElement::getAsJsonObject)
                    .anyMatch(r->l.from.name().equals(r.get("port").getAsString()) && r.get("verified").getAsBoolean());
            pairs.add(pair);
        }
        var result=session.base("LINKS");
        result.add("pairs",pairs);
        result.add("observations",records);
        result.addProperty("watching",watches.getOrDefault(session.site.level.getServer(),Map.of()).containsKey(session.plan.placementId));
        result.addProperty("pairing",ready?"PAIRED":"CHECK_ENDPOINTS");
        result.addProperty("transfer",ready && delivered?"VERIFIED":"NOT_VERIFIED");
        return result;
    }
    JsonObject begin() {
        require(!session.plan.portalLinks.isEmpty(),"NO_LINKS","No cross-dimension portal links in this candidate");
        require("PAIRED".equals(report().get("pairing").getAsString()),"MISPAIRED","Inspect links and activate the intended portals");
        watches.computeIfAbsent(session.site.level.getServer(),s->new HashMap<>()).put(session.plan.placementId,this);
        return report();
    }
    static void stop(MinecraftServer server) { watches.remove(server); }
    static void tick(MinecraftServer server) {
        var jobs=watches.get(server);
        if (jobs==null) return;
        for (var it=jobs.values().iterator();it.hasNext();) {
            var job=it.next();
            if(job.session.player.isRemoved()) { it.remove(); continue; }
            try {
                job.observe();
                if(job.handled) it.remove();
            } catch(IOException e) {
                job.session.player.sendSystemMessage(net.minecraft.network.chat.Component.literal("[RSL] "+e));
                it.remove();
            }
        }
    }
    private void observe() throws IOException {
        gates.clear();
        for(var link:session.plan.portalLinks) {
            var src=gate(link.from);
            if (!src.active()) continue;
            for (var cell:src.inside) for (var e:src.level.getEntities((Entity)null,new AABB(cell),Entity::isAlive)) {
                if (travelling.containsKey(e.getUUID())) continue;
                var portal=e.portalProcess;
                if (portal==null || !portal.isSamePortal((NetherPortalBlock)Blocks.NETHER_PORTAL)
                        || !src.inside.contains(portal.getEntryPosition())) continue;
                var pair=pairing(link,e.getX(),e.getY(),e.getZ());
                pair.add("entry",Json.GSON.toJsonTree(pos(portal.getEntryPosition())));
                travelling.put(e.getUUID(),new Tracking(link,e,src.level.getGameTime(),pair));
            }
        }
        for (var it=travelling.values().iterator();it.hasNext();) {
            var rec=it.next();
            var src=gate(rec.link.from); var dst=gate(rec.link.to);
            var old=rec.entity;
            var arrived=dst.level.getEntity(old.getUUID());
            if (arrived==null) {
                if (old.isRemoved() && old.getRemovalReason()!=Entity.RemovalReason.CHANGED_DIMENSION) it.remove();
                else if (!old.isRemoved() && old.portalProcess==null && !src.inside.contains(old.blockPosition())) it.remove();
                continue;
            }
            boolean absent=src.level.getEntity(old.getUUID())==null;
            boolean inside=dst.inside.contains(arrived.blockPosition());
            boolean coherent=absent && inside && src.active() && "PAIRED".equals(rec.entry.get("status").getAsString());
            records.add(Json.obj("port",rec.link.from.name(),"pairing",rec.entry,"enteredGt",rec.gt,"arrivedGt",dst.level.getGameTime(),
                    "uuid",old.getUUID(),"entity",BuiltInRegistries.ENTITY_TYPE.getKey(arrived.getType()).toString(),
                    "arrival",pos(arrived.blockPosition()),"sourceAbsent",absent,"insideDestination",inside,"verified",coherent));
            var current=Json.read(session.directory.resolve("plan.json"),BuildSession.Plan.class);
            if (current.archived || current.planRevision!=session.plan.planRevision) { handled=true; return; }
            var report=report();
            BuildLedger.write(archive,report);
            handled=report.get("transfer").getAsString().equals("VERIFIED");
            session.player.sendSystemMessage(BuildMod.message(report));
            it.remove();
        }
    }
}
