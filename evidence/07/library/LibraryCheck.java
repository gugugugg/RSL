import com.google.gson.*;
import dev.rsl.compiler.RslCompiler;
import dev.rsl.core.*;
import dev.rsl.lang.Values;
import dev.rsl.profile.TargetProfile;
import dev.rsl.project.*;
import dev.rsl.tools.RslApi;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Check the public cards against the locked development profile and archived native runs. */
public final class LibraryCheck {
    private static final Path PKG=Path.of("library/official/rsl/std/0.1.0");
    private static final String DEV="rsl-e5603aa1-3379-35ed-878c-2d8afa90b799";
    private static final String VERSION="0.1.0";
    private final JsonArray checks=new JsonArray(), searches=new JsonArray();
    private final TargetProfile profile;
    private final RslCompiler compiler;
    private final Project twin;
    private final Map<String,String> sources=new TreeMap<>();
    private final String profilePath;
    private LibraryCheck() throws IOException {
        twin=Project.open(Path.of("examples/twin"));
        Path file=twin.profilePath();
        if (!TargetProfile.read(file).id().equals(DEV)) file=Path.of("evidence/02/repair/profile.json");
        profile=TargetProfile.read(file);
        need(DEV.equals(profile.id()),"Missing development profile");
        profilePath=Path.of("").toAbsolutePath().relativize(file.toAbsolutePath()).toString().replace('\\','/');
        try(var files=Files.walk(PKG)) {
            for(var src:files.filter(p->p.toString().endsWith(".rsl")).toList())
                sources.put(PKG.relativize(src).toString().replace('\\','/'),Files.readString(src));
        }
        compiler=new RslCompiler(sources,profile,twin.lock());
    }

    private static void need(boolean ok,String failure) {
        if(!ok)throw new AssertionError(failure);
    }
    private static String get(JsonObject o,String key){return o.get(key).getAsString();}
    private static JsonObject read(String file) throws IOException {return Json.read(Path.of("evidence",file));}
    private static Map<String,Object> parameters(JsonObject card){
        var result=new LinkedHashMap<String,Object>();
        for(var entry:card.getAsJsonObject("parameters").entrySet()){
            var v=entry.getValue();
            String s=v.getAsString();
            Object value=s.endsWith("rt")?Values.duration(Integer.parseInt(s.substring(0,s.length()-2))*2):v.getAsInt();
            result.put(entry.getKey(),value);
        }
        return result;
    }

    private static Map<String,JsonObject> cells(Blueprint bp) {
        var result=new TreeMap<String,JsonObject>();
        for(var c:bp.cells())need(result.put(c.part()+"/"+c.pos().key(),obj("block",c.block(),"state",c.state()))==null,"duplicate cell");
        return result;
    }
    private static Map<String,JsonObject> ports(Blueprint bp) {
        var result=new TreeMap<String,JsonObject>();
        for(var p:bp.ports())need(result.put(p.name(),obj("part",p.part(),"pos",p.pos(),"type",p.type(),
                "direction",p.direction(),"face",p.face()))==null,"duplicate port");
        return result;
    }
    private static Blueprint equivalent(Blueprint bp,String folder) throws IOException {
        var ref=BlueprintIO.read(Path.of("evidence",folder,"candidate.rsbp"));
        String what=bp.name()+" vs "+folder;
        need(ref.profileId().equals(bp.profileId()),what+" profile");
        need(ref.parts().equals(bp.parts()),what+" parts "+ref.parts()+" "+bp.parts());
        need(cells(ref).equals(cells(bp)),what+" cells");
        need(ports(ref).equals(ports(bp)),what+" ports");
        need(ref.entities().equals(bp.entities()) && ref.blockEntities().equals(bp.blockEntities()),what+" entities");
        return ref;
    }

    private static JsonObject reference(Blueprint ref,JsonObject raw,String evidence,String status,String scope) {
        need(ref.candidateId().equals(get(raw,"candidateId")),evidence+" candidate");
        if(raw.has("profileId"))need(DEV.equals(get(raw,"profileId")),evidence+" profile");
        if(raw.has("designId"))need(ref.designId().equals(get(raw,"designId")),evidence+" design");
        var item=obj("kind","physical-equivalence","status","MATCH","profileId",DEV,"rotation","identity",
                "runId",get(raw,"runId"),"referenceCandidateId",ref.candidateId(),"referenceStatus",status,
                "evidence","evidence/"+evidence,"scope",scope);
        for(String field:List.of("specId","test"))if(raw.has(field))item.add(field,raw.get(field));
        return item;
    }

