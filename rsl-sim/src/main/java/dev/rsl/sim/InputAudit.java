package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.core.Scenario.Action;
import dev.rsl.core.Scenario.Trial;
import dev.rsl.sim.Judge.Status;

import java.util.*;

/** Reconstruct a new run's schedule from its own post samples. Never use a previous
 * request time, or the recorded decision itself, to decide what should have happened. */
public final class InputAudit {
    private InputAudit() {}

    @FunctionalInterface interface Findings {
        void record(Status status, String code, String message);
        default void injection(Status status,String code,String message,Action action,JsonObject reading,int index) {
            record(status,code,message);
        }
    }

    static boolean required(Scenario spec, JsonObject actual) {
        return spec.dependencies().has("inputPolicy") || actual.has("inputVersion");
    }

    private static JsonArray array(JsonObject row, String key) {
        return row.has(key) && row.get(key).isJsonArray() ? row.getAsJsonArray(key) : new JsonArray();
    }

    private static boolean matches(JsonObject row, String key, Object expected) {
        return Json.GSON.toJsonTree(expected).equals(row.get(key));
    }

    /** Only for an explicitly requested fixed-time diagnostic. Ordinary reruns keep the
     * original policy and calculate fresh times while the new candidate is running. */
    public static Scenario diagnosticSchedule(Blueprint bp, Scenario original, JsonObject observations) {
        if (!original.dependencies().has("inputPolicy")) return original;
        var deps = original.dependencies().deepCopy();
        var policies = deps.getAsJsonObject("inputPolicy").getAsJsonObject("trials");
        if (policies.entrySet().stream().noneMatch(e ->
                !array(e.getValue().getAsJsonObject(), "stateWaitChecks").isEmpty())) return original;
        original.requireCompatible(bp);
        if (!matches(observations, "candidateId", bp.candidateId()) || !matches(observations, "specId", original.specId())
                || !matches(observations, "planId", original.planId()))
            throw new IllegalArgumentException("FEEDBACK_TIMING 父运行与候选或原规格不符");
        var actual = array(observations, "trials");
        if (actual.size() != original.trials().size()) throw new IllegalArgumentException("MISSING_FEEDBACK 父试次不完整");
        var trials = new ArrayList<Trial>();
        for (var plan : original.trials()) {
            var row = actual.get(trials.size()).getAsJsonObject();
            if (!matches(row, "id", plan.id())) throw new IllegalArgumentException("MISSING_FEEDBACK " + plan.id());
            var resolved = resolve(bp, original, plan, row, observations, (status, code, message) -> {
                throw new IllegalStateException(code + " " + message);
            });
            trials.add(resolved);
            var policy = policies.getAsJsonObject(plan.id());
            if (!array(policy, "stateWaitChecks").isEmpty()) {
                policy.addProperty("mode", "diagnostic");
                policy.add("stateWaitChecks", new JsonArray());
                policy.remove("script");
            }
        }
        deps.remove("memberSpecId");
        deps.remove("memberIndex");
        deps.add("diagnosticTiming", Json.obj("baseSpecId", original.specId(), "runId", observations.get("runId")));
        return new Scenario(null, original.name(), original.target(), original.environment(), original.mounts(),
                original.conditions(), trials, deps).withDependencies(deps);
    }

