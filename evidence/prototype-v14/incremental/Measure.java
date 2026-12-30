package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.route.Layout;
import java.lang.classfile.*;
import java.lang.classfile.instruction.ReturnInstruction;
import java.lang.constant.*;
import java.lang.instrument.*;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/**
 * Standalone API client. Its optional JDK 25 agent times method boundaries on the
 * caller's real compile; no second export is substituted for the published archive.
 */
public final class Measure {
    private static final Map<String,List<String>> WATCH=Map.of(
            "dev/rsl/compiler/IrPipeline",List.of("run","layout","physical"),
            "dev/rsl/compiler/IncrementalLayout",List.of("evaluate"),
            "dev/rsl/route/LayoutWires",List.of("route"),
            "dev/rsl/route/SignalAudit",List.of("check"),
            "dev/rsl/tools/Compile",List.of("publish"),
            "dev/rsl/tools/Acceptance",List.of("recordCandidate"),
            "dev/rsl/core/BlueprintIO",List.of("write","read"));
    private static final Map<String,List<Long>> durations=new TreeMap<>();
    private static final ThreadLocal<Map<String,Long>> entered=ThreadLocal.withInitial(HashMap::new);
    private static boolean agent;
    public static void enter(String name) {
        entered.get().put(name,System.nanoTime());
    }
    public static synchronized void leave(String name) {
        long delta=System.nanoTime()-entered.get().remove(name);
        if("read".equals(name))name=entered.get().containsKey("publish")?"archiveReadback":"priorRead";
        durations.computeIfAbsent(name,k->new ArrayList<>()).add(delta);
    }
    public static void premain(String ignored,Instrumentation vm) {
        agent=true;
        vm.addTransformer(new ClassFileTransformer() {
            @Override public byte[] transform(ClassLoader loader,String name,Class<?> type,
                    java.security.ProtectionDomain domain,byte[] bytes) {
                if(name==null || !WATCH.containsKey(name))return null;
                var cf=ClassFile.of();
                var target=ClassDesc.of("dev.rsl.tools.Measure");
                var desc=MethodTypeDesc.of(ConstantDescs.CD_void,ConstantDescs.CD_String);
                for(var method:WATCH.get(name)) {
                    var probe=new CodeTransform() {
                        public void atStart(CodeBuilder b) { b.ldc(method).invokestatic(target,"enter",desc); }
                        public void accept(CodeBuilder b,CodeElement e) {
                            if(e instanceof ReturnInstruction)b.ldc(method).invokestatic(target,"leave",desc);
                            b.with(e);
                        }
                    };
                    bytes=cf.transformClass(cf.parse(bytes),ClassTransform.transformingMethodBodies(
                            m->m.methodName().equalsString(method) &&
                                    (!method.equals("write") || m.methodTypeSymbol().parameterCount()==3),probe));
                }
                return bytes;
            }
        });
    }

    public static void main(String[] args) throws Exception {
        Path dir=Path.of(args[0]);
        var request=Json.read(dir.resolve("request.json"));
        try(var api=new RslApi()) {
            long submitted=System.nanoTime();
            var response=api.execute("design_compile",request);
            long returned=System.nanoTime();
            var stats=obj("agent",agent,"apiNs",returned-submitted,"methodsNs",durations);
            Json.write(dir.resolve("response.json"),response);
            if("STATIC_OK".equals(response.get("status").getAsString())) {
                var project=Path.of(request.get("project").getAsString());
                var file=Path.of(response.get("blueprint").getAsString());
                var id=response.get("candidateId").getAsString();
                long reopen=System.nanoTime();
                var registered=Acceptance.lookup(project,"candidates",id);
                if(registered==null || !Files.isSameFile(file,registered))throw new AssertionError("candidate index");
                var bp=BlueprintIO.read(registered);
                long opened=System.nanoTime();
                var ir=Json.read(file.resolveSibling("ir/physical.json"),Blueprint.class);
                if(!id.equals(bp.candidateId()) || !bp.equals(ir))throw new AssertionError("published blueprint vs physical IR");
                var accepted=Acceptance.readGroup(file.resolveSibling("scenario.json"));
                if(!accepted.specId().equals(response.get("specId").getAsString()))throw new AssertionError("specification");
                try(var scope=Semantics.use(Semantics.revision(bp.metadata()))) {
                    var review=Layout.recheck(bp);
                    if(!review.valid() || !review.physical().equals(bp.metadata().getAsJsonObject("layout").get("timing")))
                        throw new AssertionError("physical timing reconstruction "+review.detail());
                }
                long checked=System.nanoTime();
                stats.addProperty("lookupAndReopenNs",opened-reopen);
                stats.addProperty("clientChecksNs",checked-opened);
                stats.addProperty("archiveBytes",Files.size(file));
                stats.addProperty("readbackEqualsPhysicalIr",true);
                stats.addProperty("reconstructedTiming",true);
                stats.addProperty("specReopened",true);
                if(agent)for(var key:List.of("run","layout","route","check","physical","publish","write",
                        "archiveReadback","recordCandidate"))
                    if(!stats.getAsJsonObject("methodsNs").has(key))throw new AssertionError("missing measurement for "+key);
            }
            Json.write(dir.resolve("times.json"),stats);
        }
    }
}
