package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.compiler.RslCompiler;
import dev.rsl.core.*;
import dev.rsl.history.WorldCopy;
import dev.rsl.profile.TargetProfile;
import dev.rsl.project.Project;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** Frozen predicates and their grouping live independently of mutable source and selected implementations. */
final class Acceptance {
    private Acceptance() {}

    record Member(String role,Scenario scenario) {}
    record Group(String specId,String revision,JsonObject rule,List<Member> members,String semanticRevision) {
        Group(String specId,String revision,JsonObject rule,List<Member> members) {
            this(specId,revision,rule,members,members==null || members.isEmpty() || members.getFirst()==null
                    || members.getFirst().scenario==null?null:Semantics.revision(members.getFirst().scenario.dependencies()));
        }
        Group {
            if (members==null || members.stream().anyMatch(Objects::isNull))
                throw new IllegalArgumentException("MISSING_DEPENDENCY acceptance.members");
            members=List.copyOf(members);
        }
        Scenario plan(int index) {
            var member=members.get(index).scenario;
            return specId.equals(member.specId())?member:member.memberOf(specId,index);
        }
    }
    record Bound(Path blueprint,Blueprint physical,Path profile,String role,Scenario plan) {}
    record Selection(Path root,Group group,List<Bound> members,Path runs) {}

    private static JsonObject leaf(int index) { return obj("member",index); }
    static Group single(Scenario scenario,String revision) {
        return new Group(scenario.specId(),revision,leaf(0),List.of(new Member("dut",scenario)));
    }
    private static String identity(JsonObject rule,List<Member> members) {
        if (members.size()==1 && "dut".equals(members.getFirst().role) && rule.equals(leaf(0)))
            return members.getFirst().scenario.specId();
        var terms=new JsonArray();
        for (var member:members) terms.add(obj("role",member.role,"memberSpecId",member.scenario.specId()));
        return Scenario.identity("spec",obj("rule",rule,"members",terms));
    }
    private static void checkRule(JsonObject rule,List<Integer> order) {
        if (rule.size()==1 && rule.has("member")) { order.add(rule.get("member").getAsInt()); return; }
        String join=rule.has("all")?"all":"any";
        if (rule.size()!=1 || !rule.has(join) || rule.getAsJsonArray(join).isEmpty())
            throw new IllegalArgumentException("INVALID_ACCEPTANCE_RULE "+rule);
        for (var child:rule.getAsJsonArray(join)) checkRule(child.getAsJsonObject(),order);
    }
    static void validate(Group group) {
        if (group.members==null || group.members.isEmpty() || group.rule==null)
            throw new IllegalArgumentException("MISSING_DEPENDENCY acceptance.members");
        try (var scope=Semantics.bind(Objects.requireNonNullElse(group.semanticRevision,Semantics.V2))) {
            validateMembers(group);
        }
    }
    private static void validateMembers(Group group) {
        var order=new ArrayList<Integer>();
        checkRule(group.rule,order);
        if (order.size()!=group.members.size()) throw new IllegalArgumentException("MISSING_DEPENDENCY acceptance.members "+order);
        for (int i=0;i<order.size();i++) {
            if (order.get(i)!=i) throw new IllegalArgumentException("INVALID_ACCEPTANCE_ORDER "+order);
            var member=group.members.get(i);
            if (member.scenario==null || member.role==null || member.role.isBlank())
                throw new IllegalArgumentException("MISSING_DEPENDENCY acceptance.member "+i);
            var scenario=member.scenario;
            if (scenario.dependencies()==null || scenario.trials()==null || scenario.trials().isEmpty())
                throw new IllegalArgumentException("MISSING_DEPENDENCY "+scenario.name()+" trials/dependencies");
            Semantics.requireCurrent(null,scenario);
            scenario.validateContract();
            if (scenario.dependencies().has("memberSpecId"))
                throw new IllegalArgumentException("MISSING_GROUP "+scenario.specId());
        }
        if (!identity(group.rule,group.members).equals(group.specId))
            throw new IllegalArgumentException("FROZEN_SPEC_CHANGED "+group.specId);
    }
    static String verdict(JsonObject rule,List<String> statuses) {
        return verdict(rule,statuses,true);
    }
    static String verdict(JsonObject rule,List<String> statuses,boolean modern) {
        if (rule.has("member")) return statuses.get(rule.get("member").getAsInt());
        boolean all=rule.has("all");
        var values=new LinkedHashSet<String>();
        for (var child:rule.getAsJsonArray(all?"all":"any")) values.add(verdict(child.getAsJsonObject(),statuses,modern));
        if (!all && values.contains("PASS")) return "PASS";
        if (modern && values.contains("ERROR")) return "ERROR";
        if (all && values.contains("FAIL")) return "FAIL";
        if (values.contains("ERROR")) return "ERROR";
        if (values.contains("INCONCLUSIVE")) return "INCONCLUSIVE";
        if (modern && all && values.size()>1) values.remove("MEASURE");
        if (values.contains("MEASURE")) return values.size()==1?"MEASURE":"INCONCLUSIVE";
        if (values.size()==1 && values.contains("PASS")) return "PASS";
        if (values.size()==1 && values.contains("FAIL")) return "FAIL";
        return "INCONCLUSIVE";
    }