    static Trial resolve(Blueprint bp, Scenario spec, Trial frozen, JsonObject actual, Findings findings) {
        return resolve(bp,spec,frozen,actual,new JsonObject(),findings);
    }
    static Trial resolve(Blueprint bp, Scenario spec, Trial frozen, JsonObject actual,JsonObject raw, Findings findings) {
        if (!required(spec, actual)) return frozen;
        if (TrialScript.available(spec,frozen))return scripted(bp,spec,frozen,actual,raw,findings);
        var clock = new InputPolicy.Clock(bp, spec, frozen);
        if (!clock.hasWaits()) return frozen;
        var captures = new ActionValues(bp);
        var evaluations = array(actual, "evaluations");
        int next = 0, expected = -frozen.warmup();
        var levels=new SampleLevels();
        try {
            for (var element : array(actual, "samples")) {
                var sample = element.getAsJsonObject();
                int gt = sample.get("gt").getAsInt();
                String phase = sample.get("phase").getAsString();
                var values=levels.read(sample,false);
                captures.sample(gt,phase,values);
                if (!phase.equals("post")) continue;
                if (gt != expected++) throw new ActionValues.Missing("缺少连续 post 样本，当前 " + gt);
                for (var action : clock.actionsAt(gt)) if (action.kind().equals("evaluate")) {
                    if (next >= evaluations.size()) throw new ActionValues.Missing("缺少动作取值 " + next);
                    var row = evaluations.get(next++).getAsJsonObject();
                    var reads = row.getAsJsonObject("reads");
                    captures.capture(action, name -> reads == null || !reads.has(name) ? null : reads.get(name).getAsInt());
                }
                clock.post(gt, values, captures);
            }
            var resolved = clock.resolved();
            if (expected - 1 < resolved.duration() || !actual.has("feedback"))
                throw new ActionValues.Missing("缺少反馈判定或终点样本 " + frozen.id());
            if (expected - 1 != resolved.duration() || !matches(actual, "feedback", clock.decisions())) {
                findings.record(Status.ERROR, "FEEDBACK_TIMING", frozen.id() + " 应为 " + clock.decisions());
                return null;
            }
            return resolved;
        } catch (ActionValues.Missing missing) {
            findings.record(Status.INCONCLUSIVE, "MISSING_FEEDBACK", missing.getMessage());
        } catch (IllegalArgumentException | ArithmeticException | IndexOutOfBoundsException failure) {
            findings.record(Status.ERROR, "FEEDBACK_TIMING", failure.getMessage());
        }
        return null;
    }

