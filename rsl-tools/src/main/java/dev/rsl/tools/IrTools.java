package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.bridge.Jobs;
import dev.rsl.compiler.IrFiles;
import dev.rsl.compiler.RslCompiler;
import dev.rsl.core.*;
import dev.rsl.profile.ProfileComparison;
import dev.rsl.profile.TargetProfile;
import dev.rsl.project.Project;
import dev.rsl.route.WorkBudget;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** The --from branch intentionally opens neither a project nor the user's current target profile. */
final class IrTools {
    private IrTools() {}

    static JsonObject run(JsonObject args,WorkBudget budget) throws IOException {
        Path source=optional(args,"from"),out=optional(args,"out"),file=optional(args,"blueprint");
        if(args.has("candidateId"))throw new IllegalArgumentException("IR_SELECTOR 请用 --from 指定阶段存档，--blueprint 指定导出位置");
        if(file!=null && Files.exists(file))throw new FileAlreadyExistsException("候选已存在 "+file);
        if(file!=null && file.equals(out))throw new IllegalArgumentException("IR_OUTPUT 蓝图和 JSON 需分别指定输出位置");
        Project project=null;
        TargetProfile profile=null;
        JsonObject archive;
        String originalStage=null;
        if(source==null) {
            String stage=require(args,"stage");
            budget.spend(WorkBudget.Kind.PREPARATION,"read project and profile");
            project=project(args);
            String test=str(args,"test",null);
            String entry=str(args,"entry",test==null?project.entry():null);
            var units=project.sources(entry,test);
            profile=Compile.targetProfile(project);
            var compiler=new RslCompiler(units,profile,project.lock(),project.writePolicy(),project.editableParameters());
            archive=compiler.pause(entry,test,parameters(args.getAsJsonObject("parameters")),budget,
                    ParameterSource.origins(args),parameters(args.getAsJsonObject("testParameters")),
                    ParameterSource.origins(args,"testParameters"),stage);
            String revision=Compile.revision(project,units);
            if(args.has("revision") && !revision.equals(require(args,"revision")))
                throw new IllegalArgumentException("STALE_REVISION "+require(args,"revision")+" / "+revision);
            archive.addProperty("revision",revision);
            archive.getAsJsonObject("metadata").addProperty("revision",revision);
            archive.getAsJsonObject("metadata").add("editPolicy",obj("write",project.writePolicy(),
                    "parameters",project.editableParameters(),"networks",project.editableNetworks(),
                    "implementations",project.editableImplementations()));
        } else {
            for(String key:List.of("entry","parameters","test","testParameters","spec","revision"))
                if(args.has(key))throw new IllegalArgumentException("IR_SELECTOR --from 已固定 "+key);
            source=IrFiles.locate(source);
            var prior=IrFiles.read(source);
            originalStage=require(prior,"stage");
            if(originalStage.equals("layout") && (yes(args,"newTask",false) || Jobs.current()!=null && prior.has("rootJobId")
                    && !Jobs.current().jobId().equals(require(prior,"rootJobId"))))prior.addProperty("candidateCharged",false);
            archive=RslCompiler.resume(prior,str(args,"stage",originalStage),budget);
            if(prior.has("revision"))archive.add("revision",prior.get("revision"));
        }
        if(Jobs.current()!=null)archive.addProperty("rootJobId",Jobs.current().jobId());
        String stage=require(archive,"stage");
        if(file!=null && !stage.equals("physical"))throw new IllegalArgumentException("IR_STAGE --blueprint 需要 --stage physical");
        var result=obj("status","IR_OK","stage",stage,"entry",archive.get("entry"),"irId",archive.get("irId"),
                "designId",archive.get("designId"),"profileId",archive.get("profileId"),"instances",archive.getAsJsonArray("instances").size(),
                "operations",archive.getAsJsonArray("operations").size(),"networks",archive.getAsJsonArray("networks").size(),
                "obligations",archive.getAsJsonObject("metadata").getAsJsonArray("obligations").size());
        for(String key:List.of("previous","lineage","revision","candidateId","parts","ports","rootJobId"))
            if(archive.has(key))result.add(key,archive.get(key));
        if(args.has("compare"))try(var scope=Semantics.bind(Semantics.revision(archive))) {
            var comparison=RslCompiler.affected(IrFiles.read(IrFiles.locate(path(args,"compare"))),archive);
            result.add("comparison",comparison);
            result.add("invalidated",comparison.get("invalidated"));
        }
        if(stage.equals("physical")) {
            var bp=RslCompiler.materialize(archive);
            if(project!=null)CompatibilityTools.stamp(bp,profile,project);
            else if(!bp.metadata().has("targetRules")) {
                profile=TargetProfile.capture(RslCompiler.archivedCatalog(archive));
                ProfileComparison.stamp(bp,profile);
                MountMigration.stamp(bp);
            }
            archive.add("metadata",bp.metadata());
            result.addProperty("cells",bp.cells().size());
            if(file!=null) {
                var catalog=RslCompiler.archivedCatalog(archive);
                if(!bp.profileId().equals(TargetProfile.capture(catalog).id()))
                    throw new IllegalArgumentException("IR_PROFILE_ID");
                BlueprintIO.write(file,bp);
                if(!bp.equals(BlueprintIO.read(file)))throw new IOException("IR_BLUEPRINT_READBACK "+file);
                var dir=Files.createDirectories(file.resolveSibling(file.getFileName()+".files"));
                TargetProfile.write(dir.resolve("profile.json"),catalog);
                if(project!=null)Acceptance.recordCandidate(project.root(),bp,file);
                result.addProperty("blueprint",file.toString());
            }
        }
        if(args.has("pos") || args.has("instance"))result.add("selection",select(args,archive));
        if(out!=null) {
            IrFiles.write(out,archive);
            result.addProperty("ir",out.toString());
        } else if(source!=null && stage.equals(originalStage))result.addProperty("ir",source.toString());
        if(yes(args,"full",false) || out==null && !result.has("ir") && file==null)result.add("archive",archive);
        result.addProperty("message",stage+" · "+result.get("instances")+" 个实例，"+result.get("operations")+" 条操作"+
                (result.has("ir")?" · "+require(result,"ir"):"")+
                (result.has("invalidated")?" · 受影响 "+result.get("invalidated"):""));
        return result;
    }