    private void signal(Blueprint bp,JsonArray coverage,String folder,String scope) throws IOException {
        var ref=equivalent(bp,folder);
        boolean cascade=folder.endsWith("/cascade");
        String file=cascade?"04/results/verification.json":folder+"/report.json";
        var raw=cascade?read(file).getAsJsonObject("cascade"):read(file);
        var execution=read((cascade?folder+"-native":folder)+"/execution.json");
        need(get(raw,"status").equals("PASS") && get(raw,"runId").equals(get(execution,"runId")),file+" run");
        var row=reference(ref,raw,file,get(raw,"status"),scope);
        row.add("environment",raw.get("environment"));
        row.add("assertions",raw.get("assertions"));
        coverage.add(row);
    }

    private void array(Blueprint bp,JsonArray coverage) throws IOException {
        var ref=equivalent(bp,"04/results/crossbar");
        for(String run:List.of("array16","alternate16")) {
            String file="04/results/"+run+"/summary.json";
            var raw=read(file);
            var spec=read("04/results/fixtures/"+run+"/spec.json");
            need(DEV.equals(get(spec.getAsJsonObject("conditions"),"profileId")),run+" fixture");
            var table=Files.readAllLines(Path.of("evidence/04/results",run,"assertions.tsv"));
            int clean=0,cases=0,fail=0;
            for(String line:table.subList(1,table.size())) {
                var fields=line.split("\t",-1);
                need(fields[0].equals(run),run+" trial");
                if(fields[1].equals("clean")) {need(fields[15].equals("PASS"),line);clean++;}
                else {need(fields[1].equals("interference"),line);cases++;if(fields[15].equals("FAIL"))fail++;}
            }
            need(clean==288 && cases==288 && fail==18 && fail==raw.get("failedAssertions").getAsInt(),run+" assertions");
            var row=reference(ref,raw,file,get(raw,"result"),"288 clean checks passed. External power failed 18 of 288 checks.");
            row.add("specId",spec.get("specId"));
            row.add("environment",obj("clean","PASS","interference","FAIL",
                    "source",spec.getAsJsonObject("conditions").get("interference"),"windowGt",raw.get("windowGt")));
            coverage.add(row);
        }
    }

    private void farm(Blueprint bp,JsonArray coverage) throws IOException {
        var ref=equivalent(bp,"05/farm");
        String file="05/farm/report.json";
        var report=read(file);
        need(get(report.getAsJsonObject("A05"),"status").equals("PASS"),"farm evidence");
        for(var entry:report.getAsJsonArray("trials")){
            var trial=entry.getAsJsonObject();
            String run=get(trial,"runId");
            if(trial.get("client").getAsBoolean() || get(trial,"mode").equals("farm-empty"))continue;
            var actual=read("05/farm/results/"+run+"/farm.json");
            boolean measure=trial.get("measurementOnly").getAsBoolean();
            var row=reference(ref,trial,file,measure?"MEASURED":get(trial,"status"),
                    measure?"Independent natural spawn window.":"Injected slimes and fixed item control.");
            var env=obj();
            for(var k:List.of("mode","levelSeed","trialSeed","chunkX","chunkZ","originY","window","fault","afk")){
                need(actual.get(k).equals(trial.get(k)),run+" "+k);
                env.add(k,trial.get(k));
            }
            row.add("environment",env);
            row.add("arrivals",trial.getAsJsonObject("stock").get("arrivals"));
            coverage.add(row);
        }
    }

    private void nativeLinks(Blueprint bp,JsonArray coverage) throws IOException {
        switch(bp.name()) {
            case "TwinDelay" -> signal(bp,coverage,"02/repair","Repaired two-lane reference, both outputs rise at 8gt.");
            case "HalfAdder" -> signal(bp,coverage,"03/adder","Four Boolean input combinations.");
            case "Counter" -> signal(bp,coverage,"03/counter","Width 4, clocked count and reset.");
            case "Cascade" -> signal(bp,coverage,"04/results/cascade","Right anchor at x=4; rising edge at pre(16gt).");
            case "Array16" -> array(bp,coverage);
            case "SlimeFarm" -> farm(bp,coverage);
            case "SlimeSorter" -> {
                String file="03/sorter/sorter-check.json";
                var raw=read(file);
                var row=reference(equivalent(bp,"03/sorter"),raw,file,get(raw,"status"),
                        "Filter primed after outlet lock. No sticks in feed.");
                row.add("environment",obj("windowGt",raw.get("windowGt"),"input",raw.get("input")));
                coverage.add(row);
            }
            case "Relay" -> {
                String file="05/history/relay/relay.json";
                var raw=read(file);
                var row=reference(equivalent(bp,"05/history/relay-input"),raw,file,get(raw,"status"),
                        "Ignited paired portals. Both directions before and after unload, fresh stack per crossing.");
                row.add("environment",raw.get("placement"));
                coverage.add(row);
            }
        }
    }