    private static Trial scripted(Blueprint bp,Scenario spec,Trial plan,JsonObject actual,JsonObject raw,Findings findings) {
        try {
            var values=new ActionValues(bp);
            var script=new TrialScript(bp,spec,plan,values);
            var events=array(actual,"events");
            var coverage=raw.getAsJsonObject("eventCounts");
            // A missing request shifts every subsequent action in the replay queue.
            // Detect a declared gap before comparing the remaining actions' timestamps.
            if (coverage!=null && coverage.has(plan.id()) && !matches(coverage,plan.id(),events.size())) {
                findings.record(Status.INCONCLUSIVE,"MISSING_DATA","事件数量与记录不一致 "+plan.id());
                return null;
            }
            script.eventsComplete(coverage!=null && matches(coverage,plan.id(),events.size()));
            var evals=array(actual,"evaluations");
            var applied=new ArrayDeque<JsonObject>();
            for(var e:events) {
                var row=e.getAsJsonObject();
                if(row.has("kind") && Set.of("drive","inject","chunk","take").contains(row.get("kind").getAsString())
                        && !row.has("player"))applied.add(row);
            }
            int warm=actual.get("warmup").getAsInt();
            var effects=new TrialScript.Effects() {
                int index;
                @Override public JsonObject history() { return actual.getAsJsonObject("history"); }
                @Override public TrialScript.Position perform(Action action) {
                    int relative=action.gt()-(script.setup()?warm:0);
                    if(action.kind().equals("evaluate")) {
                        if (index>=evals.size())throw new ActionValues.Missing("缺少实时求值 "+index);
                        var capture=evals.get(index++).getAsJsonObject();
                        var reads=capture.getAsJsonObject("reads");
                        values.history(history());
                        var trace=values.capture(action,name->reads==null||!reads.has(name)?null:reads.get(name).getAsInt(),
                                ()->capture.getAsJsonArray("spatialReads"));
                        if(!matches(capture,"gt",relative) || !Objects.equals(capture.get("phase"),trace.get("phase")))
                            throw new IllegalArgumentException("求值边界不一致 "+relative);
                        return null;
                    }
                    if(!Set.of("drive","inject","chunk","take").contains(action.kind()) || values.resolve(action)==null)return null;
                    if(applied.isEmpty())throw new ActionValues.Missing("缺少请求事件 "+action.kind()+" @ "+relative);
                    var event=applied.removeFirst();
                    if(!matches(event,"kind",action.kind()) || !matches(event,"gt",relative))
                        throw new IllegalArgumentException("请求先后或时刻不一致 "+action.kind()+" @ "+relative);
                    return new TrialScript.Position(action.gt(),event.get("seq").getAsInt());
                }
            };
            int eventIndex=0;
            while(true) {
                boolean setup=script.setup();
                var spatial=setup?array(actual,"setupSpatial"):array(raw,"spatialSamples");
                for(var element:spatial) {
                    var item=element.getAsJsonObject();
                    int gt=item.get("gt").getAsInt()+(setup?warm:0);
                    if(gt>=0 && matches(item,"trial",plan.id()))script.spatial(gt,item.get("phase").getAsString(),item);
                }
                int boundary=0;
                var levels=new SampleLevels();
                for(var element:array(actual,setup?"setupSamples":"samples")) {
                    var row=element.getAsJsonObject();
                    int gt=row.get("gt").getAsInt()+(setup?warm:0);
                    if(gt<0 && !setup)continue;
                    boolean post=matches(row,"phase","post");
                    if(2L*gt+(post?1:0)!=boundary++)throw new ActionValues.Missing("等待缺少连续边界 "+gt);
                    if(script.done())throw new IllegalArgumentException("恢复后多推进到 "+gt);
                    while(eventIndex<events.size()) {
                        var e=events.get(eventIndex).getAsJsonObject();
                        if(matches(e,"stage","setup")!=setup)break;
                        int at=e.get("gt").getAsInt()+(setup?warm:0);
                        // All world effects at this boundary precede a positive wait. An
                        // operation still starts at its own recorded request sequence.
                        if(at>gt)break;
                        var local=e.deepCopy();
                        local.addProperty("gt",at);
                        script.event(local);
                        eventIndex++;
                    }
                    script.sample(gt,post?"post":"pre",levels.read(row,false));
                    if(!post && gt==0)script.initialSubscriptions(effects);
                    script.run(gt,post,effects);
                }
                if(!script.done())throw new ActionValues.Missing("等待未封存 "+plan.id());
                if(!setup)break;
                script.timeline();
            }
            var resolved=script.resolved();
            if(!actual.has("feedback"))throw new ActionValues.Missing("缺少等待轨迹 "+plan.id());
            if(!matches(actual,"feedback",script.feedback()) || warm!=resolved.warmup())
                throw new IllegalArgumentException("等待轨迹与实读样本不符 "+script.feedback());
            if(!script.skipped().isEmpty() && !matches(actual,"skipped",script.skipped()))
                throw new ActionValues.Missing("缺少未执行记录 "+plan.id());
            return resolved;
        } catch(ActionValues.Missing missing) {
            findings.record(Status.INCONCLUSIVE,"MISSING_FEEDBACK",missing.getMessage());
        } catch(IllegalArgumentException | ArithmeticException | java.io.IOException | IndexOutOfBoundsException error) {
            findings.record(Status.ERROR,"FEEDBACK_TIMING",error.getMessage());
        }
        return null;
    }

