package dev.rsl.engine;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.core.Scenario.Action;
import dev.rsl.farm.TrialHistory;
import dev.rsl.probe.ProbeMod;
import dev.rsl.profile.TargetProfile;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CopperBulbBlock;
import net.minecraft.world.level.block.entity.ComparatorBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static dev.rsl.engine.NativeBlocks.*;
import static dev.rsl.core.Json.obj;

/** One isolated world. The server executes the frozen program, the judge replays the observations. */
public final class NativeRun implements ProbeMod.Step, TrialScript.Effects {
    private record WiringFault(String trial, List<String> ports) {
        String target(String trialId, String source) {
            int index = ports.indexOf(source);
            return trial.equals(trialId) && index >= 0 ? ports.get(1 - index) : source;
        }
    }
    private record Sample(int gt, String phase, Map<String,Integer> values, Map<String,Integer> drivers,
                          Map<String,Integer> contacts) {}
    private record Teardown(int duration,List<Action> actions) {}
    private static final class Observation {
        String id;
        int warmup,duration,inputVersion=InputPolicy.VERSION;
        long nativeT0;
        List<NativeLayout.Chunk> chunks;
        List<NativeLayout.PowerFixture> powerFixtures;
        final List<Sample> samples=new ArrayList<>(),setupSamples=new ArrayList<>();
        final List<JsonObject> contactEvidence=new ArrayList<>();
        final List<JsonObject> slotRequests=new ArrayList<>();
        final List<JsonObject> supportFixtures=new ArrayList<>();
        final List<JsonObject> events=new ArrayList<>(),driveReadbacks=new ArrayList<>(),setupSpatial=new ArrayList<>(),
                uncovered=new ArrayList<>(),evaluations=new ArrayList<>();
        JsonObject history,logicObservation;
        OutputLamps outputLamps;
        Object feedback,skipped;
        boolean complete;
    }

    private static NativeRun active;
    private final NativeTiming timing;
    private final LiveDebug debugger;
    private final ServerLevel level;
    private final Path out;
    private final JsonObject receipt,profileCheck;
    private final Blueprint candidate;
    private final Scenario scenario;
    private final Scenario.Trial plan;
    private final NativeWorlds worlds;
    private final LogicWorld logicWorld;
    private final NativeContactEvidence media;
    private final NativeActors actors;
    private final SlotFixture slotFixture=new SlotFixture();
    private final WiringFault fixtureSwap;
    private final Set<String> powerDrivers=new LinkedHashSet<>();
    private final List<JsonObject> cleanups=new ArrayList<>(),injections=new ArrayList<>(),spatial=new ArrayList<>(),
            transfers=new ArrayList<>();
    private final Teardown teardown;
    private final ActionValues control;
    private final InputPolicy.Clock legacy;
    private final TrialScript script;
    private JsonObject site;
    private TrialHistory history;
    private LogicTrace logicTrace;
    private Observation trial;
    private Map<String,Integer> scriptValues;
    private int driveOrder,actionSeq,boundary;
    private int actionIndex=-1;
    private long origin,last;
    private String phase="tick";
    private boolean cleaning;
    private final Map<UUID,JsonObject> tracked=new LinkedHashMap<>();
    private NativePortals portals;
    private final boolean checkpoint;
    private final int progressEvery=Integer.getInteger("rsl.progressGt",0);

    public static ProbeMod.Step create(ServerLevel level,Path out,Path inputFolder) throws Exception {
        var timing=new NativeTiming();
        var scenario=Json.read(inputFolder.resolve("scenario.json"),Scenario.class);
        try(var scope=Semantics.use(Semantics.revision(scenario.dependencies()))) {
            var run=new NativeRun(level,out,inputFolder,scenario,timing);
            if(run.receipt!=null)Json.write(out.resolve("native-started.json"),run.receipt);
            timing.mark("prepared");
            return run;
        }
    }