    /** A passing alternative discharges only its own any-node. Preserve every
     * rejected alternative in the member reports, including its missing data. */
    static void required(JsonObject rule,List<String> statuses,BitSet members) {
        if(rule.has("member")) { members.set(rule.get("member").getAsInt());return; }
        boolean any=rule.has("any");
        boolean selected=any && verdict(rule,statuses).equals("PASS");
        for(var item:rule.getAsJsonArray(any?"any":"all")) {
            var child=item.getAsJsonObject();
            if(!selected || verdict(child,statuses).equals("PASS"))required(child,statuses,members);
        }
    }

    /** Parse before consulting any sidecar. Mixed selectors cannot silently become one another. */
    static JsonObject normalized(JsonObject a) { return normalized(a,false); }
    static JsonObject normalized(JsonObject a,boolean compiling) {
        var result=a.deepCopy();
        for (var key:List.of("specId","specFromRun","fromRun")) if (result.has(key)) {
            String canonical=key.equals("specId")?"spec":"spec-from-run";
            if (result.has(canonical)) throw new IllegalArgumentException("SELECTOR_CONFLICT "+key+" "+canonical);
            result.add(canonical,result.remove(key));
        }
        var supplied=List.of("test","group","tests","spec","spec-from-run").stream().filter(result::has).toList();
        if (supplied.size()>1) throw new IllegalArgumentException("SELECTOR_CONFLICT "+supplied);
        if (!result.has("test") && result.has("testParameters"))
            throw new IllegalArgumentException("TEST_PARAMETERS 须随测试名传入，组内参数写在对应成员");
        if (result.has("revision") && !(compiling && supplied.isEmpty()) && supplied.stream().noneMatch(k->List.of("test","group","tests").contains(k)))
            throw new IllegalArgumentException("SELECTOR_CONFLICT revision 只能与新建验收一起使用");
        if (result.has("tests")) result.add("group",obj("all",result.remove("tests")));
        return result;
    }
    static Path root(JsonObject a,Path candidate) {
        Path start=a.has("project")?path(a,"project"):candidate==null?Path.of("").toAbsolutePath():candidate.toAbsolutePath().getParent();
        for (Path p=start;p!=null;p=p.getParent())
            if (Files.isRegularFile(p.resolve("rsl.toml"))) return p;
        if (a.has("project")) return start;
        for (Path p=Path.of("").toAbsolutePath();p!=null;p=p.getParent())
            if (Files.isRegularFile(p.resolve("rsl.toml"))) return p;
        return candidate!=null?sidecars(candidate):home();
    }
    static Path indexDirectory(Path root,String kind) {
        var override=System.getenv("RSL_STATE_HOME");
        Path base=(override!=null && !override.isBlank())?
                Path.of(override).toAbsolutePath().resolve(Scenario.identity("project",new JsonPrimitive(root.toAbsolutePath().normalize().toString()))):
                root.resolve(".rsl/acceptance");
        return base.resolve(kind);
    }
    private static Path index(Path root,String kind,String id) {
        if (id==null || !id.matches("[a-zA-Z0-9_-]+")) throw new IllegalArgumentException("INVALID_REFERENCE "+id);
        return indexDirectory(root,kind).resolve(id+".json");
    }
    static Path register(Path root,Group group) throws IOException {
        validate(group);
        var dest=index(root,"specs",group.specId);
        if (Files.exists(dest)) {
            var old=readGroup(dest);
            if (!old.specId.equals(group.specId)) throw new IOException("SPEC_ID_MISMATCH "+dest);
        } else publish(dest,group);
        return dest;
    }
    static void recordRun(Path root,String id,Path dir,Group group) throws IOException {
        publish(index(root,"runs",id),obj("runId",id,"specId",group.specId,"semanticRevision",Semantics.current(),
                "path",dir.toAbsolutePath().normalize().toString()));
    }
    static void recordCandidate(Path root,Blueprint bp,Path file) throws IOException {
        publish(index(root,"candidates",bp.candidateId()),obj("candidateId",bp.candidateId(),"designId",bp.designId(),
                "profileId",bp.profileId(),"semanticRevision",Semantics.revision(bp.metadata()),"path",file.toAbsolutePath().normalize().toString()));
    }
    private static void publish(Path file,Object value) throws IOException {
        Files.createDirectories(file.getParent());
        var tmp=Files.createTempFile(file.getParent(),".new-",".tmp");
        try {
            Json.write(tmp,value);
            try { Files.move(tmp,file); } catch (FileAlreadyExistsException race) {
                if (!Json.read(tmp).equals(Json.read(file))) throw race;
            }
        } finally { Files.deleteIfExists(tmp); }
    }
    static Path lookup(Path root,String kind,String id) throws IOException {
        var file=index(root,kind,id);
        if (!Files.isRegularFile(file)) return null;
        var ref=Json.read(file);
        String field=kind.equals("runs")?"runId":"candidateId";
        if (!id.equals(str(ref,field,""))) throw new IOException("REFERENCE_MISMATCH "+id);
        return path(ref,"path");
    }
    static Path candidate(JsonObject a,String ref) throws IOException {
        if (ref.matches("[a-zA-Z0-9_-]+") && !Files.exists(Path.of(ref))) {
            var file=lookup(root(a,null),"candidates",ref);
            if (file==null) throw new IOException("MISSING_CANDIDATE "+ref);
            CandidatePublication.published(file);
            if (!BlueprintIO.readManifest(file).candidateId().equals(ref)) throw new IOException("CANDIDATE_MISMATCH "+ref);
            return file;
        }
        return CandidatePublication.published(Path.of(ref).toAbsolutePath().normalize());
    }
    static Group readGroup(Path source) throws IOException {
        if (!Files.isRegularFile(source)) throw new IOException("MISSING_SPEC "+source);
        var data=Json.read(source);
        if (data.has("members") || data.has("rule")) {
            var group=Json.GSON.fromJson(data,Group.class);
            validate(group);
            return group;
        }
        if (!data.has("dependencies") || !data.has("trials")) throw new IOException("MISSING_DEPENDENCY "+source+" dependencies/trials");
        var plan=Json.GSON.fromJson(data,Scenario.class);
        var full=source.resolveSibling("acceptance.json");
        boolean grouped=plan.dependencies().has("memberSpecId");
        if (grouped || source.getFileName().toString().equals("scenario.json") && Files.isRegularFile(full)) {
            if (source.equals(full) || !Files.isRegularFile(full)) throw new IOException("MISSING_GROUP "+plan.specId());
            var group=readGroup(full);
            int index=grouped && plan.dependencies().has("memberIndex")?plan.dependencies().get("memberIndex").getAsInt():grouped?-1:0;
            if (!group.specId.equals(plan.specId()) || index<0 || index>=group.members.size() || !plan.sameExecution(group.plan(index)))
                throw new IOException("MEMBER_PLAN_MISMATCH "+plan.specId());
            return group;
        }
        var group=single(plan,null);
        validate(group);
        return group;
    }
    static Group frozen(JsonObject a,Path root,Path candidate) throws IOException {
        if (a.has("spec-from-run")) {
            String ref=require(a,"spec-from-run");
            var dir=runDir(obj("runId",ref,"project",root.toString()));
            var report=dir.resolve("report.json");
            if (!Files.isRegularFile(report)) throw new IOException("MISSING_RUN "+ref+" "+report);
            var prior=Json.read(report);
            if (ref.matches("[a-zA-Z0-9_-]+") && !ref.equals(str(prior,"runId","")))
                throw new IOException("RUN_ID_MISMATCH "+ref);
            Path full=dir.resolve("acceptance.json");
            if (!Files.exists(full) && prior.has("groupRunId"))
                throw new IOException("MISSING_GROUP "+str(prior,"specId","")+" "+full);
            var group=readGroup(Files.isRegularFile(full)?full:dir.resolve("scenario.json"));
            if (!group.specId.equals(str(prior,"specId",""))) throw new IOException("SPEC_ID_MISMATCH "+report);
            return group;
        }
        if (a.has("spec")) {
            String ref=require(a,"spec");
            if (ref.matches("[a-zA-Z0-9_-]+")) {
                var group=readGroup(index(root,"specs",ref));
                if (!group.specId.equals(ref)) throw new IOException("SPEC_ID_MISMATCH "+ref);
                return group;
            }
            return readGroup(path(a,"spec"));
        }
        if (candidate==null) throw new IllegalArgumentException("MISSING_SPEC 指定规格号或旧运行号");
        var sidecar=sidecars(candidate).resolve("scenario.json");
        return Files.isRegularFile(sidecar)?readGroup(sidecar):null;
    }
    static Path exportPath(JsonObject request,Path root,Path bp) throws IOException {
        var a=normalized(request);
        if (a.has("spec") && !require(a,"spec").matches("[a-zA-Z0-9_-]+")) {
            var file=path(a,"spec");
            var raw=Json.read(file);
            if (raw.has("dependencies") && !raw.getAsJsonObject("dependencies").has("contractFormat")) {
                var plan=Json.GSON.fromJson(raw,Scenario.class);
                plan.validateContract();
                return file;
            }
            var group=readGroup(file);
            if (raw.has("dependencies") && (group.revision()!=null || raw.getAsJsonObject("dependencies").has("memberSpecId")))
                return file.resolveSibling("acceptance.json");
            return file;
        }
        var group=frozen(a,root,bp);
        if (group==null) throw new IOException("MISSING_SPEC 导出需要已冻结的验收");
        return register(root,group);
    }