    private JsonObject checkCard(JsonObject original) throws IOException {
        var card=original.deepCopy();
        String id=get(card,"id");
        need(compiler.entries(get(card,"kind")).contains(id) && id.equals(get(card,"entry")),id+" entry");
        String source=sources.get(get(card,"source"));
        need(source!=null && source.contains("pub "+get(card,"kind")+" "+get(card,"name")),id+" source");
        var bp=compiler.compile(id,parameters(card)).blueprint();
        var blocks=new TreeMap<String,Integer>();
        for(var c:bp.cells())if(c.material())blocks.merge(c.block(),1,Integer::sum);
        need(card.get("materials").equals(Json.GSON.toJsonTree(blocks)),id+" materials "+blocks);
        var items=new TreeMap<String,Integer>();
        for(var be:bp.blockEntities()) for(var node:be.getAsJsonArray("inventory")){
            var stack=node.getAsJsonObject();
            items.merge(get(stack,"id"),stack.get("count").getAsInt(),Integer::sum);
        }
        need((items.isEmpty()&&!card.has("initialItems")) || Json.GSON.toJsonTree(items).equals(card.get("initialItems")),id+" items");
        var entities=bp.entities().stream().map(e->get(e,"id")).toList();
        need((entities.isEmpty()&&!card.has("entities")) || Json.GSON.toJsonTree(entities).equals(card.get("entities")),id+" entities");
        var labels=bp.ports().stream().map(p->p.direction()+" "+p.name()).toList();
        var types=bp.ports().stream().map(Blueprint.Port::type).distinct().sorted().toList();
        need(card.get("ports").equals(Json.GSON.toJsonTree(labels)),id+" port labels "+labels);
        need(card.get("interfaces").equals(Json.GSON.toJsonTree(types)),id+" interfaces "+types);
        int volume=0,width=0,height=0,depth=0;
        var shapes=new ArrayList<String>();
        for(var part:bp.parts()){
            var d=part.max().sub(part.min()).add(1,1,1);
            volume+=d.x()*d.y()*d.z();
            width=Math.max(width,d.x());height=Math.max(height,d.y());depth=Math.max(depth,d.z());
            shapes.add(d.x()+"x"+d.y()+"x"+d.z());
        }
        need(width==card.get("width").getAsInt()&&volume==card.get("volume").getAsInt(),id+" width/volume "+width+"/"+volume);
        card.addProperty("shape",String.join("+",shapes));
        card.addProperty("height",height);
        card.addProperty("depth",depth);
        card.addProperty("version",VERSION);
        card.addProperty("interfaceVersion","1.0");
        card.addProperty("minecraft",profile.minecraft());
        card.addProperty("loader","fabric");
        card.add("requires",Json.GSON.toJsonTree(switch(id){
            case "std.farm.SlimeFarm" -> List.of("std.farm.Catchment","std.farm.Pit","std.farm.Platform","std.farm.Assays");
            case "std.portal.PortalSender","std.portal.PortalReceiver" -> List.of("std.portal.Gate");
            case "std.portal.Relay" -> List.of("std.portal.PortalSender","std.portal.PortalReceiver");
            case "std.sorting.SlimeSorter" -> List.of("std.logistics.FilterHopper");
            case "std.timing.TwinDelay","std.timing.Cascade" -> List.of("std.timing.Lane");
            case "std.timing.Lane" -> List.of("std.timing.Track");
            case "std.timing.Track" -> List.of("std.timing.Bed");
            default -> List.of();
        }));
        var coverage=new JsonArray();
        var compile=obj("profileId",DEV,"kind","compile","status","STATIC_OK","rotation","identity","parameters",card.get("parameters"));
        if(card.has("test")){
            var plan=compiler.scenario(get(card,"test"),bp);
            need(plan.target().equals(id),id+" test");
            compile.addProperty("specId",plan.specId());
        }
        coverage.add(compile);
        nativeLinks(bp,coverage);
        for(int i=1;i<coverage.size();i++)coverage.get(i).getAsJsonObject().add("parameters",card.get("parameters"));
        card.add("coverage",coverage);
        var summary=obj("id",id,"designId",bp.designId(),"shape",card.get("shape"),"volume",volume,
                "defined",bp.cells().size(),"portCount",labels.size(),"initialContainers",bp.blockEntities().size(),
                "entityCount",bp.entities().size(),"static",compile.get("status"));
        if(coverage.size()>1) {
            var links=new ArrayList<String>();
            for(int i=1;i<coverage.size();i++)links.add(get(coverage.get(i).getAsJsonObject(),"runId"));
            summary.add("equivalentReferenceRuns",Json.GSON.toJsonTree(links));
        }
        checks.add(summary);
        return card;
    }