    private NativeRun(ServerLevel world,Path out,Path folder,Scenario scenario,NativeTiming timing) throws IOException {
        this.timing=timing;
        this.scenario=scenario;
        this.out=out;
        var reservation=folder.resolve("reservation.json");
        receipt=Files.isRegularFile(reservation)?Json.read(reservation):null;
        debugger=LiveDebug.open(out,folder);
        candidate=BlueprintIO.read(folder.resolve("candidate.rsbp"));
        scenario.requireCompatible(candidate);
        if(scenario.trials().isEmpty())throw new IOException("No trials in "+scenario.name());
        String index=System.getenv("RSL_TRIAL_INDEX");
        if(index==null && scenario.trials().size()>1)
            throw new IOException("Multiple independent worlds require Run-World or Start-Engine");
        plan=scenario.trials().get(index==null?0:Integer.parseInt(index));
        level=NativeWorlds.find(world,Installation.of(candidate,scenario).dimension(candidate.parts().getFirst().id()));
        var profile=TargetProfile.read(folder.resolve("profile.json"));
        if(!profile.id().equals(candidate.profileId()) || !profile.minecraft().equals(level.getServer().getServerVersion()))
            throw new IOException("Profile mismatch: candidate "+candidate.profileId()+", supplied "
                    +profile.id()+", server "+level.getServer().getServerVersion());
        NativeWorlds.configure(level,scenario);
        profileCheck=ProfileCheck.verify(profile,level,candidate,scenario,out);
        worlds=new NativeWorlds(level,candidate,scenario,profile);
        media=new NativeContactEvidence(candidate,worlds);
        actors=new NativeActors(level,scenario,candidate,plan);
        var fixture=folder.resolve("fixture-swap.json");
        fixtureSwap=Files.isRegularFile(fixture)?Json.read(fixture,WiringFault.class):null;
        if(fixtureSwap!=null && (fixtureSwap.ports.size()!=2 || fixtureSwap.ports.getFirst().equals(fixtureSwap.ports.getLast())
                || !worlds.drivers.containsAll(fixtureSwap.ports)
                || scenario.trials().stream().noneMatch(t->t.id().equals(fixtureSwap.trial))))
            throw new IOException("The fault fixture must name a trial and two distinct input ports: "+fixtureSwap);
        var steps=scenario.conditions().getAsJsonObject("teardown");
        teardown=steps==null?null:Json.GSON.fromJson(steps.get(plan.id()),Teardown.class);
        control=new ActionValues(candidate);
        script=TrialScript.available(scenario,plan)?new TrialScript(candidate,scenario,plan,control):null;
        legacy=script==null?new InputPolicy.Clock(candidate,scenario,plan):null;
        var requested=folder.resolve("history-request.json");
        checkpoint=Files.isRegularFile(requested) || Files.isRegularFile(out.resolve("history-request.json"));
        logicWorld=scenario.conditions().has("logicWorld")?new LogicWorld(level,out,candidate,scenario):null;
        if(logicWorld!=null && (debugger!=null || checkpoint || fixtureSwap!=null || teardown!=null))
            throw new IOException("LOGIC_WORLD requires an unmodified trial");
        if(Files.isRegularFile(requested) && !Files.exists(out.resolve("history-request.json")))
            Files.copy(requested,out.resolve("history-request.json"));
        if(checkpoint) {
            var request=Json.read(out.resolve("history-request.json"));
            for(var layout:worlds.levels.values())layout.contents.identityPlan(request);
        }
    }
    private boolean setup() { return script!=null && script.setup(); }
    private String stage() { return cleaning?"teardown":setup()?"setup":"timeline"; }
    private void begin(long now,List<NativeLayout.Chunk> chunks) throws IOException {
        timing.mark("chunksReady");
        worlds.overlay();
        site=worlds.inspect();
        Json.write(out.resolve("site.json"),site);
        if(site.get("status").getAsString().equals("FAIL"))throw new IOException("Site conflict before installation");
        var stages=teardown==null?List.of(plan.actions()):List.of(plan.actions(),teardown.actions);
        for(var stage:stages)for(var action:stage)if(action.kind().equals("drive")) {
            String target=connectedPort(plan.id(),action.port());
            if(!worlds.drivers.contains(target))throw new IOException("No electrical fixture "+target);
            if(worlds.powerInputs.contains(target))powerDrivers.add(target);
        }
        List<NativeLayout.PowerFixture> fixtures;
        boolean reopen=logicWorld!=null && logicWorld.reopen;
        if(logicWorld!=null) {
            logicTrace=LogicTrace.open(out,candidate,scenario);
            if(logicTrace==null || !powerDrivers.isEmpty())
                throw new IOException("LOGIC_WORLD requires a clocked root and binary drivers");
        }
        try {
            if(reopen) {
                logicWorld.attach(worlds);
                fixtures=List.of();
            } else fixtures=worlds.install(powerDrivers);
        } catch (NativeLayout.OccupiedSite occupied) {
            site.add("conditionStatus",site.get("status"));
            site.addProperty("status","FAIL");
            site.addProperty("code","SITE_OCCUPIED");
            site.add("installConflict",occupied.conflict);
            Json.write(out.resolve("site.json"),site);
            throw occupied;
        }
        String phase=reopen?"reopened":"installed";
        for(var section:worlds.levels.values())section.recordInitialState(plan.id(),phase);
        if(logicWorld==null && debugger==null && !checkpoint)logicTrace=LogicTrace.open(out,candidate,scenario);
        if(logicTrace!=null)logicTrace.snapshot(worlds,phase);
        if(logicWorld!=null)logicWorld.verifyStart(logicTrace,phase);
        timing.mark(phase);
        portals=new NativePortals(candidate,worlds,plan.id());
        trial=new Observation();
        trial.id=plan.id();
        trial.outputLamps=OutputLamps.open(worlds,candidate);
        if(scenario.dependencies().has(LogicObservationPlan.KEY)) {
            var contacts=new TreeSet<String>();
            for(var layout:worlds.levels.values())contacts.addAll(layout.contacts.keySet());
            trial.logicObservation=LogicObservationPlan.subscribe(scenario,trial.id,worlds.ports.keySet(),contacts,worlds.drivers);
        }
        trial.chunks=chunks;
        trial.warmup=plan.warmup();
        trial.duration=plan.duration();
        trial.feedback=script==null?legacy.decisions():script.feedback();
        if(script!=null)trial.skipped=script.skipped();
        if(!fixtures.isEmpty())trial.powerFixtures=fixtures;
        trial.nativeT0=now+(script==null?trial.warmup:0);
        origin=now;
        last=now-1;
        actors.start(plan);
        worlds.startChunks();
        for(var section:worlds.levels.values())for(var data:section.installedContents.getFirst())
            if(data.has("uuid"))track(section.level,data);
        active=this;
        timing.mark("setupStart");
    }
    private void startHistory() throws IOException {
        for(var layout:worlds.levels.values())layout.finishInstallation();
        if(logicTrace!=null)logicTrace.snapshot(worlds,"timelineStart");
        if(logicWorld!=null)logicWorld.verifyStart(logicTrace,"timelineStart");
        timing.mark("timelineStart");
        // begin() emits initial stacks immediately. The preceding setup visit left
        // the event clock pointing at its next tick, outside the timeline.
        boundary=0;
        phase="tick";
        history=new TrialHistory(level,candidate,scenario,plan,out);
        history.holders(worlds.levels.values().stream().flatMap(l->l.installedContents.getFirst().stream()).toList());
        history.begin();
    }
    @Override public JsonObject history() { return history==null?null:history.current(); }

