package dev.rsl.farm;

import com.google.gson.*;
import static dev.rsl.core.Json.obj;

/** A registered measurement has a physical source, a unit and a rule for normalization by time. */
enum FarmMetric {
    SPAWNS("naturalSpawns","entities",true,"history.facts"),
    ENTRIES("entered","entities",true,"history.facts"),
    SPLITS("splits","entities",true,"history.facts"),
    CHILDREN("children","entities",true,"history.facts"),
    SETTLEMENTS("settlements","entities",true,"history.facts"),
    UNSETTLED("unsettled","entities",false,"history.facts"),
    SETTLED_DROPS("settledDrops","items",true,"history.facts.settled"),
    GENERATED("generated","items",true,"history.events"),
    INITIAL("initial","items",false,"history.events"),
    ENDING("ending","items",false,"history.events"),
    NET("net","items",true,"history.events"),
    TARGET_ENDING("targetEnding","items",false,"history.events"),
    INTAKE("intake","items",true,"history.events"),
    FIRST_DELIVERY("firstDelivery","items",true,"history.events"),
    IN_TRANSIT("inTransit","items",false,"history.events"),
    IN_TARGET("inTarget","items",false,"history.events"),
    LOST("lossBeforeDelivery","items",true,"history.events"),
    UNKNOWN_DESTINATION("unknownDestination","items",false,"history.events"),
    DROPPED("dropped","items",true,"history.events"),
    ON_TIME("onTime","items",true,"history.events"),
    COLLECTION_RATE("collectionRate","ratio",false,"history.events");

    final String field,unit;
    private final String source;
    private final boolean accumulated;

    FarmMetric(String field,String unit,boolean accumulated,String source) {
        this.field=field;
        this.unit=unit;
        this.accumulated=accumulated;
        this.source=source;
    }

    private static String name(JsonObject plan,String field,String fallback) {
        if(!plan.has(field))return fallback;
        var value=plan.get(field);
        if(!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException("FARM_METRIC "+field+" 必须是指标名");
        return value.getAsString();
    }

    boolean cohort() {
        return switch(this) {
            case SPAWNS, ENTRIES, SPLITS, CHILDREN, SETTLEMENTS, UNSETTLED, SETTLED_DROPS -> true;
            default -> false;
        };
    }

    boolean wholeInventory() {
        return this==INITIAL || this==ENDING || this==NET || this==GENERATED;
    }

    boolean inventoryOnly(JsonObject plan) {
        return wholeInventory() || this==TARGET_ENDING && plan.has("targets") &&
                !(plan.has("requireCollection") && plan.get("requireCollection").getAsBoolean());
    }

    boolean supportsSource() {
        // Intake includes every arrival. End stock includes goods already present at opening.
        return !wholeInventory() && this!=INTAKE && this!=TARGET_ENDING;
    }

    static FarmMetric select(JsonObject plan) {
        String metric=name(plan,"metric","count");
        boolean rate=metric.equals("rate") || metric.equals("perGameHour");
        boolean count=metric.equals("count");
        if(!rate && !count && plan.has("sourceMetric"))
            throw new IllegalArgumentException("FARM_METRIC 只有 count、rate、perGameHour 可以指定 sourceMetric");
        String selected=rate || count?name(plan,"sourceMetric","firstDelivery"):metric;
        for(var measure:values())if(measure.field.equals(selected)) {
            if(rate && !measure.accumulated)
                throw new IllegalArgumentException("FARM_METRIC 每游戏小时产量需要窗口累计量，不能使用 "+selected);
            if(count && measure==COLLECTION_RATE)
                throw new IllegalArgumentException("FARM_METRIC count 需要实体数或物品件数，收集率请直接使用 collectionRate");
            return measure;
        }
        throw new IllegalArgumentException("FARM_METRIC 未知农场测量指标 "+selected);
    }

    void describe(JsonObject stages,JsonObject row) {
        var stage=obj("unit",unit,"source",source);
        if(row.has(field) && !row.get(field).isJsonNull())stage.add("value",row.get(field));
        else stage.addProperty("status","UNOBSERVED");
        stages.add(field,stage);
    }

    JsonElement value(JsonObject row) {
        var stages=row.getAsJsonObject("stages");
        var stage=stages==null?null:stages.getAsJsonObject(field);
        return stage==null?null:stage.get("value");
    }
}