    static JsonObject imported(JsonObject report,Path root) throws IOException {
        var result=CompatibilityTools.imported(report,root);
        if (!yes(result,"currentSemantics",false) || !result.getAsJsonArray("missingFiles").isEmpty()) return result;
        var file=root.resolve(require(report,"blueprint")).normalize();
        var bp=BlueprintIO.read(file);
        var group=readGroup(root.resolve(require(report,"spec")).normalize());
        if (!bp.candidateId().equals(require(report,"candidateId")) || !bp.designId().equals(require(report,"designId"))
                || !bp.profileId().equals(require(report,"profileId")) || !group.specId.equals(require(report,"specId")))
            throw new IOException("BUNDLE_REFERENCE_MISMATCH");
        recordCandidate(root,bp,file);
        register(root,group);
        var history=new JsonArray();
        Path runs=root.resolve("out/runs");
        if (Files.isDirectory(runs)) try (var dirs=Files.list(runs)) {
            for (var dir:dirs.filter(Files::isDirectory).sorted().toList()) {
                var archived=dir.resolve("report.json");
                if (!Files.isRegularFile(archived)) continue;
                var data=Json.read(archived);
                if (!data.has("runId") || !group.specId.equals(str(data,"specId",""))) continue;
                if (!data.has("members") && !bp.candidateId().equals(str(data,"candidateId",str(data,"fixtureId","")))) continue;
                if (!Files.isRegularFile(dir.resolve("acceptance.json")) && !Files.isRegularFile(dir.resolve("scenario.json"))) continue;
                String id=require(data,"runId");
                recordRun(root,id,dir,group);
                history.add(id);
            }
        }
        result.add("indexedRuns",history);
        return result;
    }

