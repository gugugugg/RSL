package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.core.Scenario.Action;
import java.io.*;
import java.math.BigInteger;
import java.util.*;

import static dev.rsl.core.Json.obj;

/** A single frozen test on an isolated non-native physical model. Neither the
 * worker nor this evaluator sees a project directory, native history or verdict. */
public final class CircuitPreview implements TrialScript.Effects {
    public interface Meter {
        void reserve(long preparation,long verify) throws IOException;
        void settle(long preparation,long verify) throws IOException;
        /** Split a failed VERIFY batch. A meter without partial settlement
         * keeps its reservation until the caller can reconcile it. */
        default void uncertain(long confirmed,long pending) throws IOException {}
        void progress(JsonObject prefix) throws IOException;
        default long remaining() { return Long.MAX_VALUE; }
        default void checkpoint() throws IOException {}
    }

    private record State(String name,Map<String,String> props) {}
    private record Cleanup(int duration,List<Action> actions) {}
    private static final class Refusal extends RuntimeException {
        final JsonObject detail;
        Refusal(JsonObject detail) {
            super(detail.get("message").getAsString());
            this.detail=detail;
        }
    }
    private static Refusal refuse(String code,String message,Object... more) {
        var row=obj(more);
        row.addProperty("code",code);
        row.addProperty("message",message);
        return new Refusal(row);
    }

    private final Blueprint bp;
    private final Scenario spec;
    private final Scenario.Trial trial;
    private final ActionValues values;
    private final Meter meter;
    private final CircuitChecks checks;
    private final Map<String,Pos> contacts=new LinkedHashMap<>(),drivers=new LinkedHashMap<>();
    private final Map<String,JsonObject> activeDrives=new LinkedHashMap<>();
    private final JsonArray ranges=new JsonArray(),changes=new JsonArray(),drives=new JsonArray();
    private final JsonObject out,coverage=new JsonObject(),observations=new JsonObject();
    private Map<String,Integer> lastValues=Map.of(),lastDrivers=Map.of();
    private JsonObject range;
    private TrialScript script;
    private Cleanup cleanup;
    private CircuitWorker worker;
    private int worldTick,gt,boundaries,visits,cleanupGt;
    private String stage="install",phase="prepare";
    private long held,spent,inFlight,planned,readCount;
    private JsonObject problem;

    public static JsonObject run(Blueprint bp,Scenario spec,List<String> workerCommand,Meter meter) throws IOException {
        spec.requireCompatible(bp);
        if(spec.trials().size()!=1) {
            var failure=obj("kind","circuit","candidateId",bp.candidateId(),"specId",spec.specId(),
                    "code","UNSUPPORTED_TRIALS","message","电路预检要求一个确定性试次","complete",false);
            failure.add("verdict",JsonNull.INSTANCE);
            return failure;
        }
        return new CircuitPreview(bp,spec,meter).execute(workerCommand);
    }

    private CircuitPreview(Blueprint bp,Scenario spec,Meter meter) {
        this.bp=bp;
        this.spec=spec;
        this.meter=meter;
        trial=spec.trials().getFirst();
        values=new ActionValues(bp);
        checks=new CircuitChecks(bp,spec,values);
        out=obj("kind","circuit","candidateId",bp.candidateId(),"specId",spec.specId(),
                "planId",spec.planId(),"trial",trial.id(),"test",spec.name(),"designId",bp.designId(),
                "profileId",bp.profileId(),"semanticRevision",Semantics.current(),
                "backend","mc-tick","driveMethod","air/redstone_block","sampleStepGt",1,
                "warmup",trial.warmup(),"duration",trial.duration(),"complete",false);
        out.add("verdict",JsonNull.INSTANCE);
        out.add("coverage",coverage);
        observations.add("ranges",ranges);
        observations.add("changes",changes);
        observations.add("driveReadbacks",drives);
        out.add("observations",observations);
    }

    private JsonObject execute(List<String> command) throws IOException {
        boolean complete=false;
        try {
            var inst=validate();
            var request=installation(inst);
            try(var process=launch(command,request.getAsJsonArray("blocks").size())) {
                worker=process;
                install(request);
                runScript();
                process.finish();
                complete=true;
            }
        } catch(Refusal e) {
            problem=e.detail;
        } catch(IOException e) {
            problem=obj("code","CIRCUIT_ENGINE_ERROR","message",e.toString());
        } finally {
            try { closeBatch(); }
            finally {
                publish(true,complete);
                meter.progress(out);
            }
        }
        return out;
    }

