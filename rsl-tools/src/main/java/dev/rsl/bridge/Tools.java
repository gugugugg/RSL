package dev.rsl.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.rsl.bridge.Bridge.obj;

/** MCP tool definitions and argument validation use the same schema. */
final class Tools {
    private Tools() {}
    private static final Map<String,JsonObject> TOOLS = new LinkedHashMap<>();

    private record Field(String name, boolean required, JsonObject schema) {
        Field(String key, String type, String description) {
            this(key.replace("*",""),key.endsWith("*"),obj("type",type,"description",description));
        }
    }
    private static Field text(String name,String description) { return new Field(name,"string",description); }
    private static Field number(String name,String description) { return new Field(name,"integer",description); }
    private static Field data(String name,String description) { return new Field(name,"object",description); }
    private static Field items(String name,String type,String description) {
        Field f = new Field(name,"array",description);
        f.schema.add("items",obj("type",type));
        return f;
    }

    private static void tool(String name,String description,boolean readOnly,Field... fields) {
        JsonObject properties = new JsonObject();
        JsonArray required = new JsonArray();
        for (Field f:fields) {
            properties.add(f.name,f.schema);
            if (f.required) required.add(f.name);
        }
        if (List.of("logic_preview","design_check","design_compile","design_optimize","design_patch","design_patch_preview","design_repair_preview","history_restore","design_ir","spec_freeze","sim_run",
                "sim_batch","sim_branch","design_repair","design_route_repair","design_impl_repair").contains(name)) {
            properties.add("rootJobId",text("rootJobId","Continue the existing root task with its remaining limits").schema);
            properties.add("budget",data("budget","Initial shared limits, immutable on continuation").schema);
            properties.add("background",new Field("background","boolean","Return the persistent job handle immediately in a connected session").schema);
        }
        if (List.of("sim_run","sim_batch","sim_branch","history_restore","design_repair").contains(name)) {
            properties.add("checkpoints",items("checkpoints","integer","Requested pre-action snapshot boundaries").schema);
            properties.add("trial",text("trial","Capture checkpoints only for this trial").schema);
        }
        if (List.of("logic_preview","design_check","design_compile","design_optimize").contains(name)) {
            properties.add("revision",text("revision","Expected source revision").schema);
            properties.add("profileId",text("profileId","Expected target profile identity").schema);
        }
        if (name.equals("design_optimize")) {
            properties.add("blueprint",text("blueprint","Evaluate this physical candidate at alternative sites").schema);
            properties.add("site",data("site","One site, with optional anchors or anchorBounds").schema);
        }
        if (properties.has("blueprint") && !name.equals("design_ir"))
            properties.add("candidateId",text("candidateId","Select an archived candidate by ID or validate the supplied path").schema);
        if (name.startsWith("job_") || properties.has("blueprint") && !properties.has("project") || name.equals("source_locate") || name.equals("trace_read") || name.equals("design_query"))
            properties.add("project",text("project","Project holding the recorded task or run").schema);
        if (List.of("design_compile","design_patch","design_patch_preview","design_optimize","installation_read","candidate_save","design_route_repair","design_impl_repair","sim_run","sim_batch","spec_read","acceptance_review","spec_freeze","profile_compare","reuse_check","project_export").contains(name)) {
            properties.add("specId",text("specId","Frozen spec ID, exclusive with the other selectors").schema);
            properties.add("specFromRun",text("specFromRun","Original member or group run ID or directory").schema);
            properties.add("spec-from-run",text("spec-from-run","Run ID or directory, same as specFromRun").schema);
        }
        if (name.startsWith("build_") || name.equals("projection_preview")) {
            properties.add("deploymentId",text("deploymentId","Deployment identity").schema);
            properties.add("candidateId",text("candidateId","Expected server candidate ID. With no local blueprint, supply the server name when planning.").schema);
        }
        if (name.equals("job_result") || name.equals("design_diagnose"))
            properties.getAsJsonObject("view").add("enum",obj("v",name.equals("job_result")?List.of("summary","logic","circuit"):List.of("explain")).get("v"));
        if(name.equals("design_diff"))properties.getAsJsonObject("view").add("enum",obj("v",List.of("impact")).get("v"));
        if(name.equals("source_locate"))properties.getAsJsonObject("view").add("enum",obj("v",List.of("logic")).get("v"));
        if(name.equals("trace_read"))properties.getAsJsonObject("view").add("enum",
                obj("v",List.of("summary","waveform","events","stats","scene","instances","breakpoints","evidence")).get("v"));
        if(name.equals("design_diagnose"))properties.getAsJsonObject("section").add("enum",
                obj("v",List.of("problems","metrics","conditions","gaps","requirements","comparison","flow")).get("v"));
        JsonObject schema = obj("type","object","properties",properties,"required",required,"additionalProperties",false);
        var alternatives=new JsonArray();
        for (var pair:List.of(List.of("blueprint","candidateId"),List.of("placementId","deploymentId"))) {
            if (!properties.has(pair.getLast()) || !required.remove(new com.google.gson.JsonPrimitive(pair.getFirst()))) continue;
            alternatives.add(obj("anyOf",pair.stream().map(key->obj("required",List.of(key))).toList()));
        }
        schema.add("required",required);
        if (!alternatives.isEmpty()) schema.add("allOf",alternatives);
        JsonObject hints = obj("readOnlyHint",readOnly,"openWorldHint",false);
        TOOLS.put(name,obj("name",name,"description",description,"inputSchema",schema,"annotations",hints));
    }