    static void verify(Blueprint bp, Scenario spec, Trial plan, JsonObject actual, JsonObject raw,
                       List<Action> issued, Findings findings, Map<String,Status> byPort, JsonArray teardownResults) {
        if (!matches(actual, "inputVersion", InputPolicy.VERSION))
            findings.record(Status.INCONCLUSIVE, "MISSING_READBACK", "缺少输入记录版本 " + plan.id());
        if (!actual.has("nativeT0")) {
            findings.record(Status.INCONCLUSIVE, "MISSING_TICK_USAGE", "缺少原生时基 " + plan.id());
            return;
        }
        long t0 = actual.get("nativeT0").getAsLong();
        var teardown = spec.conditions().getAsJsonObject("teardown");
        var cleanup = teardown == null ? null : teardown.getAsJsonObject(plan.id());
        var drives = issued.stream().filter(a -> a.kind().equals("drive")).toList();
        int cleanupGt=cleanup==null?0:cleanup(bp,spec,plan,cleanup,raw,drives.size(),t0+plan.duration(),
                findings,byPort,teardownResults);
        ticks(spec, plan, actual, raw, t0, cleanupGt, findings);
        var rows = array(actual, "driveReadbacks");
        var events = new ArrayList<JsonObject>();
        int sequence = 0;
        for (var event : array(actual, "events")) {
            sequence++;
            var record = event.getAsJsonObject();
            if (!matches(record, "kind", "drive")) continue;
            if (!matches(record, "seq", sequence))
                findings.record(Status.INCONCLUSIVE, "MISSING_READBACK", plan.id() + " 驱动事件序列缺失 " + sequence);
            events.add(record);
        }
        if (events.size() != drives.size() || rows.size() != drives.size()) {
            findings.record(events.size() > drives.size() || rows.size() > drives.size() ? Status.ERROR : Status.INCONCLUSIVE,
                    "DRIVE_COUNT", plan.id() + " 请求 " + drives.size() + " 事件 " + events.size() + " 读回 " + rows.size());
        }
        // Correlate by recorded request ordinal even if the middle row of a copy was lost.
        int previous = 0;
        for (var element : rows) {
            var row = element.getAsJsonObject();
            if (!row.has("order") || !row.has("requestSeq")) {
                findings.record(Status.INCONCLUSIVE, "MISSING_READBACK", "缺少驱动顺序 " + plan.id());
                continue;
            }
            int order = row.get("order").getAsInt();
            if (order <= previous || order > drives.size()) {
                findings.record(Status.ERROR, "DRIVE_REQUEST", "驱动次序不符 " + plan.id() + " #" + order);
                continue;
            }
            previous = order;
            var event = events.size() == drives.size() ? events.get(order - 1) :
                    events.stream().filter(e -> row.get("requestSeq").equals(e.get("seq"))).findFirst().orElse(null);
            drive(bp, spec, drives.get(order - 1), row, event, order, t0, false, findings, byPort);
        }
        injections(bp, spec, raw, plan.id(), issued, t0, findings);
        SceneAudit.verify(bp,spec,plan,actual,raw,issued,t0,findings);
    }

    /** Cleanup starts after the final post sample. Its failure cannot invalidate that sample. */
    private static int cleanup(Blueprint bp,Scenario spec,Trial plan,JsonObject cleanup,JsonObject raw,
                               int order,long base,Findings body,Map<String,Status> bodyPorts,JsonArray results) {
        int budget=cleanup.get("duration").getAsInt();
        var actions=new ArrayList<Action>();
        for(var row:array(cleanup,"actions"))actions.add(Json.GSON.fromJson(row,Action.class));
        var entries=new ArrayList<JsonObject>();
        for(var entry:array(raw,"teardown"))
            if(matches(entry.getAsJsonObject(),"trial",plan.id()))entries.add(entry.getAsJsonObject());
        var end=!entries.isEmpty() && entries.getLast().has("complete")?entries.removeLast():null;
        var diagnostics=new JsonArray();
        Findings findings=spec.timingSemantics()?(status,code,message)->
                diagnostics.add(Json.obj("status",status,"code",code,"message",message)):body;
        var ports=spec.timingSemantics()?new HashMap<String,Status>():bodyPorts;
        boolean stopped=spec.timingSemantics() && end!=null && matches(end,"complete",false) && end.has("error");
        int elapsed=stopped && end.has("gt")?end.get("gt").getAsInt():budget;
        int attempted=entries.size();
        boolean knownFailure=stopped && attempted>0 && attempted<=actions.size() &&
                elapsed==actions.get(attempted-1).gt() && elapsed>=0 && elapsed<=budget;
        if(knownFailure) {
            diagnostics.add(Json.obj("status","ERROR","code","TEARDOWN_FAILED","message",end.get("error"),
                    "gt",elapsed,"action",actions.get(attempted-1)));
        } else if(end==null || !matches(end,"complete",true) || attempted!=actions.size())
            findings.record(Status.INCONCLUSIVE,"MISSING_READBACK","清理轨迹不完整 "+plan.id());
        if(end!=null && (!matches(end,"gt",elapsed) || !matches(end,"nativeTime",base+elapsed)))
            findings.record(Status.ERROR,"TEARDOWN_CLOCK","清理结束时刻不符 "+plan.id());
        int completed=knownFailure?attempted-1:actions.size();
        injections(bp,spec,raw,plan.id()+"/teardown",actions.subList(0,completed),base,findings);
        for(int i=0;i<Math.min(attempted,actions.size());i++) {
            var action=actions.get(i);
            var entry=entries.get(i);
            if(!matches(entry,"action",action) || !matches(entry,"nativeTime",base+action.gt()))
                findings.record(Status.ERROR,"DRIVE_REQUEST","清理请求不一致 "+plan.id()+" #"+i);
            if(i<completed && action.kind().equals("drive"))
                drive(bp,spec,action,entry.getAsJsonObject("driveReadback"),null,++order,base,true,findings,ports);
        }
        if(spec.timingSemantics()) {
            var status=Status.PASS;
            for(var issue:diagnostics)status=status.merge(Status.valueOf(issue.getAsJsonObject().get("status").getAsString()));
            results.add(Json.obj("trial",plan.id(),"status",status,"plannedGt",budget,"advancedGt",elapsed,
                    "requested",attempted,"planned",actions.size(),"diagnostics",diagnostics,"basis","observations.json#teardown"));
        }
        return knownFailure?elapsed:budget;
    }

