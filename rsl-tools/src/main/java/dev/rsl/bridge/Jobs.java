package dev.rsl.bridge;

import com.google.gson.*;
import com.google.gson.stream.JsonReader;
import dev.rsl.compiler.IrFiles;
import dev.rsl.core.Json;
import dev.rsl.route.WorkBudget;
import dev.rsl.tools.JobSummary;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;

import static dev.rsl.bridge.Bridge.obj;

/** The first accepted operation creates the root. Continuations reopen it with the same limits and balance. */
public final class Jobs implements AutoCloseable {
    static final String PROCESS_ID=UUID.randomUUID().toString();
    private static final ThreadLocal<Context> ACTIVE=new ThreadLocal<>();
    @FunctionalInterface public interface Work { JsonObject run(Context context) throws Exception; }
    public interface Context {
        String jobId();
        default int attempt() { return 1; }
        void checkpoint();
        void event(JsonObject payload);
        void retain(JsonObject completed);
        default void unfinished(JsonArray items) {}
        default Context subtask() { return this; }
        boolean cancelled();
    }
    public static Context current() { return ACTIVE.get(); }
    public static void bindPatch(JsonObject grant) {
        if (ACTIVE.get() instanceof Job job)
            job.ledger.access(entry->{entry.bindPatch(grant);return null;});
    }

    private final Map<String,Job> jobs=new ConcurrentHashMap<>();
    private final JobSummary.Cache summaries=new JobSummary.Cache();
    private boolean closed;

