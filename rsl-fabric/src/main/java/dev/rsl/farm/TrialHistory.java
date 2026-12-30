package dev.rsl.farm;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.engine.NativeBlocks;
import dev.rsl.engine.NativeRun;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Server-thread journal scoped to one installed test. No tracking data is written to game objects. */
public final class TrialHistory {
    private static final ThreadLocal<TrialHistory> ACTIVE=new ThreadLocal<>();
    private final ServerLevel primary;
    private final Blueprint bp;
    private final Scenario spec;
    private final Scenario.Trial plan;
    private final JsonObject farm;
    private final Path out;
    private final JsonObject request;
    private final JsonObject journal=obj("format","rsl.history/2");
    private final JsonArray facts=new JsonArray(),cuts=new JsonArray(),flows=new JsonArray(),gaps=new JsonArray();
    private final JsonArray snapshots=new JsonArray(),motion=new JsonArray();
    private final JsonArray operations=new JsonArray();
    private final JsonObject subscriptions=new JsonObject(),holders=new JsonObject();
    private final Map<String,Scope> spaces=new LinkedHashMap<>();
    private final Set<Predicate> predicates=new LinkedHashSet<>();
    private final Map<UUID,Subject> tracked=new LinkedHashMap<>();
    private final Deque<Settlement> settlements=new ArrayDeque<>();
    private final Deque<UUID> splitting=new ArrayDeque<>();
    private final boolean observe;
    private final InventoryCapture inventory;
    private final boolean detailed;
    private ServerLevel spawning;
    private ChunkPos spawnChunk;
    private long start,t0;
    private int seq,lastGt;
    private boolean running,restoring;
    private String phase="pre";

    record Scope(String id,ServerLevel level,Pos offset,AABB bounds) {
        BlockPos world(Pos local) { return NativeBlocks.blockPos(local.add(offset)); }
        String holder(BlockPos world) { return LogisticsWait.holder(id,NativeBlocks.pos(world).sub(offset)); }
    }
    private record Point(ServerLevel level,Vec3 at,AABB box) {}
    private record Predicate(String name,JsonObject region,String by,Scope scope,Set<BlockPos> cells,String type) {
        boolean matches(Point state) {
            if(state.level!=scope.level)return false;
            if(by.equals("point"))return cells.contains(BlockPos.containing(state.at));
            var b=state.box;
            boolean contained=by.equals("contained");
            int x0=(int)Math.floor(b.minX),y0=(int)Math.floor(b.minY),z0=(int)Math.floor(b.minZ);
            int x1=(int)Math.ceil(b.maxX),y1=(int)Math.ceil(b.maxY),z1=(int)Math.ceil(b.maxZ);
            if(x0>=x1 || y0>=y1 || z0>=z1)return false;
            for(int x=x0;x<x1;x++)for(int y=y0;y<y1;y++)for(int z=z0;z<z1;z++) {
                if(cells.contains(new BlockPos(x,y,z))!=contained)return !contained;
            }
            return contained;
        }
    }
    private record Subject(String alias,String batch,Point last) {}
    private record Settlement(UUID uuid,Subject subject,String batch,Map<String,Integer> drops) {}