    private Installation validate() throws IOException {
        meter.checkpoint();
        var conditions=spec.conditions();
        var world=conditions.getAsJsonObject("world");
        if(bp.parts().size()!=1 || !bp.entities().isEmpty() || !bp.blockEntities().isEmpty() ||
                bp.metadata().has("deploymentSnapshot") ||
                !Set.of("world","dimensions","chunks","teardown","probes").containsAll(conditions.keySet()) ||
                world==null || !"empty".equals(text(world,"kind")) ||
                !Set.of("kind","args").containsAll(world.keySet()) ||
                !"loaded".equals(text(conditions,"chunks")))
            throw refuse("UNSUPPORTED_WORLD","只支持单分区、空世界、持续加载、无实体的冷启动电路",
                    "parts",bp.parts().size(),"entities",bp.entities().size(),"blockEntities",bp.blockEntities().size(),
                    "conditions",conditions.keySet());
        var inst=Installation.of(bp,spec);
        var placement=inst.placement(bp.parts().getFirst().id());
        if(!"minecraft:overworld".equals(placement.dimension()) ||
                world.has("args") && !world.getAsJsonArray("args").isEmpty() &&
                !world.getAsJsonArray("args").equals(Json.GSON.toJsonTree(List.of(placement.dimension()))))
            throw refuse("UNSUPPORTED_DIMENSION","预检只支持主世界","placement",placement);
        var conflict=inst.fixtureConflict(bp);
        if(conflict.isPresent()) {
            var row=conflict.get();
            row.remove("status");
            row.addProperty("message","驱动夹具位置冲突");
            throw new Refusal(row);
        }
        for(var p:bp.ports()) {
            if(!Set.of("Clock","Signal<Bit>","Signal<Bool>").contains(p.type()))
                throw refuse("UNSUPPORTED_PORT","只支持布尔、位和时钟接点","port",p.name(),"type",p.type());
            contacts.put(p.name(),inst.world(p.part(),p.pos()));
            if(Installation.electricalInput(p))drivers.put(p.name(),inst.world(p.part(),p.outside()));
        }
        out.add("contacts",Json.GSON.toJsonTree(contacts));
        out.add("drivers",Json.GSON.toJsonTree(drivers));
        out.add("placement",Json.GSON.toJsonTree(placement));
        if(!TrialScript.available(spec,trial))
            throw refuse("UNSUPPORTED_PLAN","缺少可执行的冻结日程");
        var inputs=spec.dependencies().getAsJsonObject("inputPolicy");
        var policy=inputs.getAsJsonObject("trials").getAsJsonObject(trial.id());
        if(!"fixed".equals(text(policy,"mode")) || !inputs.has("version") ||
                inputs.get("version").getAsInt()!=InputPolicy.VERSION)
            throw refuse("UNSUPPORTED_SCHEDULE","预检需要固定日程，不能依赖世界反馈","mode",text(policy,"mode"));
        var program=policy.getAsJsonObject("script");
        for(var entry:program.entrySet()) {
            for(var instruction:entry.getValue().getAsJsonArray()) {
                var op=instruction.getAsJsonObject();
                if(!Set.of("setup","timeline").contains(entry.getKey()) || op.has("when") ||
                        !(op.has("action") || op.has("checks") || op.has("wait")))
                    throw refuse("UNSUPPORTED_SCHEDULE","动作或等待依赖世界反馈","stage",entry.getKey(),"step",op);
            }
        }
        for(var action:trial.actions())checkAction(action);
        for(var check:trial.checks())if(!Set.of("instant","always","report").contains(check.mode()))
            throw refuse("UNSUPPORTED_WAIT","预检仅支持确定检查窗口","mode",check.mode(),"source",check.source());
        var teardown=conditions.getAsJsonObject("teardown");
        if(teardown!=null && teardown.has(trial.id())) {
            cleanup=Json.GSON.fromJson(teardown.get(trial.id()),Cleanup.class);
            for(var action:cleanup.actions())checkAction(action);
        }
        script=new TrialScript(bp,spec,trial,values);
        script.eventsComplete(false);
        long visits=(script.setup()?1L+trial.warmup():0L)+trial.duration()+1L;
        planned=InputPolicy.maxTicks(spec,trial)+2L*contacts.size()*visits+checks.assertionCount()+
                2L*(trial.actions().size()+(cleanup==null?0:cleanup.actions().size()));
        return inst;
    }

