package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.bridge.Bridge;
import dev.rsl.core.Json;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

public final class Main {
    private Main() {}
    private record Request(String op,JsonObject args) {}
    private static void help(PrintWriter out) {
        out.println("""
                RSL 0.1.0     Minecraft Java 26.4.1    Fabric
                rsl check [src/file.rsl] [--ast] [--project <dir>] [--test <name>] [--parameters @file] [--testParameters @file]
                rsl compile [entry] [--test <name> [--testParameters @file] | --spec <file>] [--parameters @file] [--out <file.rsbp|dir>]
                rsl test [test | --group @file | --spec <id|file> | --spec-from-run <run>] --blueprint <file.rsbp> [--report <file>]
                rsl freeze [test | --group @file] --blueprint <file.rsbp> [--revision <rev>] [--bindings @file]
                rsl review [--spec <id|file> | --spec-from-run <run>] --blueprint <file.rsbp> --reports @file
                rsl spec <id|file> | spec --spec-from-run <run>
                rsl ir [entry] --stage structure|logic|layout|physical [--from <file>] [--compare <file>] [--out <file>]
                rsl read <file.rsbp> [--full | --section x,y,z --part <id>]
                rsl reuse <file.rsbp> [--parent <file>] [--report <file>] [--fresh]
                rsl job <status|events|result|pause|resume|cancel> <jobId> [--after n --limit n]
                rsl logic-preview <test> --project <dir> [--test-parameters @file] [--json]
                rsl circuit-preview --project <dir> --candidate-id <id> --spec-id <id> [--root-job-id <id>] [--budget @file] [--json]
                rsl job result <jobId> --project <dir> --view summary|logic|circuit [--attempt n] [--include-requirements]
                rsl locate <blueprint> --project <dir> --view logic --part-id <part> --instance <path|.> --symbol <name> [--word n] [--bit n]
                rsl diagnose --project <dir> --report <run> --view explain [--section gaps|requirements|comparison|flow | --problem-ref id]
                rsl diagnose --project <dir> --report <run> --view explain --section flow --trial <id> --plan-check-index <n>
                rsl trace <run> --project <dir> --view evidence --evidence-ref <id> [--from 0 --to 20]
                rsl lock <preview|update> --project <dir> [--semantic-revision rev] [--out new-dir]
                rsl deployment-view <candidate> --world <stopped-world> --deployment-id <id> --plan-revision <n> --out <new.rsbp>
                rsl installation <candidateId|file.rsbp> [--spec <id> | --spec-from-run <run>] [--part name]
                rsl space <candidateId|file.rsbp> [--part name --instance path] --local x,y,z [--point --velocity x,y,z --mount @file]
                rsl patch-preview <candidate> --base-revision <revision> --changes @file [--authorization @file]
                rsl patch <candidate> --base-revision <revision> --changes @file [--proposal-id <id> --root-job-id <id>]
                rsl history <show|restore|branch> <runId> --at 4gt [--inputs @file]  |  history compare <parent> <child>
                rsl diagnose|repair-preview|repair --project <dir> --report <run|file> [--blueprint <id|file>]
                rsl route-repair|impl-repair --project <dir> --blueprint <id|file> [options]
                rsl build <preview|plan|status|apply|resume> --session-id <grant> [--placement-id <id> --plan-revision <rev>]
                rsl save <candidate> --name <id> --version <version> [--reports @file]  |  promote <id> --version <version>
                rsl profile-compare <file.rsbp> --profile <profile.json>
                rsl query <file.rsbp> [--report <file>] [--network <name> | --min x,y,z --max x,y,z] [--offset n --limit n]
                rsl trace <runId|report.json> [--port outB --from 0gt --to 12gt] [--view waveform|events|scene --out path]
                rsl locate <file.rsbp> [--instance b.path.bed --pos 2,1,0 | --port outB | --entity n] [--slot n | --state key | --report <run> --event n]
                rsl diff <parent.rsbp> <child.rsbp> [--view impact [--spec <id> [--role <name>]]]
                rsl search [query] | compare <name> <name> | inspect | optimize [entry]
                rsl pack <file.rsproj> --blueprint <file.rsbp> --spec <file> [--compact]
                rsl unpack <file.rsproj> --out <dir>
                rsl export <file.rsbp> --out <file.nbt|file.litematic>
                rsl import <file.nbt|file.litematic> --out <file.rsbp>
                rsl api <operation> [<JSON|@file>]   |   rsl serve   |   rsl mcp
                支持 --project 指定工程、--json 供程序读取。--budget @file 设置额度，--rootJobId 续用同一委托。默认离线执行。""");
    }
    public static void main(String[] argv) {
        var out=new PrintWriter(new OutputStreamWriter(System.out,StandardCharsets.UTF_8),true);
        if(argv.length==0||Set.of("help","--help","-h").contains(argv[0])) { help(out);return; }
        boolean json=Arrays.asList(argv).contains("--json");
        int exit=0;
        try(var api=new RslApi()) {
            if(argv[0].equals("mcp")||argv[0].equals("serve")) {
                Bridge.serve(argv[0].equals("mcp"),api::call);return;
            }
            var req=parse(argv);
            JsonObject result=api.execute(req.op,req.args);
            if (argv[0].equals("circuit-preview")) result=CircuitTool.summary(result);
            var serializer=result.has("viewVersion") || req.op.equals("circuit_preview") || req.op.equals("job_result")
                    ?Json.GSON.newBuilder().serializeNulls().create():Json.GSON;
            out.println(json?serializer.toJson(result):readable(req.op,result));
            exit=switch(str(result,"status","")) {
                case "FAIL","NO_SOLUTION" -> 1;
                case "ERROR","BUDGET_EXHAUSTED","CANCELLED" -> 2;
                case "SEARCH_STALLED","INCONCLUSIVE","NOT_VERIFIED","RECOMPILE_REQUIRED","HISTORICAL" -> 3;
                default -> 0;
            };
        } catch(Exception e) {
            var error=RslApi.error(argv[0],e);
            out.println(json?Json.GSON.toJson(error):"ERROR  "+e.getMessage());
            if(Boolean.getBoolean("rsl.debug"))e.printStackTrace(System.err);
            exit=2;
        }
        if(exit!=0)System.exit(exit);
    }
    private static Request parse(String[] argv) throws IOException {
        String cmd=argv[0];
        var pos=new ArrayList<String>();
        JsonObject args=new JsonObject();
        for(int i=1;i<argv.length;i++) {
            String arg=argv[i];
            if(arg.equals("--json"))continue;
            if(!arg.startsWith("--")) { pos.add(arg);continue; }
            String key=switch (arg.substring(2)) {
                case "problem-ref" -> "problemRef";
                case "evidence-ref" -> "evidenceRef";
                case "page-ref" -> "pageRef";
                case "plan-check-index" -> "planCheckIndex";
                case "symbol-ref" -> "symbolRef";
                case "include-requirements" -> "includeRequirements";
                case "semantic-revision" -> "semanticRevision";
                case "farm-plan" -> "farmPlan";
                case "farm-slots" -> "farmSlots";
                case "root-job-id" -> "rootJobId";
                case "new-task" -> "newTask";
                case "spec-id" -> "specId";
                case "candidate-id" -> "candidateId";
                case "profile-id" -> "profileId";
                case "base-revision" -> "baseRevision";
                case "proposal-id" -> "proposalId";
                case "session-id" -> "sessionId";
                case "plan-revision" -> "planRevision";
                case "placement-id" -> "placementId";
                case "deployment-id" -> "deploymentId";
                case "source-part" -> "sourcePart";
                case "part-id" -> "partId";
                case "part" -> Set.of("space","installation","locate","trace","query").contains(cmd)?"partId":"part";
                case "incremental-from" -> "incrementalFrom";
                case "compare-full" -> "compareFull";
                case "test-parameters" -> "testParameters";
                default -> arg.substring(2);
            };
            if (args.has(key)) throw new IllegalArgumentException("SELECTOR_CONFLICT 重复选项 "+arg);
            if(Set.of("ast","offline","candidates","includeCandidates","point","full","fresh","newTask","compareFull","includeRequirements","compact").contains(key)) {args.addProperty(key,true);continue;}
            if(key.equals("online")) { args.addProperty("offline",false);continue; }
            if(++i==argv.length)throw new IllegalArgumentException("选项缺值 "+arg);
            String value=argv[i];
            if (key.equals("from") && cmd.equals("ir")) args.addProperty(key,value);
            else if (key.equals("offset") && cmd.equals("import") || Set.of("local","velocity","world","target","pos","cursor","anchor","environment","source").contains(key)
                    && (value.startsWith("[") || value.startsWith("{") || value.startsWith("@"))) {
                if (value.startsWith("@") || value.startsWith("[") || value.startsWith("{")) args.add(key,read(value));
                else args.add(key,Json.GSON.toJsonTree(pos(new JsonPrimitive(value))));
            }
            else if(Set.of("from","to","at","attempt","limit","offset","planCheckIndex","count","page","after","slot","word","bit","entity","event","maxVolume","maxWidth","maxHeight","maxDepth","maxDelayGt").contains(key))
                args.addProperty(key,Integer.parseInt(value.replaceFirst("gt$","")));
            else if (key.equals("parameters") || key.equals("testParameters")) {
                boolean file=value.startsWith("@");
                String raw=file?Files.readString(Path.of(value.substring(1))):value;
                args.add(key,JsonParser.parseString(raw).getAsJsonObject());
                args.add(ParameterSource.key(key),Json.GSON.toJsonTree(ParameterSource.locate(file?value.substring(1):"--"+key,raw)));
            }
            else if(Set.of("group","tests","bindings","reports","changes","budget","inputs","objectives","tags","interfaces","extras","cases","variants","debug","conditions","authorizedNetworks","implementations","mounts","mount","scales","weights","sites","interference","authorization","pairedSites","directions","aggregates","constraints","filters","site","runs","checkpoints","samples","events","queries","checks","plan","gaps","facts","operations","farmPlan","farmSlots").contains(key))
                args.add(key,read(value));
            // Some Windows shells discard an empty argument when launching a batch file.
            else if(cmd.equals("locate") && key.equals("instance") && value.equals("."))args.addProperty(key,"");
            else args.addProperty(key,value);
        }
        String operation=switch(cmd) {
            case "check" -> {take(args,pos,"source");yield "design_check";}
            case "inspect" -> "project_inspect";
            case "logic-preview" -> {take(args,pos,"test");yield "logic_preview";}
            case "circuit-preview" -> "circuit_preview";
            case "compile" -> {take(args,pos,"entry");yield "design_compile";}
            case "optimize" -> {take(args,pos,"entry");yield "design_optimize";}
            case "freeze" -> {take(args,pos,"test");yield "spec_freeze";}
            case "review" -> {take(args,pos,"spec");yield "acceptance_review";}
            case "spec" -> {take(args,pos,"spec");yield "spec_read";}
            case "ir" -> {take(args,pos,"entry");yield "design_ir";}
            case "read" -> {take(args,pos,"blueprint");yield "blueprint_read";}
            case "reuse" -> {take(args,pos,"blueprint");yield "reuse_check";}
            case "lock" -> {
                if (pos.isEmpty() || !Set.of("preview","update").contains(pos.getFirst()))
                    throw new IllegalArgumentException("需要 lock preview 或 lock update");
                yield "lock_"+pos.removeFirst();
            }
            case "job" -> {
                if (pos.isEmpty()) throw new IllegalArgumentException("需要任务操作和任务号");
                String action=pos.removeFirst();
                take(args,pos,"jobId");
                yield "job_"+action;
            }
            case "test" -> {take(args,pos,"test");yield "sim_run";}
            case "trace" -> {take(args,pos,"report");yield "trace_read";}
            case "profile-compare" -> {take(args,pos,"blueprint");yield "profile_compare";}
            case "query" -> {take(args,pos,"blueprint");yield "design_query";}
            case "locate" -> {take(args,pos,"blueprint");yield "source_locate";}
            case "space" -> {take(args,pos,"blueprint");yield "space_resolve";}
            case "deployment-view" -> {take(args,pos,"blueprint");yield "deployment_view";}
            case "installation" -> {take(args,pos,"blueprint");yield "installation_read";}
            case "patch-preview","patch" -> {take(args,pos,"blueprint");yield cmd.equals("patch")?"design_patch":"design_patch_preview";}
            case "save" -> {take(args,pos,"blueprint");yield "candidate_save";}
            case "promote" -> {take(args,pos,"id");yield "library_promote";}
            case "history" -> {
                if (pos.isEmpty()) throw new IllegalArgumentException("需要历史操作名");
                var action=pos.removeFirst();
                if (action.equals("compare")) {take(args,pos,"parent");take(args,pos,"child");}
                else take(args,pos,"runId");
                yield action.equals("branch")?"sim_branch":"history_"+action;
            }
            case "diagnose","repair-preview","repair","route-repair","impl-repair" -> "design_"+cmd.replace('-','_');
            case "build" -> {
                if (pos.isEmpty()) throw new IllegalArgumentException("需要操作名");
                var action=pos.removeFirst().replace('-','_');
                if (Set.of("plan","preview").contains(action)) take(args,pos,"blueprint");
                yield action.equals("preview")?"projection_preview":cmd+"_"+action;
            }
            case "logistics" -> "logistics_review";
            case "statistics" -> "farm_statistics";
            case "diff" -> {take(args,pos,"parent");take(args,pos,"child");yield "design_diff";}
            case "search" -> {take(args,pos,"query");yield "library_search";}
            case "compare" -> {args.add("names",Json.GSON.toJsonTree(pos));pos.clear();yield "library_compare";}
            case "pack" -> {take(args,pos,"out");yield "project_export";}
            case "unpack" -> {take(args,pos,"archive");yield "project_import";}
            case "export" -> {take(args,pos,"blueprint");yield "structure_export";}
            case "import" -> {take(args,pos,"source");yield "structure_import";}
            case "api" -> {
                if(pos.isEmpty())throw new IllegalArgumentException("需要操作名");
                String op=pos.removeFirst();
                if(!pos.isEmpty())for(var e:read(pos.removeFirst()).getAsJsonObject().entrySet()) {
                    if(args.has(e.getKey()))throw new IllegalArgumentException("SELECTOR_CONFLICT "+e.getKey());
                    args.add(e.getKey(),e.getValue());
                }
                yield op;
            }
            default -> throw new IllegalArgumentException("未知命令 "+cmd+"，使用 rsl help 查看用法");
        };
        if(!pos.isEmpty())throw new IllegalArgumentException("多余参数 "+pos);
        return new Request(operation,args);
    }
    private static void take(JsonObject a,List<String> values,String key) {
        if(!values.isEmpty()) {
            if (a.has(key)) throw new IllegalArgumentException("SELECTOR_CONFLICT "+key);
            a.addProperty(key,values.removeFirst());
        }
    }
    private static JsonElement read(String value) throws IOException {
        return JsonParser.parseString(value.startsWith("@")?Files.readString(Path.of(value.substring(1))):value);
    }
    private static String readable(String op,JsonObject r) {
        if (r.has("viewVersion") || op.equals("circuit_preview")) return Json.PRETTY.newBuilder().serializeNulls().create().toJson(r);
        StringBuilder s=new StringBuilder();
        s.append(str(r,"status",op)).append("  ").append(str(r,"test",str(r,"entry",str(r,"name",""))));
        for(String key:List.of("cells","blueprint","candidateId","specId","runId","rootJobId","report","revision","code","historicalStatus","assertionStatus","message"))
            if(r.has(key) && r.get(key).isJsonPrimitive())s.append('\n').append(key).append("  ").append(r.get(key).getAsString());
        if (r.has("budget") && r.get("budget").isJsonObject()) {
            var account=r.getAsJsonObject("budget");
            s.append('\n').append("预算  已用 ").append(str(account,"used","?")).append("  在途 ")
                    .append(str(account,"allocated","?")).append("  剩余 ").append(str(account,"remaining","?"));
        }
        if (r.has("warnings")) for (var warning:r.getAsJsonArray("warnings")) s.append("\n  ").append(warning.isJsonPrimitive()?warning.getAsString():warning);
        if(r.has("ports") && r.get("ports").isJsonObject())r.getAsJsonObject("ports").entrySet().forEach(e->
                s.append("\n  ").append(e.getKey()).append("  ").append(e.getValue().isJsonPrimitive()?e.getValue().getAsString():e.getValue()));
        if(r.has("diagnostics"))for(var item:r.getAsJsonArray("diagnostics")) {
            var d=item.getAsJsonObject();
            s.append("\n  ").append(str(d,"code","")).append(' ').append(str(d,"message",str(d,"port","")));
            if(d.has("expectedGt"))s.append("  期望 ").append(str(d,"expectedGt","?")).append("gt  实测 ")
                    .append(str(d,"observedGt","?")).append("gt");
            if(d.has("effectiveValue"))s.append("  实参 ").append(d.get("effectiveValue"));
            if(d.has("source") && d.get("source").isJsonObject()) {
                var source=d.getAsJsonObject("source");
                s.append("  ").append(str(source,"file","")).append('(').append(str(source,"line",""))
                        .append(',').append(str(source,"column","")).append(")  ").append(str(source,"path",""));
            }
            for(String key:List.of("probeWorld","upstreamWorld"))if(d.has(key))s.append("  (").append(pos(d.get(key)).key()).append(')');
        }
        if (op.equals("source_locate") && r.has("machinePos") && r.has("sources")) {
            s.append("\n分区  ").append(str(r,"partId","main"))
                    .append("  机器坐标 (").append(pos(r.get("machinePos")).key()).append(")");
            if (r.has("localPos")) s.append("  局部坐标 (").append(pos(r.get("localPos")).key()).append(")");
            if (r.has("cell")) {
                var cell=r.getAsJsonObject("cell");
                s.append("\n").append(str(cell,"block","")).append("  ").append(str(r,"owner",""));
                if (cell.has("state")) s.append("  ").append(cell.get("state"));
            }
            for (var entry:r.getAsJsonObject("sources").entrySet()) {
                if (!entry.getValue().isJsonObject()) continue;
                var location=entry.getValue().getAsJsonObject();
                s.append("\n  ").append(entry.getKey()).append("  ").append(str(location,"file","?"))
                        .append(':').append(str(location,"line","?")).append(':').append(str(location,"column","?"))
                        .append("  ").append(str(location,"path",""));
            }
            if (r.has("upstreamMachinePos") && !r.get("machinePos").equals(r.get("upstreamMachinePos")))
                s.append("\n上游  (").append(pos(r.get("upstreamMachinePos")).key()).append(")  ").append(str(r,"upstream",""));
            return s.append("\n加 --json 可查看完整来源链和事件。").toString();
        }
        if(op.startsWith("job_")||op.startsWith("spec_")||op.startsWith("history_")||op.startsWith("build_")||
                Set.of("design_diagnose","design_repair_preview","design_repair","design_route_repair","design_impl_repair","installation_read","space_resolve","design_patch_preview","logistics_review","farm_statistics","projection_preview","structure_export","structure_import").contains(op)||r.has("members")||r.has("items")||r.has("ast")||!r.has("status")||Set.of("source_locate","trace_read","project_inspect","design_optimize","design_patch",
                "design_ir","blueprint_read","reuse_check","profile_compare","library_compare","library_search","project_import","project_export").contains(op))
            return Json.PRETTY.toJson(r);
        return s.toString();
    }
}