    public TrialHistory(ServerLevel level,Blueprint bp,Scenario spec,Scenario.Trial plan,Path out) throws IOException {
        this.primary=level;
        this.bp=bp;
        this.spec=spec;
        String revision=Semantics.revision(spec.dependencies());
        detailed=Semantics.isV3(revision);
        this.plan=plan;
        farm=detailed?FarmObservation.plan(spec,plan.id()):null;
        this.out=out;
        Path path=out.resolve("history-request.json");
        if(!Files.isRegularFile(path))path=Path.of(System.getProperty("rsl.root","."))
                .resolve(System.getProperty("rsl.input","baseline")).resolve("history-request.json");
        request=Files.isRegularFile(path)?Json.read(path):new JsonObject();
        var installation=Installation.of(bp,spec);
        for(var part:bp.parts()) {
            var dimension=level.getServer().getLevel(ResourceKey.create(Registries.DIMENSION,Identifier.parse(installation.dimension(part.id()))));
            if(dimension==null)throw new IOException("Unknown dimension "+part.dimension());
            Pos offset=installation.offset(part.id());
            var lo=Objects.requireNonNullElse(part.runMin(),Objects.requireNonNullElse(part.min(),part.anchor())).add(offset);
            var hi=Objects.requireNonNullElse(part.runMax(),Objects.requireNonNullElse(part.max(),part.anchor())).add(offset);
            var box=new AABB(lo.x(),lo.y(),lo.z(),hi.x()+1,hi.y()+1,hi.z()+1);
            spaces.put(part.id(),new Scope(part.id(),dimension,offset,box));
        }
        for(var check:plan.checks())collect(check.expression());
        for(var action:plan.actions())collect(action.data());
        var entry=FarmObservation.entry(farm);
        if(entry!=null && spaces.containsKey(entry.getAsJsonObject("region").get("part").getAsString()))collect(entry);
        boolean requested=request.has("checkpoints") && !request.getAsJsonArray("checkpoints").isEmpty()
                || request.has("observeHistory") && request.get("observeHistory").getAsBoolean();
        inventory=detailed?new NativeActions(this,bp,spaces):new NativeInventory(this,bp,spaces);
        observe=requested || farm!=null || !bp.entities().isEmpty() || !bp.blockEntities().isEmpty()
                || inventory instanceof NativeActions actions && !actions.names.isEmpty()
                || plan.actions().stream().anyMatch(a->a.kind().equals("inject"))
                || detailed && plan.actions().stream().anyMatch(a->a.kind().equals("take"))
                || plan.actions().stream().anyMatch(a->LogisticsWait.contains(a.data()))
                || plan.checks().stream().anyMatch(c->LogisticsWait.contains(c.expression()));
        if(detailed) {
            journal.addProperty("semanticRevision",revision);
            journal.add("operations",operations);
            journal.add("capabilities",Json.GSON.toJsonTree(List.of("inventory.operations/1","inventory.flows/1")));
        }
        journal.add("events",flows);
        journal.add("samples",cuts);
        journal.add("facts",facts);
        journal.add("gaps",gaps);
        journal.add("motion",motion);
        journal.add("subscriptions",subscriptions);
        journal.add("holders",holders);
        journal.add("snapshots",snapshots);
        journal.addProperty("trial",plan.id());
        journal.addProperty("observed",observe);
        journal.addProperty("worldSeed",primary.getSeed());
        journal.addProperty("profileId",bp.profileId());
    }