    private void checkAction(Action action) {
        var data=action.data();
        if(!action.kind().equals("drive") || !drivers.containsKey(action.port()) ||
                !data.has("value") || data.has("when") || data.has("slot") ||
                !Set.of(0,15).contains(data.get("value").getAsBigDecimal().intValueExact()))
            throw refuse("UNSUPPORTED_ACTION","需要已展开的固定布尔驱动","action",action.kind(),
                    "port",action.port(),"source",action.source());
    }

    private JsonObject installation(Installation inst) throws IOException {
        int count=0;
        var bounds=new Bounds();
        contacts.values().forEach(bounds::include);
        drivers.values().forEach(bounds::include);
        for(var b:bp.cells())if(b.material()) {
            if((++count&4095)==0)meter.checkpoint();
            bounds.include(inst.world(b.part(),b.pos()));
        }
        var envelope=bounds.describe();
        out.add("envelope",envelope);
        if(envelope.get("volume").getAsBigInteger().compareTo(BigInteger.valueOf(8_000_000))>0) {
            var error=envelope.deepCopy();
            error.addProperty("code","VOLUME_LIMIT");
            error.addProperty("message","包含夹具和邻居的安装包围盒超出 mc-tick 0.22.0 的容量");
            throw new Refusal(error);
        }
        var request=obj("op","install","ports",contacts,"drivers",drivers);
        var index=new HashMap<State,Integer>();
        var palette=new JsonArray();
        var cells=new JsonArray(count);
        for(var b:bp.cells())if(b.material()) {
            if((cells.size()&4095)==0)meter.checkpoint();
            var pos=inst.world(b.part(),b.pos());
            int id=index.computeIfAbsent(new State(b.block(),b.state()),key->{
                var row=new JsonArray();
                row.add(key.name());
                row.add(Json.GSON.toJsonTree(key.props()));
                palette.add(row);
                return palette.size()-1;
            });
            var row=new JsonArray(4);
            row.add(pos.x());row.add(pos.y());row.add(pos.z());row.add(id);
            cells.add(row);
        }
        request.add("palette",palette);
        request.add("blocks",cells);
        return request;
    }

    /** The adapter adds two neighbouring cells at each face of its dense allocation. */
    private static final class Bounds {
        private int minX=Integer.MAX_VALUE,minY=Integer.MAX_VALUE,minZ=Integer.MAX_VALUE;
        private int maxX=Integer.MIN_VALUE,maxY=Integer.MIN_VALUE,maxZ=Integer.MIN_VALUE;
        void include(Pos p) {
            minX=Math.min(minX,p.x());minY=Math.min(minY,p.y());minZ=Math.min(minZ,p.z());
            maxX=Math.max(maxX,p.x());maxY=Math.max(maxY,p.y());maxZ=Math.max(maxZ,p.z());
        }
        JsonObject describe() {
            if(minX>maxX)throw refuse("EMPTY_LAYOUT","没有可装载的电路");
            long x=(long)maxX-minX+5,y=(long)maxY-minY+5,z=(long)maxZ-minZ+5;
            return obj("origin",List.of(minX-2L,minY-2L,minZ-2L),"dimensions",List.of(x,y,z),
                    "volume",BigInteger.valueOf(x).multiply(BigInteger.valueOf(y)).multiply(BigInteger.valueOf(z)),
                    "limit",8_000_000);
        }
    }

