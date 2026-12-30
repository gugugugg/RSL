package dev.rsl.core;

import com.google.gson.*;
import java.util.*;

/** Keep language rules independent of the product, game and archive versions. */
public final class Semantics {
    private Semantics() {}

    public static final String FAMILY = "1.0";
    public static final String V2 = "rsl-1.0-draft.2";
    public static final String V3 = "rsl-1.0-draft.3";
    public static final String V4 = "rsl-1.0-draft.4";
    /** Default for source-only clients which predate explicit project revisions. */
    public static final String REVISION = V2;
    public static final String COMPILER = "0.1.0";
    public static final String BUILD = "v1.3";

    private static final ThreadLocal<String> ACTIVE = new ThreadLocal<>();

    public static String current() { return Objects.requireNonNullElse(ACTIVE.get(), V2); }
    public static boolean isV3() { return isV3(current()); }
    /** Includes later revisions that retain the draft.3 behavior. Bindings still require exact equality. */
    public static boolean isV3(String revision) { return V3.equals(revision) || isV4(revision); }
    public static boolean isV4() { return isV4(current()); }
    public static boolean isV4(String revision) { return V4.equals(revision); }
    public static boolean supported(String revision) { return V2.equals(revision) || isV3(revision); }

    /** Bind at the execution boundary, including inside workers. Close restores a nested caller. */
    public interface Scope extends AutoCloseable {
        @Override void close();
    }
    public static Scope use(String revision) {
        String selected = Objects.requireNonNullElse(revision, V2);
        if (!supported(selected)) throw new IllegalArgumentException("SEMANTIC_REVISION 不支持 "+selected);
        String previous = ACTIVE.get();
        ACTIVE.set(selected);
        return () -> {
            if (previous == null) ACTIVE.remove();
            else ACTIVE.set(previous);
        };
    }

    /** Public compiler entry points may start from a lock, but cannot switch an active project. */
    public static Scope bind(String revision) {
        if (!supported(revision) || ACTIVE.get() != null && !current().equals(revision))
            throw new IllegalArgumentException("SEMANTIC_REVISION "+revision+" 与本次操作 "+current()+" 不一致");
        return use(revision);
    }

    public static void stamp(JsonObject description) {
        description.addProperty("language",FAMILY);
        description.addProperty("semanticRevision",current());
        description.addProperty("compiler",COMPILER);
        description.addProperty("compilerBuild",isV4()?"v1.4-preview.1":BUILD);
    }

    public static String revision(JsonObject description) {
        if (description == null || !description.has("semanticRevision")
                || description.get("semanticRevision").isJsonNull()) return null;
        var value=description.get("semanticRevision");
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException("SEMANTIC_REVISION semanticRevision 应为完整修订名");
        return value.getAsString();
    }

    public static List<String> gaps(Blueprint bp, Scenario spec) {
        List<String> gaps = new ArrayList<>();
        String expected=ACTIVE.get();
        if (expected==null) {
            String stored=revision(bp!=null?bp.metadata():spec!=null?spec.dependencies():null);
            expected=supported(stored)?stored:V2;
        }
        if (bp != null) check(gaps,"蓝图",bp.metadata(),"lock",expected);
        if (spec != null) check(gaps,"规格",spec.dependencies(),"dependencies",expected);
        return List.copyOf(gaps);
    }

    private static void check(List<String> gaps, String subject, JsonObject description, String lockKey,String expected) {
        String rev = revision(description);
        if (rev == null) gaps.add(subject+"缺少 semanticRevision，原分区与公开名的对应关系未经核对");
        else if (!expected.equals(rev)) gaps.add(subject+"使用 "+rev+"，当前操作使用 "+expected+"，需要核对原分区、锚点与变换");
        if (description == null || !description.has(lockKey)) return;
        var value=description.get(lockKey);
        try {
            if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
                if (value.getAsString().isBlank()) return; // standalone source with no project
                value=JsonParser.parseString(value.getAsString());
            }
            if (!value.isJsonObject() || !expected.equals(revision(value.getAsJsonObject()))
                    || isV3(expected) && !new JsonPrimitive(2).equals(value.getAsJsonObject().get("format")))
                gaps.add(subject+"内嵌依赖锁与 "+expected+" 不匹配");
        } catch (JsonParseException | IllegalArgumentException malformed) {
            gaps.add(subject+"内嵌依赖锁无法解析");
        }
    }

    public static void requireCurrent(Blueprint bp, Scenario spec) {
        var issues = gaps(bp,spec);
        if (!issues.isEmpty()) throw new IllegalArgumentException("SEMANTIC_REVISION "+String.join("。",issues)
                +"。可查阅历史记录，请从源码另存当前候选和规格");
    }
}
