package dev.rsl.tools;

import com.google.gson.JsonObject;
import dev.rsl.build.*;
import dev.rsl.core.*;
import dev.rsl.history.WorldCopy;
import dev.rsl.profile.TargetProfile;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

import static dev.rsl.core.Json.*;
import static dev.rsl.tools.Arguments.*;

/** Offline local-save operation. The input deployment and candidate are never edited. */
final class DeploymentTools {
    private DeploymentTools() {}

    static JsonObject view(JsonObject args) throws IOException {
        var input=path(args,"blueprint").toRealPath();
        var out=path(args,"out");
        var world=path(args,"world").toRealPath();
        var id=UUID.fromString(require(args,"deploymentId")).toString();
        int revision=Integer.parseInt(require(args,"planRevision"));
        if (!Files.isRegularFile(world.resolve("level.dat"))) throw new IOException("MISSING_WORLD "+world);
        if (out.startsWith(world) || out.equals(input)) throw new IOException("单独输出到原始存档和候选之外");
        var side=out.resolveSibling(out.getFileName()+".files");
        if (Files.exists(out) || Files.exists(side)) throw new FileAlreadyExistsException(out.toString());
        var original=BlueprintIO.read(input);
        var root=world.resolve("rsl/build");
        var directory=root.resolve(id);
        var file=directory.resolve("plan.json");
        var lockFile=world.resolve("session.lock");
        JsonObject plan;
        TargetProfile profile;
        BuildPlan design;
        BuildLedger ledger;
        try (var channel=Files.isRegularFile(lockFile)?FileChannel.open(lockFile,StandardOpenOption.READ):null;
             var lock=channel==null?null:channel.tryLock(0,Long.MAX_VALUE,true)) {
            if (channel!=null && lock==null) throw new IOException("WORLD_ACTIVE "+world);
            plan=read(file);
            if (!id.equals(require(plan,"deploymentId")) || !id.equals(require(plan,"placementId"))
                    || !require(read(root.resolve("world.json")),"worldId").equals(require(plan,"worldId")))
                throw new IllegalArgumentException("DEPLOYMENT_BINDING_MISMATCH "+id);
            if (revision!=plan.get("planRevision").getAsInt()) throw new IllegalArgumentException("STALE_PLAN "+id);
            if (!original.equals(BlueprintIO.read(directory.resolve("candidate.rsbp"))))
                throw new IllegalArgumentException("CANDIDATE_MISMATCH "+id);
            design=GSON.fromJson(plan.get("design"),BuildPlan.class);
            ledger=new BuildLedger(directory.resolve("ledger"),id,design.candidateId());
            var archive=root.resolve("profiles").resolve(design.profileId()+".json").normalize();
            if (!archive.getParent().equals(root.resolve("profiles"))) throw new IOException("PROFILE_ID "+design.profileId());
            profile=TargetProfile.read(Files.isRegularFile(archive)?archive:root.resolve("profile.json"));
        }
        var source=obj("deploymentId",id,"planRevision",revision,"worldId",plan.get("worldId"),
                "parentDeploymentId",plan.get("parentDeploymentId"),"archived",plan.get("archived"),
                "sourceCandidateId",original.candidateId(),"compiledProfile",original.profileId(),"profileId",design.profileId(),
                "mounts",design.mounts(),"entityBindings",bindings(plan,design,ledger),"portalLinks",plan.get("portalLinks"),
                "pendingReconciliation",ledger.pending()!=null);
        source.entrySet().removeIf(e->e.getValue().isJsonNull());
        var view=new DeploymentView(design,source,profile);
        var candidate=view.project(original);
        var result=obj("status","STATIC_OK","source",source,"candidateId",candidate.candidateId(),"designId",candidate.designId(),
                "profileId",profile.id(),"blueprint",out.toString(),"parts",candidate.parts(),"ports",candidate.ports(),
                "deploymentId",id,"planRevision",revision,"worldId",plan.get("worldId"));
        Scenario frozen=null;
        Scenario trial=null;
        if (args.has("test")) {
            var s=Acceptance.select(args,false);
            if (s.members().size()!=1) throw new IllegalArgumentException("选择单个候选的试验");
            frozen=s.members().getFirst().plan();
        } else if (args.has("spec") || Files.isRegularFile(sidecars(input).resolve("scenario.json"))) {
            var plans=Acceptance.resolveScenarios(args,input);
            if (plans.size()!=1) throw new IllegalArgumentException("选择单个候选的试验");
            frozen=plans.getFirst();
        }
        if (frozen!=null) {
            frozen.requireCompatible(original);
            var projected=view.scenario(frozen,candidate);
            projected.conditions().add("world",obj("kind","copy","source",world.toString(),"args",List.of()));
            trial=WorldCopy.freeze(projected,world);
            trial.requireCompatible(candidate);
            if (!read(file).equals(plan)) throw new IOException("STALE_PLAN "+id);
            result.addProperty("sourceSpecId",frozen.specId());
            result.addProperty("specId",trial.specId());
            result.addProperty("spec",side.resolve("scenario.json").toString());
            result.add("installation",Installation.of(candidate,trial).describe(candidate,trial));
            result.add("worldRevision",trial.dependencies().getAsJsonObject("worldBaseline").get("revision"));
        }
        Files.createDirectories(out.getParent());
        if (out.getParent().toRealPath().startsWith(world)) throw new IOException("不能在原始存档中输出");
        Files.createDirectory(side);
        BlueprintIO.write(out,candidate);
        if (!candidate.equals(BlueprintIO.read(out))) throw new IOException("部署蓝图读回不符");
        profile.write(side.resolve("profile.json"));
        if (trial!=null) {
            write(side.resolve("scenario.json"),trial);
            write(side.resolve("acceptance.json"),Acceptance.single(trial,str(original.metadata(),"revision",null)));
        }
        write(side.resolve("deployment.json"),result);
        return result;
    }

    private static JsonObject bindings(JsonObject plan, BuildPlan design,BuildLedger ledger) {
        var pinned=new JsonObject();
        for (var step:design.steps()) if (step.kind()==BuildPlan.Kind.ENTITY&&step.data().has("name")) {
            var entry=ledger.completed().get(step.index());
            var uuid=entry!=null?entry.actual().get("uuid"):plan.has("bindings")?
                    plan.getAsJsonObject("bindings").get(String.valueOf(step.index())):null;
            if (uuid!=null) pinned.add(step.data().get("name").getAsString(),uuid);
        }
        return pinned;
    }
}