    private static String text(JsonObject obj,String key) {
        return obj.has(key) && obj.get(key).isJsonPrimitive()?obj.get(key).getAsString():"";
    }
    private static int integer(JsonObject obj,String key) throws IOException {
        if(obj.has(key) && obj.get(key).isJsonPrimitive() && obj.get(key).getAsJsonPrimitive().isNumber()) {
            try { return obj.get(key).getAsBigDecimal().intValueExact(); }
            catch(ArithmeticException ignored) { }
        }
        throw new IOException("缺少整数读数 "+key);
    }
    private CircuitWorker launch(List<String> command,int cells) throws IOException {
        meter.reserve(cells,0);
        try { return new CircuitWorker(command,meter); }
        catch(IOException failure) {
            meter.settle(0,0);
            throw failure;
        }
    }
    private void install(JsonObject request) throws IOException {
        int cells=request.getAsJsonArray("blocks").size();
        var reply=worker.exchange(request);
        if(reply.has("error")) {
            if(!reply.has("uncertain") || !reply.get("uncertain").getAsBoolean()) {
                int loaded=reply.has("loadedCells")?integer(reply,"loadedCells"):0;
                if(loaded<0 || loaded>cells)throw new IOException("已装载格数与请求不符");
                meter.settle(loaded,0);
            }
            throw responseError(reply);
        }
        if(integer(reply,"tick")!=0 || integer(reply,"cells")!=cells)
            throw new IOException("安装结果与请求不一致");
        meter.settle(cells,0);
        if(!"mc-tick".equals(text(reply,"name")) || !"0.22.0".equals(text(reply,"binding")) ||
                !"rsl.mc-tick/2".equals(text(reply,"adapter")))
            throw refuse("UNSUPPORTED_VERSION","预检工作进程或绑定版本不符","actual",reply);
        var envelope=out.getAsJsonObject("envelope");
        for(String key:List.of("origin","dimensions","volume"))
            if(!Objects.equals(envelope.get(key),reply.get(key)))throw new IOException("安装范围不符 "+key);
        out.add("backendInfo",reply);
        publish(false,false);
        meter.progress(out);
    }

    private static Refusal responseError(JsonObject response) {
        var problem=response.deepCopy();
        problem.add("code",problem.remove("error"));
        if(!problem.has("message"))problem.addProperty("message","预检工作进程拒绝本次请求");
        return new Refusal(problem);
    }

    /** Reserve before the next pipe operation. Only the last dispatched
     * operation can be unacknowledged on this ordered pipe. */
    private void prepare(long amount) throws IOException {
        if(held-spent>=amount)return;
        closeBatch();
        publish(false,false);
        meter.progress(out);
        long batch=Math.max(amount,Math.min(Math.min(planned,meter.remaining()),64L*(2L*contacts.size()+1)));
        meter.reserve(0,batch);
        held=batch;
    }

    private void closeBatch() throws IOException {
        if(held==0)return;
        long actual=spent,pending=inFlight;
        spent=held=inFlight=0;
        if(pending>0)meter.uncertain(actual,pending);
        else meter.settle(0,actual);
    }
    private void confirm(long amount) {
        spent+=amount;
        planned-=amount;
        inFlight=0;
    }

    private JsonObject request(JsonObject request,boolean advance,int reads,boolean drive) throws IOException {
        long cost=(advance?1L:0L)+reads+(drive?1:0);
        prepare(cost);
        inFlight=cost;
        var r=worker.exchange(request);
        if(r.has("error")) {
            if(r.has("tick")) {
                int tick=integer(r,"tick");
                if(tick==worldTick || advance && tick==worldTick+1) {
                    int received=received(r,reads);
                    confirm(tick-worldTick+received+(drive?1:0));
                    worldTick=tick;
                }
            }
            throw responseError(r);
        }
        int tick=integer(r,"tick");
        if(tick!=worldTick+(advance?1:0))throw new IOException("工作进程推进量与日程不符");
        worldTick=tick;
        return r;
    }

    private int received(JsonObject response,int requested) throws IOException {
        var data=response.get("values");
        if(data==null)return 0;
        if(!data.isJsonObject() || data.getAsJsonObject().size()>requested ||
                !contacts.keySet().containsAll(data.getAsJsonObject().keySet()))
            throw new IOException("工作进程返回了未请求的接点");
        return data.getAsJsonObject().size();
    }

    @Override public JsonObject history() { return null; }

    @Override public TrialScript.Position perform(Action step) throws IOException {
        return perform(-1,step);
    }

