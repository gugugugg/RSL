package dev.rsl.core;

import com.google.gson.*;
import java.util.ArrayList;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** Frozen actions and observations, independent of any particular physical candidate. */
public record Scenario(String specId, String name, String target, String environment,
                       Map<String, Pos> mounts, JsonObject conditions, List<Trial> trials,
                       JsonObject dependencies) {
    public record Trial(String id, int warmup, int duration, List<Action> actions, List<Check> checks) {}
    public record Action(int gt, String kind, String port, JsonObject data, Blueprint.Source source) {}
    public record Check(int gt, String mode, int window, JsonObject expression, Blueprint.Source source) {}
    public Pos mount(String part) { return mounts.getOrDefault(part, new Pos(0,80,0)); }
    /** Declaration order affects same-boundary world actions. JSON object key order is not part of the contract. */
    public static List<String> playerKeys(JsonObject conditions) {
        var declared=conditions.keySet().stream().filter(k->k.startsWith("player.")).toList();
        if(!conditions.has("playerOrder"))return declared;
        var order=new ArrayList<String>();
        for(var value:conditions.getAsJsonArray("playerOrder"))order.add(value.getAsString());
        if(order.size()!=declared.size() || !new java.util.HashSet<>(order).containsAll(declared))
            throw new IllegalArgumentException("PLAYER_BINDING 玩家顺序与已声明的玩家不一致");
        return order;
    }
    /** Bind required contacts by logical identity. A different layout may move a free terminal. */
    public void requireCompatible(Blueprint bp) {
        Semantics.requireCurrent(bp,this);
        validateContract();
        if (!target.equals(bp.metadata().has("entry")?bp.metadata().get("entry").getAsString():bp.name()))
            throw new IllegalArgumentException("WRONG_TARGET "+target);
        if (dependencies.has("profileId") && !bp.profileId().equals(dependencies.get("profileId").getAsString()))
            throw new IllegalArgumentException("RECOMPILE_REQUIRED 规格与蓝图的目标档案不同");
        if (dependencies.has("fixedTypeArguments") &&
                !dependencies.get("fixedTypeArguments").equals(bp.metadata().get("typeArguments")))
            throw new IllegalArgumentException("FIXED_PARAMETER 冻结泛型参数不符 "+target);
        var actual=bp.metadata().getAsJsonObject("parameters");
        if (dependencies.has("fixedParameters")) for(var e:dependencies.getAsJsonObject("fixedParameters").entrySet())
            if (actual==null || !e.getValue().equals(actual.get(e.getKey())))
                throw new IllegalArgumentException("FIXED_PARAMETER 冻结参数不符 "+target+"."+e.getKey());
        if (dependencies.has("portTypes")) for(var entry:dependencies.getAsJsonArray("portTypes")) {
            var required=entry.getAsJsonObject();
            String key=required.get("name").getAsString();
            var contact=bp.ports().stream().filter(p->key.equals(p.name())).findFirst().orElseThrow(
                    ()->new IllegalArgumentException("MISSING_PORT "+key));
            if (!describe(contact).equals(required)) throw new IllegalArgumentException("PORT_CONTRACT "+key);
        }
        FrozenBindings.check(this,bp);
    }

    public JsonArray obligations(Blueprint bp) {
        return Obligations.merge(dependencies.getAsJsonArray("obligations"),bp.metadata().getAsJsonArray("obligations"));
    }

    public boolean timingSemantics() {
        return dependencies!=null && dependencies.has("timingSemantics") &&
                dependencies.get("timingSemantics").getAsInt()==1;
    }

    /** An individual case has a semantic identity even when executed as part of an acceptance group. */
    public Scenario freeze(Blueprint bp) {
        var copy=dependencies.deepCopy();
        copy.addProperty("contractFormat",2);
        copy.addProperty("timingSemantics",1);
        if (bp!=null) FrozenBindings.capture(this,bp,copy);
        return withDependencies(copy);
    }

    /** Freeze fixed input programs produced directly by a tool, without a source module. */
    public Scenario freezeGenerated(Blueprint bp) {
        var deps=dependencies.deepCopy();
        deps.addProperty("profileId",bp.profileId());
        deps.add("fixedParameters",Json.obj());
        deps.add("portTypes",Json.GSON.toJsonTree(bp.ports().stream().map(Scenario::describe).toList()));
        var policies=new JsonObject();
        for (var trial:trials) {
            var script=Json.obj("setup",fixedSteps(trial,true),"timeline",fixedSteps(trial,false));
            policies.add(trial.id(),Json.obj("mode","fixed","stateWaitChecks",List.of(),"script",script));
        }
        deps.add("inputPolicy",Json.obj("version",InputPolicy.VERSION,"timebase","T0","unit","gt",
                "sampling","pre,actions,post,tick","waitPhase","post","resume","nextOpenAction","trials",policies));
        // The generated definitions already live in the frozen plan. Refer to those sections
        // instead of duplicating all test vectors. A suite and its environment can share a name.
        deps.add("requiredDefinitions",Json.GSON.toJsonTree(List.of(name,environment).stream().distinct().toList()));
        if (!deps.has(name)) deps.add(name,Json.obj("trials","/trials"));
        if (name.equals(environment)) deps.add(name,Json.obj("trials","/trials","mounts","/mounts","conditions","/conditions"));
        else if (!deps.has(environment)) deps.add(environment,Json.obj("mounts","/mounts","conditions","/conditions"));
        var frozen=new Scenario(null,name,target,environment,mounts,conditions,trials,deps).freeze(bp);
        frozen.requireCompatible(bp);
        return frozen;
    }

    private static JsonArray fixedSteps(Trial trial,boolean setup) {
        int from=setup?-trial.warmup():0, end=setup?0:trial.duration();
        var steps=new JsonArray();
        var byTime=new TreeMap<Integer,List<JsonObject>>();
        for (int i=0;i<trial.actions().size();i++) {
            int time=trial.actions().get(i).gt();
            if ((time<0)==setup) byTime.computeIfAbsent(time,k->new ArrayList<>()).add(Json.obj("action",i,"needsOpen",true));
        }
        for (int i=0;i<trial.checks().size();i++) {
            int time=trial.checks().get(i).gt();
            if ((time<0)==setup) byTime.computeIfAbsent(time,k->new ArrayList<>()).add(Json.obj("checks",List.of(i)));
        }
        for (var entry:byTime.entrySet()) {
            int time=entry.getKey();
            if (time<from || time>end) throw new IllegalArgumentException("TRIAL_TIME "+trial.id()+" "+time);
            if (time>from) steps.add(Json.obj("wait",time-from));
            entry.getValue().forEach(steps::add);
            from=time;
        }
        if (end>from) steps.add(Json.obj("wait",end-from));
        return steps;
    }

    public Scenario withDependencies(JsonObject deps) {
        var updated=new Scenario(specId,name,target,environment,mounts,conditions,trials,deps);
        return new Scenario(identity("spec",updated.contract()),name,target,environment,mounts,conditions,trials,deps);
    }

    public Scenario memberOf(String groupId, int index) {
        var copy=dependencies.deepCopy();
        copy.addProperty("memberSpecId",specId);
        copy.addProperty("memberIndex",index);
        return new Scenario(groupId,name,target,environment,mounts,conditions,trials,copy);
    }

    public void validateContract() {
        if (dependencies==null) throw new IllegalArgumentException("MISSING_DEPENDENCY dependencies");
        if (!Semantics.isV3(Semantics.revision(dependencies))
                && !dependencies.has("contractFormat") && !dependencies.has("requiredDefinitions")
                && !dependencies.has("inputPolicy") && !dependencies.has("memberSpecId")
                && (!dependencies.has("compilerBuild") || !List.of("v1.2-stage8",Semantics.BUILD)
                        .contains(dependencies.get("compilerBuild").getAsString()))) return;
        var missing=new ArrayList<String>();
        for (var field:List.of("contractFormat","semanticRevision","profileId","fixedParameters","requiredDefinitions","inputPolicy",name,environment))
            if (!dependencies.has(field)) missing.add(field);
        if (dependencies.has("requiredDefinitions"))
            for (var field:dependencies.getAsJsonArray("requiredDefinitions"))
                if (!dependencies.has(field.getAsString())) missing.add(field.getAsString());
        if (!missing.isEmpty()) throw new IllegalArgumentException("MISSING_DEPENDENCY "+missing);
        String id=dependencies.has("memberSpecId")?dependencies.get("memberSpecId").getAsString():specId;
        if (dependencies.get("contractFormat").getAsInt()!=2 || !identity("spec",contract()).equals(id))
            throw new IllegalArgumentException("FROZEN_SPEC_CHANGED "+id+" "+name);
    }

    public JsonObject mapping(Blueprint bp) { return FrozenBindings.mapping(this,bp); }

    public static JsonObject describe(Blueprint.Port p) {
        var result=Json.obj("name",p.name(),"direction",p.direction(),"type",p.type(),"readonly",p.readonly());
        if (p.aggregate()!=null) result.addProperty("aggregate",p.aggregate());
        if (p.lane()!=null) result.addProperty("lane",p.lane());
        return result;
    }

    /** Keep source locations for reporting without making file names part of the test contract. */
    public static JsonObject requirements(JsonObject dependencies) {
        var requirements=dependencies.deepCopy();
        for (var key:List.of("testOrigins","environmentOrigins","environmentLayers","testParameterDeclarations","environmentParameterDeclarations"))
            requirements.remove(key);
        return requirements;
    }

    /** The frozen world revision identifies the contents. Its host directory is only a locator.
     * Older snapshots retain the original identity algorithm for historical replay. */
    private static void normalizeWorldLocation(JsonObject plan) {
        var deps=plan.getAsJsonObject("dependencies");
        var baseline=deps.getAsJsonObject("worldBaseline");
        if (baseline==null || !baseline.has("locationFormat") || baseline.get("locationFormat").getAsInt()!=1) return;
        var world=plan.getAsJsonObject("conditions").getAsJsonObject("world");
        if (world==null) return;
        world.remove("source");
        if (world.has("overlays")) for (var overlay:world.getAsJsonArray("overlays")) overlay.getAsJsonObject().remove("source");
        if (baseline.has("missing")) baseline.addProperty("missing",baseline.getAsJsonArray("missing").size());
        deps.remove("environmentLayers");
    }

    private JsonObject executablePlan() {
        var plan=Json.obj("name",name,"target",target,"environment",environment,"mounts",new TreeMap<>(mounts),
                "conditions",conditions,"trials",trials,"dependencies",requirements(dependencies));
        normalizeWorldLocation(plan);
        for (var entry:plan.getAsJsonArray("trials")) {
            for (var section:List.of("actions","checks")) for (var item:entry.getAsJsonObject().getAsJsonArray(section)) {
                var stmt=item.getAsJsonObject();
                if (stmt.has("source")) {
                    var where=stmt.remove("source").getAsJsonObject();
                    if (where.has("reason")) stmt.add("phase",where.get("reason"));
                }
            }
        }
        return plan;
    }

    private JsonObject contract() {
        var plan=executablePlan();
        var deps=plan.getAsJsonObject("dependencies");
        for (var field:List.of("memberSpecId","memberIndex","originalContacts","compiler","compilerBuild"))
            deps.remove(field);
        if (deps.has("fixedPlacements")) for (var item:deps.getAsJsonArray("fixedPlacements"))
            item.getAsJsonObject().remove("obligation");
        if (deps.has("obligations")) deps.add("obligations",Obligations.predicates(deps.getAsJsonArray("obligations")));
        return plan;
    }

    /** Key order and source spans have no effect on the predicate. Array order is significant. */
    public static String identity(String prefix, JsonElement value) {
        return prefix+"-"+UUID.nameUUIDFromBytes(Json.GSON.toJson(canonical(value)).getBytes(StandardCharsets.UTF_8));
    }
    private static JsonElement canonical(JsonElement value) {
        if (value.isJsonArray()) {
            var out=new JsonArray();
            for (var item:value.getAsJsonArray()) out.add(canonical(item));
            return out;
        }
        if (!value.isJsonObject()) return value;
        var fields=new TreeMap<String,JsonElement>();
        for (var e:value.getAsJsonObject().entrySet()) {
            var v=e.getValue();
            if (v.isJsonObject() && v.getAsJsonObject().has("file") && v.getAsJsonObject().has("line")
                    && v.getAsJsonObject().has("column") && (v.getAsJsonObject().has("chain") || v.getAsJsonObject().has("start"))) continue;
            fields.put(e.getKey(),canonical(v));
        }
        var out=new JsonObject();
        fields.forEach(out::add);
        return out;
    }

    /** Compare actual trial inputs independently of what those trials assert. */
    public boolean sameStimulus(Scenario other) {
        return timingSemantics() && other.timingSemantics() && stimulus().equals(other.stimulus());
    }
    private JsonElement stimulus() {
        var value=executablePlan();
        value.remove("name");
        var deps=value.remove("dependencies").getAsJsonObject();
        for (String field:List.of("profileId","inputPolicy","worldBaseline","environmentLayers",
                "environmentParameters","environmentTypeArguments","fixedMounts","fixedHolders"))
            if (deps.has(field)) value.add(field,deps.get(field));
        // Fixed scripts include positions of the checks as well as actual actions and waits.
        // A supplementary assertion cannot itself supply a different input.
        if (value.has("inputPolicy") && value.getAsJsonObject("inputPolicy").has("trials")) {
            for (var e:value.getAsJsonObject("inputPolicy").getAsJsonObject("trials").entrySet()) {
                var t=e.getValue().getAsJsonObject();
                if (!t.has("script") || !new JsonPrimitive("fixed").equals(t.get("mode"))) continue;
                for(var part:t.getAsJsonObject("script").entrySet()) {
                    if(part.getValue().isJsonArray()) part.getValue().getAsJsonArray().asList().removeIf(op->
                            op.isJsonObject() && op.getAsJsonObject().size()==1 && op.getAsJsonObject().has("checks"));
                }
            }
        }
        for (var row:value.getAsJsonArray("trials")) {
            var t=row.getAsJsonObject();
            var guards=new JsonArray();
            for (var check:t.remove("checks").getAsJsonArray()) {
                var expr=check.getAsJsonObject().getAsJsonObject("expression");
                if (expr.has("inputEffect") && expr.get("inputEffect").getAsBoolean()) guards.add(check);
            }
            t.add("inputGuards",guards);
        }
        return canonical(value);
    }

    public boolean sameExecution(Scenario other) {
        return executablePlan().equals(other.executablePlan());
    }

    /** Bind a native observation to the actual expanded actions and checks used for this run. */
    public String planId() {
        var plan=Json.obj("name",name,"target",target,"environment",environment,"mounts",new TreeMap<>(mounts),
                "conditions",conditions,"trials",trials,"dependencies",dependencies);
        normalizeWorldLocation(plan);
        return "plan-"+UUID.nameUUIDFromBytes(Json.GSON.toJson(plan).getBytes(StandardCharsets.UTF_8));
    }
}