    private static JsonObject select(JsonObject args,JsonObject archive) {
        var result=new JsonObject();
        String instance=str(args,"instance","");
        var paths=new LinkedHashSet<String>();
        var contacts=new JsonArray();
        if(args.has("instance") && !instance.isEmpty() && archive.getAsJsonArray("instances").asList().stream()
                .noneMatch(e->str(e.getAsJsonObject(),"path","").equals(require(args,"instance"))))
            throw new IllegalArgumentException("IR_INSTANCE "+instance);
        if(args.has("pos")) {
            String part=str(args,"part",Blueprint.MAIN);
            var position=pos(args.get("pos"));
            var match=find(archive,part,position,instance);
            result.add("cell",match);
            instance=str(match,"owner",instance);
            var metadata=archive.getAsJsonObject("metadata");
            if(metadata.has("traceData"))for(var item:metadata.getAsJsonObject("traceData").getAsJsonArray("networks")) {
                var row=item.getAsJsonObject();
                if(!instance.equals(str(row,"name","")) || !part.equals(str(row,"part",null)))continue;
                result.add("network",row);
                instance=str(row,"path","");
                var endpoints=List.of(str(row,"from",""),str(row,"to",""));
                for(var itemPort:metadata.getAsJsonObject("traceData").getAsJsonArray("ports")) {
                    var port=itemPort.getAsJsonObject();
                    if(!endpoints.contains(str(port,"name","")))continue;
                    contacts.add(port);
                    paths.add(str(port,"path",""));
                    paths.add(str(port,"owner",""));
                }
                break;
            }
        }
        paths.add(instance);
        if(!contacts.isEmpty())result.add("contacts",contacts);
        var instances=new JsonArray();
        for(var item:archive.getAsJsonArray("instances")) {
            var row=item.getAsJsonObject();
            String owner=str(row,"path","");
            if(contains(paths,owner))instances.add(row);
        }
        var operations=new JsonArray();
        for(var item:archive.getAsJsonArray("operations")) {
            var row=item.getAsJsonObject();
            String owner=str(row,"path","");
            if(contains(paths,owner))operations.add(row);
        }
        result.add("instances",instances);
        result.add("operations",operations);
        if(archive.has("previous"))result.add("previous",archive.get("previous"));
        if(archive.has("lineage"))result.add("lineage",archive.get("lineage"));
        return result;
    }

    private static boolean contains(Set<String> paths,String owner) {
        return owner.isEmpty() || paths.stream().anyMatch(target->owner.equals(target) || target.startsWith(owner+"."));
    }

    private static JsonObject local(JsonObject frame,String path) {
        if(str(frame,"path","").equals(path))return frame;
        for(var child:frame.getAsJsonObject("children").entrySet()) {
            var found=local(child.getValue().getAsJsonObject().getAsJsonObject("frame"),path);
            if(found!=null)return found;
        }
        return null;
    }

    private static JsonObject find(JsonObject archive,String part,Pos pos,String instance) {
        if(archive.has("cells"))for(var cell:archive.getAsJsonArray("cells")) {
            var row=cell.getAsJsonObject();
            if(part.equals(str(row,"part","")) && pos.equals(pos(row.get("pos"))))return row;
        }
        if(archive.has("stamps"))for(var item:archive.getAsJsonArray("stamps")) {
            var stamp=item.getAsJsonObject();
            if(!pos.equals(pos(stamp.get("at"))))continue;
            var template=archive.getAsJsonArray("templates").get(stamp.get("template").getAsInt()).getAsJsonObject();
            if(!part.equals(str(template,"part","")))continue;
            var row=template.deepCopy();
            row.add("pos",stamp.get("at"));
            return row;
        }
        var frame=archive.has("frame")?local(archive.getAsJsonObject("frame"),instance):null;
        if(frame!=null)for(var cell:frame.getAsJsonArray("localWrites")) {
            var row=cell.getAsJsonObject();
            if(part.equals(str(row,"part","")) && pos.equals(pos(row.get("pos"))))return row;
        }
        throw new IllegalArgumentException("IR_LOCATION "+part+"/"+pos.key()+" 在 "+archive.get("stage")+" 没有已知写入");
    }
}