    private static long number(JsonObject options,String key,long fallback) {
        if (!options.has(key)) return fallback;
        var v=options.get(key);
        if (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isNumber()) throw new IllegalArgumentException("Expected number "+key);
        long n=v.getAsBigDecimal().longValueExact();
        if (n<0) throw new IllegalArgumentException("Negative budget "+key);
        return n;
    }
    private static WorkBudget.Limits limits(JsonObject options,long start,WorkBudget.Limits original) {
        var prior=original==null?new WorkBudget.Limits(WorkBudget.DEFAULT_WORK):original;
        long deadline=number(options,"deadlineEpochMs",prior.deadlineEpochMs());
        long duration=number(options,"durationMs",0);
        if (duration!=0) {
            long end=Math.addExact(start,duration);
            deadline=deadline==0?end:Math.min(deadline,end);
        }
        var frozen=new WorkBudget.Limits(number(options,"work",prior.work()),deadline,
                number(options,"expansions",prior.expansions()),number(options,"candidates",prior.candidates()),
                number(options,"iterations",prior.iterations()),number(options,"simulationTicks",prior.simulationTicks()));
        if (original!=null && !original.equals(frozen)) throw new IllegalArgumentException("Changed root task limits");
        return frozen;
    }
    private static String reference(JsonObject args) {
        if (args.has("jobId") && args.has("rootJobId") && !args.get("jobId").equals(args.get("rootJobId")))
            throw new IllegalArgumentException("JOB_ID_MISMATCH jobId 与 rootJobId 不一致");
        if (args.has("rootJobId")) return args.get("rootJobId").getAsString();
        return args.has("jobId")?args.get("jobId").getAsString():null;
    }
    private synchronized Job begin(String operation,JsonObject args) {
        if (closed) throw new IllegalStateException("Job manager is closed");
        if (current()!=null) throw new IllegalStateException("Nested asynchronous tasks must use the root context");
        long started=System.currentTimeMillis(),startedNanos=System.nanoTime();
        var options=args.has("budget")?args.getAsJsonObject("budget"):obj();
        String root=reference(args);
        var initial=root==null?new WorkBudget(limits(options,started,null)):null;
        try {
            var ledger=root==null?JobLedger.create(args):JobLedger.find(root,args);
            Job job=ledger.access(e->{
                WorkBudget budget=initial;
                if (root!=null) {
                    e.checkContinuation(args);
                    if (e.active() && !e.orphan()) throw new IllegalStateException("Root job already active "+root);
                    if (Set.of("CANCELLED","CANCELLING").contains(e.status()))
                        throw new WorkBudget.Stop("Root job cancelled "+root,true);
                    var progress=Json.GSON.fromJson(e.budget(),WorkBudget.Progress.class);
                    if (progress.reservations().values().stream().anyMatch(a->a.kind()==WorkBudget.Kind.SIMULATION))
                        throw new IllegalArgumentException("PENDING_ACCOUNTING 原任务仍有未核实的仿真预留，不能重复派发");
                    limits(options,e.summary().get("startedEpochMs").getAsLong(),progress.limits());
                    budget=new WorkBudget(progress);
                    if (e.orphan()) e.finish("INTERRUPTED",null,null,"PROCESS_EXITED");
                }
                e.begin(operation,args,started,budget.progress());
                return new Job(ledger,e.summary(),budget,startedNanos);
            });
            jobs.put(job.id,job);
            return job;
        } catch (IllegalArgumentException ex) {
            if (operation.equals("design_ir") && args.has("from") && ex.getMessage().startsWith("Unknown jobId "))
                throw new IllegalArgumentException("IR_ROOT_JOB_MISSING "+root+" 找不到原账本。可指定 jobsDir 或用 newTask=true 开始独立任务",ex);
            throw ex;
        } catch (IOException ex) { throw new UncheckedIOException(ex); }
    }
    public JsonObject submit(String operation,Work task) { return submit(operation,obj(),task); }
    public JsonObject submit(String operation,JsonObject args,Work task) {
        Job job=begin(operation,args);
        Thread.ofVirtual().name(job.id).start(()->job.run(task));
        return job.submitted;
    }
    public JsonObject execute(String operation,JsonObject args,Work task) throws Exception {
        Context active=current();
        if (operation.equals("design_ir") && args.has("from")) {
            String stage=null,root=null;
            try (var reader=new JsonReader(IrFiles.reader(IrFiles.locate(Path.of(args.get("from").getAsString()))))) {
                reader.beginObject();
                while (reader.hasNext()) {
                    switch (reader.nextName()) {
                        case "stage" -> stage=reader.nextString();
                        case "rootJobId" -> root=reader.nextString();
                        default -> reader.skipValue();
                    }
                    if (stage!=null && root!=null) break;
                }
            }
            if ((!args.has("stage") || args.get("stage").getAsString().equals(stage)) &&
                    !args.has("blueprint") && !args.has("out")) return task.run(null);
            if (reference(args)==null && !(args.has("newTask") && args.get("newTask").getAsBoolean())) {
                if (root==null) throw new IllegalArgumentException("IR_ROOT_JOB_MISSING 检查点无根任务号，请指定 rootJobId 或 newTask=true");
                args=args.deepCopy();
                args.addProperty("rootJobId",root);
            }
        }
        if (active==null) return begin(operation,args).run(task);
        String root=reference(args);
        if (root!=null && !active.jobId().equals(root)) throw new IllegalArgumentException("Cannot switch the active root");
        active.checkpoint();
        return task.run(active);
    }
    public JsonObject dispatch(String op,JsonObject args) {
        String id=reference(args);
        if (id==null) throw new IllegalArgumentException("jobId is required");
        boolean summary=op.equals("job_result") && args.has("view");
        if (args.has("includeRequirements")) {
            if (!summary || !new JsonPrimitive("summary").equals(args.get("view")))
                throw new IllegalArgumentException("INVALID_VIEW includeRequirements 仅用于 job_result 的 summary 视图");
            var value=args.get("includeRequirements");
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean())
                throw new IllegalArgumentException("INVALID_SELECTOR includeRequirements 需要布尔值");
        }
        if (args.has("view") && (!summary || !(new JsonPrimitive("summary").equals(args.get("view")) ||
                new JsonPrimitive("logic").equals(args.get("view")) || new JsonPrimitive("circuit").equals(args.get("view")))))
            throw new IllegalArgumentException("INVALID_VIEW job_result 仅支持 summary、logic 或 circuit");
        if (op.equals("job_result") && !summary &&
                (args.has("attempt") || args.has("pageRef") || args.has("offset") || args.has("limit")))
            throw new IllegalArgumentException("INVALID_VIEW 指定提交或分页需使用 job_result 的 summary、logic 或 circuit 视图");
        try {
            JobLedger ledger=JobLedger.find(id,args);
            if (summary) {
                JobSummary selected=ledger.read(e->e.select(args));
                if (!"summary".equals(args.get("view").getAsString())) return selected.preview(args);
                return selected.read(args,summaries);
            }
            if (Set.of("job_pause","job_resume","job_cancel").contains(op))
                return ledger.access(e->{ e.checkProject(args,false); return control(e,op); });
            return ledger.read(e->{
                e.checkProject(args,op.equals("job_result") || op.equals("job_events"));
                return switch (op) {
                    case "job_status" -> e.summary();
                    case "job_events" -> e.events(args.has("after")?args.get("after").getAsBigDecimal().intValueExact():0,
                            args.has("limit")?args.get("limit").getAsBigDecimal().intValueExact():Integer.MAX_VALUE);
                    case "job_result" -> e.result();
                    default -> throw new UnsupportedOperationException(op);
                };
            });
        } catch (IOException ex) { throw new UncheckedIOException(ex); }
    }
    private static JsonObject control(JobLedger.Entry e,String operation) throws IOException {
        if (e.active() && !e.status().equals("CANCELLING")) {
            if (e.orphan()) {
                if (operation.equals("job_cancel")) e.finish("CANCELLED",null,null,"CANCELLED");
            } else switch (operation) {
                case "job_pause" -> { if (!e.status().equals("PAUSED")) e.transition("PAUSING"); }
                case "job_resume" -> { if (Set.of("PAUSED","PAUSING").contains(e.status())) e.transition("RUNNING"); }
                case "job_cancel" -> e.transition("CANCELLING");
            }
        }
        return e.summary();
    }
    @Override public synchronized void close() {
        closed=true;
        for (Job job:jobs.values()) job.detach();
    }

    private final class Job implements Context {
        private final String id;
        private final JobLedger ledger;
        private final JsonObject submitted;
        private final WorkBudget budget;
        private final long startedNanos;
        private JsonArray pending;
        private volatile boolean detached;

        Job(JobLedger ledger,JsonObject submitted,WorkBudget budget,long startedNanos) {
            this.ledger=ledger;
            this.submitted=submitted;
            this.startedNanos=startedNanos;
            id=submitted.get("jobId").getAsString();
            this.budget=budget;
            budget.onChange(change->ledger.access(e->{
                e.update(change.progress());
                JsonObject data=obj("event",change.event(),"progress",change.progress());
                if (change.allocation()!=null) {
                    data.add("allocation",Json.GSON.toJsonTree(change.allocation()));
                    if ("settled".equals(change.event()) || "partial".equals(change.event())) data.addProperty("actual",change.actual());
                }
                e.event("progress",data);
                return null;
            }),this::poll);
        }
        @Override public String jobId() { return id; }
        @Override public int attempt() { return submitted.get("attempt").getAsInt(); }
        @Override public boolean cancelled() {
            return detached || budget.cancelled() || ledger.access(e->"CANCELLING".equals(e.status()));
        }
        private void detach() {
            detached=true;
            var last=budget.progress();
            ledger.access(e->{
                if (e.attempt()==submitted.get("attempt").getAsInt() && e.active() && !"CANCELLING".equals(e.status())) {
                    e.update(last);
                    e.transition("INTERRUPTING");
                }
                return null;
            });
        }
        private void poll() {
            while (true) {
                if (detached) throw new CancellationException("Disconnected");
                String state=ledger.access(e->{
                    if (e.status().equals("QUEUED")) e.transition("RUNNING");
                    if (e.budget().get("used").getAsLong()!=budget.used()) e.update(budget.progress());
                    if (e.status().equals("PAUSING")) {
                        e.update(budget.progress());
                        e.transition("PAUSED");
                    }
                    return e.status();
                });
                if (state.equals("CANCELLING")) budget.cancel();
                if (!state.equals("PAUSED") || budget.expired() || budget.cancelled()) return;
                try { Thread.sleep(50); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); return; }
            }
        }
        @Override public void checkpoint() { budget.checkpoint(budget.progress().action()); }
        @Override public void event(JsonObject payload) {
            ledger.access(e->{ e.update(budget.progress()); e.event("progress",payload); return null; });
        }
        @Override public void retain(JsonObject value) {
            ledger.access(e->{
                e.update(budget.progress());
                e.retain(value);
                // Publish the retained member and its removal from the remaining work together.
                if (pending!=null && !pending.isEmpty() && value.has("report") && value.has("runId") &&
                        Set.of("sim_run","sim_batch").contains(submitted.get("operation").getAsString())) {
                    pending.remove(0);
                    e.pending(pending);
                }
                return null;
            });
        }
        @Override public void unfinished(JsonArray items) {
            pending=items.deepCopy();
            ledger.access(e->{ e.pending(pending); return null; });
        }
        @Override public Context subtask() {
            if (pending==null || pending.isEmpty()) return this;
            var outer=pending.deepCopy();
            var step=outer.remove(0);
            // A child reports its own remaining trials without dropping later stages in the parent.
            return new Context() {
                public String jobId() { return id; }
                public int attempt() { return Job.this.attempt(); }
                public boolean cancelled() { return Job.this.cancelled(); }
                public void checkpoint() { Job.this.checkpoint(); }
                public void event(JsonObject payload) { Job.this.event(payload); }
                public void retain(JsonObject value) { Job.this.retain(value); }
                public void unfinished(JsonArray items) {
                    var merged=new JsonArray();
                    for (var item:items) merged.add(obj("step",step,"member",item));
                    merged.addAll(outer);
                    Job.this.unfinished(merged);
                }
            };
        }
        JsonObject run(Work work) {
            ACTIVE.set(this);
            try (var ignored=budget.bind()) {
                JsonObject output;
                JsonObject error=null;
                try {
                    checkpoint();
                    budget.spend(WorkBudget.Kind.PREPARATION,"prepare "+submitted.get("operation").getAsString());
                    output=work.run(this);
                } catch (WorkBudget.Stop stop) {
                    output=obj("status",stop.cancelled()?"CANCELLED":"BUDGET_EXHAUSTED","message",stop.getMessage());
                } catch (CancellationException | InterruptedException ex) {
                    if (!detached) budget.cancel();
                    output=obj("status","CANCELLED","message","cancelled at "+budget.progress().action());
                } catch (Exception ex) {
                    error=Bridge.failure(ex);
                    output=obj("status","ERROR","code",error.get("code"),"message",error.get("message"));
                }
                boolean interrupted=Thread.interrupted();
                if (interrupted) budget.cancel();
                try { return finish(output,error); }
                finally { if (interrupted) Thread.currentThread().interrupt(); }
            } finally {
                ACTIVE.remove();
                jobs.remove(id,this);
            }
        }
        private JsonObject finish(JsonObject output,JsonObject error) {
            return ledger.access(e->{
                if ("CANCELLING".equals(e.status())) budget.cancel();
                if (budget.cancelled()) output.addProperty("status","CANCELLED");
                else if (detached) {
                    output.addProperty("status","INTERRUPTED");
                    output.addProperty("stopReason","DISCONNECTED");
                }
                else if (budget.expired()) {
                    output.addProperty("status","BUDGET_EXHAUSTED");
                    output.addProperty("stopReason","deadline at "+budget.progress().action());
                }
                String verdict=output.has("status")?output.get("status").getAsString():"";
                if ("circuit_preview".equals(submitted.get("operation").getAsString())) {
                    output.addProperty("kind","circuit");
                    output.add("verdict",JsonNull.INSTANCE);
                    if (!output.has("previewGt")) output.addProperty("previewGt",0);
                    if (!output.has("simulationTicks")) output.addProperty("simulationTicks",0);
                    if (!output.has("candidates")) output.addProperty("candidates",0);
                    if (budget.cancelled() || detached || budget.expired() || "BUDGET_EXHAUSTED".equals(verdict)) output.remove("nextAction");
                }
                if (Set.of("circuit_preview","logic_preview").contains(submitted.get("operation").getAsString()) &&
                        Set.of("BUDGET_EXHAUSTED","CANCELLED","INTERRUPTED","ERROR").contains(verdict))
                    output.addProperty("complete",false);
                String state=Set.of("CANCELLED","INTERRUPTED").contains(verdict)?verdict:
                        error!=null || ("ERROR".equals(verdict) && !output.has("runId"))?"FAILED":"SUCCEEDED";
                if ("CANCELLED".equals(state)) budget.cancel();
                var progress=budget.progress();
                e.update(progress);
                String reason=output.has("stopReason")?output.get("stopReason").getAsString():null;
                if (!"SUCCEEDED".equals(state) || Set.of("BUDGET_EXHAUSTED","ERROR").contains(verdict)) {
                    if (reason==null && output.has("message")) reason=output.get("message").getAsString();
                    if (reason==null) reason=verdict+" at "+progress.action();
                    if (pending==null) {
                        pending=new JsonArray();
                        pending.add(obj("operation",submitted.get("operation"),"action",progress.action()));
                    }
                    e.pending(pending);
                    output.addProperty("stopReason",reason);
                }
                if (pending!=null && !output.has("unfinished")) output.add("unfinished",pending);
                output.addProperty("jobId",id);
                output.addProperty("rootJobId",id);
                output.addProperty("attempt",e.attempt());
                output.add("budget",e.budget());
                output.addProperty("meteringVersion",WorkBudget.METERING_VERSION);
                output.add("jobsDir",submitted.get("jobsDir"));
                if (("design_compile".equals(submitted.get("operation").getAsString()) ||
                        "design_patch".equals(submitted.get("operation").getAsString())) && output.has("candidateId") && output.has("blueprint") && !"ERROR".equals(verdict))
                    e.retain(output);
                e.finish(state,output,error,reason,System.nanoTime()-startedNanos);
                return output;
            });
        }
    }
}