    private static int count(JsonArray inventory, JsonElement item) {
        int total = 0;
        for (var entry : inventory) {
            var stack = entry.getAsJsonObject();
            if (item.equals(stack.get("id"))) total += stack.has("count") ? stack.get("count").getAsInt() : 1;
        }
        return total;
    }

    private static boolean slotReadback(JsonObject row,JsonObject request,JsonObject raw,String trial,int amount) {
        if(!request.has("slot"))return true;
        var index=request.get("slot");
        if(!matches(row,"slot",index) || !matches(row,"holderId",request.get("holderId")))return false;
        if(request.has("entityName")) {
            if(!matches(row,"entityName",request.get("entityName")) || !row.has("holderUUID"))return false;
            boolean found=false;
            var trials=array(raw,"trials");
            var snapshots=array(raw,"initialContentsByTrial");
            for(int i=0;i<Math.min(trials.size(),snapshots.size());i++) {
                if(!matches(trials.get(i).getAsJsonObject(),"id",trial.replaceFirst("/teardown$","")))continue;
                for(var holder:snapshots.get(i).getAsJsonArray()) {
                    var record=holder.getAsJsonObject();
                    found|=matches(record,"name",request.get("entityName")) && matches(record,"uuid",row.get("holderUUID"))
                            && matches(record,"part",row.get("part")) && matches(record,"id",row.get("holderId"));
                }
            }
            if(!found)return false;
        }
        var before=array(row,"before").deepCopy();
        var after=array(row,"after").deepCopy();
        int previous=0;
        for(var item:array(row,"before"))if(matches(item.getAsJsonObject(),"slot",index)) {
            var stack=item.getAsJsonObject();
            if(!matches(stack,"id",request.get("id")))return false;
            previous=stack.has("count")?stack.get("count").getAsInt():1;
            before.remove(item);
        }
        for(var item:array(row,"after"))if(matches(item.getAsJsonObject(),"slot",index)) {
            var stack=item.getAsJsonObject();
            after.remove(item);
            return before.equals(after) && matches(stack,"id",request.get("id"))
                    && (stack.has("count")?stack.get("count").getAsInt():1)==previous+amount
                    && (!request.has("components") || matches(stack,"components",request.get("components")));
        }
        return false;
    }