    private static void shift(JsonObject row,String field,int warmup) {
        if(row.has(field)&&!row.get(field).isJsonNull())row.addProperty(field,row.get(field).getAsInt()-warmup);
    }
    private void finishSetup(long now) {
        script.timeline();
        int warmup=trial.warmup=script.warmup();
        if(trial.outputLamps!=null)trial.outputLamps.finishSetup(warmup);
        if(warmup>0)for(var section:worlds.levels.values())section.recordInitialState(trial.id,"timelineStart");
        trial.nativeT0=now;
        trial.setupSamples.replaceAll(s->new Sample(s.gt-warmup,s.phase,s.values,s.drivers,s.contacts));
        for(var sample:trial.setupSamples)if(sample.gt<0)trial.samples.add(sample);
        for(var row:trial.setupSpatial) {
            shift(row,"gt",warmup);
            if(row.get("gt").getAsInt()<0)spatial.add(row);
        }
        for(var rows:List.of(trial.evaluations,trial.driveReadbacks,trial.uncovered,trial.slotRequests,
                injections,worlds.commands,transfers,portals.records))
            for(var row:rows) {
                shift(row,"gt",warmup);
                shift(row,"effectiveGt",warmup);
                shift(row,"blockTickingGt",warmup);
                shift(row,"entityTickingGt",warmup);
                if(row.has("history"))for(var read:row.getAsJsonArray("history"))shift(read.getAsJsonObject(),"gt",warmup);
            }
        for(var row:actors.events)if(row.get("action").getAsString().equals("attach"))row.addProperty("gt",-warmup);
        for(var section:worlds.levels.values())for(var row:section.chunkActivity)shift(row,"gt",warmup);
    }
    @Override public TrialScript.Position perform(Action action) throws IOException {
        return perform(action,false);
    }
    @Override public TrialScript.Position perform(int index,Action action) throws IOException {
        if(trial.logicObservation!=null)actionIndex=index;
        try { return perform(action,false); }
        finally { actionIndex=-1; }
    }

    private TrialScript.Position perform(Action action,boolean player) throws IOException {
        int gt=action.gt();
        String context=plan.id()+(cleaning?"/teardown":"");
        if(action.kind().equals("evaluate")) {
            control.history(history());
            var row=control.capture(action,this::portPower,()->{
                var states=new JsonArray();
                for(var section:worlds.levels.values())section.space.read(trial.id,gt,phase,point->{
                    // The enclosing evaluation carries the effective stage, clock and sample phase.
                    point.remove("gt");
                    point.remove("phase");
                    states.add(point);
                });
                return states;
            });
            row.addProperty("nativeTime",level.getGameTime());
            trial.evaluations.add(row);
            return null;
        }
        action=control.resolve(action);
        if(action==null)return null;
        if(action.kind().equals("observe")) {
            if(history!=null)history.subscribed(action.port(),action.data(),gt,trial.events.size());
            return null;
        }
        if(action.kind().equals("uncovered")) {
            trial.uncovered.add(obj("gt",gt,"tag",action.port(),"source",action.source()));
            return null;
        }
        actionSeq++;
        int seq=trial.events.size()+1;
        switch(action.kind()) {
            case "take" -> {
                var actor=player?actors.player(action.port()):null;
                var world=action.data().has("dimension")?NativeWorlds.find(level,action.data().get("dimension").getAsString())
                        :actor==null?level:actor.level();
                var at=blockPos(Json.GSON.fromJson(action.data().get("pos"),Pos.class));
                if(!cleaning)event(world,"take",at,null,action.port(),null,null,action.data(),player);
                var readback=slotFixture.transfer(actor,world,at,action,seq,actionSeq);
                if(cleaning)cleanups.getLast().add("slotReadback",readback);
                else {
                    trial.slotRequests.add(readback);
                    if(history!=null)history.taken(world,at,actor,readback);
                }
            }
            case "drive" -> {
                var row=drive(action);
                if(cleaning)cleanups.getLast().add("driveReadback",row);
                else trial.driveReadbacks.add(row);
            }
            case "chunk" -> {
                var world=action.data().has("dimension")?NativeWorlds.find(level,action.data().get("dimension").getAsString()):level;
                if(!cleaning)event(world,"chunk",null,null,action.port(),null,null,action.data(),player);
                var row=worlds.control(action,context);
                row.addProperty("stage",stage());
                row.addProperty("actionSeq",actionSeq);
                if(!cleaning)row.addProperty("requestSeq",seq);
            }
            case "inject" -> {
                long requested=level.getGameTime();
                var layout=worlds.parts.get(action.data().get("part").getAsString());
                if(!cleaning)event(layout.level,"inject",null,null,action.port(),null,null,action.data(),false);
                layout.space.inject(layout.contents,context,action);
                var row=layout.space.injections.getLast();
                row.add("request",action.data());
                row.addProperty("nativeTime",requested);
                row.addProperty("effectiveNativeTime",level.getGameTime());
                row.addProperty("effectiveGt",gt+level.getGameTime()-requested);
                row.addProperty("requestSeq",seq);
                row.addProperty("actionSeq",actionSeq);
                row.addProperty("stage",stage());
                injections.add(row);
                if(row.has("uuid"))track(layout.level,row,layout.space.injectedEntity);
                if(history!=null && !cleaning)history.injected(action,row);
            }
            default -> {
                if(!actors.accepts(action))throw new IOException("Unknown player action "+action);
                if(!cleaning)event(actors.dimension(action.port()),"player",null,null,action.port(),null,null,action.data(),true);
                actors.perform(action);
                var row=actors.events.getLast();
                row.addProperty("requestSeq",seq);
                row.addProperty("actionSeq",actionSeq);
                row.addProperty("stage",stage());
            }
        }
        return new TrialScript.Position(gt,seq);
    }