    @Override public TrialScript.Position perform(int actionIndex,Action step) throws IOException {
        var action=values.resolve(step);
        String port=action.port();
        int power=integer(action.data(),"value");
        var r=request(obj("op","drive","port",port,"requested",power),false,1,true);
        int driver=integer(r,"driver"),contact=integer(r,"contact");
        confirm(2);
        boolean applied=driver==power && contact>=0 && contact<=15 && (contact>0)==(power>0)
                && "APPLIED".equals(text(r,"status"));
        var row=obj("stage",stage,"phase",phase,"gt",gt,"worldTick",worldTick,"port",port,"order",drives.size()+1,
                "requested",power,"driverWorld",drivers.get(port),"contactWorld",contacts.get(port),
                "driver",driver,"contact",contact,"status",applied?"APPLIED":"MISMATCH","source",action.source());
        if(actionIndex>=0)row.addProperty("actionIndex",actionIndex);
        drives.add(row);
        if(!applied)throw inputConflict(row);
        activeDrives.put(port,row);
        return new TrialScript.Position(action.gt(),0);
    }

    private Refusal inputConflict(JsonObject row) {
        row.addProperty("cause","UNKNOWN");
        out.add("firstInputMismatch",row);
        return refuse("INPUT_NOT_EFFECTIVE","激励与实际夹具或接点读数冲突","port",row.get("port"),"readback",row);
    }

    /** A later write or propagation through the circuit may oppose an earlier
     * drive even when every immediate readback was correct. */
    private void checkInputs() {
        for(var entry:activeDrives.entrySet()) {
            String port=entry.getKey();
            var write=entry.getValue();
            int requested=write.get("requested").getAsInt();
            int driver=lastDrivers.get(port),contact=lastValues.get(port);
            if(driver==requested && (contact>0)==(requested>0))continue;
            throw inputConflict(obj("stage",stage,"phase",phase,"gt",gt,"worldTick",worldTick,
                    "boundary",boundaries-1,"port",port,"requestOrder",write.get("order"),
                    "requested",requested,"driverWorld",drivers.get(port),"contactWorld",contacts.get(port),
                    "driver",driver,"contact",contact,"status","MISMATCH","source",write.get("source")));
        }
    }

    private Map<String,Integer> levels(JsonObject response,String key,Set<String> expected) throws IOException {
        if(!response.has(key) || !response.get(key).isJsonObject() ||
                !response.getAsJsonObject(key).keySet().equals(expected))
            throw refuse("MISSING_CONTACT","预检接点读取不完整","field",key,"required",expected,"observed",response.get(key));
        var pins=response.getAsJsonObject(key);
        var values=new LinkedHashMap<String,Integer>();
        for(String port:expected) {
            int n=integer(pins,port);
            if(n<0 || n>15 || key.equals("drivers") && n!=0 && n!=15)
                throw refuse("INVALID_CONTACT","无效的接点读数","port",port,"value",n);
            values.put(port,n);
        }
        return values;
    }
    private static void delta(JsonObject row,String key,Map<String,Integer> prior,Map<String,Integer> now) {
        var changed=new JsonObject();
        for(var e:now.entrySet())if(!Objects.equals(prior.get(e.getKey()),e.getValue()))
            changed.addProperty(e.getKey(),e.getValue());
        if(!changed.isEmpty())row.add(key,changed);
    }