    static {
        Field project = text("project","Local RSL project directory");
        Field revisionChoice=text("semanticRevision","Exact RSL semantic revision");
        Field pageRef=text("pageRef","Use with the previous page's next offset and the same selection");
        Field pageStart=number("offset","Zero-based offset within this selection");
        Field pageSize=number("limit","Records in one page. The default is 20.");
        Field entry = text("entry","Qualified RSL declaration name");
        Field blueprint = text("blueprint*","Path to the selected .rsbp blueprint");
        Field report = text("report","Local simulation report path");
        Field test = text("test","Qualified testbench name");
        Field spec = text("spec","Frozen specification identifier or path");
        Field revision=text("revision","Expected source revision for a new predicate");
        Field group=data("group","Nested all/any tree. Leaves have test, optional role and testParameters");
        Field roles=data("bindings","Selected .rsbp file or candidate ID by declared role");
        Field selected=text("blueprint","Selected .rsbp file or candidate ID");
        Field network=text("network","Connection or network name");
        Field part=text("partId","Physical partition ID");
        Field event=number("event","Event index in the trial");
        Field section=text("section","Signed section coordinates x,y,z");
        Field port = text("port","Exposed port name, for example outB");
        Field instance = text("instance","Nested instance path, for example b.path.bed");
        Field placement = text("placementId","Deployment mapping identifier");
        Field session = text("sessionId*","Local grantFile path for an authorized Minecraft session");
        Field parameters = data("parameters","Entry arguments keyed by RSL parameter name");
        Field testParameters = data("testParameters","Arguments for the testbench declaration");
        Field budget = data("budget","Shared work and simulation limits");
        Field out = text("out","New output folder or .rsbp file");
        Field results = text("results","Directory for new simulation runs");
        Field offline = new Field("offline","boolean","Run the local simulator offline");
        Field job = text("jobId*","Persistent root job identifier");
        Field position = new Field("pos",false,obj("description","Instance-local x,y,z cell, or machine-local without instance",
                "oneOf",List.of(obj("type","string"),obj("type","array","items",obj("type","integer"),
                "minItems",3,"maxItems",3),obj("type","object","required",List.of("x","y","z"),
                "properties",obj("x",obj("type","integer"),"y",obj("type","integer"),"z",obj("type","integer")),
                "additionalProperties",false))));
        tool("project_export","Export the selected candidate with its frozen acceptance and chosen history files.",false,
                new Field("compact","boolean","Require sealed embedded observations for every selected run. Defaults to compatible export."),
                project,blueprint,spec,revision,items("runs","string","Selected archived run IDs or directories"),text("out*","Destination .rsproj file"),items("extras","string","Local selected history files or run directories"));
        tool("project_import","Import an RSL project and register the selected artifacts and history.",false,
                text("archive*","Local .rsproj file"),text("out*","New project directory"));
        tool("structure_export","Export the physical objects and report each loss for NBT or Litematica.",false,
                project,blueprint,text("out*","Destination .nbt or .litematic file"));
        tool("structure_import","Read physical objects and explicit losses without inferring RSL intent.",false,
                project,text("source*","Structure, Litematica or exchange manifest file"),text("out*","New blueprint"),
                text("dimension","Minecraft dimension"),new Field("offset",false,position.schema));
        tool("lock_preview","Inspect dependency resolution or preview a migration without writing.",true,project,revisionChoice);
        tool("lock_update","Resolve dependencies and update the project lock or create a migrated copy.",false,project,revisionChoice,out);
        tool("library_promote","Promote an explicitly selected candidate package and its recorded dependency closure.",false,
                project,text("id*","Candidate package ID"),text("version*","Exact candidate package version"));
        tool("project_inspect","Read project entry points, modules and dependency versions.",true,project);
        tool("library_search","Find compatible components. Apply hard constraints before ranking labels and interfaces.",true,project,
                text("query","Search text"),items("tags","string","Desired labels"),text("version","Target game version"),
                items("interfaces","string","Required interfaces"),number("maxVolume","Maximum component volume in cells"),
                text("kind","Required component kind"),text("tier","Required library tier"),
                items("conditions","string","Required operating conditions"),text("shape","Required component shape"),
                number("maxWidth","Maximum width in cells"),number("maxHeight","Maximum height in cells"),
                number("maxDepth","Maximum depth in cells"),number("maxDelayGt","Maximum delay in game ticks"),
                text("interfaceVersion","Required interface version"),text("packageVersion","Required package version"),
                text("profileId","Required verification profile"),text("orientation","Verified orientation"),parameters,
                text("environment","Verified environment"),text("specId","Verified acceptance specification"),
                text("package","Package ID"),text("id","Library card ID"),entry,text("orientationSupported","Supported orientation"),
                text("loader","Mod loader"),text("category","Tool category"),
                new Field("includeCandidates","boolean","Include unpromoted candidates, excluded by default"),
                new Field("candidates","boolean","Legacy alias for includeCandidates"));
        tool("library_compare","Compare interfaces, timing, materials and verification of selected library components.",true,project,
                items("names*","string","Component names to compare"));
        tool("profile_compare","Compare two target catalogs against the supplied physical candidate and scenario.",true,
                blueprint,spec,project,text("profile*","Target catalog path"),text("compiledProfile","Catalog used to compile this candidate"));
        tool("circuit_preview","Preview the published physical candidate against one frozen spec. Returns a job. Only sim_run issues a native verdict.",false,
                text("project*","Local RSL project directory"),text("candidateId*","Published candidate ID"),
                text("specId*","Frozen specification ID"),text("rootJobId","Continue with this task's remaining budget"),
                data("budget","Initial shared limits, immutable on continuation"));
        tool("logic_preview","Evaluate deterministic testbench values on the logical model before layout. Returns a job, never a native verdict.",false,
                text("project*","Local RSL project directory"),text("test*","Qualified testbench name"),testParameters);
        tool("design_check","Check RSL source and return diagnostics with source locations.",false,
                project,text("source","Local .rsl source path"),entry,test,parameters,testParameters,
                new Field("ast","boolean","Include the syntax tree with original source positions"));
        tool("design_compile","Compile a selected declaration into a physical candidate and write the blueprint.",false,
                project,entry,test,spec,out,parameters,testParameters,budget,revision,text("incrementalFrom","Prior candidate for dependency reuse"),data("site","Site facts and occupied cells"),
                data("farmPlan","Freeze a formal sampling and comparison plan"),data("farmSlots","Frozen trial to sample assignments"));
        tool("design_optimize","Start an optimization job with shared search limits and objectives. Use job_events to follow it.",
                false,project,entry,test,spec,budget,parameters,testParameters,items("variants","object","One set of entry arguments per candidate"),
                items("objectives","string","Priority ordered objectives"),text("ranking","priority, weighted or pareto"),
                data("scales","Objective units"),data("weights","Objective weights"),items("sites","object","Evaluation sites"),
                items("reports","string","Observation inputs"),revision,data("plan","Predefined sampling plan"),
                items("samples","object","Recorded independent samples"),items("pairedSites","string","Fixed site pairings"),
                data("directions","Maximize or minimize each metric"),data("aggregates","Metric aggregations"),
                data("constraints","Hard objective constraints"));
        Field debug = data("debug","Enable live simulation controls. Match breakpoints against native event fields.");
        debug.schema.add("properties",obj("speed",obj("type","number"),"paused",obj("type","boolean"),
                "breakpoints",obj("type","array","items",obj("type","object"))));
        debug.schema.add("required",new JsonArray());
        debug.schema.addProperty("additionalProperties",false);
        tool("design_ir","Stop, resume or compare the compiler's four representations.",false,project,entry,test,
                parameters,testParameters,text("stage","structure, logic, layout or physical"),out,
                new Field("newTask","boolean","Start an independent task from this checkpoint"),text("from","Input checkpoint"),text("compare","Other checkpoint"),text("blueprint","Physical output path"),
                position,instance,text("part","Partition name"),new Field("full","boolean","Include full checkpoint"));
        tool("blueprint_read","Read a manifest, one independent section, or the full blueprint.",true,blueprint,section,
                text("part","Partition name"),new Field("full","boolean","Expand the complete blueprint"));
        tool("design_diff","Compare blueprints including inventory, intent and provenance.",true,
                project,text("parent*","First blueprint"),text("child*","Second blueprint"),section,text("part","Partition name"),
                text("view","impact for physical changes, build receipts and affected tests"),spec,
                text("role","Inspect this role of the frozen specification"),pageRef,pageStart,pageSize);
        tool("reuse_check","Assess static, physical and evidence reuse separately.",true,blueprint,project,spec,
                text("parent","Other blueprint"),text("parentSpec","Other specification"),text("profile","Target catalog"),
                text("compiledProfile","Original catalog"),report,text("runId","Run reference"),
                items("reports","string","Recorded run references"),new Field("fresh","boolean","Require a new run"));
        tool("spec_freeze","Freeze a named test or an ordered group against selected roles.",false,
                selected,test,testParameters,project,revision,group,roles,items("tests","string","Required tests in order"));
        tool("acceptance_review","Review one original attempt, old candidates and extra diagnostics. Never runs the engine.",true,
                project,spec,selected,roles,items("reports","string","Original reports, earlier candidates and supplementary runs"));
        tool("spec_read","Read an archived specification and missing baseline dependencies.",true,project,spec,selected,roles);
        tool("sim_run","Run a test against the given candidate. With report, verify the existing observations.",false,
                selected,test,testParameters,project,spec,report,offline,budget,results,debug,group,roles,revision,text("profile","Active profile path"),
                items("tests","string","Required tests in order"));
        tool("sim_batch","Run independent simulation cases on a selected blueprint and retain completed cases.",false,
                blueprint,test,testParameters,project,spec,offline,results,items("cases","object","Trial selection, inputs and environment per case"));
        Field run=text("runId*","Run ID, directory or report");
        Field boundary=number("at*","Boundary in game ticks");
        tool("history_show","Read a sorted boundary from an archived run.",true,project,run,boundary,
                text("phase","pre, post, tick, action or any"),text("trial","Selected trial"));
        tool("history_compare","Compare two recorded executions and their event order.",true,project,
                text("parent*","Reference run"),text("child*","Run to compare"),
                number("at","Compare through pre(at), including tick events"),text("trial","Selected trial"));
        tool("history_restore","Restore a pre boundary with explicit coverage and replay fallback.",false,project,run,boundary,offline,
                text("trial","Selected trial"),data("environment","Diagnostic overrides"),text("snapshot","Alternative snapshot path"));
        tool("logistics_review","Account for transfers and report attribution intervals for indistinguishable stock.",true,
                items("events*","object","Ordered inventory mutations"),items("queries*","object","Tracked batches and destinations"),
                items("checks","object","Checks on intervals"),items("samples","object","Slot observations"),
                revisionChoice,items("operations","object","Native operation evidence"),items("gaps","object","Unresolved transfers"),
                items("facts","object","Observed production, entity and settlement records"));
        tool("farm_statistics","Evaluate the predefined trial plan with independent observed samples.",true,
                data("plan*","Metric, matching rules, required trials and threshold"),items("samples*","object","Samples keyed by trial and run"));
        tool("installation_read","Read placement, initial stock and separate test fixtures from the selected artifacts.",true,
                project,selected,spec,roles,part,number("offset","First object"),number("limit","Page size"));
        var triple=obj("type","array","items",obj("type","number"),"minItems",3,"maxItems",3);
        var coordinate=obj("oneOf",List.of(obj("type","string"),triple),"description","Three coordinates as x,y,z or an array");
        tool("space_resolve","Transform a local or world position and its velocity. Supply one direction only.",true,
                project,blueprint,part,instance,text("sourcePart","Source partition before merging"),
                new Field("local",false,coordinate),new Field("world",false,coordinate),
                new Field("point","boolean","Use continuous points for integral coordinates, instead of block cells"),
                new Field("velocity",false,triple),data("mount","Outer placement transform"));
        tool("sim_branch","Branch a saved simulation at a tick boundary with replacement inputs.",false,
                text("runId*","Parent run directory, report path or run identifier"),number("at*","Pre-action boundary in game ticks"),
                items("inputs*","object","Branch input events"),project,offline,text("trial","Selected parent trial"),
                data("environment","Environment overrides for this diagnostic run"));
        tool("design_query","Read a candidate, its ports and, when supplied, the matching report and diagnostics.",true,
                blueprint,report,instance,port,network,part,position,new Field("min",false,position.schema),new Field("max",false,position.schema),
                number("offset","Start index"),number("limit","Page size"));
        tool("trace_read","Read a time window of recorded port activity from a simulation report, optionally exporting an offline scene to a new file.",false,
                text("report*","Simulation report path"),port,number("from","First game tick"),number("to","Last game tick"),
                text("trial","Trial identifier"),number("offset","Sample offset from the previous next field"),
                number("limit","Maximum number of boundary samples"),selected,event,part,position,network,instance,
                new Field("cursor",false,obj("oneOf",List.of(obj("type","object"),obj("type","string")))),
                text("view","summary, waveform, events, stats, scene, instances, breakpoints or evidence"),
                text("evidenceRef","Observed samples or events from a member explanation"),pageRef,text("phase","pre, action, tick or post"),out,new Field("min",false,position.schema),new Field("max",false,position.schema));
        tool("source_locate","Trace a cell or port to source, or a logical symbol to the archived implementation.",true,
                text("view","logic for bidirectional symbol lookup"),text("symbol","Declaration name in the specified instance"),
                text("symbolRef","Candidate-bound declaration reference"),number("word","Array row"),number("bit","Bit index"),pageRef,
                blueprint,instance,position,port,part,network,text("state","Block state field"),number("entity","Entity index"),
                number("slot","Inventory slot"),report,text("trial","Trial identifier"),event,number("from","First tick"),number("to","Last tick"),
                number("offset","Start index"),number("limit","Page size"));
        Field changes = items("changes*","object","Approved argument edits");
        changes.schema.add("items",obj("type","object","properties",obj(
                "path",obj("type","string","description","Instance argument, e.g. b.tail"),
                "before",obj("type","string","description","Expected current literal, e.g. 3rt"),
                "value",obj("type","string","description","Replacement RSL literal, e.g. 2rt")),
                "required",List.of("path","value"),"additionalProperties",false));
        Field authorization=data("authorization","Narrow the project grant by actor, rootJobId, candidateId, baseRevision and paths");
        Field proposal=text("proposalId","Exact reviewed proposal. Apply in the same root job");
        Field[] patch={project,text("role","Selected original role"),text("baseRevision*","Expected source revision"),changes,blueprint,spec,test,authorization,proposal,
                text("actor","Requesting principal"),report,budget};
        tool("design_patch_preview","Evaluate authorized edits in memory and show changes, affected instances and pending verification.",false,patch);
        var apply=new java.util.ArrayList<>(List.of(patch));
        apply.add(out);
        tool("design_patch","Apply authorized edits to the exact source revision. Return the new revision and affected objects.",false,apply.toArray(Field[]::new));
        tool("candidate_save","Save a selected candidate and its associated verification report.",false,
                project,blueprint,report,spec,test,text("name","Candidate label"),text("version","Candidate package version"),
                text("source","Candidate module source"),items("reports","string","Selected run IDs or paths"));
        Field workspace=text("project*","Local RSL project directory");
        Field evidence=text("report*","Original run ID, run directory or report file");
        Field targetRole=text("role","Role to inspect or revise within the original group");
        Field principal=text("actor","Requesting principal");
        tool("design_diagnose","Read a verified failure, its upstream source and the relevant trace window.",true,
                workspace,evidence,selected,targetRole,text("view","explain for observed values and evidence references"),
                text("problemRef","Select one problem from job_result or an explanation"),
                text("section","problems, metrics, conditions, gaps, requirements, comparison or flow"),
                text("trial","Trial identifier for a flow check"),number("planCheckIndex","Zero-based flow check index in the plan"),
                pageRef,pageStart,pageSize);
        tool("design_repair_preview","Preview a permitted single-site correction against the selected report. Does not save a candidate.",false,
                workspace,evidence,selected,targetRole,principal,authorization);
        tool("design_repair","Reproduce a failure, apply a permitted single-site change and rerun the original acceptance group. Returns a job.",false,
                workspace,evidence,selected,targetRole,principal,authorization,proposal,offline);
        tool("design_route_repair","Reproduce an array fault, reroute an authorized network and verify from a fresh baseline. Returns a job.",false,
                text("project*","Local RSL project directory"),blueprint,text("scene","Routing scene name"),report,test,group,roles,
                items("interference","integer","Observed interference coordinates"),new Field("compareFull","boolean","Re-solve fully in the same budget"),
                items("authorizedNetworks*","string","Permitted subset of project routing grants"),
                text("baseRevision","Expected project revision"),spec,budget);
        tool("design_impl_repair","Reproduce an observed failure and recheck authorized implementations of one instance. Returns a job.",false,
                text("project*","Local RSL project directory"),blueprint,text("report*","Original failure report path"),
                text("instance*","Instance with explicit using"),text("baseRevision*","Expected project revision"),
                items("implementations","string","Restrict the implementations allowed by the project"),spec,
                text("role","Role to revise within the original group"),text("actor","Account requesting the revision"),
                data("authorization","Narrow the original implementation grant"),budget);
        tool("deployment_view","Export the actual placement from a stopped, locally owned world as an independent simulation candidate.",false,
                blueprint,project,test,spec,text("world*","Stopped world directory"),text("deploymentId*","Deployment in world/rsl/build"),
                new Field("planRevision",true,obj("oneOf",List.of(obj("type","integer"),obj("type","string")))),
                text("out*","New .rsbp outside the source world"));
        Field[] deploy = {blueprint,placement,session,text("name","Deployment label"),
                new Field("target",false,position.schema),text("mode","Construction mode"),
                text("up","Up axis"),text("forward","Forward axis"),text("mirror","Local mirror axis"),
                new Field("anchor",false,obj("oneOf",List.of(obj("type","string"),obj("type","object")))),
                data("mounts","Per-part target, anchor and orientation")};
        tool("projection_preview","Preview a candidate at a placement without placing blocks.",true,
                deploy);
        tool("build_plan","Prepare a construction plan and difference list for a placement.",false,
                deploy);
        for (String action : List.of("build_apply","build_resume")) {
            tool(action,action.equals("build_apply") ?
                    "Execute an authorized build plan. Can consume items and change the current world." :
                    "Reconcile and resume a paused build. Can consume items and change the current world.",false,
                    text("placementId*","Target deployment mapping"),
                    new Field("planRevision",true,obj("description","Approved build plan revision",
                            "oneOf",List.of(obj("type","integer"),obj("type","string")))),
                    text("sessionId*","Local path to the authorized session grantFile"),
                    number("count","Number of approved steps to apply"));
        }
        tool("build_status","Read the current state of an authorized placement and plan.",true,
                text("placementId*","Target deployment mapping"),text("sessionId*","Local path to the session grantFile"),number("page","Page number"));
        tool("job_status","Read a job's current state and counts.",true,job);
        tool("job_events","Read new progress events and a cursor for the next request.",true,job,
                number("after","Last acknowledged event sequence, initially 0"),number("limit","Maximum events for this page"));
        tool("job_pause","Request a cooperative pause at the next safe search boundary.",false,job);
        tool("job_resume","Continue a paused job with its existing budget.",false,job);
        tool("job_cancel","Request cancellation while preserving completed results.",false,job);
        tool("job_result","Read the full result, a native summary, logical checkpoints or circuit checks.",true,job,
                new Field("includeRequirements","boolean","Include pending requirements for view=summary"),
                text("view","summary, logic or circuit"),number("attempt","One-based submission. Required with pageRef. Omit on the first page to select the latest."),pageRef,pageStart,pageSize);
    }