    private void lookup(String query,JsonObject filter,String first) throws Exception {
        var lib=new Library(twin);
        filter.addProperty("tier","official");
        filter.addProperty("package","rsl/std");
        var result=lib.search(query,filter,false);
        var ids=result.asList().stream().map(c->get(c.getAsJsonObject(),"id")).toList();
        need(first==null?ids.isEmpty():!ids.isEmpty() && ids.getFirst().equals(first),query+" "+filter+" -> "+ids);
        var args=filter.deepCopy();
        args.remove("package");
        if(args.has("version"))args.add("packageVersion",args.remove("version"));
        if(args.has("minecraft"))args.add("version",args.remove("minecraft"));
        args.addProperty("project","examples/twin");
        args.addProperty("query",query);
        try(var api=new RslApi()) {
            var hits=api.execute("library_search",args).getAsJsonArray("results");
            var actual=hits.asList().stream().map(JsonElement::getAsJsonObject).filter(c->"rsl/std".equals(get(c,"package")))
                    .map(c->get(c,"id")).toList();
            need(actual.equals(ids),"library_search "+args+" got "+actual);
        }
        searches.add(obj("request",args,"model","off","results",ids));
    }
    private void retrieval() throws Exception {
        lookup("半加器",obj(),"std.logic.HalfAdder");
        lookup("HALFADDER",obj(),"std.logic.HalfAdder");
        lookup("std.timing.Lane",obj("version",VERSION,"interfaces","Signal<Bool>","shape","4x2x1","maxDelayGt",8),"std.timing.Lane");
        lookup("史莱姆农场",obj("conditions",List.of("slime chunk","natural spawning")),"std.farm.SlimeFarm");
        lookup("史莱姆农场",obj("conditions","unavailable"),null);
        lookup("计数器",obj("interfaces",List.of("Signal<Bool>","Clock"),"interfaceVersion","1.0","minecraft","26.4.1"),"std.logic.Counter");
        lookup("",obj("interfaceVersion","2.0"),null);
        lookup("",obj("version","0.2.0"),null);
        lookup("",obj("shape","4x5x7","maxWidth",4,"maxDepth",7,"maxHeight",5,"maxVolume",140),"std.sorting.SlimeSorter");
        lookup("",obj("shape","4x5x7","maxVolume",139),null);
        lookup("",obj("interfaces","Clock","maxWidth",21),null);
        lookup("跨维度运输",obj("shape","4x5x3+4x5x3"),"std.portal.Relay");
        // Deterministic scorer tests the optional callback and hard-filter order, with no network or LLM.
        var seen=new TreeSet<String>();
        var ranked=new Library(twin).search("timing",obj("tier","official","package","rsl/std","shape","4x2x1"),false,(query,card)->{
            need(get(card,"shape").equals("4x2x1"),"semantic filter");
            seen.add(get(card,"id"));
            return get(card,"id").equals("std.timing.Bed")?100:0;
        });
        need(seen.size()==3 && get(ranked.get(0).getAsJsonObject(),"id").equals("std.timing.Bed"),"optional ranker "+seen);
        searches.add(obj("query","timing","model","controlled callback","scored",seen,"first","std.timing.Bed"));
    }
    private void run(Path out,boolean draft) throws Exception {
        var cards=Json.read(PKG.resolve("cards.json"),JsonArray.class);
        var keys=new TreeSet<String>();
        for(var kind:List.of("machine","component","structure","redstone"))keys.addAll(compiler.entries(kind));
        var updated=new ArrayList<JsonObject>();
        for(var node:cards){
            var card=node.getAsJsonObject();
            String id=get(card,"id");
            need(keys.remove(id),"duplicate or missing "+id);
            var next=checkCard(card);
            if(!draft)need(next.equals(card),id+" metadata drift");
            updated.add(next);
        }
        need(keys.isEmpty(),"missing cards "+keys);
        Files.createDirectories(out);
        if(draft){
            Json.write(out.resolve("cards.json"),updated);
            return;
        }
        retrieval();
        long linked=checks.asList().stream().filter(c->c.getAsJsonObject().has("equivalentReferenceRuns")).count();
        Json.write(out.resolve("report.json"),obj("package","rsl/std","version",VERSION,"profileId",DEV,
                "profile",profilePath,"compiled",checks.size(),"referenceMatches",linked,"staticOnly",checks.size()-linked,
                "checks",checks,"queries",searches,"status","PASS"));
        System.out.println("Library PASS. "+checks.size()+" builds, "+linked+" matches, "+searches.size()+" queries. "+out);
    }
    public static void main(String[] args)throws Exception {
        new LibraryCheck().run(Path.of(args[0]),args.length>1&&args[1].equals("--draft"));
    }
}