    static List<Scenario> resolveScenarios(JsonObject a,Path bpPath) throws IOException {
        var group=frozen(normalized(a),root(a,bpPath),bpPath);
        if (group==null) return List.of();
        var result=new ArrayList<Scenario>();
        for (int i=0;i<group.members.size();i++) result.add(group.plan(i));
        return List.copyOf(result);
    }
    static Scenario resolveScenario(JsonObject a,Path bpPath) throws IOException {
        var plans=resolveScenarios(a,bpPath);
        return plans.isEmpty()?null:plans.getFirst();
    }
    static JsonObject resolveRule(JsonObject a,Path bpPath) throws IOException {
        var group=frozen(normalized(a),root(a,bpPath),bpPath);
        return group==null?leaf(0):group.rule;
    }
    private record Request(String role,String test,JsonObject parameters) {}
    private static JsonObject parse(JsonElement item,List<Request> requests) {
        if (item.isJsonPrimitive() && item.getAsJsonPrimitive().isString()) item=obj("test",item);
        if (!item.isJsonObject()) throw new IllegalArgumentException("INVALID_ACCEPTANCE_RULE "+item);
        var node=item.getAsJsonObject();
        if (node.has("all") || node.has("any")) {
            String key=node.has("all")?"all":"any";
            if (node.size()!=1 || !node.get(key).isJsonArray() || node.getAsJsonArray(key).isEmpty())
                throw new IllegalArgumentException("INVALID_ACCEPTANCE_RULE "+node);
            var children=new JsonArray();
            for (var child:node.getAsJsonArray(key)) children.add(parse(child,requests));
            return obj(key,children);
        }
        for (var k:node.keySet()) if (!Set.of("test","testParameters","role").contains(k))
            throw new IllegalArgumentException("INVALID_ACCEPTANCE_FIELD "+k);
        String role=str(node,"role","dut");
        if (role.isBlank()) throw new IllegalArgumentException("EMPTY_ROLE");
        requests.add(new Request(role,require(node,"test"),node.getAsJsonObject("testParameters")));
        return leaf(requests.size()-1);
    }