    @Override public boolean advance() throws Exception {
        try(var scope=Semantics.use(Semantics.revision(scenario.dependencies()))) {
            long now=level.getGameTime();
            if(trial==null) {
                var chunks=worlds.readyChunks(true);
                if(chunks.isEmpty())return false;
                begin(now,chunks);
            }
            if(now!=last+1)throw new IOException("Lost native boundary before "+now);
            last=now;
            if(progressEvery>0 && (now-origin)%progressEvery==0) {
                var step=usage(false);
                step.addProperty("stage",stage());
                step.addProperty("nativeTime",now);
                step.addProperty("eventCount",trial.events.size());
                Files.writeString(out.resolve("tick-progress.jsonl"),new Gson().toJson(step)+"\n",
                        java.nio.file.StandardOpenOption.CREATE,java.nio.file.StandardOpenOption.APPEND);
            }
            if(!cleaning) {
                int gt=Math.toIntExact(now-trial.nativeT0);
                if(setup()) {
                    visit(gt);
                    if(!script.done())return false;
                    finishSetup(now);
                    gt=0;
                }
                if(gt==0)startHistory();
                visit(gt);
                boolean done=script==null?gt==legacy.duration():script.done();
                if(debugger!=null)debugger.after(trial.id,gt,trial.samples.getLast(),done);
                if(!done)return false;
                if(script!=null)script.resolved(); else legacy.resolved();
                trial.duration=gt;
                active=null;
                if(logicWorld!=null) {
                    logicTrace.snapshot(worlds,"timelineEnd");
                    logicWorld.finish(logicTrace,gt,trial.samples.getLast().drivers);
                }
                if(logicTrace!=null)logicTrace.close();
                if(history!=null)trial.history=history.finish();
                site=worlds.siteReport();
                Json.write(out.resolve("site.json"),site);
                trial.complete=true;
                cleaning=true;
                timing.mark("teardownStart");
            }
            int t=Math.toIntExact(now-trial.nativeT0-trial.duration);
            if(teardown!=null) {
                try {
                    for(var action:teardown.actions)if(action.gt()==t) {
                        var entry=obj("trial",trial.id,"gt",t,"nativeTime",now,"action",action);
                        cleanups.add(entry);
                        perform(action);
                    }
                    if(t<teardown.duration)return false;
                    cleanups.add(obj("trial",trial.id,"gt",t,"nativeTime",now,"complete",true));
                } catch(Exception cleanupFailure) {
                    cleanups.add(obj("trial",trial.id,"gt",t,"nativeTime",now,"complete",false,
                            "error",cleanupFailure.toString()));
                }
            }
            actors.clear(trial.duration+t);
            for(var section:worlds.levels.values())section.supports.release(trial.supportFixtures);
            timing.mark("observationStart");
            writeResults();
            timing.finish(out);
            return true;
        } catch(Exception failure) {
            active=null;
            if(logicTrace!=null)try { logicTrace.close(); } catch(IOException ex) { failure.addSuppressed(ex); }
            try { Json.write(out.resolve("tick-usage.json"),usage(false)); }
            catch(IOException e) { failure.addSuppressed(e); }
            throw failure;
        }
    }