    private void collect(JsonElement e) {
        if(e==null)return;
        if(e.isJsonArray())for(var child:e.getAsJsonArray())collect(child);
        if(!e.isJsonObject())return;
        var x=e.getAsJsonObject();
        if(x.has("op") && x.get("op").isJsonPrimitive() && "logistics".equals(x.get("op").getAsString()) && x.has("region")) {
            String name=x.get("name").getAsString();
            var r=x.getAsJsonObject("region");
            var scope=spaces.get(r.get("part").getAsString());
            if(scope==null)throw new IllegalArgumentException("Unbound partition "+r);
            var cells=new LinkedHashSet<BlockPos>();
            if(r.has("positions"))for(var p:r.getAsJsonArray("positions"))cells.add(scope.world(Json.GSON.fromJson(p,Pos.class)));
            predicates.add(new Predicate(name,r,x.has("by")?x.get("by").getAsString():"point",scope,cells,
                    x.has("entity")?x.get("entity").getAsString():null));
        }
        for(var field:x.entrySet())collect(field.getValue());
    }
    public void holders(List<JsonObject> loaded) {
        for(var e:loaded)if(e.has("uuid") && e.has("name") && !e.get("name").isJsonNull()) {
            var id=e.get("uuid").getAsString();
            holders.addProperty(e.get("name").getAsString(),"entity:"+id);
        }
    }
    public void begin() {
        start=System.nanoTime();
        t0=primary.getGameTime();
        running=true;
        ACTIVE.set(this);
        if(spec.conditions().has("trialSeed")) {
            long seed=spec.conditions().get("trialSeed").getAsLong();
            spaces.values().stream().map(Scope::level).distinct().forEach(level->level.getRandom().setSeed(seed));
            journal.addProperty("trialSeed",seed);
            journal.addProperty("randomSource","level.getRandom()");
        }
        if(observe) {
            if(detailed) {
                var entries=new JsonArray();
                for(var predicate:predicates)if(predicate.name.equals("entered")) {
                    var entry=obj("region",predicate.region,"by",predicate.by,"fromGt",0,"cursorSeq",seq);
                    if(predicate.type!=null)entry.addProperty("entity",predicate.type);
                    entries.add(entry);
                }
                if(!entries.isEmpty())journal.add("entryObservers",entries);
                if(farm!=null && farm.has("targets"))for(var key:farm.getAsJsonArray("targets")) {
                    var target=FarmObservation.target(key.getAsString());
                    if(target==null || target.part()==null)continue;
                    var scope=spaces.get(target.part());
                    if(scope!=null)inventory.include(scope,Set.of(scope.world(target.local())));
                }
            }
            for(var predicate:predicates)inventory.include(predicate.scope,predicate.cells);
            inventory.begin();
        }
    }
    public static void assign(Entity e,String alias) {
        var h=ACTIVE.get();
        if(h!=null)assign(e,alias,h.request);
    }
    public static void assign(Entity e,String alias,JsonObject request) {
        if(alias==null || request==null || !request.has("identities"))return;
        var identities=request.getAsJsonObject("identities");
        if(identities.has(alias))e.setUUID(UUID.fromString(identities.get(alias).getAsString()));
    }
    public void subscribed(String alias,JsonObject expression,int fromGt,int cursorSeq) {
        collect(expression);
        subscriptions.add(alias,obj("fromGt",fromGt,"cursorSeq",cursorSeq,"expression",expression));
    }
    public void injected(Scenario.Action action,JsonObject row) {
        if(!running)return;
        var target=spaces.get(row.get("part").getAsString());
        var p=NativeBlocks.blockPos(Json.GSON.fromJson(row.get("world"),Pos.class));
        String alias=action.port();
        if("stack".equals(row.get("kind").getAsString())) {
            if(row.has("holderUUID") && row.has("entityName"))
                holders.addProperty(row.get("entityName").getAsString(),"entity:"+row.get("holderUUID").getAsString());
            inventory.injection(alias,target,p,row);
        } else {
            var entity=target.level.getEntity(UUID.fromString(row.get("uuid").getAsString()));
            if(entity==null)gap("ENTITY_UNRESOLVED",row);
            else {
                register(entity,alias,alias,"injected",null);
                if(detailed && entity instanceof ItemEntity)inventory.injection(alias,target,p,row);
            }
        }
        row.addProperty("batch",alias);
    }
    public void taken(ServerLevel level,BlockPos pos,net.minecraft.server.level.ServerPlayer player,JsonObject readback) {
        if(running && inventory instanceof NativeActions actions)actions.taken(level,pos,player,readback);
    }
    public void boundary(int gt,String phase) {
        if(!running)return;
        this.phase=phase;
        lastGt=gt;
        if(observe) {
            inventory.record();
            if(inventory instanceof NativeActions actions)actions.hoppers.boundary(gt,phase);
            for(var id:List.copyOf(tracked.keySet())) {
                var subject=tracked.get(id);
                var e=subject.last.level.getEntity(id);
                if(e!=null && !e.isRemoved())changed(e);
            }
            cuts.add(obj("gt",gt,"seq",seq,"phase",phase));
        }
        journal.addProperty("gt",gt);
        this.phase=phase.equals("pre")?"action":"tick";
    }
    public void checkpoint(int gt,JsonObject cursors) throws IOException {
        if(request.isEmpty() || !running)return;
        if(request.has("trial") && !request.get("trial").getAsString().equals(plan.id()))return;
        if(!request.has("checkpoints") || request.getAsJsonArray("checkpoints").asList().stream().noneMatch(v->v.getAsInt()==gt))
            return;
        restoring=true;
        try {
            var record=TrialImages.checkpoint(bp,spec,plan,out,spaces,request,gt,cursors);
            snapshots.add(record);
        } finally { restoring=false; }
    }
    public void event(int gt,String phase,String kind,BlockPos pos,String port,Integer before,Integer after) {
        if(running && !restoring)seq++;
    }
    public JsonObject current() { return journal; }
    public JsonObject finish() throws IOException {
        running=false;
        if(ACTIVE.get()==this)ACTIVE.remove();
        journal.addProperty("completedGt",lastGt);
        if(journal.has("entryObservers"))for(var observer:journal.getAsJsonArray("entryObservers"))
            observer.getAsJsonObject().addProperty("throughGt",lastGt);
        journal.addProperty("wallMillis",(System.nanoTime()-start)/1_000_000.0);
        if(observe)journal.add("endingInventory",inventory.snapshot());
        return journal;
    }

