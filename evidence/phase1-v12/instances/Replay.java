import com.google.gson.*;
import dev.rsl.compiler.RslCompiler;
import dev.rsl.core.Json;
import dev.rsl.lang.Values;
import dev.rsl.profile.TargetProfile;
import dev.rsl.route.WorkBudget;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Collectors;

/** Rebuild the recorded examples through the public compiler, without starting a Minecraft process. */
class Replay {
    static TargetProfile profile;
    static final JsonObject selected=new JsonObject();
    static final StringBuilder results=new StringBuilder();

    static void line(String id,String status,Object detail) {
        results.append(id).append('\t').append(status).append('\t').append(detail).append('\n');
    }

    static void run(String id,String source,String entry) {
        try {
            var compiler=new RslCompiler(Map.of(id+".rsl",source),profile);
            var tested=Set.of("Three","Five").contains(id)
                    ? compiler.compileTest(entry+"Trial",entry,Map.of(),new WorkBudget(),Map.of(),Map.of()):null;
            var output=tested==null?compiler.compile(entry):tested.output();
            var bp=output.blueprint();
            String cells=id.startsWith("example-")?"":bp.cells().stream()
                    .filter(c->!c.block().equals("minecraft:stone")||bp.cells().size()<12)
                    .map(c->c.owner()+"@"+c.pos().key()+"="+c.block().substring(10)+c.state().getOrDefault("delay",""))
                    .collect(Collectors.joining(","));
            line(id,"OK",bp.parts().size()+" parts "+bp.cells().size()+" cells "+
                    bp.ports().stream().map(p->p.name()+"("+p.readonly()+")").toList()+" ports "+
                    cells+" inventories "+bp.blockEntities().size());
            switch(id) {
                case "uniform","newrows" -> selected.add(id,Json.obj("instances",
                        output.ir().get("structure").get("instances"),"repeaters",
                        bp.cells().stream().filter(c->c.block().equals("minecraft:repeater")).toList()));
                case "limit","slack" -> selected.add(id,bp.metadata().get("pendingChecks"));
                case "prior","publicHandle" -> selected.add(id,Json.GSON.toJsonTree(bp.blockEntities()));
                case "exposedSlice" -> selected.add(id,output.ir().get("logic").get("networks"));
                case "Three","Five" -> selected.add(id,Json.obj("networks",output.ir().get("logic").get("networks"),
                        "drivers",tested.scenario().trials().getFirst().actions(),
                        "materials",bp.cells().stream().collect(Collectors.groupingBy(c->c.block(),TreeMap::new,Collectors.counting())),
                        "firstStage",bp.cells().stream().filter(c->c.block().equals("minecraft:repeater") && c.pos().x()==12).toList()));
                case "reversed","mapHandles" -> selected.add(id,bp.metadata().get("instancePlacements"));
                case "viaSlice","viaSliceAlias","viaSliceCopy","viaAlias","viaRecord" -> selected.add(id,Json.obj(
                        "instances",output.ir().get("structure").get("instances"),
                        "placements",bp.metadata().get("instancePlacements"),
                        "sourceByOwner",bp.cells().stream().collect(Collectors.toMap(
                                c->c.owner(),c->c.origin(),(a,b)->a,LinkedHashMap::new))));
                case "iface_single_mixed","dynamicEqual" -> selected.add(id,Json.GSON.toJsonTree(bp.ports()));
                case "area_Locker_oldBefore","area_Locker_old" -> selected.add(id,Json.GSON.toJsonTree(bp.blockEntities()));
            }
        } catch(IllegalArgumentException e) { line(id,"ERR",e); }
    }

    static void head(String source,String id,Map<String,Object> supplied) {
        try {
            var compiler=new RslCompiler(Map.of(id+".rsl",source),profile);
            var bp=compiler.compileTest("field.delay.Arrival","field.delay.PulseRack",supplied,
                    new WorkBudget(),Map.of(),Map.of()).output().blueprint();
            var last=bp.cells().stream().filter(c->c.block().equals("minecraft:repeater")).toList().getLast();
            line(id,"OK",bp.metadata().get("parameters")+" delay="+last.state().get("delay")+" "+last.sources().get("delay"));
            selected.add(id,Json.obj("parameters",bp.metadata().get("parameters"),
                    "origins",bp.metadata().get("parameterOrigins"),"tail",last));
        } catch(IllegalArgumentException e) { line(id,"ERR",e); }
    }