    private void visit(int gt) throws Exception {
        boundary=gt;
        phase="tick";
        if(!setup())actors.observe(gt);
        trackTransfers(gt);
        var before=sample(gt,"pre");
        if(checkpoint && history!=null) {
            var cursor=script==null?obj("eventSeq",trial.events.size()):script.checkpoint();
            cursor.addProperty("driveOrder",driveOrder);
            cursor.add("drivers",Json.GSON.toJsonTree(before.drivers));
            cursor.add("evaluations",Json.GSON.toJsonTree(trial.evaluations));
            history.checkpoint(gt,cursor);
        }
        phase="action";
        if(script!=null && gt==0)script.initialSubscriptions(this);
        if(!setup())for(var step:actors.actions(gt))perform(step,true);
        if(script==null)for(var action:legacy.actionsAt(gt))perform(action);
        else script.run(gt,false,this);
        var after=sample(gt,"post");
        if(script==null)legacy.post(gt,after.values,control);
        else script.run(gt,true,this);
        phase="tick";
        boundary=gt+1;
    }

    private JsonObject usage(boolean complete) {
        long elapsed=trial==null?0:level.getGameTime()-origin;
        long setup=trial==null?0:setup()?elapsed:Math.min(elapsed,trial.warmup);
        long timeline=trial==null?0:Math.min(elapsed-setup,trial.duration);
        var steps=new JsonArray();
        if(trial!=null)steps.add(obj("trial",trial.id,"startNativeTime",origin,"nativeT0",origin+setup,
                "endNativeTime",origin+elapsed,"setupGt",setup,"timelineGt",timeline,
                "teardownGt",elapsed-setup-timeline,"advancedGt",elapsed,"complete",complete));
        var usage=obj("advancedGt",elapsed,"maxGt",InputPolicy.maxTicks(scenario),"tickUsage",steps,
                "trialIndex",Integer.parseInt(System.getenv().getOrDefault("RSL_TRIAL_INDEX","0")));
        if(receipt!=null)usage.add("receipt",receipt);
        return usage;
    }

    private String connectedPort(String trialId,String port) {
        return fixtureSwap==null?port:fixtureSwap.target(trialId,port);
    }
    private JsonObject drive(Action action) throws IOException {
        var actual=connectedPort(trial.id,action.port());
        var layout=worlds.terminals.get(actual);
        var world=layout.level;
        var p=layout.drivers.get(actual);
        if(!world.isLoaded(p))throw new IOException("Cannot drive unloaded "+actual+" at "+p);
        int power=action.data().get("value").getAsBigDecimal().intValueExact();
        long requestedAt=level.getGameTime();
        Integer request=cleaning?null:trial.events.size()+1;
        if(layout.powerInputs.contains(actual)) {
            if(power<0 || power>15)throw new IOException("Invalid power "+power+" for "+actual);
            var source=world.getBlockState(p);
            if(!source.is(Blocks.TARGET))throw new IOException("Missing power fixture for "+actual+" at "+p);
            if(!cleaning)event(world,"drive",p,Blocks.TARGET,actual,source.getOwnSignal(world,p),power,null,false);
            world.setBlockAndUpdate(p,source.setValue(BlockStateProperties.POWER,power));
        } else {
            if(power!=0 && power!=15)throw new IOException("Binary source cannot apply "+power+" at "+p);
            var block=power==0?Blocks.AIR:Blocks.REDSTONE_BLOCK;
            if(!cleaning)event(world,"drive",p,block,actual,driverPower(layout,actual,p),power,null,false);
            world.setBlockAndUpdate(p,block.defaultBlockState());
        }
        var contact=layout.ports.get(actual).world();
        Integer driver=driverPower(layout,actual,p), measured=portPower(actual);
        long observedAt=level.getGameTime();
        boolean missing=driver==null || measured==null;
        boolean effective=!missing && driver==power && (layout.powerInputs.contains(actual)
                ?measured==power:(measured!=0)==(power!=0));
        var row=obj("order",++driveOrder,"gt",action.gt(),"nativeTime",requestedAt,
                "phase",cleaning?"teardown":phase,"stage",cleaning?"teardown":action.source()!=null &&
                        action.source().reason().equals("setup")?"setup":"timeline",
                "requestedPort",action.port(),"port",actual,"requested",power,"driverWorld",pos(p),
                "contactWorld",contact,"status",missing?"MISSING":effective?"APPLIED":"MISMATCH",
                "part",layout.ports.get(actual).part(),"dimension",world.dimension().identifier().toString(),
                "actionSeq",actionSeq,"source",action.source());
        if(driver!=null)row.addProperty("driver",driver);
        if(measured!=null)row.addProperty("contact",measured);
        if(request!=null)row.addProperty("requestSeq",request);
        if(actionIndex>=0)row.addProperty("actionIndex",actionIndex);
        if(!missing && !effective && driver==power && power==0 && measured>0)
            backfeed(layout,blockPos(contact),p,measured,row);
        if(effective) {
            row.addProperty("effectiveGt",action.gt()+observedAt-requestedAt);
            row.addProperty("effectiveNativeTime",observedAt);
        }
        return row;
    }

