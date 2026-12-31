package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.BlueprintIO;
import dev.rsl.core.Json;
import dev.rsl.core.ObservationArchive;
import dev.rsl.core.Semantics;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.str;

/** Immutable ledger selection. Read the small published reports after releasing the job lock. */
public record JobSummary(Path directory, Path project, JsonObject root, int attempt, JsonObject request) {
    private record Range(int from,int size) {}
    private record Window(int size,int planned,boolean finished,String prefix,String version,String snapshot) {
        // No result file exists yet. Bind the small, already public attempt view to the
        // same version as the sealed prefix so another client can continue the page.
        Window capture(JsonObject job,JsonObject pending) {
            String data=Base64.getUrlEncoder().withoutPadding().encodeToString(
                    Json.GSON.toJson(obj("job",job,"pending",pending)).getBytes(StandardCharsets.UTF_8));
            return new Window(size,planned,false,prefix+data+".",null,data);
        }
        JsonObject captured() {
            try {
                byte[] data=Base64.getUrlDecoder().decode(snapshot);
                return JsonParser.parseString(new String(data,StandardCharsets.UTF_8)).getAsJsonObject();
            } catch (IllegalArgumentException | JsonParseException | IllegalStateException malformed) {
                throw invalid(true);
            }
        }
    }
    private record Member(JsonObject head,JsonObject report,Path file) {}

    /** Keep only the last sealed selection for this client. Never cache a balance,
     * an in-flight attempt, or a report from an older ledger without a version. */
    public static final class Cache {
        private volatile Saved latest;
    }
    private record Saved(String scope,JsonObject header,List<JsonObject> heads,Map<Path,String> files) {
        boolean unchanged() throws IOException {
            for (var item:files.entrySet())
                if (!item.getValue().equals(RunIndex.stamp(item.getKey()))) return false;
            return true;
        }
    }
    private static final class Source {
        final JsonArray versions=new JsonArray();
        final Map<Path,String> files=new LinkedHashMap<>();
        final Map<String,Long> oldSettlements=new HashMap<>();
        final Set<String> allocations=new HashSet<>();
        boolean reusable;
        long reportBytes;
        Source(boolean reusable) { this.reusable=reusable; }
        void track(Path path) throws IOException {
            if (reusable) files.put(path,RunIndex.stamp(path));
        }
        JsonObject read(Path file) throws IOException {
            track(file);
            if ("report.json".equals(file.getFileName().toString())) reportBytes+=Files.size(file);
            return Json.read(file);
        }
    }