    static Map<String,Path> bind(JsonObject a,Set<String> roles) throws IOException {
        var paths=new LinkedHashMap<String,Path>();
        var selected=a.getAsJsonObject("bindings");
        if (selected!=null) for (var e:selected.entrySet()) {
            if (!roles.contains(e.getKey())) throw new IllegalArgumentException("UNKNOWN_ROLE "+e.getKey());
            paths.put(e.getKey(),candidate(a,e.getValue().getAsString()));
        }
        if (a.has("blueprint")) {
            var file=candidate(a,require(a,"blueprint"));
            boolean used=false;
            for (String role:roles) if (!paths.containsKey(role)) { paths.put(role,file); used=true; }
            if (!used && !paths.containsValue(file)) throw new IllegalArgumentException("CANDIDATE_CONFLICT "+file);
        }
        for (String role:roles) if (!paths.containsKey(role)) throw new IllegalArgumentException("MISSING_CANDIDATE "+role);
        return paths;
    }
    private static Map<Path,Blueprint> open(Map<String,Path> bindings) throws IOException {
        var candidates=new LinkedHashMap<Path,Blueprint>();
        for (var path:bindings.values()) if (!candidates.containsKey(path)) candidates.put(path,BlueprintIO.read(path));
        return candidates;
    }
    static Selection select(JsonObject request) throws IOException { return select(request,true); }
    static Selection select(JsonObject request,boolean save) throws IOException {
        var a=normalized(request);
        Path initial=a.has("blueprint")?candidate(a,require(a,"blueprint")):null;
        Path base=root(a,initial);
        String revision;
        if (Files.isRegularFile(base.resolve("rsl.toml")) && (save || a.has("test") || a.has("group"))) {
            revision=Project.revisionAt(base);
        } else if (initial!=null) revision=BlueprintIO.readManifest(initial).semanticRevision();
        else if (a.has("bindings") && !a.getAsJsonObject("bindings").isEmpty()) {
            var first=a.getAsJsonObject("bindings").entrySet().iterator().next().getValue().getAsString();
            revision=BlueprintIO.readManifest(candidate(a,first)).semanticRevision();
        } else revision=Semantics.current();
        try (var scope=Semantics.bind(revision)) {
            return selectBound(a,save,initial,base);
        }
    }
    private static Selection selectBound(JsonObject a,boolean save,Path initial,Path base) throws IOException {
        Group group;
        Map<String,Path> files;
        Map<Path,Blueprint> artifacts;
        Project project=null;
        if (a.has("test") || a.has("group")) {
            var requests=new ArrayList<Request>();
            var rule=parse(a.has("group")?a.get("group"):obj("test",a.get("test")),requests);
            if (a.has("testParameters")) {
                var one=requests.getFirst();
                requests.set(0,new Request(one.role,one.test,a.getAsJsonObject("testParameters")));
            }
            var roles=new LinkedHashSet<String>();
            for (var r:requests) roles.add(r.role);
            files=bind(a,roles);
            artifacts=open(files);
            project=Project.open(base);
            base=project.root();
            var units=project.sources(requests.stream().map(Request::test).toArray(String[]::new));
            String revision=Compile.revision(project,units);
            if (a.has("revision") && !require(a,"revision").equals(revision))
                throw new IllegalArgumentException("STALE_REVISION "+require(a,"revision")+" / "+revision);
            var compiler=new RslCompiler(units,Compile.targetProfile(project),project.lock(),project.writePolicy(),project.editableParameters());
            var members=new ArrayList<Member>();
            for (var r:requests) {
                var bp=artifacts.get(files.get(r.role));
                var plan=compiler.scenario(r.test,bp,parameters(r.parameters),ParameterSource.origins(a,"testParameters"));
                plan=WorldCopy.freeze(plan,project.root());
                members.add(new Member(r.role,plan));
            }
            group=new Group(identity(rule,members),revision,rule,members);
        } else {
            if (initial==null && !a.has("spec") && !a.has("spec-from-run"))
                throw new IllegalArgumentException("MISSING_SPEC 指定测试、规格或旧运行及本次候选");
            group=frozen(a,base,initial);
            if (group==null) throw new IllegalArgumentException("MISSING_SPEC 指定测试、规格或旧运行");
            var roles=new LinkedHashSet<String>();
            for (var member:group.members) roles.add(member.role);
            files=bind(a,roles);
            artifacts=open(files);
        }
        validate(group);
        var bound=new ArrayList<Bound>();
        var profiles=new HashMap<Path,TargetProfile>();
        var missing=new ArrayList<String>();
        Path siteProfile=a.has("profile")?path(a,"profile"):
                a.has("project") && Files.isRegularFile(base.resolve("rsl.toml"))?Project.profileAt(base):null;
        if (siteProfile!=null && !Files.isRegularFile(siteProfile)) missing.add("target profile "+siteProfile);
        for (int i=0;i<group.members.size();i++) {
            String role=group.members.get(i).role;
            var plan=group.plan(i);
            var path=files.get(role);
            var bp=artifacts.get(path);
            plan.requireCompatible(bp);
            Path profile=sidecars(path).resolve("profile.json");
            if (!Files.isRegularFile(profile)) {
                if (Files.isRegularFile(base.resolve("rsl.toml"))) profile=Project.profileAt(base);
                if (!Files.isRegularFile(profile)) missing.add("profile "+profile);
            }
            if (Files.isRegularFile(profile)) {
                if (!profiles.containsKey(profile)) profiles.put(profile,TargetProfile.read(profile));
                if (!profiles.get(profile).id().equals(bp.profileId())) missing.add("RECOMPILE_REQUIRED "+profile+" "+bp.profileId());
                if (siteProfile!=null && Files.isRegularFile(siteProfile)) {
                    if (!profiles.containsKey(siteProfile)) profiles.put(siteProfile,TargetProfile.read(siteProfile));
                    CompatibilityTools.requireTarget(bp,plan,profiles.get(profile),profiles.get(siteProfile));
                }
            }
            for (String issue:WorldCopy.gaps(plan)) missing.add("world "+plan.name()+" "+issue);
            bound.add(new Bound(path,bp,profile,role,plan));
        }
        if (!missing.isEmpty()) throw new Missing(missing);
        if (save) register(base,group);
        Path runs=a.has("results")?path(a,"results"):base.resolve("out/runs");
        return new Selection(base,group,List.copyOf(bound),runs);
    }
    static final class Missing extends IOException {
        final List<String> missing;
        Missing(List<String> missing) {
            super("MISSING_DEPENDENCY "+String.join(" | ",missing));
            this.missing=List.copyOf(missing);
        }
    }