    /** A conductive neighbour alone cannot distinguish an internal source from an external fixture. */
    private void backfeed(NativeLayout layout,BlockPos contact,BlockPos driver,int power,JsonObject row) {
        if(!layout.level.getBlockState(contact).is(Blocks.REDSTONE_WIRE))return;
        for(var direction:net.minecraft.core.Direction.values()) {
            var adjacent=contact.relative(direction);
            var part=layout.owner(adjacent);
            if(adjacent.equals(driver) || part==null)continue;
            var state=layout.level.getBlockState(adjacent);
            if(!state.is(Blocks.REDSTONE_BLOCK) && !state.is(Blocks.REDSTONE_TORCH)
                    && !state.is(Blocks.REDSTONE_WALL_TORCH) && !state.is(Blocks.REPEATER)
                    && !state.is(Blocks.COMPARATOR) && !state.is(Blocks.OBSERVER)
                    && !state.is(Blocks.LEVER))continue;
            int emitted=layout.level.getSignal(adjacent,direction);
            if(emitted!=power)continue;
            var world=pos(adjacent);
            var local=world.sub(Installation.of(candidate,scenario).offset(part));
            var declared=candidate.cell(part,local).orElse(null);
            if(declared==null || !declared.block().equals(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString()))continue;
            row.add("backfeed",obj("part",part,"local",local,"world",world,"direction",direction.getSerializedName(),
                    "block",declared.block(),"state",state.toString(),"power",emitted));
            return;
        }
    }

    private static Integer driverPower(NativeLayout layout,String name,BlockPos p) {
        var chunk=resident(layout.level,p);
        if(chunk==null)return null;
        var state=chunk.getBlockState(p);
        if(layout.powerInputs.contains(name))return state.is(Blocks.TARGET)?state.getOwnSignal(layout.level,p):null;
        return state.is(Blocks.REDSTONE_BLOCK)?15:0;
    }

    private Integer portPower(String name) {
        var layout=worlds.terminals.get(name);
        return layout==null?null:power(layout.level,blockPos(layout.ports.get(name).world()));
    }
    private static Integer power(ServerLevel world,BlockPos p) {
        var chunk=resident(world,p);
        if(chunk==null)return null;
        var state=chunk.getBlockState(p);
        if(state.is(Blocks.COMPARATOR) && chunk.getBlockEntity(p,LevelChunk.EntityCreationType.CHECK)
                instanceof ComparatorBlockEntity comparator)return comparator.getOutputSignal();
        Integer observed=signal(state);
        if(observed!=null)return observed;
        return world.isPositionTickingWithEntitiesLoaded(ChunkPos.pack(p))?world.getBestNeighborSignal(p):null;
    }
    private static Integer signal(BlockState state) {
        if(state.hasProperty(BlockStateProperties.POWER))return state.getValue(BlockStateProperties.POWER);
        if(state.hasProperty(BlockStateProperties.LIT))return state.getValue(BlockStateProperties.LIT)?15:0;
        if(state.hasProperty(BlockStateProperties.POWERED))return state.getValue(BlockStateProperties.POWERED)?15:0;
        if(state.is(Blocks.REDSTONE_BLOCK))return 15;
        return null;
    }

    private Map<String,Integer> values() {
        var values=new LinkedHashMap<String,Integer>();
        for(var name:worlds.ports.keySet()) {
            var value=portPower(name);
            if(value!=null)values.put(name,value);
        }
        return values;
    }
    private Map<String,Integer> contacts() {
        var values=new LinkedHashMap<String,Integer>();
        for(var section:worlds.levels.values())for(var entry:section.contacts.entrySet()) {
            var value=power(section.level,entry.getValue());
            if(value!=null)values.put(entry.getKey(),value);
        }
        return values;
    }
    // Each map is freshly read from the world. Only sealed, equal snapshots
    // share storage; event snapshots are separate mutable maps.
    private static Map<String,Integer> seal(Map<String,Integer> fresh,Map<String,Integer> previous) {
        return fresh.equals(previous)?previous:Collections.unmodifiableMap(fresh);
    }
    private Sample sample(int gt,String phase) throws IOException {
        worlds.readChunks(phase);
        if(!setup() && gt>=0)media.sample(gt,phase,trial.contactEvidence);
        if(!setup() && gt>=0)worlds.boundary(gt,phase);
        if(history!=null)history.boundary(gt,phase);
        var drivers=new LinkedHashMap<String,Integer>();
        for(var layout:worlds.levels.values()) {
            layout.observe(trial.id,gt,phase);
            int at=layout.space.samples.size();
            layout.space.sample(trial.id,gt,phase);
            for(int i=at;i<layout.space.samples.size();i++) {
                var row=layout.space.samples.get(i);
                (setup()?trial.setupSpatial:spatial).add(row);
                if(script!=null)script.spatial(gt,phase,row);
            }
            layout.drivers.forEach((key,p)->{
                var value=driverPower(layout,key,p);
                if(value!=null)drivers.put(key,value);
            });
        }
        var samples=setup()?trial.setupSamples:trial.samples;
        var previous=samples.isEmpty()?null:samples.getLast();
        var sample=new Sample(gt,phase,seal(values(),previous==null?null:previous.values),
                seal(drivers,previous==null?null:previous.drivers),seal(contacts(),previous==null?null:previous.contacts));
        samples.add(sample);
        if(trial.outputLamps!=null)trial.outputLamps.sample(gt,phase,setup());
        if(logicWorld!=null && !setup())logicWorld.sample(sample.values);
        if(script!=null) {
            // AssertionRead also calls Map.copyOf. Supply an immutable map it
            // can retain directly while preserving declaration order in the file.
            if(!sample.values.equals(scriptValues))scriptValues=Map.copyOf(sample.values);
            script.sample(gt,phase,scriptValues);
        } else control.sample(gt,phase,sample.values);
        if(debugger!=null && !setup())debugger.sample(trial.id,sample);
        return sample;
    }