    static void nested(String block,String id) {
        String lock="""
                {"semanticRevision":"rsl-1.0-draft.2","roots":{"outer":"1"},"packages":{
                  "1":{"source":"local","id":"alice/kit","version":"1.2","roots":{"inner":"2"}},
                  "2":{"source":"local","id":"bob/parts","version":"2.0","roots":{}}}}
                """;
        var files=Map.of("entry.rsl","module app\nimport outer.module1 as one\nmachine Main { place one.Carrier() as rack at (8,0,0) }\n",
                ".rsl/packages/local/alice/kit/1.2/src/a.rsl","module module1\nimport inner.module2 as two\npub component Carrier { place two.Unit() as unit at (4,0,0) }\n",
                ".rsl/packages/local/bob/parts/2.0/src/b.rsl","module module2\npub structure Unit {\n self[0,0,0] = "+block+"\n}\n");
        try {
            var bp=new RslCompiler(files,profile,lock).compile("app.Main").blueprint();
            line(id,"OK",bp.metadata().get("pendingChecks"));
        } catch(IllegalArgumentException e) { line(id,"ERR",e); }
    }

    public static void main(String[] args) throws Exception {
        Path here=Path.of(args[0]), out=Path.of(args[1]);
        profile=TargetProfile.read(Path.of("examples/twin/profiles/lab-fabric.json"));
        System.out.println("base "+profile.id());
        for(String id:List.of("uniform","newrows","dup","unbound","private","exposed","pair","policy",
                "impl","used","map","skip","holder","limit","slack"))
            run(id,Files.readString(out.resolve(id+".rsl")),"field.delay.PulseRack");
        for(String id:List.of("twin","cascade","space","relay","validation","crossbar")) {
            try(var list=Files.list(Path.of("examples/"+id+"/src"))) {
                var path=list.filter(p->p.toString().endsWith(".rsl")).sorted().findFirst().orElseThrow();
                var source=Files.readString(path);
                var entry=java.util.regex.Pattern.compile("(?m)^(?:pub )?machine ([A-Za-z_0-9]+)").matcher(source);
                if(!entry.find())throw new IllegalArgumentException(path.toString());
                run("example-"+id,source,entry.group(1));
            }
        }
        var common=Files.readString(here.resolve("common.rsl"));
        for(var entry:Files.readString(here.resolve("cases.txt")).split("(?m)^## "))if(!entry.isBlank()) {
            int newline=entry.indexOf('\n');
            run(entry.substring(0,newline).strip(),common+"\nmachine Main {\n"+entry.substring(newline+1)+"\n}\n","app.Main");
        }
        var contracts=Files.readString(here.resolve("contracts.rsl"));
        for(var entry:List.of("KnownFace","SwappedFace","ShiftedFace","Reenter","Skipped","ThroughArgument",
                "Forwarded","Reordered","Three","Five"))
            run(entry,contracts,"app."+entry);
        profile=TargetProfile.read(Path.of(args[2]));
        System.out.println("calibration "+profile.id());
        String src=Files.readString(out.resolve("head.rsl"));
        head(src,"testHead",Map.of());
        head(src,"repeatHead",Map.of("span",Values.duration(8)));
        head(src,"wrongHead",Map.of("span",Values.duration(4)));
        head(src.replace("width = span","width = span + 0gt"),"computedHead",Map.of());
        head(src.replace("span: Duration = 2rt","span: Duration").replace("span = 4rt",""),"missingHead",Map.of());
        head(src.replace("width = span","width = true ? span : skipped")
                .replace("span: Duration = 2rt","span: Duration = 2rt, skipped: Duration = 1rt"),"branchHead",Map.of());
        nested("block(mc.stone, impossible = true)","badProperty");
        nested("mc.sand","unknownSupport");
        Files.writeString(out.resolve("results.tsv"),results);
        Files.writeString(out.resolve("selection.json"),Json.GSON.toJson(selected));

        results.setLength(0);
        selected.entrySet().clear();
        var review=Files.readString(here.resolve("review.txt")).split("(?m)^## ");
        for(int i=1;i<review.length;i++) {
            int newline=review[i].indexOf('\n');
            run(review[i].substring(0,newline).strip(),review[0]+review[i].substring(newline+1),"app.Main");
        }
        Files.writeString(out.resolve("review.tsv"),results);
        Files.writeString(out.resolve("review.json"),Json.GSON.toJson(selected));
    }
}
