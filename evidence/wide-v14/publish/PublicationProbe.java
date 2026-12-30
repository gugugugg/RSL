package dev.rsl.tools;

import com.google.gson.JsonObject;
import dev.rsl.core.*;
import dev.rsl.project.Project;
import dev.rsl.route.WorkBudget;
import java.io.*;
import java.nio.file.*;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import static dev.rsl.core.Json.obj;

/** I1 publication only. The writer exits without running finally blocks. */
public class PublicationProbe {
    private static void check(boolean ok,Object detail) {
        if (!ok) throw new AssertionError(detail);
    }
    private static JsonObject read(RslApi api,Path root,String key,Object value) throws Exception {
        return api.execute("blueprint_read",obj("project",root.toString(),key,value.toString(),"full",true));
    }
    private static void opened(RslApi api,Path root,Path path,String id,String revision) throws Exception {
        for (var reply:new JsonObject[]{read(api,root,"blueprint",path),read(api,root,"candidateId",id)}) {
            check(reply.has("candidateId") && id.equals(reply.get("candidateId").getAsString()),reply);
            check(revision.equals(reply.get("semanticRevision").getAsString()),reply);
        }
    }
    private static void rejected(JsonObject result,String code) {
        check(result.has("code") && code.equals(result.get("code").getAsString()),result);
    }
    private static Compile.Product compile(Project project,Path out,Path parent,WorkBudget budget) throws Exception {
        return Compile.build(project,null,"demo.logic.Truth",Map.of(),out,Map.of(),parent,null,budget);
    }
    public static void main(String[] args) throws Exception {
        Path work=Path.of(args[0]).toAbsolutePath(),root=work.resolve("logic-lab");
        var project=Project.open(root);
        Path parent=root.resolve("parent/candidate.rsbp"),child=root.resolve("child.rsbp");
        if (args[1].equals("halt")) {
            var first=compile(project,parent.getParent(),null,new WorkBudget());
            check(first.path().equals(parent),first.path());
            Files.copy(parent,work.resolve("standalone.rsbp"));
            var budget=new WorkBudget();
            budget.onChange(null,()->{
                if (budget.progress().action().startsWith("prepare candidate files ")) Runtime.getRuntime().halt(57);
            });
            compile(project,child,parent,budget);
            throw new AssertionError("writer did not stop");
        }
        Path staging;
        try (var dirs=Files.newDirectoryStream(root,".rsl-publish-*")) { staging=dirs.iterator().next(); }
        Path pending=staging.resolve("blueprint.pending");
        var archived=BlueprintIO.read(pending);
        var baseline=BlueprintIO.read(work.resolve("standalone.rsbp"));
        String old=baseline.candidateId(),id=archived.candidateId();
        check(!old.equals(id) && old.equals(archived.metadata().get("parentCandidateId").getAsString()),id);
        check(Files.notExists(child) && Files.notExists(root.resolve("child.rsbp.files")),child);
        check(Acceptance.lookup(root,"candidates",id)==null,id);
        try (var api=new RslApi()) {
            rejected(read(api,root,"blueprint",child),"MISSING_CANDIDATE");
            rejected(read(api,root,"candidateId",id),"MISSING_CANDIDATE");
            rejected(read(api,root,"blueprint",pending),"UNPUBLISHED_CANDIDATE");
            rejected(api.execute("spec_read",obj("project",root.toString(),"blueprint",pending.toString())),
                    "UNPUBLISHED_CANDIDATE");
            opened(api,root,parent,old,project.semanticRevision());
            var portable=read(api,work,"blueprint",work.resolve("standalone.rsbp"));
            check(portable.has("candidateId") && old.equals(portable.get("candidateId").getAsString()),portable);
            System.out.println("reopen: "+id+" ("+archived.cells().size()+" cells) rejected by path, ID and staging path");
            System.out.println("parent: "+old+" read by path and ID, standalone archive read without sidecars");
            // Reconstruct the later window between index registration and the final rename.
            Acceptance.recordCandidate(root,archived,child);
            rejected(read(api,root,"candidateId",id),"MISSING_CANDIDATE");
            var cancel=new WorkBudget();
            var cancelled=new AtomicReference<String>();
            cancel.onChange(null,()->{
                if (!cancel.progress().action().startsWith("publish candidate ")) return;
                try (var dirs=Files.newDirectoryStream(root,".rsl-publish-*")) {
                    for (var dir:dirs) if (!dir.equals(staging)) {
                        cancelled.set(Json.read(dir.resolve("files/compile.json")).get("candidateId").getAsString());
                    }
                } catch (IOException ex) { throw new UncheckedIOException(ex); }
                cancel.cancel();
            });
            try {
                compile(project,child,parent,cancel);
                throw new AssertionError("cancellation ignored");
            } catch (WorkBudget.Stop stop) { check(stop.cancelled(),stop); }
            check(cancelled.get()!=null && Files.notExists(root.resolve("child.rsbp.files")),child);
            rejected(read(api,root,"candidateId",cancelled.get()),"MISSING_CANDIDATE");
            rejected(read(api,root,"blueprint",child),"MISSING_CANDIDATE");
            var retry=Compile.build(project,"demo.logic.HalfAdder",null,Map.of(),child,Map.of(),parent,null);
            opened(api,root,child,retry.blueprint().candidateId(),project.semanticRevision());
            rejected(read(api,root,"candidateId",id),"CANDIDATE_MISMATCH");
            System.out.println("simulated dangling index: rejected while absent and after path reuse by another candidate");
            rejected(api.execute("spec_read",obj("project",root.toString(),"candidateId",retry.blueprint().candidateId())),"MISSING_SPEC");
            var spec=api.execute("spec_read",obj("project",root.toString(),"candidateId",old));
            check(spec.has("specId") && spec.get("specId").equals(Json.read(parent.resolveSibling("compile.json")).get("specId")),spec);
            check(Files.mismatch(parent,work.resolve("standalone.rsbp"))==-1,"parent changed");
            System.out.println("cancelled: "+cancelled.get()+" invisible, retry: "+retry.blueprint().candidateId()+" no stale spec");
            for (var sample:Map.of("logic","demo.logic.Truth","berth","demo.berth.Crossing").entrySet()) {
                var prior=Project.open(work.resolve(sample.getKey()));
                var result=Compile.build(prior,null,sample.getValue(),Map.of(),null,Map.of(),null,null);
                opened(api,prior.root(),result.path(),result.blueprint().candidateId(),prior.semanticRevision());
                System.out.println("legacy: "+prior.semanticRevision()+" "+result.blueprint().candidateId()+" path and ID opened");
            }
        }
    }
}
