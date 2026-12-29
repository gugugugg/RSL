package dev.rsl.core;

import com.google.gson.JsonObject;
import java.util.*;

/** Keep language rules independent of the product, game and archive versions. */
public final class Semantics {
    private Semantics() {}

    public static final String FAMILY = "1.0";
    public static final String REVISION = "rsl-1.0-draft.2";
    public static final String COMPILER = "0.1.0";
    public static final String BUILD = "v1.2-stage8";

    public static void stamp(JsonObject description) {
        description.addProperty("language",FAMILY);
        description.addProperty("semanticRevision",REVISION);
        description.addProperty("compiler",COMPILER);
        description.addProperty("compilerBuild",BUILD);
    }

    public static String revision(JsonObject description) {
        if (description == null || !description.has("semanticRevision")
                || description.get("semanticRevision").isJsonNull()) return null;
        return description.get("semanticRevision").getAsString();
    }

    public static List<String> gaps(Blueprint bp, Scenario spec) {
        List<String> gaps = new ArrayList<>();
        if (bp != null) check(gaps,"蓝图",bp.metadata());
        if (spec != null) check(gaps,"规格",spec.dependencies());
        return List.copyOf(gaps);
    }

    private static void check(List<String> gaps, String subject, JsonObject description) {
        String rev = revision(description);
        if (rev == null) gaps.add(subject+"缺少 semanticRevision，原分区与公开名的对应关系未经核对");
        else if (!REVISION.equals(rev)) gaps.add(subject+"使用 "+rev+"，当前工具使用 "+REVISION+"，需要核对原分区、锚点与变换");
    }

    public static void requireCurrent(Blueprint bp, Scenario spec) {
        var issues = gaps(bp,spec);
        if (!issues.isEmpty()) throw new IllegalArgumentException("SEMANTIC_REVISION "+String.join("。",issues)
                +"。可查阅历史记录，请从源码另存当前候选和规格");
    }
}
