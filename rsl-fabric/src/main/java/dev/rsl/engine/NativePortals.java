package dev.rsl.engine;

import com.google.gson.JsonObject;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Json;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.portal.PortalShape;

import java.io.IOException;
import java.util.*;

import static dev.rsl.core.Json.obj;
import static dev.rsl.engine.NativeBlocks.*;

/** A PortalLink is an instruction to ignite the compiled frames. Only vanilla moves entities. */
final class NativePortals {
    private record Gate(String name,String part,ServerLevel level,BlockPos contact,Set<BlockPos> inside,
                        Set<BlockPos> frame,Direction.Axis axis) {
        boolean ready() {
            for(var p:frame) {
                var chunk=resident(level,p);
                if(chunk==null || !chunk.getBlockState(p).is(Blocks.OBSIDIAN))return false;
            }
            for(var p:inside) {
                var chunk=resident(level,p);
                if(chunk==null || !chunk.getBlockState(p).is(Blocks.NETHER_PORTAL))return false;
            }
            return true;
        }
        JsonObject describe() {
            return obj("name",name,"part",part,"dimension",level.dimension().identifier().toString(),
                    "contact",pos(contact),"inside",inside.stream().map(NativeBlocks::pos).toList(),
                    "frame",frame.stream().map(NativeBlocks::pos).toList(),"axis",axis);
        }
    }
    private record Link(Gate from,Gate to) {}
    private static final class Subject {
        Entity instance;
        Link link;
        boolean entered,left;
        Subject(Entity instance) { this.instance=instance; }
    }
    private final String trial;
    private final Map<String,Gate> gates=new LinkedHashMap<>();
    private final List<Link> links=new ArrayList<>();
    private final Map<UUID,Subject> subjects=new LinkedHashMap<>();
    final List<JsonObject> records=new ArrayList<>();

    NativePortals(Blueprint bp,NativeWorlds worlds,String trial) throws IOException {
        this.trial=trial;
        if(!bp.metadata().has("connections"))return;
        for(var item:bp.metadata().getAsJsonArray("connections")) {
            var link=item.getAsJsonObject();
            if(!link.has("using") || !"PortalLink".equals(link.get("using").getAsString()))continue;
            var from=activate(worlds,link.get("part").getAsString(),link.get("from").getAsString());
            var to=activate(worlds,link.get("toPart").getAsString(),link.get("to").getAsString());
            if(from.level==to.level)throw new IOException("Portal ends in the same dimension: "+from.name+" -> "+to.name);
            links.add(new Link(from,to));
            records.add(obj("trial",trial,"event","installed","nativeTime",from.level.getGameTime(),
                    "from",from.describe(),"to",to.describe(),"connection",link));
        }
    }

    private Gate activate(NativeWorlds worlds,String part,String name) throws IOException {
        if(gates.containsKey(name))return gates.get(name);
        var layout=worlds.parts.get(part);
        if(layout==null)throw new IOException("Missing region "+part+" of "+name);
        BlockPos center=layout.contacts.get(name);
        if(center==null && layout.ports.containsKey(name))center=blockPos(layout.ports.get(name).world());
        if(center==null)throw new IOException("Missing physical entity contact "+name);
        var world=layout.level;
        if(!world.getBlockState(center).is(Blocks.NETHER_PORTAL)) {
            if(PortalShape.findEmptyPortalShape(world,center,Direction.Axis.X).isEmpty())
                throw new IOException("No ignitable frame at "+name+" "+center);
            world.setBlockAndUpdate(center,BaseFireBlock.getState(world,center));
        }
        var state=world.getBlockState(center);
        if(!state.is(Blocks.NETHER_PORTAL))throw new IOException("Portal ignition failed at "+name);
        var axis=state.getValue(NetherPortalBlock.AXIS);
        if(!PortalShape.findAnyShape(world,center,axis).isComplete())throw new IOException("Incomplete portal "+name);
        var along=axis==Direction.Axis.X?Direction.EAST:Direction.SOUTH;
        var inside=new LinkedHashSet<BlockPos>();
        var frame=new LinkedHashSet<BlockPos>();
        var queue=new ArrayDeque<BlockPos>();
        var installed=new HashSet<BlockPos>();
        for(var cell:layout.cells)if(cell.part().equals(part) && cell.block().equals("minecraft:obsidian"))
            installed.add(blockPos(cell.world()));
        queue.add(center);
        while(!queue.isEmpty()) {
            var p=queue.remove();
            var block=world.getBlockState(p);
            if(block.is(Blocks.NETHER_PORTAL) && block.getValue(NetherPortalBlock.AXIS)==axis) {
                if(!inside.add(p))continue;
                for(var next:List.of(Direction.UP,Direction.DOWN,along,along.getOpposite()))queue.add(p.relative(next));
            } else if(block.is(Blocks.OBSIDIAN) && installed.contains(p))frame.add(p);
            else throw new IOException("Portal "+name+" uses a frame cell outside the candidate at "+p);
        }
        var gate=new Gate(name,part,world,center,inside,frame,axis);
        gates.put(name,gate);
        return gate;
    }