    private int event(ServerLevel world,String kind,BlockPos point,Block block,String port,
                      Integer before,Integer after,JsonObject data,boolean player) {
        var layout=worlds.levels.get(world);
        int seq=trial.events.size()+1;
        String dimension=layout==null?world.dimension().identifier().toString():layout.dimension;
        String part=layout==null || point==null?null:layout.owner(point);
        String blockId=block==null?null:BuiltInRegistries.BLOCK.getKey(block).toString();
        int action=phase.equals("action")?actionSeq:0;
        if(logicTrace!=null && block!=null && point!=null && port==null && data==null &&
                !(block instanceof CopperBulbBlock) && !kind.equals("drive")) {
            logicTrace.internal(seq-1,boundary,phase,stage(),kind,dimension,world.getGameTime(),
                    action,pos(point),part,blockId,before,after);
            return -1;
        }
        var row=obj("seq",seq,"gt",boundary,"phase",phase,"stage",stage(),"kind",kind,
                "dimension",dimension,"nativeTime",world.getGameTime(),"actionSeq",action);
        if(actionIndex>=0&&phase.equals("action"))row.addProperty("actionIndex",actionIndex);
        if(point!=null) {
            row.add("world",Json.GSON.toJsonTree(pos(point)));
            if(part!=null)row.addProperty("part",part);
        }
        if(block!=null)row.addProperty("block",blockId);
        if(port!=null)row.addProperty("port",port);
        if(before!=null)row.addProperty("before",before);
        if(after!=null)row.addProperty("after",after);
        if(trial.outputLamps!=null && block!=null && point!=null && before!=null && after!=null &&
                (before==0)!=(after==0) && !kind.equals("drive")) {
            var bits=trial.outputLamps.onEdge(world,point);
            if(bits!=null)row.addProperty("outputLamps",bits);
        }
        if(player)row.addProperty("player",port);
        if(data!=null) {
            row.add("data",data);
            // A snapshot boundary and the event stream's tick/action slice are distinct.
            if(data.has("phase") && data.get("phase").isJsonPrimitive()
                    && ("pre".equals(data.get("phase").getAsString()) || "post".equals(data.get("phase").getAsString())))
                row.add("samplePhase",data.get("phase"));
        }
        if(script!=null) {
            var snapshot=contacts();
            snapshot.putAll(values());
            var prior=new LinkedHashMap<>(snapshot);
            if(layout!=null && point!=null && before!=null && after!=null && !kind.equals("drive")) {
                var aliases=new JsonArray();
                for(var entry:layout.ports.entrySet())if(point.equals(blockPos(entry.getValue().world()))) {
                    prior.put(entry.getKey(),before);
                    snapshot.put(entry.getKey(),after);
                    if(!entry.getKey().equals(port))aliases.add(entry.getKey());
                }
                if(!aliases.isEmpty())row.add("contactAliases",aliases);
                for(var entry:layout.contacts.entrySet())if(point.equals(entry.getValue())) {
                    prior.put(entry.getKey(),before);
                    snapshot.put(entry.getKey(),after);
                }
            }
            row.add("beforeValues",Json.GSON.toJsonTree(prior));
            row.add("afterValues",Json.GSON.toJsonTree(snapshot));
        }
        trial.events.add(row);
        if(script!=null)script.event(row);
        if(debugger!=null)debugger.event(row);
        if(history!=null && block!=null)history.event(boundary,phase,kind,point,port,before,after);
        return seq;
    }
    public static int external(ServerLevel world,String kind,BlockPos pos,String port,JsonObject data) {
        var run=active;
        if(run==null || world==null || run.level.getServer()!=world.getServer())return -1;
        return run.event(world,kind,pos,null,port,null,null,data,false);
    }
    public static void spawnPass(ServerLevel level,ChunkPos pos) {
        if(active!=null)active.actors.pass(level,pos);
    }
    public static void spawnPlayers(ChunkPos pos,List<ServerPlayer> near) {
        if(active!=null)active.actors.selected(pos,near);
    }
    public static void spawnSelection(ServerLevel level,boolean complete) {
        if(active!=null)active.actors.selection(level,complete);
    }
    public static void spawnDecision(ChunkPos pos,ServerPlayer player,net.minecraft.world.entity.MobCategory category) {
        if(active!=null)active.actors.decision(pos,player,category);
    }
    public static void spawnCap(ChunkPos pos,net.minecraft.world.entity.MobCategory category,boolean accepted) {
        if(active!=null)active.actors.cap(pos,category,accepted);
    }
    public static void spawnBirth(ServerLevel world,ChunkPos pos) {
        if(active!=null)active.actors.birth(world,pos);
    }
    static void dispatched(ServerLevel level,BlockPos p,Block block) {
        var run=active;
        var layout=run==null?null:run.worlds.levels.get(level);
        if(layout!=null && layout.tracks(p))run.event(level,"dispatch",p,block,layout.probes.get(p),null,null,null,false);
    }
    static void written(Level level,BlockPos p,BlockState before,BlockState after) {
        var run=active;
        var layout=run==null?null:run.worlds.levels.get(level);
        if(layout==null || !layout.tracks(p) || before.getBlock()!=after.getBlock())return;
        Integer old=signal(before),value=signal(after);
        if(Objects.equals(old,value))return;
        String kind=after.is(Blocks.REDSTONE_WIRE)?"power":after.is(Blocks.REPEATER)?"repeater":"state";
        run.event(layout.level,kind,p,after.getBlock(),layout.probes.get(p),old,value,null,false);
    }

