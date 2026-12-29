package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;

import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** The same selected artifacts are used for readback and for preparing native input. */
final class Installations {
    private Installations() {}

    static JsonObject read(JsonObject request) throws IOException {
        var a=Acceptance.normalized(request);
        if (a.has("test") || a.has("group"))
            throw new IllegalArgumentException("FROZEN_REQUIRED 只读安装查询只能绑定已冻结的验收");
        var projections=new JsonObject();
        var runs=new JsonArray();
        Path bp=a.has("blueprint")?path(a,"blueprint"):null;
        if (bp!=null && !a.has("bindings") && !a.has("spec-from-run") && !a.has("spec")
                && !Files.exists(sidecars(bp).resolve("scenario.json"))) {
            var physical=BlueprintIO.read(bp);
            projections.add(physical.candidateId(),projection(physical,a));
            return obj("status","PROJECTION_ONLY","candidateId",physical.candidateId(),"projections",projections,"runs",runs);
        }
        var selected=Acceptance.select(a,false);
        for (var input:selected.members()) {
            var physical=input.physical();
            if (!projections.has(physical.candidateId())) projections.add(physical.candidateId(),projection(physical,a));
            var plan=input.plan();
            var installed=Installation.of(physical,plan).describe(physical,plan);
            installed.addProperty("role",input.role());
            installed.add("conditions",plan.conditions());
            runs.add(installed);
        }
        var result=obj("status","BOUND","specId",selected.group().specId(),"rule",selected.group().rule(),
                "projections",projections,"runs",runs);
        if (projections.size()==1) result.addProperty("candidateId",projections.keySet().iterator().next());
        return result;
    }

    private static JsonObject projection(Blueprint bp,JsonObject a) {
        int from=a.has("offset")?a.get("offset").getAsBigDecimal().intValueExact():0;
        int limit=a.has("limit")?a.get("limit").getAsBigDecimal().intValueExact():256;
        if (from<0 || limit<=0) throw new IllegalArgumentException("INVALID_PAGE");
        String part=str(a,"partId",null);
        if (part!=null) bp.part(part);
        int total=0;
        var counts=new TreeMap<String,Integer>();
        var page=new JsonArray();
        for (var c:bp.cells()) if (part==null || part.equals(c.part())) {
            if (c.material()) counts.merge(c.block(),1,Integer::sum);
            if (total++>=from && page.size()<limit) page.add(Json.GSON.toJsonTree(c));
        }
        if (from>total) throw new IllegalArgumentException("INVALID_PAGE offset "+from);
        var result=obj("candidateId",bp.candidateId(),"designId",bp.designId(),"profileId",bp.profileId(),
                "revision",bp.metadata().get("revision"),"parts",bp.parts(),"mounts",bp.metadata().get("partBindings"),
                "ports",bp.ports(),"partId",part,"counts",counts,"cells",page,"offset",from,"total",total,
                "blockEntities",bp.blockEntities(),"entities",bp.entities());
        if (from+page.size()<total) result.addProperty("next",from+page.size());
        return result;
    }
}
