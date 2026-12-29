package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.core.BlueprintIO.Manifest;
import java.io.IOException;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;

/** Offline .rsbp operations. No source, sidecar, project or game is consulted. */
public final class ArchiveTools {
    private ArchiveTools() {}

    public static JsonObject call(String op, JsonObject request) throws IOException {
        Pos section = request.has("section") ? pos(request.get("section")) : null;
        String part = str(request, "part", Blueprint.MAIN);
        if (request.has("part") && section == null) throw new IllegalArgumentException("part 需要同时指定 section");
        return switch (op) {
            case "blueprint_read" -> read(request, part, section);
            case "design_diff" -> diff(request, part, section);
            default -> throw new IllegalArgumentException("未知蓝图操作 " + op);
        };
    }

    private static boolean hasPart(Manifest m, String part) {
        return m.parts().stream().anyMatch(p -> part.equals(p.id()));
    }

    private static JsonObject read(JsonObject request, String part, Pos section) throws IOException {
        boolean full = yes(request, "full", false);
        if (full && section != null) throw new IllegalArgumentException("full 与 section 不能同时指定");
        try (var archive = BlueprintIO.open(path(request, "blueprint"))) {
            var m = archive.manifest();
            if (section != null && !hasPart(m, part)) throw new IllegalArgumentException("未知蓝图分区 " + part);
            var value = section != null ? archive.readSection(part, section) : full ? archive.read() : m;
            var result = Json.GSON.toJsonTree(value).getAsJsonObject();
            result.addProperty("candidateId", m.candidateId());
            result.addProperty("designId", m.designId());
            result.addProperty("profileId", m.profileId());
            result.addProperty("formatVersion", m.formatVersion());
            result.addProperty("compilerVersion", m.compilerVersion());
            result.addProperty("semanticRevision", m.semanticRevision());
            var missing = new JsonArray();
            if (m.compilerVersion() == null) missing.add("compilerVersion");
            if (m.semanticRevision() == null) missing.add("semanticRevision");
            for (var field : List.of("entry", "minecraft", "loader", "revision", "parameters", "lock", "generation"))
                if (!m.metadata().has(field) || m.metadata().get(field).isJsonNull()) missing.add("metadata." + field);
            result.add("missingFields", missing);
            return result;
        }
    }

    private static JsonObject diff(JsonObject request, String part, Pos section) throws IOException {
        try (var a = BlueprintIO.open(path(request, "parent")); var b = BlueprintIO.open(path(request, "child"))) {
            var left = a.manifest();
            var right = b.manifest();
            var result = obj("parentCandidateId", left.candidateId(), "childCandidateId", right.candidateId(),
                    "parentFormat", left.formatVersion(), "childFormat", right.formatVersion());
            if (section == null) {
                var before = a.read();
                var after = b.read();
                result.add("changes", BlueprintDiff.changes(before, after));
                result.add("physicalChanges", BlueprintDiff.physicalChanges(before, after));
            } else {
                if (!hasPart(left, part) && !hasPart(right, part)) throw new IllegalArgumentException("未知蓝图分区 " + part);
                result.addProperty("part", part);
                result.add("section", Json.GSON.toJsonTree(section));
                result.add("changes", BlueprintDiff.changes(a.readSection(part, section), b.readSection(part, section)));
            }
            return result;
        }
    }
}