    private void track(ServerLevel world,JsonObject data) {
        track(world,data,null);
    }
    private void track(ServerLevel world,JsonObject data,net.minecraft.world.entity.Entity created) {
        if(worlds.levels.size()<2)return;
        var id=UUID.fromString(data.get("uuid").getAsString());
        var entity=created==null?world.getEntity(id):created;
        if(entity==null)return;
        portals.track(entity,boundary);
        tracked.put(id,obj("uuid",id,"dimension",world.dimension().identifier().toString(),
                "point",List.of(entity.getX(),entity.getY(),entity.getZ()),"world",pos(entity.blockPosition())));
    }
    private void trackTransfers(int gt) {
        portals.boundary(gt);
        for(var item:tracked.entrySet()) {
            var previous=item.getValue();
            for(var world:level.getServer().getAllLevels()) {
                var entity=world.getEntity(item.getKey());
                if(entity==null)continue;
                String dimension=world.dimension().identifier().toString();
                var now=obj("uuid",item.getKey(),"dimension",dimension,
                        "point",List.of(entity.getX(),entity.getY(),entity.getZ()),"world",pos(entity.blockPosition()));
                if(!dimension.equals(previous.get("dimension").getAsString())) {
                    var row=obj("trial",trial.id,"gt",gt,"kind","dimensionChange","uuid",item.getKey(),
                            "before",previous,"after",now,"basis","adjacentBoundary");
                    transfers.add(row);
                }
                item.setValue(now);
                break;
            }
        }
    }
    private void writeResults() throws IOException {
        var report=new LinkedHashMap<String,Object>();
        report.put("runId",System.getProperty("rsl.runId",out.getFileName().toString()));
        report.put("designId",candidate.designId());
        if(logicTrace!=null)report.put("logicTrace",logicTrace);
        report.put("candidateId",candidate.candidateId());
        report.put("profileId",candidate.profileId());
        report.put("profileCheck",profileCheck);
        report.put("specId",scenario.specId());
        report.put("planId",scenario.planId());
        String revision=Semantics.revision(scenario.dependencies());
        if(Semantics.isV3(revision))report.put("semanticRevision",revision);
        if(receipt!=null)report.put("receipt",receipt);
        report.put("minecraft",level.getServer().getServerVersion());
        report.put("dimension",level.dimension().identifier().toString());
        report.put("dimensions",worlds.dimensions);
        report.put("seed",level.getSeed());
        if(fixtureSwap!=null)report.put("fixtureSwap",fixtureSwap);
        report.put("mounts",worlds.mounts);
        report.put("ports",worlds.ports);
        if(!powerDrivers.isEmpty())report.put("powerDrivers",obj("block","minecraft:target","ports",powerDrivers));
        var layouts=worlds.levels.values();
        report.put("cells",layouts.size()==1?layouts.iterator().next().cells:layouts.stream().flatMap(l->l.cells.stream()).toList());
        report.put("initialStateChanges",layouts.stream().flatMap(l->l.initialStateChanges.stream()).toList());
        report.put("initialContentsByTrial",List.of(layouts.stream().flatMap(l->l.installedContents.getFirst().stream()).toList()));
        var kept=layouts.stream().flatMap(l->l.contents.keepExisting.stream()).toList();
        kept.forEach(row->row.addProperty("trial",trial.id));
        report.put("keepExisting",kept);
        report.put("spatialSamples",spatial);
        report.put("injections",injections);
        report.put("teardown",cleanups);
        report.put("players",actors.events);
        report.put("playerParticipation",actors.participation);
        report.put("chunkMode",worlds.chunkMode);
        report.put("chunkCommands",worlds.commands);
        report.put("chunkActivity",layouts.stream().flatMap(l->l.chunkActivity.stream()).toList());
        report.put("transfers",transfers);
        report.put("portalLinks",portals.records);
        report.put("site",site);
        report.put("overlays",worlds.overlays);
        if(logicWorld!=null)report.put("world",logicWorld.report());
        else if(Files.isRegularFile(out.resolve("world.json")))report.put("world",Json.read(out.resolve("world.json")));
        report.put("trials",List.of(trial));
        var usage=usage(true);
        Json.write(out.resolve("tick-usage.json"),usage);
        usage.entrySet().forEach(e->report.put(e.getKey(),e.getValue()));
        report.put("eventCounts",Map.of(trial.id,trial.events.size()));
        try(var output=Files.newBufferedWriter(out.resolve("observations.json"))) {
            if(logicTrace==null)Json.GSON.toJson(report,output);
            else logicTrace.writeReport(output,report,script==null?0:trial.warmup);
            output.write('\n');
        }
    }
}