    public static int number(JsonObject args,String key,int fallback,int minimum) {
        if (!args.has(key)) return fallback;
        var value=args.get(key);
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) try {
            int n=value.getAsBigDecimal().intValueExact();
            if (n>=minimum) return n;
        } catch (ArithmeticException ignored) {}
        throw new IllegalArgumentException("INVALID_PAGE "+key+" 必须是大于等于 "+minimum+" 的整数");
    }
    private static JsonObject pick(JsonObject source,String... keys) {
        var row=new JsonObject();
        if (source!=null) for (var key:keys) if (source.has(key)) row.add(key,source.get(key));
        return row;
    }
    private static JsonArray rows(JsonObject source,String key) {
        return source.has(key) && source.get(key).isJsonArray()?source.getAsJsonArray(key):new JsonArray();
    }
    private static boolean yes(JsonObject source,String key) {
        return source.has(key) && !source.get(key).isJsonNull() && source.get(key).getAsBoolean();
    }
    private static String stamp(Object value) {
        return UUID.nameUUIDFromBytes(Json.GSON.toJson(value).getBytes(StandardCharsets.UTF_8)).toString();
    }
    private static IllegalArgumentException invalid(boolean page) {
        return new IllegalArgumentException(page?"STALE_PAGE 记录范围已改变，请从第一页刷新":
                "ATTEMPT_UNAVAILABLE 无法从提交记录与封存原件核实这次仿真，请直接查询成员报告");
    }
    private static IllegalArgumentException mismatch() {
        return new IllegalArgumentException("REFERENCE_MISMATCH 请使用原工程、任务、提交序号和分页条件");
    }
    private static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("Inconsistent simulation receipt");
    }

    private Range range(JsonObject record,Source source) throws IOException {
        int total=root.get("completedCount").getAsInt();
        if (request.has("completedFrom")) {
            int first=request.get("completedFrom").getAsInt();
            int end=record.has("completedTo")?record.get("completedTo").getAsInt():total;
            require(first>=0 && first<=end && end<=total && (record.has("completedTo") || attempt==root.get("attempt").getAsInt()));
            return new Range(first,end-first);
        }
        // v1.2 stored only the root count. The committed retained events identify each
        // attempt, including interrupted attempts absent from result.completed.
        int first=0,size=0,count=0;
        boolean found=false;
        try (var events=Files.newBufferedReader(directory.resolve("events.jsonl"))) {
            for (int seq=1;seq<=root.get("eventCount").getAsInt();seq++) {
                var line=events.readLine();
                require(line!=null);
                var row=JsonParser.parseString(line).getAsJsonObject();
                require(row.get("seq").getAsInt()==seq);
                var data=row.getAsJsonObject("data");
                int n=row.get("attempt").getAsInt();
                if ("request".equals(str(row,"kind","")) && n==attempt) {
                    require(!found && request.get("operation").equals(data.get("operation")));
                    found=true;
                }
                if (n==attempt && "progress".equals(str(row,"kind","")) && "settled".equals(str(data,"event",""))) {
                    var allocation=data.getAsJsonObject("allocation");
                    if (allocation!=null && "SIMULATION".equals(str(allocation,"kind",""))) {
                        String id=allocation.get("id").getAsString();
                        long actual=data.get("actual").getAsLong();
                        var previous=source.oldSettlements.put(id,actual);
                        require(previous==null || previous==actual);
                    }
                }
                if (!"retained".equals(str(row,"kind",""))) continue;
                require(data.get("index").getAsInt()==count++);
                if (n<attempt) first++;
                if (n==attempt) { require(found && first+size==count-1); size++; }
            }
        }
        require(found && count==total);
        return new Range(first,size);
    }

    private Window window(JsonObject args,String scope,int limit,int offset,int size,int planned,boolean finished) {
        String prefix="J1."+scope+".";
        if (!args.has("pageRef")) {
            if (offset!=0) throw new IllegalArgumentException("INVALID_PAGE 续页需要 pageRef 与 attempt");
            return new Window(size,planned,finished,prefix+size+"."+planned+"."+(finished?1:0)+".",null,null);
        }
        if (!args.has("attempt") || !args.get("pageRef").isJsonPrimitive()) throw mismatch();
        String token=args.get("pageRef").getAsString();
        if (!token.startsWith(prefix)) throw mismatch();
        String[] parts=token.substring(prefix.length()).split("\\.",-1);
        if (parts.length!=4 && parts.length!=5) throw mismatch();
        try {
            int count=Integer.parseInt(parts[0]),expected=Integer.parseInt(parts[1]);
            boolean closed="1".equals(parts[2]);
            if (closed ? parts.length!=4 : !"0".equals(parts[2])) throw mismatch();
            if (count<0 || count>size || expected<count || expected!=planned ||
                    closed && (!finished || size!=count)) throw invalid(true);
            if (offset<0 || offset>=count && offset!=0 || offset%limit!=0)
                throw new IllegalArgumentException("INVALID_PAGE 请用 next 作为 offset");
            String snapshot=parts.length==5?parts[3]:null;
            String bound=prefix+count+"."+expected+"."+parts[2]+"."+(snapshot==null?"":snapshot+".");
            return new Window(count,expected,closed,bound,parts[parts.length-1],snapshot);
        } catch (NumberFormatException e) { throw mismatch(); }
    }

    private JsonObject rootView() {
        var view=pick(root,"jobId","attempt","startedEpochMs","endedEpochMs","elapsedMs","completedCount","meteringVersion");
        view.add("asOfEpochMs",root.get("asOfEpochMs"));
        if (yes(root,"done") && !root.has("endedEpochMs")) {
            view.remove("elapsedMs");
            view.addProperty("elapsedUnavailable","中断前没有记录结束时间");
        }
        var budget=root.getAsJsonObject("budget");
        var balance=pick(budget,"used","allocated","remaining","limits","counts");
        balance.addProperty("outstanding",budget.has("reservations")?budget.getAsJsonObject("reservations").size():0);
        view.add("budget",balance);
        return view;
    }
    private JsonObject jobView(JsonObject record,JsonObject output,int count,boolean finished) {
        var state=finished?record:root;
        long start=request.get("startedEpochMs").getAsLong();
        var job=pick(state,"status","endedEpochMs","stopReason");
        job.addProperty("startedEpochMs",start);
        job.add("asOfEpochMs",finished?record.get("endedEpochMs"):root.get("asOfEpochMs"));
        job.addProperty("done",finished || yes(root,"done"));
        job.addProperty("completedCount",count);
        if (output.has("status")) job.add("outcome",output.get("status"));
        if (record.has("elapsedNanos")) {
            job.addProperty("elapsedMs",record.get("elapsedNanos").getAsLong()/1_000_000.0);
            job.addProperty("elapsedClock","monotonic");
        } else if (state.has("endedEpochMs") || !yes(root,"done")) {
            long end=(state.has("endedEpochMs")?state.get("endedEpochMs"):root.get("asOfEpochMs")).getAsLong();
            job.addProperty("elapsedMs",Math.max(0,end-start));
            job.addProperty("elapsedClock","epoch");
        } else job.addProperty("elapsedUnavailable","中断前没有记录结束时间");
        if (record.has("error")) job.add("error",pick(record.getAsJsonObject("error"),"code","message","stage","responsibility"));
        else if (output.has("code")) job.add("error",pick(output,"code","message","stage","responsibility"));
        var before=request.getAsJsonObject("budget");
        var after=state.getAsJsonObject("budget");
        if (before!=null && after!=null) {
            job.addProperty("used",after.get("used").getAsLong()-before.get("used").getAsLong());
            job.addProperty("simulationTicks",ticks(after)-ticks(before));
            var holds=after.has("reservations")?after.getAsJsonObject("reservations"):new JsonObject();
            job.addProperty("outstanding",holds.size());
            if (!holds.isEmpty()) {
                job.addProperty("accountingStatus",yes(job,"done")?"PENDING_ACCOUNTING":"RESERVED");
                job.add("firstReservation",pick(holds.entrySet().iterator().next().getValue().getAsJsonObject(),
                        "id","kind","amount","attempt","runId","trialIndex"));
            }
        }
        return job;
    }
    private static long ticks(JsonObject budget) {
        var counts=budget.getAsJsonObject("counts");
        return counts!=null && counts.has("SIMULATION")?counts.get("SIMULATION").getAsLong():0;
    }
    private Path resolve(String name) {
        Path path=Path.of(name);
        return (path.isAbsolute()?path:Path.of(request.get("cwd").getAsString()).resolve(path)).normalize();
    }

    // The compact native bill carries the original reservation, including the ordered trial list.
    // Older jobs have one settlement per member and no per-trial allocation array.
    private static void allocations(Path dir,JsonObject receipt,JsonObject report,Source source) throws IOException {
        if (!receipt.has("attempt") && !receipt.has("allocations")) return;
        var reservations=rows(receipt,"allocations");
        var bill=source.read(dir.resolve("tick-usage.json"));
        var usage=rows(bill,"tickUsage");
        require(!reservations.isEmpty() && reservations.size()==usage.size() && receipt.equals(bill.get("receipt"))
                && receipt.get("reservedGt").equals(bill.get("maxGt")) && report.get("advancedGt").equals(bill.get("advancedGt")));
        long reserved=0,advanced=0;
        for (int i=0;i<reservations.size();i++) {
            var hold=reservations.get(i).getAsJsonObject();
            var trial=usage.get(i).getAsJsonObject();
            String id=str(hold,"allocation","");
            require(!id.isBlank() && source.allocations.add(id)
                    && (i!=0 || hold.get("allocation").equals(receipt.get("allocation")))
                    && hold.get("trialIndex").getAsBigDecimal().intValueExact()==i
                    && !str(hold,"trial","").isBlank() && hold.get("trial").equals(trial.get("trial")) && yes(trial,"complete"));
            long planned=hold.get("reservedGt").getAsBigDecimal().longValueExact();
            long actual=trial.get("advancedGt").getAsBigDecimal().longValueExact();
            require(actual>=0 && actual<=planned);
            reserved=Math.addExact(reserved,planned);
            advanced=Math.addExact(advanced,actual);
        }
        require(reserved==receipt.get("reservedGt").getAsBigDecimal().longValueExact()
                && advanced==report.get("advancedGt").getAsBigDecimal().longValueExact());
    }

    private Member member(int index,int ordinal,boolean batch,Source source) throws IOException {
        var entry=source.read(directory.resolve("completed-"+index+".json"));
        source.reusable&=entry.has("reportVersion");
        require(entry.has("report") && entry.has("runId"));
        Path file=resolve(entry.get("report").getAsString());
        var dir=file.getParent();
        require("report.json".equals(file.getFileName().toString()) && dir.getFileName().toString().equals(str(entry,"runId","")));
        var inputs=request.getAsJsonObject("args");
        if (project!=null || inputs.has("results")) {
            Path runs=inputs.has("results")?resolve(inputs.get("results").getAsString()):project.resolve("out/runs");
            require(Files.isSameFile(runs,dir.toRealPath().getParent()));
        }
        var report=source.read(file);
        for (var path:RunIndex.inputs(dir,report)) source.track(path);
        for (var key:List.of("runId","specId","planId","test","role","profileId","semanticRevision"))
            require(!str(report,key,"").isBlank());
        require(!entry.has("attempt") || entry.get("attempt").getAsInt()==attempt);
        require(!entry.has("reportVersion") || stamp(report).equals(str(entry,"reportVersion","")));
        for (String key:List.of("planId","test","role","member","profileId","groupRunId","advancedGt","reservedGt",
                "semanticRevision","attempt","caseIndex","baseSpecId"))
            if (entry.has(key)) require(entry.get(key).equals(report.get(key)));
        require(root.get("jobId").equals(report.get("rootJobId")) && entry.get("runId").equals(report.get("runId"))
                && entry.get("specId").equals(report.get("specId")) && Objects.equals(entry.get("status"),report.get("status")));
        var candidate=report.has("fixtureId")?report.get("fixtureId"):report.get("candidateId");
        require(candidate!=null && candidate.equals(entry.has("fixtureId")?entry.get("fixtureId"):entry.get("candidateId")));
        var receipt=source.read(dir.resolve("reservation.json"));
        require(!receipt.has("attempt") || receipt.get("attempt").getAsInt()==attempt);
        if (!request.has("completedFrom"))
            require(Objects.equals(source.oldSettlements.get(str(receipt,"allocation","")),report.get("advancedGt").getAsLong()));
        for (String key:List.of("runId","specId","planId","rootJobId","member","role","groupRunId","specRevision","reservedGt",
                "attempt","caseIndex","baseSpecId"))
            require(Objects.equals(receipt.get(key),report.get(key)));
        require(candidate.equals(receipt.has("fixtureId")?receipt.get("fixtureId"):receipt.get("candidateId"))
                && (batch || report.get("member").getAsInt()==ordinal));
        allocations(dir,receipt,report,source);
        String revision=Semantics.revision(report);
        require(Semantics.supported(revision));
        JsonObject head;
        try (var scope=Semantics.use(revision)) {
            var physical=BlueprintIO.readManifest(dir.resolve("candidate.rsbp"));
            require(candidate.getAsString().equals(physical.candidateId()) && revision.equals(physical.semanticRevision()) &&
                    physical.profileId().equals(str(report,"profileId","")) && physical.designId().equals(str(report,"designId","")));
            require(report.get("runId").equals(source.read(dir.resolve("execution.json")).get("runId")));
            head=EvidenceView.head(project,file,report);
        }
        source.versions.add(head.remove("_archiveVersion"));
        head.addProperty("report",report.get("runId").getAsString());
        if (entry.has("elapsedMs")) head.add("elapsedMs",entry.get("elapsedMs"));
        if (batch) {
            var branch=report.getAsJsonObject("branch");
            require(branch!=null && "batch".equals(str(branch,"mode","")) && branch.has("baseSpecId"));
            require(!branch.has("caseIndex") || branch.get("caseIndex").getAsInt()==ordinal);
            require(!report.has("caseIndex") || report.get("caseIndex").equals(branch.get("caseIndex")));
            require(!report.has("baseSpecId") || report.get("baseSpecId").equals(branch.get("baseSpecId")));
            var cases=rows(inputs,"cases");
            if (!cases.isEmpty()) require(cases.get(ordinal).equals(branch.get("case")));
            head.addProperty("caseIndex",ordinal);
            head.add("baseSpecId",branch.get("baseSpecId"));
        }
        head.addProperty("uncovered",rows(report,"uncovered").size());
        head.addProperty("unexecuted",rows(report,"unexecuted").size());
        head.addProperty("complete",(!report.has("complete") || yes(report,"complete")) && rows(report,"unexecuted").isEmpty());
        head.addProperty("measurementOnly",yes(report,"measurementOnly"));
        if (report.has("advancedGt")) head.add("advancedGt",report.get("advancedGt"));
        if (yes(report,"measurementOnly")) metricPreview(head,report);
        source.versions.add(stamp(entry));
        source.versions.add(stamp(receipt));
        source.versions.add(RunIndex.stamp(dir.resolve("execution.json")));
        for (String name:List.of("report.json","scenario.json","profile.json","acceptance.json"))
            require(Files.isRegularFile(dir.resolve(name),LinkOption.NOFOLLOW_LINKS));
        require(Files.isRegularFile(ObservationArchive.originalFile(dir),LinkOption.NOFOLLOW_LINKS));
        return new Member(head,report,file);
    }
    private static void metricPreview(JsonObject head,JsonObject report) {
        var metrics=rows(report,"metrics");
        var preview=new JsonArray();
        for (var item:metrics) {
            if (preview.size()==3) break;
            var metric=item.getAsJsonObject();
            var summary=pick(metric,"name","trial","gt","phase","unit","status");
            for (var key:List.of("value","actual","lower","upper","minimum","maximum"))
                if (metric.has(key) && metric.get(key).isJsonPrimitive()) summary.add(key,metric.get(key));
            preview.add(summary);
        }
        head.add("metrics",preview);
        head.addProperty("metricCount",metrics.size());
        if (preview.size()<metrics.size()) head.addProperty("metricSection","metrics");
    }

    private static void compare(JsonObject report,JsonObject embedded) throws IOException {
        for (var field:report.entrySet()) {
            // The coordinator may mark a task cancelled after it has sealed the last report.
            if ("status".equals(field.getKey()) &&
                    Set.of("CANCELLED","BUDGET_EXHAUSTED","INTERRUPTED").contains(str(embedded,"status",""))) continue;
            require(field.getValue().equals(embedded.get(field.getKey())));
        }
        if (!report.has("status")) require(yes(report,"measurementOnly") || "MEASURE".equals(str(report,"kind","")));
    }

    private JsonObject rule(List<Member> members,Window window,JsonObject output,JsonObject result,Source source) throws IOException {
        var first=members.getFirst();
        var groupId=first.report.get("groupRunId");
        result.add("specId",first.report.get("specId"));
        if (groupId==null) {
            require(window.size==1 && window.planned==1);
            if (output.has("report")) compare(first.report,output);
            return obj("member",0);
        }
        result.add("groupRunId",groupId);
        require(groupId.getAsString().matches("[a-zA-Z0-9_-]+"));
        Path group=first.file.getParent().resolveSibling(groupId.getAsString());
        var manifest=source.read(group.resolve("acceptance.json"));
        var specs=manifest.getAsJsonArray("members");
        require(manifest.get("specId").equals(first.report.get("specId")) && specs.size()==window.planned);
        var rule=manifest.getAsJsonObject("rule");
        source.versions.add(stamp(manifest));
        for (int i=0;i<members.size();i++) {
            var report=members.get(i).report;
            require(groupId.equals(report.get("groupRunId")) && first.report.get("specId").equals(report.get("specId"))
                    && first.report.get("semanticRevision").equals(report.get("semanticRevision"))
                    && specs.get(i).getAsJsonObject().get("role").equals(report.get("role"))
                    && specs.get(i).getAsJsonObject().getAsJsonObject("scenario").get("name").equals(report.get("test")));
        }
        if (window.finished && output.has("members")) {
            var saved=source.read(group.resolve("report.json"));
            require(groupId.equals(saved.get("groupRunId")) && groupId.equals(saved.get("runId")) &&
                    root.get("jobId").equals(saved.get("rootJobId")) && rule.equals(saved.get("rule"))
                    && manifest.get("specId").equals(saved.get("specId")) && rows(saved,"members").size()==window.size);
            compare(saved,output);
            for (int i=0;i<members.size();i++)
                compare(members.get(i).report,saved.getAsJsonArray("members").get(i).getAsJsonObject());
            result.add("report",groupId);
            source.versions.add(stamp(saved));
        }
        return rule;
    }

    private void aggregate(JsonObject result,List<Member> members,Window window,boolean batch,
                           JsonObject output,JsonObject pending,Source source) throws IOException {
        int remaining=window.planned-window.size;
        result.addProperty("plannedCount",window.planned);
        result.addProperty("sealedCount",window.size);
        result.addProperty("unfinishedCount",remaining);
        var statuses=new ArrayList<String>();
        JsonObject problem=null;
        boolean measure=!members.isEmpty() && remaining==0;
        for (var member:members) {
            statuses.add(str(member.report,"status","MEASURE"));
            measure&=yes(member.report,"measurementOnly");
        }
        boolean complete=remaining==0 && !members.isEmpty() && window.finished;
        String verdict=null;
        var required=new BitSet();
        if (batch) {
            var base=members.isEmpty()?pending.get("baseSpecId"):members.getFirst().head.get("baseSpecId");
            if (output.has("baseSpecId")) {
                require(base==null || base.equals(output.get("baseSpecId")));
                base=output.get("baseSpecId");
            }
            if (base!=null) result.add("baseSpecId",base);
            if (output.has("batchElapsedMs")) result.add("batchElapsedMs",output.get("batchElapsedMs"));
            var cases=rows(output,"completed");
            if (output.has("completed")) require(cases.size()>=window.size);
            for (int i=0;i<members.size();i++) {
                var member=members.get(i);
                require(member.head.get("baseSpecId").equals(base));
                if (output.has("completed")) {
                    var item=cases.get(i).getAsJsonObject();
                    for (var key:List.of("runId","status","specId")) require(Objects.equals(member.report.get(key),item.get(key)));
                }
            }
            required.set(0,window.size);
        } else if (!members.isEmpty()) {
            var rule=rule(members,window,output,result,source);
            if (result.has("groupRunId") && !result.has("report")) complete=false;
            while (statuses.size()<window.planned) statuses.add("INCONCLUSIVE");
            boolean modern=members.stream().anyMatch(m->m.report.has("timingSemantics"));
            Acceptance.required(rule,statuses,required);
            String known=Acceptance.verdict(rule,statuses,modern);
            if (complete && output.has("members") && !Set.of("CANCELLED","INTERRUPTED","BUDGET_EXHAUSTED").contains(str(output,"status","")))
                require(known.equals(str(output,"status","MEASURE")));
            if (!known.equals("MEASURE") && (complete || Set.of("ERROR","FAIL").contains(known))) verdict=known;
        }
        // A passing alternative discharges the other branches of that any-node.
        for(int i=0;i<members.size();i++) {
            var member=members.get(i);
            var issue=member.head.getAsJsonObject("firstProblem");
            member.head.remove("firstProblem");
            if (required.get(i) && issue!=null && (problem==null || issue.get("priority").getAsInt()<problem.get("priority").getAsInt())) {
                problem=issue.deepCopy();
                for (String key:List.of("runId","report","role","caseIndex","member"))
                    if (member.head.has(key)) problem.add(key,member.head.get(key));
            }
        }
        int uncovered=0,unexecuted=remaining;
        for (int i=0;i<members.size();i++) if (required.get(i)) {
            var head=members.get(i).head;
            uncovered+=head.get("uncovered").getAsInt();
            unexecuted+=head.get("unexecuted").getAsInt();
            complete&=yes(head,"complete");
            if (problem==null && result.has("groupRunId")) {
                for (String kind:List.of("uncovered","unexecuted")) {
                    var gaps=rows(members.get(i).report,kind);
                    if (gaps.isEmpty()) continue;
                    problem=pick(result,"groupRunId","specId");
                    problem.addProperty("code",kind.equals("uncovered")?"GROUP_UNCOVERED":"GROUP_INCOMPLETE");
                    problem.addProperty("member",i);
                    problem.addProperty("basis",kind+"[0]");
                    if (gaps.get(0).isJsonObject()) problem.add("requirement",pick(gaps.get(0).getAsJsonObject(),
                            "tag","trial","code","reason","phase","minimum","triggered","obligationId","requirementId"));
                    break;
                }
            }
        }
        if (!complete && "PASS".equals(verdict)) verdict=null;
        result.addProperty("complete",complete);
        result.addProperty("measurementOnly",measure);
        result.addProperty("uncovered",uncovered);
        result.addProperty("unexecuted",unexecuted);
        result.addProperty("verdict",verdict);
        if (verdict==null) result.addProperty("verdictReason",batch?"BATCH_CASES_ONLY":
                result.getAsJsonObject("job").has("error")?"EXECUTION_ERROR":!complete?"INCOMPLETE":
                        measure?"MEASUREMENT_ONLY":"NO_VERDICT");
        if (remaining>0) {
            if (batch && !pending.has("caseIndex")) pending.addProperty("caseIndex",window.size);
            result.add("firstUnfinished",pending);
            if (!batch) for (String key:List.of("groupRunId","specId"))
                if (pending.has(key) && !result.has(key)) result.add(key,pending.get(key));
            if (problem==null && result.has("groupRunId")) {
                problem=pick(result,"groupRunId","specId");
                problem.addProperty("code","GROUP_INCOMPLETE");
                if (pending.has("member")) problem.add("member",pending.get("member"));
            }
        }
        if (problem!=null) result.add("firstProblem",problem);
    }

    private JsonObject page(JsonObject header,List<JsonObject> heads,int offset,int limit,long reportBytes,boolean hit) {
        var result=header.deepCopy();
        var page=new JsonArray();
        int end=(int)Math.min((long)offset+limit,heads.size());
        for (int i=offset;i<end;i++) page.add(heads.get(i).deepCopy());
        result.add("root",rootView());
        result.add("members",page);
        result.addProperty("offset",offset);
        result.addProperty("limit",limit);
        result.addProperty("total",heads.size());
        result.addProperty("returned",page.size());
        result.add("next",end<heads.size()?new JsonPrimitive(end):JsonNull.INSTANCE);
        result.add("access",obj("source","REPORT","cacheHit",hit,"fullDecodes",0,"observationBytes",0,"reportBytes",reportBytes));
        return result;
    }

    /** A logical submission has no simulation members and cannot mint a native evidence reference. */
    public JsonObject preview(JsonObject args) throws IOException {
        String view=str(args,"view","");
        boolean circuit="circuit".equals(view);
        String operation=circuit?"circuit_preview":"logic_preview";
        String entries=circuit?"checks":"checkpoints";
        for(String key:args.keySet()) if (!Set.of("jobId","project","rootJobId","jobsDir","view","attempt",
                "offset","limit","pageRef").contains(key))
            throw new IllegalArgumentException("INVALID_SELECTOR "+view+" 不接受 "+key);
        if (!operation.equals(str(request,"operation","")))
            throw new IllegalArgumentException(circuit?"NOT_CIRCUIT_PREVIEW 选中的提交不是电路预检":"NOT_LOGIC_PREVIEW 选中的提交不是逻辑预演");
        int offset=number(args,"offset",0,0),limit=number(args,"limit",20,1);
        if(args.has("pageRef") && !args.has("attempt"))
            throw new IllegalArgumentException("REFERENCE_MISMATCH 预演续页需传回首页的 attempt、pageRef 和相同的 limit，offset 使用上一页的 next");
        var out=obj("view",view,"viewVersion",1,"kind",view,"jobId",root.get("jobId"),
                "rootJobId",root.get("jobId"),"attempt",attempt,"complete",false);
        out.add("verdict",JsonNull.INSTANCE);
        boolean finished=attempt<root.get("attempt").getAsInt() || root.has("endedEpochMs");
        if (!finished) {
            if (args.has("pageRef") || offset!=0) throw mismatch();
            out.add("job",pick(root,"status","done"));
            return out;
        }
        Path file=directory.resolve("result-"+attempt+".json");
        if (!Files.isRegularFile(file)) throw invalid(args.has("pageRef"));
        var record=Json.read(file);
        if (number(record,"attempt",0,1)!=attempt || !operation.equals(str(record,"operation","")))
            throw invalid(args.has("pageRef"));
        var result=record.has("result")?record.getAsJsonObject("result"):new JsonObject();
        if (!result.has("rootJobId") || !root.get("jobId").equals(result.get("rootJobId")) ||
                number(result,"attempt",0,1)!=attempt) throw invalid(args.has("pageRef"));
        out.add("job",obj("status",record.get("status"),"done",true));
        for (var e:result.entrySet()) if (!Set.of(entries,"edges","drives","jobsDir","verdict","observations","reports").contains(e.getKey()))
            out.add(e.getKey(),e.getValue());
        if (record.has("error")) out.add("error",record.get("error"));
        var list=new JsonArray();
        list.addAll(rows(result,entries));
        if (circuit && result.has("reports") && !result.getAsJsonArray("reports").isEmpty()) {
            list.addAll(result.getAsJsonArray("reports"));
            list.asList().sort(Comparator.comparingInt(row->row.getAsJsonObject().get("checkIndex").getAsInt()));
        }
        int total=list.size();
        String token=stamp(obj("view",view,"version",1,"ledger",directory.toString(),
                "project",String.valueOf(project),"limit",limit,"request",request,"record",record.toString()));
        if (args.has("pageRef") ? !new JsonPrimitive(token).equals(args.get("pageRef"))
                : offset!=0) throw mismatch();
        int end=(int)Math.min((long)offset+limit,total);
        var page=new JsonArray();
        var reports=new JsonArray();
        for (int i=offset;i<end;i++) {
            var row=list.get(i);
            if (circuit && "report".equals(str(row.getAsJsonObject(),"mode",""))) reports.add(row);
            else page.add(row);
        }
        out.add(entries,page);
        if (circuit) out.add("reports",reports);
        out.addProperty("pageRef",token);
        out.addProperty("limit",limit);
        out.addProperty("offset",offset);
        out.addProperty("total",total);
        out.addProperty("returned",page.size()+reports.size());
        out.add("next",end<total?new JsonPrimitive(end):JsonNull.INSTANCE);
        return out;
    }

    public JsonObject read(JsonObject args,Cache cache) {
        for (String key:args.keySet()) if (!Set.of("jobId","rootJobId","project","jobsDir","view","attempt","offset","limit","pageRef","includeRequirements").contains(key)) {
            if (args.has("pageRef")) throw mismatch();
            throw new IllegalArgumentException("INVALID_SELECTOR summary 不接受 "+key);
        }
        String operation=str(request,"operation","");
        boolean batch=operation.equals("sim_batch");
        boolean requirements=yes(args,"includeRequirements");
        var result=obj("view","summary","viewVersion",requirements?2:1,"jobId",root.get("jobId"),"rootJobId",root.get("jobId"),
                "attempt",attempt,"operation",operation);
        if (!batch && !operation.equals("sim_run")) {
            if (args.has("pageRef")) throw mismatch();
            result.addProperty("status","ERROR");
            result.addProperty("code","NO_SIMULATION_SUMMARY");
            result.addProperty("message","本次提交为 "+operation+"，没有仿真摘要");
            return result;
        }
        try {
            int offset=number(args,"offset",0,0),limit=number(args,"limit",20,1);
            boolean finished=attempt<root.get("attempt").getAsInt() || root.has("endedEpochMs");
            String scope=stamp(obj("ledger",directory.toRealPath().toString(),"owner",Objects.toString(project,""),
                    "projectSelected",args.has("project"),"jobId",root.get("jobId"),"attempt",attempt,"limit",limit));
            if (requirements) scope=stamp(obj("scope",scope,"viewVersion",2,"includeRequirements",true));
            var cached=cache.latest;
            if (finished && cached!=null && scope.equals(cached.scope) &&
                    (!args.has("pageRef") || args.get("pageRef").equals(cached.header.get("pageRef"))) && cached.unchanged()) {
                window(args,scope,limit,offset,cached.heads.size(),cached.header.get("plannedCount").getAsInt(),true);
                return page(cached.header,cached.heads,offset,limit,0,true);
            }
            var source=new Source(finished && request.has("completedFrom"));
            source.track(directory.resolve("request-"+attempt+".json"));
            var record=finished?source.read(directory.resolve("result-"+attempt+".json")):new JsonObject();
            if (finished) require(record.get("attempt").getAsInt()==attempt && operation.equals(str(record,"operation","")));
            var output=record.has("result")?record.getAsJsonObject("result"):new JsonObject();
            require(!output.has("attempt") || output.get("attempt").getAsInt()==attempt);
            require(!output.has("rootJobId") || root.get("jobId").equals(output.get("rootJobId")));
            Range range=range(record,source);
            var planFile=directory.resolve("plan-"+attempt+".json");
            var plan=Files.isRegularFile(planFile)?source.read(planFile):new JsonObject();
            var schedule=rows(plan,"members");
            var unfinished=rows(finished?record:root,"unfinished");
            int planned=schedule.isEmpty()?range.size+unfinished.size():schedule.size();
            if (range.size==0 && unfinished.size()==1 && unfinished.get(0).isJsonObject()
                    && unfinished.get(0).getAsJsonObject().has("operation")) planned=0;
            if (batch && !rows(request.getAsJsonObject("args"),"cases").isEmpty())
                planned=rows(request.getAsJsonObject("args"),"cases").size();
            require(planned>=range.size);
            Window window=window(args,scope,limit,offset,range.size,planned,finished);
            var nextPending=schedule.size()>window.size?schedule.get(window.size):
                    unfinished.isEmpty() || range.size!=window.size?null:unfinished.get(0);
            var pending=pick(nextPending!=null && nextPending.isJsonObject()?nextPending.getAsJsonObject():null,
                    "specId","planId","member","test","role","caseIndex","baseSpecId","groupRunId");
            if (requirements) {
                var remaining=new JsonArray();
                for (int i=window.size;i<window.planned;i++) {
                    int index=i-range.size;
                    var item=i<schedule.size()?schedule.get(i):index>=0 && index<unfinished.size()?unfinished.get(index):null;
                    var row=pick(item!=null && item.isJsonObject()?item.getAsJsonObject():null,
                            "specId","planId","member","test","role","caseIndex","baseSpecId","groupRunId");
                    row.addProperty(batch?"caseIndex":"member",i);
                    remaining.add(row);
                }
                result.add("unfinishedMembers",remaining);
            }
            var job=jobView(record,output,range.size,finished);
            if (!window.finished) {
                var latest=pick(job,"status","done","completedCount","endedEpochMs");
                latest.addProperty("attempt",attempt);
                latest.add("asOfEpochMs",root.get("asOfEpochMs"));
                result.add("latestJob",latest);
                if (window.version==null) window=window.capture(job,pending);
                else if (window.snapshot!=null) {
                    var captured=window.captured();
                    job=captured.get("job").getAsJsonObject();
                    pending=captured.get("pending").getAsJsonObject();
                    require(job.get("completedCount").getAsInt()==window.size && job.has("asOfEpochMs")
                            && request.get("startedEpochMs").equals(job.get("startedEpochMs")));
                } else {
                    // Early J1 pages committed only to the sealed range, not a live balance.
                    job=obj("startedEpochMs",request.get("startedEpochMs"),"completedCount",window.size,
                            "status",null,"done",null,"snapshotUnavailable","旧分页未记录当时的状态、耗时和计费");
                }
            }
            result.add("job",job);
            var versions=source.versions;
            versions.add(window.prefix);
            versions.add(stamp(request));
            versions.add(stamp(plan));
            if (window.finished) versions.add(stamp(record));
            var members=new ArrayList<Member>();
            var runs=new HashSet<String>();
            for (int i=0;i<window.size;i++) {
                var member=member(range.from+i,i,batch,source);
                if (requirements) RequirementReview.head(member.head,member.report);
                require(runs.add(str(member.report,"runId","")));
                if (i<schedule.size()) for (var item:schedule.get(i).getAsJsonObject().entrySet())
                    require(item.getValue().equals(member.head.get(item.getKey())));
                members.add(member);
            }
            aggregate(result,members,window,batch,window.finished?output:new JsonObject(),pending,source);
            if (requirements) versions.add(result.get("unfinishedMembers"));
            var version=stamp(versions);
            if (window.version!=null && !window.version.equals(version)) throw invalid(true);
            result.addProperty("pageRef",window.prefix+version);
            var heads=members.stream().map(Member::head).toList();
            if (source.reusable && window.finished && !heads.isEmpty())
                cache.latest=new Saved(scope,result,heads,source.files);
            return page(result,heads,offset,limit,source.reportBytes,false);
        } catch (IOException | JsonParseException | NullPointerException | IndexOutOfBoundsException | IllegalStateException
                 | ArithmeticException | NumberFormatException ex) {
            throw invalid(args.has("pageRef"));
        }
    }
}