    void track(Entity entity,int gt) {
        if(links.isEmpty())return;
        var s=new Subject(entity);
        subjects.put(entity.getUUID(),s);
        select(s,entity.blockPosition(),gt);
    }

    private void select(Subject subject,BlockPos entry,int gt) {
        var entity=subject.instance;
        for(var link:links) {
            if(link.from.level!=entity.level() || !link.from.inside.contains(entry))continue;
            subject.link=link;
            var to=link.to;
            var row=observe("pairing",gt,link,entity);
            boolean ready=link.from.ready() && to.ready();
            row.addProperty("bothFramesActive",ready);
            if(!ready) {
                row.addProperty("status","INCONCLUSIVE");
                return;
            }
            double scale=DimensionType.getTeleportationScale(link.from.level.dimensionType(),to.level.dimensionType());
            var border=to.level.getWorldBorder();
            var search=border.clampToBounds(entity.getX()*scale,entity.getY(),entity.getZ()*scale);
            var match=to.level.getPortalForcer().findClosestPortalPosition(search,to.level.dimension()==Level.NETHER,border);
            row.add("search",Json.GSON.toJsonTree(pos(search)));
            match.ifPresent(p->row.add("selectedPortal",Json.GSON.toJsonTree(pos(p))));
            row.addProperty("status",match.filter(to.inside::contains).isPresent()?"PASS":"FAIL");
            return;
        }
    }

    private JsonObject observe(String kind,int gt,Link link,Entity entity) {
        var row=obj("trial",trial,"event",kind,"gt",gt,"nativeTime",entity.level().getGameTime(),
                "from",link.from.name,"to",link.to.name,"uuid",entity.getUUID(),
                "dimension",entity.level().dimension().identifier().toString(),"world",pos(entity.blockPosition()),
                "point",List.of(entity.getX(),entity.getY(),entity.getZ()),
                "entityType",BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
        if(entity instanceof ItemEntity item) {
            row.addProperty("item",BuiltInRegistries.ITEM.getKey(item.getItem().getItem()).toString());
            row.addProperty("count",item.getItem().getCount());
        }
        records.add(row);
        return row;
    }

    void boundary(int gt) {
        for(var s:subjects.values()) {
            var entity=s.instance;
            var portal=entity.portalProcess;
            if(!s.entered && portal!=null && portal.isSamePortal((NetherPortalBlock)Blocks.NETHER_PORTAL)) {
                var entry=portal.getEntryPosition();
                if(s.link==null || !s.link.from.inside.contains(entry))select(s,entry,gt);
                if(s.link!=null && s.link.from.inside.contains(entry)) {
                    observe("entered",gt,s.link,entity).add("portalCell",Json.GSON.toJsonTree(pos(entry)));
                    s.entered=true;
                }
            }
            if(!entity.isRemoved())continue;
            if(entity.getRemovalReason()!=Entity.RemovalReason.CHANGED_DIMENSION) {
                if(entity.level() instanceof ServerLevel level) {
                    var reloaded=level.getEntity(entity.getUUID());
                    if(reloaded!=null && reloaded!=entity)s.instance=reloaded;
                }
                continue;
            }
            if(s.link==null)continue;
            if(!s.left) {
                observe("left",gt,s.link,entity).addProperty("reason",entity.getRemovalReason().name());
                s.left=true;
            }
            var arrived=s.link.to.level.getEntity(entity.getUUID());
            if(arrived==null)continue;
            var row=observe("arrived",gt,s.link,arrived);
            boolean absent=s.link.from.level.getEntity(entity.getUUID())==null;
            boolean inside=s.link.to.inside.contains(arrived.blockPosition());
            row.addProperty("sourceAbsent",absent);
            row.addProperty("insideDestination",inside);
            row.addProperty("status",absent && inside && s.entered?"PASS":"FAIL");
            s.instance=arrived;
            s.entered=s.left=false;
            s.link=null;
        }
    }
}