    private static void injections(Blueprint bp, Scenario spec, JsonObject raw, String trial, List<Action> actions,
                                   long origin, Findings findings) {
        var expected = actions.stream().filter(a -> a.kind().equals("inject")).toList();
        var rows = new ArrayList<JsonObject>();
        for (var element : array(raw, "injections"))
            if (matches(element.getAsJsonObject(), "trial", trial)) rows.add(element.getAsJsonObject());
        if (rows.size() != expected.size()) {
            findings.record(rows.size() < expected.size() ? Status.INCONCLUSIVE : Status.ERROR, "INJECTION_COUNT",
                    trial + " 投料请求 " + expected.size() + " 读回 " + rows.size());
            return;
        }
        for (int i = 0; i < rows.size(); i++) {
            var action = expected.get(i);
            var request = action.data();
            var row = rows.get(i);
            String label = trial + " 投料 #" + (i + 1) + " @ " + action.gt() + "gt";
            String part = request.get("part").getAsString();
            var pos = Json.GSON.fromJson(request.get("pos"), Pos.class);
            var world = pos.add(spec.mount(part).sub(bp.part(part).anchor()));
            if (!row.has("request") || !row.has("effectiveGt") || !row.has("effectiveNativeTime")
                    || !row.has("uuid") && !(row.has("before") && row.has("after"))) {
                findings.injection(Status.INCONCLUSIVE,"MISSING_READBACK",label,action,row,i);
                continue;
            }
            int amount = request.has("count") ? request.get("count").getAsInt() : 1;
            if (!matches(row, "request", request) || !matches(row, "gt", action.gt()) || !matches(row, "part", part)
                    || spec.timingSemantics() && !matches(row,"dimension",Installation.of(bp,spec).dimension(part))
                    || action.port() != null && !matches(row, "alias", action.port())
                    || !matches(row, "nativeTime", origin + action.gt()) || !matches(row, "pos", pos)
                    || !request.has("entityName") && !matches(row,"world",world) || !matches(row, "kind", request.get("kind"))
                    || !slotReadback(row,request,raw,trial,amount)
                    || !matches(row, "id", request.get("id")) || !matches(row, "count", amount)
                    || !matches(row, "effectiveGt", action.gt()) || !matches(row, "effectiveNativeTime", origin + action.gt())
                    || row.has("after") && count(array(row, "after"), request.get("id"))
                        - count(array(row, "before"), request.get("id")) != amount)
                findings.injection(Status.ERROR,"INJECTION_READBACK",label + " 数量、目标或生效时刻不符",action,row,i);
        }
    }

    private static void ticks(Scenario spec, Trial plan, JsonObject trial, JsonObject raw, long t0,
                              int cleanup, Findings findings) {
        var usage = array(raw, "tickUsage");
        if (usage.size() != spec.trials().size() || !raw.has("advancedGt") || !raw.has("maxGt")) {
            findings.record(Status.INCONCLUSIVE, "MISSING_TICK_USAGE", plan.id());
            return;
        }
        long elapsed = (long) plan.warmup() + plan.duration() + cleanup;
        var expected = Json.obj("trial", plan.id(), "startNativeTime", t0 - plan.warmup(), "nativeT0", t0,
                "endNativeTime", t0 + plan.duration() + cleanup, "setupGt", plan.warmup(),
                "timelineGt", plan.duration(), "teardownGt", cleanup, "advancedGt", elapsed, "complete", true);
        if (!usage.contains(expected) || !matches(trial, "duration", plan.duration()) || !matches(trial, "warmup", plan.warmup()))
            findings.record(Status.ERROR, "TICK_USAGE", "原生推进与规格或反馈轨迹不符 " + expected);
        if (!spec.trials().getFirst().id().equals(plan.id())) return;
        long total = 0;
        for (var entry : usage) {
            var row = entry.getAsJsonObject();
            if (!row.has("advancedGt")) {
                findings.record(Status.INCONCLUSIVE, "MISSING_TICK_USAGE", "缺少实际推进刻数");
                return;
            }
            total += row.get("advancedGt").getAsLong();
        }
        if (!matches(raw, "advancedGt", total) || !matches(raw, "maxGt", InputPolicy.maxTicks(spec)))
            findings.record(Status.ERROR, "TICK_USAGE", "实际推进合计 " + total + "gt，预留 " + InputPolicy.maxTicks(spec) + "gt");
    }

