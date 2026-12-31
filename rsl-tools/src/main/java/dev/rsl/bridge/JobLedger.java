package dev.rsl.bridge;

import com.google.gson.*;
import dev.rsl.core.Json;
import dev.rsl.route.WorkBudget;
import dev.rsl.tools.JobSummary;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import static dev.rsl.bridge.Bridge.obj;
import static java.nio.file.StandardOpenOption.*;

/** A job has one writer at a time. Other processes can read it and change the requested state. */
final class JobLedger {
    private static final Object LOCAL_LOCK=new Object();
    private final Path dir;
    private final Path snapshot;
    private final String id;

    private JobLedger(Path dir,String id) {
        this.dir=dir;
        this.id=id;
        snapshot=dir.resolve("state.json");
    }

    private static String value(JsonObject a,String key) {
        return a.has(key) && !a.get(key).isJsonNull() ? a.get(key).getAsString() : null;
    }
    private static Path index() {
        return Path.of(System.getProperty("rsl.home",System.getenv().getOrDefault("RSL_HOME",".")))
                .toAbsolutePath().normalize().resolve(".rsl/jobs");
    }
    private static Path override(JsonObject a) {
        String override=value(a,"jobsDir");
        if (override==null) override=System.getProperty("rsl.jobs",System.getenv("RSL_JOBS"));
        if (override!=null && !override.isBlank()) return Path.of(override).toAbsolutePath().normalize();
        String shared=System.getenv("RSL_STATE_HOME");
        return shared==null || shared.isBlank()?null:Path.of(shared).toAbsolutePath().normalize().resolve("jobs");
    }
    private static Path base(JsonObject a) {
        Path selected=override(a);
        if (selected!=null) return selected;
        for (String key:List.of("project","blueprint","source","runId","from","")) {
            String path=key.isEmpty()?"":value(a,key);
            if (path==null) continue;
            for (Path p=Path.of(path).toAbsolutePath().normalize();p!=null;p=p.getParent())
                if (Files.isRegularFile(p.resolve("rsl.toml"))) return p.resolve(".rsl/jobs");
        }
        return index();
    }
    static JobLedger create(JsonObject args) throws IOException {
        String id="job-"+UUID.randomUUID();
        Path dir=Files.createDirectories(base(args)).resolve(id);
        Files.createDirectory(dir);
        if (!dir.getParent().equals(index()) && override(args)==null) {
            // SDK calls using only jobId need a locator even when the working directory changes.
            Files.createDirectories(index());
            Files.writeString(index().resolve(id+".path"),dir.toString(),CREATE_NEW);
        }
        return new JobLedger(dir,id);
    }
    static JobLedger find(String id,JsonObject args) throws IOException {
        if (id==null || !id.matches("job-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
            throw new IllegalArgumentException("Invalid jobId");
        Path dir=base(args).resolve(id);
        if (!Files.isRegularFile(dir.resolve("state.json")) && override(args)==null) {
            Path pointer=index().resolve(id+".path");
            dir=Files.isRegularFile(pointer)?Path.of(Files.readString(pointer)):index().resolve(id);
        }
        if (!Files.isRegularFile(dir.resolve("state.json"))) throw new IllegalArgumentException("Unknown jobId "+id);
        return new JobLedger(dir,id);
    }

    @FunctionalInterface interface Access<T> { T apply(Entry entry) throws IOException; }
    <T> T read(Access<T> action) {
        // The snapshot publishes the committed event/member bounds. A historical copy may
        // have no lock file, and a query must not create one or repair the snapshot.
        synchronized (LOCAL_LOCK) {
            Path lock=dir.resolve("state.lock");
            try (var file=Files.isRegularFile(lock)?FileChannel.open(lock,READ):null;
                 var ignored=file==null?null:file.lock(0,Long.MAX_VALUE,true)) {
                return action.apply(new Entry(Json.read(snapshot)));
            } catch (IOException ex) { throw new UncheckedIOException("Cannot read job "+id,ex); }
        }
    }
    <T> T access(Access<T> action) {
        // Java rejects overlapping locks held by another thread in this JVM.
        synchronized (LOCAL_LOCK) {
            try (var file=FileChannel.open(dir.resolve("state.lock"),CREATE,WRITE); var ignored=file.lock()) {
                var e=new Entry(Files.isRegularFile(snapshot)?Json.read(snapshot):null);
                T result=action.apply(e);
                if (e.modified) e.save();
                return result;
            } catch (IOException ex) { throw new UncheckedIOException("Cannot access "+dir,ex); }
        }
    }

    /** Use submission-time paths. A shared job directory and the global locator prove no ownership. */
    private static Path project(JsonObject args,Path cwd) throws IOException {
        if (args.has("project") && (value(args,"project")==null || value(args,"project").isBlank())) return null;
        for (String key:List.of("project","blueprint","source","from","runId","")) {
            String path=key.isEmpty()?"":value(args,key);
            if (path==null) continue;
            Path selected=cwd.resolve(path).toAbsolutePath().normalize();
            if (key.equals("project") && !Files.exists(selected)) return null;
            for (Path p=selected;p!=null;p=p.getParent())
                if (Files.isRegularFile(p.resolve("rsl.toml"))) return p.toRealPath();
            if (key.equals("project")) return Files.isDirectory(selected)?selected.toRealPath():null;
        }
        return null;
    }

    private void write(String name,JsonObject data) throws IOException {
        Path target=dir.resolve(name);
        Path tmp=dir.resolve(name+".pending");
        // Previews distinguish an explicit null from an absent field.
        boolean preview=name.startsWith("result-") && Set.of("logic_preview","circuit_preview").contains(value(data,"operation"));
        Files.writeString(tmp,preview?data.toString():Json.GSON.toJson(data));
        for (int retry=0;;retry++) {
            try {
                Files.move(tmp,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp,target,StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (AccessDeniedException denied) {
                // Windows readers such as Get-Content can briefly deny replacement of the open snapshot.
                // Retry only the rename. The event append and the job operation have already run.
                if (File.separatorChar!='\\' || !target.equals(snapshot) || !Files.isRegularFile(target) || retry>=8)
                    throw denied;
                try { Thread.sleep(Math.min(1L<<retry,16L)); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    denied.addSuppressed(interrupted);
                    throw denied;
                }
            }
        }
    }

    final class Entry {
        private final JsonObject state;
        private boolean modified;
        private final StringBuilder lines=new StringBuilder();
        Entry(JsonObject existing) {
            state=existing==null?obj("jobId",id,"rootJobId",id,"eventCount",0,"completedCount",0,"eventBytes",0,
                    "attempt",0,"meteringVersion",WorkBudget.METERING_VERSION):existing;
            if (!id.equals(value(state,"jobId")) || !WorkBudget.METERING_VERSION.equals(value(state,"meteringVersion")))
                throw new IllegalArgumentException("Job identity or metering version mismatch");
        }
        private void save() throws IOException {
            if (!lines.isEmpty()) {
                try (var out=FileChannel.open(dir.resolve("events.jsonl"),CREATE,WRITE)) {
                    // Ignore an incomplete append if the previous writer stopped before publishing state.json.
                    long offset=state.get("eventBytes").getAsLong();
                    out.truncate(offset);
                    out.position(offset);
                    var bytes=ByteBuffer.wrap(lines.toString().getBytes(StandardCharsets.UTF_8));
                    while (bytes.hasRemaining()) out.write(bytes);
                    state.addProperty("eventBytes",out.position());
                }
            }
            write("state.json",state);
        }
        String id() { return id; }
        String status() { return value(state,"status"); }
        int attempt() { return state.get("attempt").getAsInt(); }
        int completed() { return state.get("completedCount").getAsInt(); }
        int eventCount() { return state.get("eventCount").getAsInt(); }
        JsonObject budget() { return state.getAsJsonObject("budget"); }
        private JsonObject request(int n) {
            if (n<1 || n>attempt()) throw new IllegalArgumentException("UNKNOWN_ATTEMPT 无此提交");
            try {
                var request=Json.read(dir.resolve("request-"+n+".json"));
                if (request!=null && request.has("args") && request.has("operation") && request.has("startedEpochMs"))
                    return request;
            } catch (IOException | JsonParseException ignored) {}
            throw new IllegalArgumentException("ATTEMPT_UNAVAILABLE 缺少可核实的提交记录，请从成员报告查询");
        }
        private Path owner(JsonObject request) throws IOException {
            if (request.has("projectRoot")) return Path.of(value(request,"projectRoot"));
            var args=request.getAsJsonObject("args");
            var cwd=request.has("cwd")?Path.of(value(request,"cwd")):Path.of("");
            String explicit=value(args,"project");
            if (!cwd.isAbsolute() && (explicit==null || !Path.of(explicit).isAbsolute())) return null;
            return project(args,cwd);
        }
        private void requireOwner(Path selected,JsonObject request) throws IOException {
            Path recorded=owner(request);
            if (selected==null || recorded==null)
                throw new IllegalArgumentException("JOB_PROJECT_UNVERIFIED 无法核实任务所属工程");
            if (!selected.equals(recorded))
                throw new IllegalArgumentException("JOB_PROJECT_MISMATCH 该提交不属于指定工程");
        }
        void checkProject(JsonObject args,boolean all) throws IOException {
            if (!args.has("project")) return;
            var selected=project(args,Path.of(""));
            for (int i=all?1:attempt();i<=attempt();i++) requireOwner(selected,request(i));
        }
        private JsonObject publicRequest(int n) {
            var copy=request(n);
            copy.remove("completedFrom");
            copy.remove("projectRoot");
            return copy;
        }
        void checkContinuation(JsonObject args) throws IOException {
            Path selected=project(args,Path.of(""));
            if (args.has("project") || selected!=null) requireOwner(selected,request(attempt()));
        }
        JobSummary select(JsonObject args) throws IOException {
            int n=JobSummary.number(args,"attempt",attempt(),1);
            var submitted=request(n);
            if (args.has("project")) requireOwner(project(args,Path.of("")),submitted);
            var root=summary();
            root.addProperty("asOfEpochMs",System.currentTimeMillis());
            return new JobSummary(dir,owner(submitted),root,n,submitted);
        }
        boolean active() { return Set.of("QUEUED","RUNNING","PAUSING","PAUSED","CANCELLING","INTERRUPTING").contains(status()); }
        boolean orphan() {
            if (!active()) return false;
            long pid=state.get("pid").getAsLong();
            if (pid==ProcessHandle.current().pid() && state.get("owner").getAsString().equals(Jobs.PROCESS_ID)) return false;
            return ProcessHandle.of(pid).filter(ProcessHandle::isAlive).filter(p->p.info().startInstant()
                    .map(t->t.toEpochMilli()==state.get("processStarted").getAsLong()).orElse(true)).isEmpty();
        }
        void event(String kind,JsonObject data) {
            int seq=eventCount()+1;
            var row=obj("seq",seq,"attempt",attempt(),"kind",kind,"timeEpochMs",System.currentTimeMillis(),"data",data);
            lines.append(Json.GSON.toJson(row)).append('\n');
            state.addProperty("eventCount",seq);
            modified=true;
        }
        private void delegated(JsonObject request) {
            var restricted=state.has("delegation")?state.getAsJsonObject("delegation").deepCopy():obj();
            var incoming=request.has("authorization")?request.getAsJsonObject("authorization").deepCopy():obj();
            if (request.has("actor")) {
                if (incoming.has("actor") && !request.get("actor").equals(incoming.get("actor")))
                    throw new IllegalArgumentException("OUT_OF_SCOPE actor");
                incoming.add("actor",request.get("actor"));
            }
            if (incoming.has("rootJobId") && !id.equals(value(incoming,"rootJobId")))
                throw new IllegalArgumentException("OUT_OF_SCOPE rootJobId");
            for (var entry:incoming.entrySet()) {
                var key=entry.getKey();
                if (!Set.of("actor","rootJobId","baseRevision","candidateId","specId","role","paths").contains(key))
                    throw new IllegalArgumentException("PATCH_FIELD "+key);
                if (key.equals("paths")) {
                    if (!entry.getValue().isJsonArray()) throw new IllegalArgumentException("PATCH_FIELD paths");
                    if (restricted.has(key) && !restricted.getAsJsonArray(key).asList().containsAll(entry.getValue().getAsJsonArray().asList()))
                        throw new IllegalArgumentException("OUT_OF_SCOPE paths");
                } else if (restricted.has(key) && !entry.getValue().equals(restricted.get(key)))
                    throw new IllegalArgumentException("OUT_OF_SCOPE "+key);
                restricted.add(key,entry.getValue());
            }
            if (!restricted.isEmpty() && !restricted.equals(state.get("delegation"))) {
                state.add("delegation",restricted);
                event("delegation",restricted);
            }
        }
        void bindPatch(JsonObject grant) {
            var restriction=state.getAsJsonObject("delegation");
            if (restriction!=null) for (var item:restriction.entrySet()) {
                if ("paths".equals(item.getKey())) {
                    if (!item.getValue().getAsJsonArray().asList().containsAll(grant.getAsJsonArray("paths").asList()))
                        throw new IllegalArgumentException("OUT_OF_SCOPE paths");
                } else if (!item.getValue().equals(grant.get(item.getKey())))
                    throw new IllegalArgumentException("OUT_OF_SCOPE "+item.getKey());
            }
            // The first delegation is the maximum authority for later attempts in this commission.
            var prior=state.getAsJsonObject("patchGrant");
            if (prior!=null) {
                for (var key:List.of("actor","rootJobId","baseRevision","candidateId","specId","role"))
                    if (!Objects.equals(value(prior,key),value(grant,key)))
                        throw new IllegalArgumentException("OUT_OF_SCOPE "+key);
                if (!prior.getAsJsonArray("paths").asList().containsAll(grant.getAsJsonArray("paths").asList()))
                    throw new IllegalArgumentException("OUT_OF_SCOPE paths");
            } else {
                state.add("patchGrant",grant.deepCopy());
                event("patch_grant",grant);
            }
        }
        void transition(String next) {
            if (next.equals(status())) return;
            state.addProperty("status",next);
            event("state",obj("status",next));
        }
        void update(WorkBudget.Progress progress) {
            state.add("budget",Json.GSON.toJsonTree(progress));
            modified=true;
        }
        void begin(String operation,JsonObject args,long started,WorkBudget.Progress progress) throws IOException {
            if (Set.of("design_repair_preview","design_repair","design_patch_preview","design_patch").contains(operation)) delegated(args);
            int n=attempt()+1;
            if (n==1) state.addProperty("startedEpochMs",started);
            state.addProperty("attempt",n);
            state.addProperty("operation",operation);
            state.addProperty("pid",ProcessHandle.current().pid());
            state.addProperty("owner",Jobs.PROCESS_ID);
            state.addProperty("processStarted",ProcessHandle.current().info().startInstant().map(t->t.toEpochMilli()).orElse(-1L));
            state.remove("endedEpochMs");
            state.remove("unfinished");
            state.remove("stopReason");
            state.remove("outcome");
            var request=obj("operation",operation,"args",args,"cwd",Path.of("").toAbsolutePath().toString(),
                    "startedEpochMs",started,"completedFrom",completed(),"budget",progress);
            Path owner=project(args,Path.of(""));
            if (owner!=null) request.addProperty("projectRoot",owner.toString());
            write("request-"+n+".json",request);
            update(progress);
            transition("QUEUED");
            event("request",obj("operation",operation,"used",progress.used(),"allocated",progress.allocated(),
                    "remaining",progress.remaining(),"meteringVersion",progress.meteringVersion()));
        }
        void retain(JsonObject item) throws IOException {
            int index=completed();
            write("completed-"+index+".json",item);
            state.addProperty("completedCount",index+1);
            event("retained",obj("index",index));
        }
        void pending(JsonArray items) throws IOException {
            if (!state.has("unfinished") && !items.isEmpty() &&
                    Set.of("sim_run","sim_batch").contains(value(state,"operation"))) {
                var members=new JsonArray();
                for (var item:items) {
                    var member=new JsonObject();
                    if (item.isJsonObject()) for (var key:List.of("member","role","test","specId","planId","groupRunId","caseIndex","baseSpecId"))
                        if (item.getAsJsonObject().has(key)) member.add(key,item.getAsJsonObject().get(key));
                    members.add(member);
                }
                write("plan-"+attempt()+".json",obj("attempt",attempt(),"members",members));
            }
            state.add("unfinished",items);
            modified=true;
        }
        void finish(String status,JsonObject output,JsonObject error,String reason) throws IOException {
            finish(status,output,error,reason,-1);
        }
        void finish(String status,JsonObject output,JsonObject error,String reason,long elapsedNanos) throws IOException {
            var record=obj("attempt",attempt(),"status",status,"operation",state.get("operation"),
                    "budget",budget(),"endedEpochMs",System.currentTimeMillis(),"completedTo",completed());
            if (elapsedNanos>=0) record.addProperty("elapsedNanos",elapsedNanos);
            if (output!=null) {
                record.add("result",output);
                if (output.has("status")) state.add("outcome",output.get("status"));
            }
            if (error!=null) record.add("error",error);
            if (reason!=null) {
                state.addProperty("stopReason",reason);
                record.addProperty("stopReason",reason);
            }
            if (state.has("unfinished")) record.add("unfinished",state.get("unfinished"));
            state.add("endedEpochMs",record.get("endedEpochMs"));
            write("result-"+attempt()+".json",record);
            event("balance",obj("used",budget().get("used"),"allocated",budget().get("allocated"),
                    "remaining",budget().get("remaining"),"action",budget().get("action"),"reason",reason));
            transition(status);
        }
        JsonObject summary() {
            var result=state.deepCopy();
            for (String key:List.of("pid","owner","processStarted","eventBytes")) result.remove(key);
            if (orphan()) result.addProperty("status","INTERRUPTED");
            result.addProperty("done",!active() || result.get("status").getAsString().equals("INTERRUPTED"));
            long start=state.get("startedEpochMs").getAsLong();
            long end=state.has("endedEpochMs")?state.get("endedEpochMs").getAsLong():System.currentTimeMillis();
            result.addProperty("elapsedMs",Math.max(end-start,0));
            long deadline=budget().getAsJsonObject("limits").get("deadlineEpochMs").getAsLong();
            if (deadline!=0) result.addProperty("remainingMs",Math.max(deadline-end,0));
            result.addProperty("jobsDir",dir.getParent().toString());
            return result;
        }
        JsonObject events(int after,int limit) throws IOException {
            if (limit<=0) throw new IllegalArgumentException("INVALID_PAGE limit must be positive");
            if (after<0 || after>eventCount()) throw new IllegalArgumentException("Invalid job event cursor "+after);
            var page=new JsonArray();
            if (after<eventCount()) try (var rows=Files.newBufferedReader(dir.resolve("events.jsonl"))) {
                for (int n=1;n<=eventCount() && page.size()<limit;n++) {
                    String row=rows.readLine();
                    if (row==null) throw new EOFException("Missing event "+n);
                    if (n>after) page.add(JsonParser.parseString(row));
                }
            }
            var result=summary();
            result.add("events",page);
            result.addProperty("next",after+page.size());
            result.addProperty("hasMore",after+page.size()<eventCount());
            return result;
        }
        JsonObject result() throws IOException {
            var result=summary();
            result.add("commission",publicRequest(1));
            var items=new JsonArray();
            for(int i=0;i<completed();i++) {
                var row=Json.read(dir.resolve("completed-"+i+".json"));
                row.remove("reportVersion");
                items.add(row);
            }
            result.add("completed",items);
            var attempts=new JsonArray();
            for (int i=1;i<=attempt();i++) {
                var request=publicRequest(i);
                var file=dir.resolve("result-"+i+".json");
                if (Files.isRegularFile(file)) {
                    var outcome=Json.read(file);
                    for (String key:List.of("status","budget","endedEpochMs","stopReason","unfinished"))
                        if (outcome.has(key)) request.add(key,outcome.get(key));
                    request.addProperty("record",file.toString());
                    if (i==attempt()) for (String key:List.of("result","error"))
                        if (outcome.has(key)) result.add(key,outcome.get(key));
                } else request.addProperty("status",i==attempt()?result.get("status").getAsString():"INTERRUPTED");
                attempts.add(request);
            }
            result.add("attempts",attempts);
            return result;
        }
    }
}