    int time() { return Math.toIntExact(primary.getGameTime()-t0); }
    void mark(JsonObject row,String key) {
        row.addProperty(key+"Gt",time());
        row.addProperty(key+"Phase",phase);
        row.addProperty(key+"Seq",seq);
    }
    private void append(JsonArray rows,ServerLevel level,BlockPos p,JsonObject entry) {
        entry.addProperty("gt",time());
        entry.addProperty("phase",phase);
        entry.addProperty("dimension",level.dimension().identifier().toString());
        if(detailed) {
            entry.addProperty("stage","timeline");
            entry.add("world",Json.GSON.toJsonTree(NativeBlocks.pos(p)));
        }
        String kind=entry.get("kind").getAsString();
        int order=NativeRun.external(level,rows==flows?"item."+kind:rows==operations?"inventory."+kind:kind,p,
                entry.has("alias")?entry.get("alias").getAsString():null,entry);
        seq=Math.max(seq+1,order);
        entry.addProperty("seq",seq);
        rows.add(entry);
    }
    void flow(ServerLevel level,BlockPos p,JsonObject e) { append(flows,level,p,e); }
    void operation(ServerLevel level,BlockPos p,JsonObject e) { append(operations,level,p,e); }
    JsonObject gap(String why,JsonElement detail) {
        var gap=obj("gt",time(),"phase",phase,"seq",seq,"reason",why,"detail",detail);
        gaps.add(gap);
        return gap;
    }
    void extend(JsonObject gap) {
        gap.addProperty("throughGt",time());
        gap.addProperty("throughSeq",seq);
        gap.addProperty("throughPhase",phase);
    }
    void motion(ServerLevel level,Entity e,String place) {
        var v=e.getDeltaMovement();
        motion.add(obj("gt",time(),"phase",phase,"at",place,"dimension",level.dimension().identifier().toString(),
                "uuid",e.getUUID(),"position",List.of(e.getX(),e.getY(),e.getZ()),"velocity",List.of(v.x,v.y,v.z)));
    }
    private static Point point(Entity e) { return new Point((ServerLevel)e.level(),e.position(),e.getBoundingBox()); }
    private static String type(Entity e) { return BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString(); }
    private static List<Double> xyz(Vec3 p) { return List.of(p.x,p.y,p.z); }
    private static List<Double> bounds(AABB b) { return List.of(b.minX,b.minY,b.minZ,b.maxX,b.maxY,b.maxZ); }

    private void register(Entity e,String alias,String batch,String kind,UUID parent) {
        var pos=point(e);
        tracked.put(e.getUUID(),new Subject(alias,batch,pos));
        var row=obj("kind",kind,"alias",alias,"batch",batch,"uuid",e.getUUID(),"entity",type(e),"point",xyz(pos.at));
        if(parent!=null)row.addProperty("parent",parent.toString());
        if(kind.equals("born"))birthLocation(e,row);
        append(facts,pos.level,e.blockPosition(),row);
    }
    private void birthLocation(Entity e,JsonObject row) {
        if(!detailed || spawnChunk==null)return;
        row.addProperty("spawnCategory",e.getType().getCategory().getName());
        row.add("spawnChunk",Json.GSON.toJsonTree(List.of(spawnChunk.x(),spawnChunk.z())));
        row.add("birthChunk",Json.GSON.toJsonTree(List.of(e.chunkPosition().x(),e.chunkPosition().z())));
    }
    private void spatial(Entity e,String kind,Subject subject,Point prior,Point now) {
        for(var predicate:predicates) {
            if(!predicate.name.equals(kind) || !predicate.matches(now))continue;
            if(prior!=null && predicate.matches(prior))continue;
            if(predicate.type!=null && !predicate.type.equals(type(e)))continue;
            var row=obj("kind",kind.equals("naturalSpawns")?"naturalSpawn":kind,"alias",subject.alias,
                    "batch",subject.batch,"uuid",e.getUUID(),"entity",type(e),"point",xyz(now.at),
                    "region",predicate.region,"by",predicate.by,"bounds",bounds(now.box));
            if(kind.equals("naturalSpawns"))birthLocation(e,row);
            if(prior!=null) {
                row.add("before",Json.GSON.toJsonTree(xyz(prior.at)));
                row.add("priorBounds",Json.GSON.toJsonTree(bounds(prior.box)));
                row.addProperty("beforeDimension",prior.level.dimension().identifier().toString());
            }
            append(facts,now.level,e.blockPosition(),row);
        }
    }
    private void changed(Entity e) {
        Subject old=tracked.get(e.getUUID());
        if(old==null || !(e.level() instanceof ServerLevel))return;
        var now=point(e);
        if(old.last.equals(now))return;
        spatial(e,"entered",old,old.last,now);
        tracked.put(e.getUUID(),new Subject(old.alias,old.batch,now));
        motion(now.level,e,old.alias);
    }