    private static void drive(Blueprint bp, Scenario spec, Action action, JsonObject row, JsonObject event,
                              int order, long origin, boolean cleanup, Findings findings, Map<String,Status> byPort) {
        String port = action.port();
        String label = port + " @ " + action.gt() + "gt #" + order;
        if (row == null || !row.has("driver") || !row.has("contact") || !cleanup && event == null) {
            findings.record(Status.INCONCLUSIVE, "MISSING_READBACK", label);
            byPort.merge(port, Status.INCONCLUSIVE, Status::merge);
            return;
        }
        int power = action.data().get("value").getAsInt();
        var terminal = bp.port(port);
        var offset = spec.mount(terminal.part()).sub(bp.part(terminal.part()).anchor());
        var driverPos = terminal.outside().add(offset);
        var contactPos = terminal.pos().add(offset);
        String stage = cleanup ? "teardown" : action.source() != null && "setup".equals(action.source().reason())
                ? "setup" : "timeline";
        if (!matches(row, "order", order) || !matches(row, "requestedPort", port) || !matches(row, "port", port)
                || !matches(row, "gt", action.gt()) || !matches(row, "nativeTime", origin + action.gt())
                || !matches(row, "requested", power) || !matches(row, "stage", stage)
                || !matches(row, "phase", cleanup ? "teardown" : "action")
                || action.source() != null && !matches(row, "source", action.source())
                || !matches(row, "driverWorld", driverPos) || !matches(row, "contactWorld", contactPos)
                || !cleanup && (!matches(event, "port", port) || !matches(event, "world", driverPos)
                    || !matches(event, "gt", action.gt()) || !matches(event, "after", power)
                    || !matches(event, "phase", "action") || !event.has("seq") || !event.get("seq").equals(row.get("requestSeq")))) {
            findings.record(Status.ERROR, "DRIVE_REQUEST", label + " 请求、事件或触点映射不一致");
            byPort.put(port, Status.ERROR);
            return;
        }
        int measured = row.get("contact").getAsInt();
        boolean correct = measured >= 0 && measured <= 15 && (terminal.type().equals("Signal<Power>")
                ? measured == power : (measured != 0) == (power != 0));
        if(spec.timingSemantics() && matches(row,"driver",power) && !correct && matches(row,"status","MISMATCH")) {
            var feed=row.getAsJsonObject("backfeed");
            if(feed!=null && power==0 && measured>0 && measured<=15 && matches(feed,"power",measured)
                    && feed.has("part") && feed.has("local") && feed.has("state")) {
                String part=feed.get("part").getAsString();
                var local=Json.GSON.fromJson(feed.get("local"),Pos.class);
                var source=bp.cell(part,local).orElse(null);
                var binding=Installation.of(bp,spec);
                if(source!=null && matches(feed,"block",source.block()) && binding.dimension(part).equals(binding.dimension(terminal.part()))) {
                    var world=binding.world(part,local);
                    var delta=world.sub(contactPos);
                    if(matches(feed,"world",world) && !world.equals(driverPos)
                            && Math.abs(delta.x())+Math.abs(delta.y())+Math.abs(delta.z())==1
                            && feed.get("state").getAsString().contains(source.block())) {
                        findings.record(Status.FAIL,"INPUT_BACKFEED",label+" 内部 "+source.block()+" @ "+world+" 反灌 "+measured);
                        byPort.merge(port,Status.FAIL,Status::merge);
                        return;
                    }
                }
            }
            findings.record(Status.INCONCLUSIVE,"INPUT_CAUSE_UNKNOWN",label+" 夹具输出 "+power+" 触点实读 "+measured);
            byPort.merge(port,Status.INCONCLUSIVE,Status::merge);
        } else if (!matches(row, "driver", power) || !correct || !matches(row, "status", "APPLIED")) {
            findings.record(Status.ERROR, "DRIVE_READBACK", label + " 期望 " + power + " 实读 " + measured);
            byPort.put(port, Status.ERROR);
        } else if (!row.has("effectiveGt") || !row.has("effectiveNativeTime")) {
            findings.record(Status.INCONCLUSIVE, "MISSING_READBACK", label + " 缺少生效时刻");
            byPort.merge(port, Status.INCONCLUSIVE, Status::merge);
        } else if (!matches(row, "effectiveGt", action.gt()) || !matches(row, "effectiveNativeTime", origin + action.gt())) {
            findings.record(Status.ERROR, "DRIVE_READBACK", label + " 直接驱动未在请求边界生效");
            byPort.put(port, Status.ERROR);
        }
    }
}
