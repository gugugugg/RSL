import com.google.gson.*;
import dev.rsl.compiler.RslCompiler;
import dev.rsl.core.*;
import dev.rsl.lang.Values;
import dev.rsl.profile.TargetProfile;
import dev.rsl.project.*;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Compare physical outputs of the shipped compiler under the two archived game profiles. */
public final class ReleaseCards {
    private static void check(boolean ok,String reason) { if(!ok)throw new AssertionError(reason); }
    private static String text(JsonObject obj,String k) { return obj.get(k).getAsString(); }

    // Candidate ids are fresh on each compile, including the alternatives in Cascade's ranking.
    // Keep repeated references to the same alternative consistent across the whole metadata tree.
    private static void normalize(JsonElement value,Map<String,String> ids) {
        if(value instanceof JsonArray rows)for(var r:rows)normalize(r,ids);
        if(value instanceof JsonObject fields)for(var e:fields.entrySet()) {
            if(e.getKey().equals("candidateId")) {
                String label=ids.computeIfAbsent(e.getValue().getAsString(),k->"candidate-"+ids.size());
                e.setValue(new JsonPrimitive(label));
            } else normalize(e.getValue(),ids);
        }
    }
    private static Blueprint comparable(Blueprint bp) {
        var meta=bp.metadata().deepCopy();
        var ids=new HashMap<String,String>();
        ids.put(bp.candidateId(),"root");
        normalize(meta,ids);
        return new Blueprint("root",bp.designId(),"profile",bp.name(),bp.parts(),bp.cells(),bp.ports(),
                bp.entities(),bp.blockEntities(),meta);
    }

    public static void main(String[] args) throws Exception {
        var twin=Project.open(Path.of("examples/twin"));
        Path root=Path.of("library/official/rsl/std/0.1.0");
        var historical=Json.read(Path.of("original.json"));
        Path archive=Path.of("development.json");
        var dev=TargetProfile.read(archive);
        var release=TargetProfile.read(twin.profilePath());
        check(dev.id().equals(text(historical,"profileId")),"development profile");
        check(release.id().equals("rsl-889f8709-e31b-38d7-816f-c1adaa9a13fd"),"release profile");
        var before=Json.read(archive);
        var after=Json.read(twin.profilePath());
        var oldMods=before.getAsJsonObject("catalog").getAsJsonObject("mods");
        var newMods=after.getAsJsonObject("catalog").getAsJsonObject("mods");
        var changes=new TreeMap<String,JsonObject>();
        for(String key:List.of("rsl_probe","dev_rsl_rsl-core")) {
            changes.put(key,obj("before",oldMods.has(key)?text(oldMods,key):"absent","after",text(newMods,key)));
            oldMods.add(key,newMods.get(key));
        }
        before.add("profileId",after.get("profileId"));
        check(before.equals(after),"profile differences outside tool version metadata");
        var packages=new TreeMap<String,String>();
        try(var files=Files.walk(root)) {
            for(Path file:files.filter(f->f.toString().endsWith(".rsl")).toList())
                packages.put(root.relativize(file).toString().replace('\\','/'),Files.readString(file));
        }
        var original=new TreeMap<String,JsonObject>();
        for(var row:historical.getAsJsonArray("checks"))original.put(text(row.getAsJsonObject(),"id"),row.getAsJsonObject());
        var devCompiler=new RslCompiler(packages,dev,twin.lock());
        var releaseCompiler=new RslCompiler(packages,release,twin.lock());
        var cards=new Library(twin).search("",obj("tier","official","package","rsl/std","version","0.1.0"),false);
        check(cards.size()==24 && original.size()==cards.size(),"card count");
        var ids=new ArrayList<String>();
        int plans=0;
        Files.createDirectories(Path.of("roundtrip"));
        for(var node:cards) {
            var card=node.getAsJsonObject();
            String id=text(card,"entry");
            var baseline=original.remove(id);
            check(baseline!=null && id.equals(text(card,"id")),id+" missing baseline");
            var params=new TreeMap<String,Object>();
            for(var item:card.getAsJsonObject("parameters").entrySet()) {
                String s=item.getValue().getAsString();
                params.put(item.getKey(),s.endsWith("rt")?Values.duration(Integer.parseInt(s.substring(0,s.length()-2))*2):item.getValue().getAsInt());
            }
            var previous=devCompiler.compile(id,params).blueprint();
            var current=releaseCompiler.compile(id,params).blueprint();
            check(previous.profileId().equals(dev.id()) && current.profileId().equals(release.id()),id+" profile");
            check(current.designId().equals(text(baseline,"designId")),id+" archived design");
            check(comparable(previous).equals(comparable(current)),id+" output differs");
            var file=Path.of("roundtrip",id+".rsbp");
            BlueprintIO.write(file,current);
            check(BlueprintIO.read(file).equals(current),id+" archive readback");
            for(var coverage:card.getAsJsonArray("coverage"))
                check(dev.id().equals(text(coverage.getAsJsonObject(),"profileId")),id+" coverage retained");
            if(card.has("test")) {
                String test=text(card,"test");
                var plan=releaseCompiler.scenario(test,current);
                check(plan.equals(devCompiler.scenario(test,previous)),id+" test plan");
                check(plan.specId().equals(text(card.getAsJsonArray("coverage").get(0).getAsJsonObject(),"specId")),id+" archived spec");
                plans++;
            }
            ids.add(id);
        }
        check(original.isEmpty(),"unmatched cards");
        var jars=new TreeSet<String>();
        for(Class<?> type:List.of(RslCompiler.class,Blueprint.class,dev.rsl.tools.RslApi.class)) {
            String name=Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).getFileName().toString();
            check(name.endsWith("-0.1.0.jar"),"unexpected class origin "+name);
            jars.add(name);
        }
        Json.write(Path.of("release.json"),obj("status","STATIC_OK","jars",jars,"package","rsl/std","version","0.1.0",
                "developmentProfile",dev.id(),"releaseProfile",release.id(),"mods",changes,"remainingProfileFieldsEqual",true,
                "compiled",ids.size(),"sameDesignAsArchived",ids.size(),"sameBlueprintExceptCandidateAndProfileIds",ids.size(),
                "roundTrips",ids.size(),"sameTestPlans",plans,"retainedDevelopmentCoverage",true,"newNativeRuns",0,"entries",ids));
    }
}