    static JsonObject describe(JsonObject input,boolean create) throws IOException {
        var a=normalized(input);
        if (!create && (a.has("test") || a.has("group"))) throw new IllegalArgumentException("SELECTOR_CONFLICT 新建规格请使用 freeze");
        if (create || a.has("blueprint") || a.has("bindings")) {
            var selected=select(a,create);
            var group=selected.group;
            var result=describe(group,selected.root);
            var bound=new JsonArray();
            for (var m:selected.members) bound.add(obj("role",m.role,"candidateId",m.physical.candidateId(),
                    "designId",m.physical.designId(),"profileId",m.physical.profileId(),"mapping",m.plan.mapping(m.physical),
                    "obligations",m.plan.obligations(m.physical)));
            result.add("bindings",bound);
            return result;
        }
        if (!a.has("spec") && !a.has("spec-from-run")) throw new IllegalArgumentException("MISSING_SPEC");
        var root=root(a,null);
        return describe(frozen(a,root,null),root);
    }
    static JsonObject describe(Group group,Path root) {
        var output=obj("specId",group.specId,"revision",group.revision,"rule",group.rule,"members",group.members,
                "semanticRevision",Semantics.revision(group.members.getFirst().scenario.dependencies()));
        var path=index(root,"specs",group.specId);
        if (Files.isRegularFile(path)) output.addProperty("spec",path.toString());
        var missing=new JsonArray();
        for (var member:group.members) for (String issue:WorldCopy.gaps(member.scenario))
            missing.add(obj("test",member.scenario.name(),"missing",issue));
        output.add("missing",missing);
        output.addProperty("retestAvailable",missing.isEmpty());
        return output;
    }
}