    private void sample(int dt,String at,boolean advance) throws IOException {
        phase=at;
        var r=request(obj("op","read","advance",advance),advance,contacts.size(),false);
        confirm(received(r,contacts.size())+(advance?1L:0));
        var pins=levels(r,"values",contacts.keySet());
        var fixtures=levels(r,"drivers",drivers.keySet());
        readCount+=pins.size();
        if(boundaries==0 || !lastValues.equals(pins) || !lastDrivers.equals(fixtures)) {
            var row=obj("stage",stage,"gt",gt,"phase",phase,"worldTick",worldTick,"boundary",boundaries);
            delta(row,"values",lastValues,pins);
            delta(row,"drivers",lastDrivers,fixtures);
            changes.add(row);
            lastValues=Map.copyOf(pins);
            lastDrivers=Map.copyOf(fixtures);
        }
        if(range==null || !stage.equals(text(range,"stage"))) {
            range=obj("stage",stage,"fromGt",gt,"firstBoundary",boundaries,"firstWorldTick",worldTick);
            ranges.add(range);
        }
        range.addProperty("toGt",gt);
        range.addProperty("lastBoundary",boundaries++);
        range.addProperty("lastPhase",phase);
        range.addProperty("lastWorldTick",worldTick);
        if("pre".equals(phase))visits++;
        script.sample(dt,phase,lastValues);
        checks.sample(script.setup(),gt,phase,lastValues);
    }
    private void runScript() throws IOException {
        int dt=0;
        while(true) {
            boolean setup=script.setup();
            stage=setup?"setup":"timeline";
            gt=dt-(setup?trial.warmup():0);
            sample(dt,"pre",dt!=0);
            phase="action";
            if(!setup && dt==0)script.initialSubscriptions(this);
            script.run(dt,false,this);
            sample(dt,"post",false);
            checkInputs();
            script.run(dt,true,this);
            var due=checks.due(setup,gt);
            if(!due.isEmpty()) {
                var reader=checks.reader(setup);
                for(int index:due) {
                    boolean assertion=!"report".equals(trial.checks().get(index).mode());
                    if(assertion)prepare(1);
                    checks.evaluate(index,reader,boundaries-1);
                    if(assertion)confirm(1);
                }
            }
            if(!script.done()) {
                if(dt>=(setup?trial.warmup():trial.duration()))
                    throw refuse("SCHEDULE_DIVERGENCE","执行超出冻结日程");
                dt++;
                continue;
            }
            if(!setup)break;
            if(dt!=trial.warmup())throw refuse("SCHEDULE_DIVERGENCE","准备阶段时长不符");
            script.timeline();
            dt=0;
        }
        var resolved=script.resolved();
        if(!script.skipped().isEmpty() || resolved.duration()!=trial.duration() ||
                resolved.checks().size()!=trial.checks().size() || resolved.actions().size()!=trial.actions().size())
            throw refuse("SCHEDULE_DIVERGENCE","执行轨迹与冻结计划不符","skipped",script.skipped());
        for(int i=0;i<trial.checks().size();i++) {
            var check=resolved.checks().get(i);
            if(check.expression().get("checkIndex").getAsInt()!=i || check.gt()!=trial.checks().get(i).gt())
                throw refuse("SCHEDULE_DIVERGENCE","检查顺序或时刻不符","checkIndex",i);
        }
        if(cleanup!=null) {
            stage=phase="teardown";
            for(gt=0;gt<=cleanup.duration();gt++) {
                if(gt>0) {
                    request(obj("op","advance"),true,0,false);
                    confirm(1);
                    cleanupGt++;
                }
                for(var action:cleanup.actions())if(action.gt()==gt)perform(action);
            }
        }
    }

    private void publish(boolean last,boolean complete) {
        out.addProperty("complete",complete);
        out.addProperty("previewGt",worldTick);
        out.addProperty("teardownGt",cleanupGt);
        out.addProperty("candidates",0);
        out.addProperty("simulationTicks",0);
        out.addProperty("nativeTrials",0);
        out.addProperty("independentSamples",0);
        coverage.addProperty("samples",readCount);
        coverage.addProperty("boundaries",boundaries);
        coverage.addProperty("visits",visits);
        coverage.addProperty("actions",drives.size());
        coverage.addProperty("contacts",contacts.size());
        out.remove("firstUncovered");
        if(problem!=null) {
            if(!problem.has("stage"))problem.addProperty("stage",stage);
            if(!problem.has("gt"))problem.addProperty("gt",gt);
            problem.addProperty("phase",phase);
            problem.addProperty("worldTick",worldTick);
            out.add("reason",problem);
            out.add("code",problem.get("code"));
            out.add("message",problem.get("message"));
            out.add("firstUncovered",problem);
            if(Set.of("CIRCUIT_ENGINE_ERROR","BACKEND_FAILURE","INVALID_COMMAND","CLOCK_DIVERGENCE",
                    "SCHEDULE_DIVERGENCE").contains(text(problem,"code")))out.addProperty("status","ERROR");
        }
        checks.publish(out,coverage,last);
    }
}
