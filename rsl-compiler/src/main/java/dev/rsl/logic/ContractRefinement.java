package dev.rsl.logic;

import com.google.gson.*;
import java.util.*;

/** A selected implementation may narrow its output guarantees, never the caller's legal input domain. */
public final class ContractRefinement {
    private ContractRefinement() {}

    public static void check(String path,JsonArray specification,JsonArray implementation) {
        var expected=collect(path,specification);
        var offered=collect(path,implementation);
        for(var assumptions:offered.getOrDefault("environment",List.of())) {
            String text=compact(assumptions);
            if(text.equals("true") || text.equals("requiretrue"))continue;
            if(expected.getOrDefault("environment",List.of()).stream().noneMatch(e->
                    compact(e).equals(text) && Objects.equals(e.get("captures"),assumptions.get("captures"))))
                throw new IllegalArgumentException("IMPL_ENVIRONMENT 新增外部前提 "+assumptions.get("text").getAsString());
        }
        for(var startup:offered.getOrDefault("startup",List.of())) {
            boolean ok=expected.getOrDefault("startup",List.of()).stream().anyMatch(original->
                    original.get("actions").equals(startup.get("actions")) &&
                    original.get("ready").equals(startup.get("ready")) &&
                    number(startup,"withinGt")<=number(original,"withinGt"));
            if(!ok)throw new IllegalArgumentException("IMPL_STARTUP 需要额外启动操作、不同的就绪端口或更长准备时间");
        }
        for(var rule:offered.getOrDefault("transfer",List.of())) {
            var same=expected.getOrDefault("transfer",List.of()).stream().filter(e->
                    rule.get("sources").equals(e.get("sources")) && rule.get("destinations").equals(e.get("destinations"))).toList();
            if(same.isEmpty()) {
                var covering=expected.getOrDefault("transfer",List.of()).stream().filter(e->
                        rule.get("sources").equals(e.get("sources"))).toList();
                if(covering.isEmpty() && (pulse(rule)>0 || number(rule,"minimumPower")>1 ||
                        number(rule,"minHighGt")>0 || number(rule,"minLowGt")>0 || number(rule,"minPeriodGt")>0))
                    throw new IllegalArgumentException("IMPL_INPUT 新增输入强度或持续时间要求 "+rule.get("sources"));
                for(var before:covering)input(before,rule);
                continue;
            }
            var matches=same.stream().filter(e->rule.get("path").equals(e.get("path")) &&
                    Objects.equals(rule.get("clock"),e.get("clock"))).toList();
            if(matches.isEmpty())throw new IllegalArgumentException("IMPL_PATH 改变了采样边界 "+rule.get("destinations"));
            for(var before:matches) {
                if(!rule.get("relation").equals(before.get("relation")) || !Objects.equals(rule.get("threshold"),before.get("threshold")))
                    throw new IllegalArgumentException("IMPL_BEHAVIOR 传输关系不符 "+rule.get("destinations"));
                input(before,rule);
                for(String key:List.of("latestGt","maxSkewGt"))
                    upper(before,rule,key);
                if(number(rule,"maxFanout")<number(before,"maxFanout") && number(before,"maxFanout")!=Integer.MAX_VALUE)
                    throw new IllegalArgumentException("IMPL_FANOUT 可带负载数低于公开承诺");
                if(number(rule,"earliestGt")<number(before,"earliestGt"))
                    throw new IllegalArgumentException("IMPL_TIMING 早于公开最早变化时刻");
                if(number(rule,"stableGt")<number(before,"stableGt"))
                    throw new IllegalArgumentException("IMPL_TIMING 输出稳定期短于公开承诺");
                for(String key:List.of("capacity","clearance"))if(number(rule,key)<number(before,key))
                    throw new IllegalArgumentException("IMPL_GEOMETRY "+key+" 低于公开承诺 "+number(before,key));
                if(rule.has("windowGt"))
                    for(String key:List.of("setup","hold","validAfter","minPeriod","minHigh","minLow"))
                        upper(before.getAsJsonObject("windowGt"),rule.getAsJsonObject("windowGt"),key);
            }
        }
    }

    private static String compact(JsonObject condition) {
        return condition.get("text").getAsString().replaceAll("\\s+","");
    }
    private static void input(JsonObject before,JsonObject rule) {
        for(String key:List.of("minPeriodGt","minHighGt","minLowGt"))upper(before,rule,key);
        if(pulse(rule)>pulse(before))
            throw new IllegalArgumentException("IMPL_PULSE 最短输入脉宽 "+pulse(rule)+"gt 超过允许的 "+pulse(before)+"gt");
        if(number(rule,"minimumPower")>number(before,"minimumPower"))
            throw new IllegalArgumentException("IMPL_POWER 最低接收强度高于公开下限");
    }
    private static void upper(JsonObject before,JsonObject rule,String key) {
        if(number(rule,key)>number(before,key))
            throw new IllegalArgumentException("IMPL_TIMING "+key+" 要求 "+number(before,key)+"gt，实现为 "+number(rule,key)+"gt");
    }
    private static int number(JsonObject rule,String key) {
        return rule.has(key)?rule.get(key).getAsInt():0;
    }
    private static int pulse(JsonObject rule) {
        int value=number(rule,"pulseGt");
        return value==Integer.MAX_VALUE?0:value;
    }
    private static Map<String,List<JsonObject>> collect(String path,JsonArray checks) {
        var result=new LinkedHashMap<String,List<JsonObject>>();
        for(var item:checks) {
            var check=item.getAsJsonObject();
            if(!path.equals(check.get("path").getAsString()))continue;
            String op=check.get("operation").getAsString();
            if(!Set.of("startup","transfer","environment").contains(op))continue;
            result.computeIfAbsent(op,k->new ArrayList<>()).add(op.equals("environment")?check:check.getAsJsonObject("protocol"));
        }
        return result;
    }
}