    private static TrialHistory live() {
        var active=ACTIVE.get();
        return active!=null && active.running && active.observe && !active.restoring?active:null;
    }
    public static NativeActions actions() {
        var h=live();
        return h!=null && h.inventory instanceof NativeActions actions?actions:null;
    }
    public static void moved(Entity entity) {
        var h=live();
        if(h!=null && !h.tracked.isEmpty())h.changed(entity);
    }
    public static void transferred() {
        var h=live();
        if(h!=null && !h.detailed)h.inventory.record();
    }
    public static void furnace(ServerLevel level,BlockPos pos,net.minecraft.world.Container furnace,boolean begin) {
        var h=live();
        if(h!=null && h.inventory instanceof NativeInventory original)original.furnace(level,pos,furnace,begin);
    }
    public static void spawnPass(ServerLevel level,ChunkPos chunk) {
        var h=live();
        if(h!=null) {
            h.spawning=chunk==null?null:level;
            h.spawnChunk=chunk;
        }
    }
    public static void split(Entity e,boolean begin) {
        var h=live();
        if(h==null || !h.tracked.containsKey(e.getUUID()))return;
        if(begin)h.splitting.push(e.getUUID());
        else if(!h.splitting.isEmpty())h.splitting.pop();
    }
    public static void added(ServerLevel level,Entity e) {
        var h=live();
        if(h==null)return;
        if(e instanceof ItemEntity item && !h.settlements.isEmpty()) {
            var death=h.settlements.peek();
            var stack=item.getItem();
            death.drops.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(),stack.getCount(),Integer::sum);
            h.inventory.dropped(level,item,death.batch,death.uuid);
        } else if(e instanceof ItemEntity item && h.inventory instanceof NativeActions actions) {
            actions.spawned(item);
        } else if(!h.splitting.isEmpty() && e instanceof LivingEntity) {
            var parent=h.splitting.peek();
            var subject=h.tracked.get(parent);
            h.register(e,e.getUUID().toString(),subject.batch,"child",parent);
        } else if(level==h.spawning && e instanceof LivingEntity) {
            var p=point(e);
            if(h.predicates.stream().noneMatch(q->q.name.equals("naturalSpawns") && q.matches(p) &&
                    (q.type==null || q.type.equals(type(e)))))return;
            String id=e.getUUID().toString();
            if(h.detailed && h.spawnChunk!=null)NativeRun.spawnBirth(level,h.spawnChunk);
            h.register(e,id,id,"born",null);
            h.spatial(e,"naturalSpawns",h.tracked.get(e.getUUID()),null,p);
        }
    }
    public static void death(ServerLevel level,LivingEntity e,DamageSource damage,boolean begin) {
        var h=live();
        if(h==null)return;
        if(begin && h.detailed && !h.tracked.containsKey(e.getUUID()) &&
                h.spaces.values().stream().anyMatch(s->s.level==level && s.bounds.intersects(e.getBoundingBox()))) {
            // A resident or an arrival from outside the subscription has no witnessed birth.
            String id=e.getStringUUID();
            h.register(e,id,id,"observed",null);
        }
        var subject=h.tracked.get(e.getUUID());
        if(subject==null)return;
        if(begin) {
            h.changed(e);
            h.spatial(e,"killedIn",subject,null,point(e));
            // Each death owns its own drops. The child fact retains the lineage separately.
            h.settlements.push(new Settlement(e.getUUID(),subject,subject.alias,new TreeMap<>()));
            if(h.inventory instanceof NativeActions actions)actions.beginDeath(e.getUUID());
        } else {
            if(h.settlements.isEmpty() || !h.settlements.peek().uuid.equals(e.getUUID())) {
                h.gap("DEATH_SETTLEMENT_ORDER",new JsonPrimitive(e.getUUID().toString()));
                return;
            }
            var death=h.settlements.pop();
            var row=obj("kind","settled","alias",subject.alias,
                    "uuid",e.getUUID(),"entity",type(e),"point",xyz(e.position()),"batch",death.batch,
                    "damage",damage.getMsgId(),"drops",death.drops);
            if(h.inventory instanceof NativeActions actions) {
                row.addProperty("empty",death.drops.isEmpty());
                actions.settled(e.getUUID(),row);
            }
            h.append(h.facts,level,e.blockPosition(),row);
        }
    }
}