    static boolean known(String name) { return TOOLS.containsKey(name); }
    static List<JsonObject> list() { return List.copyOf(TOOLS.values()); }

    static void validate(String name, JsonObject args) {
        JsonObject schema = TOOLS.get(name).getAsJsonObject("inputSchema");
        JsonObject fields = schema.getAsJsonObject("properties");
        for (var key : schema.getAsJsonArray("required"))
            if (!args.has(key.getAsString())) throw new IllegalArgumentException("Missing argument "+key.getAsString());
        if (schema.has("allOf")) for (var group:schema.getAsJsonArray("allOf")) {
            var choices=group.getAsJsonObject().getAsJsonArray("anyOf").asList().stream()
                    .map(option->option.getAsJsonObject().getAsJsonArray("required").get(0).getAsString()).toList();
            if (choices.stream().noneMatch(args::has)) throw new IllegalArgumentException("Expected one of "+choices);
        }
        for (var e : args.entrySet()) {
            if (!fields.has(e.getKey())) throw new IllegalArgumentException("Unknown argument "+e.getKey());
            if (!matches(fields.getAsJsonObject(e.getKey()),e.getValue()))
                throw new IllegalArgumentException("Wrong type or shape for "+e.getKey());
        }
    }

    private static boolean matches(JsonObject schema, JsonElement value) {
        if (schema.has("enum") && !schema.getAsJsonArray("enum").contains(value)) return false;
        if (schema.has("oneOf")) {
            for (var choice : schema.getAsJsonArray("oneOf")) if (matches(choice.getAsJsonObject(),value)) return true;
            return false;
        }
        return switch (schema.get("type").getAsString()) {
            case "number" -> value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber();
            case "integer" -> value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()
                    && value.getAsBigDecimal().stripTrailingZeros().scale()<=0;
            case "string" -> value.isJsonPrimitive() && value.getAsJsonPrimitive().isString();
            case "boolean" -> value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean();
            case "object" -> {
                if (!value.isJsonObject()) yield false;
                if (schema.has("properties")) {
                    var input = value.getAsJsonObject();
                    var fields = schema.getAsJsonObject("properties");
                    for (var required : schema.getAsJsonArray("required"))
                        if (!input.has(required.getAsString())) yield false;
                    for (var e:input.entrySet())
                        if (!fields.has(e.getKey()) || !matches(fields.getAsJsonObject(e.getKey()),e.getValue())) yield false;
                }
                yield true;
            }
            case "array" -> {
                if (!value.isJsonArray()) yield false;
                var array = value.getAsJsonArray();
                if (schema.has("minItems") && array.size()<schema.get("minItems").getAsInt() ||
                        schema.has("maxItems") && array.size()>schema.get("maxItems").getAsInt()) yield false;
                yield array.asList().stream().allMatch(item -> matches(schema.getAsJsonObject("items"),item));
            }
            default -> false;
        };
    }
}
