package dev.rsl.compiler;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.lang.*;
import dev.rsl.lang.Ast.Decl;
import dev.rsl.space.Region;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Values still needed by unselected circuits, template arguments and region constraints.
 * Ordinary JSON numbers alone lose exact literals, unit dimensions and bounded integer types. */
final class IrValues {
    private final Expansion expansion;
    private final Map<String,Expansion.Construction> restored=new LinkedHashMap<>();

    IrValues(Expansion expansion) { this.expansion=expansion; }

    JsonObject freeze(Map<String,Object> bindings,boolean all) {
        var data=new JsonObject();
        bindings.forEach((name,value)->{
            if(all || value instanceof Region)data.add(name,freeze(value));
        });
        return data;
    }

    Map<String,Object> read(JsonObject bindings) {
        var data=new LinkedHashMap<String,Object>();
        bindings.entrySet().forEach(e->data.put(e.getKey(),readValue(e.getValue().getAsJsonObject())));
        return data;
    }

    private JsonObject freeze(Object value) {
        return switch(value) {
            case null -> obj("kind","null");
            case Decl d -> obj("kind","declaration","name",expansion.definitions.canonicalName(d));
            case Eval.ReadOnly r -> obj("kind","readonly","name",expansion.definitions.canonicalName(r.declaration()));
            case Expansion.Handle h -> {
                var construction=h.instance();
                var location=expansion.locations.get(construction);
                var saved=obj("kind","instance","name",expansion.definitions.canonicalName(construction.definition),
                        "location",IrState.CODEC.toJsonTree(location),"element",h.element(),"type",h.type(),"readonly",h.readonly(),
                        "origins",construction.origins,"call",IrState.CODEC.toJsonTree(construction.call));
                saved.add("arguments",freeze(construction.arguments,true));
                yield saved;
            }
            case Eval.Struct s -> obj("kind","record","type",s.type(),"fields",freeze(s.fields(),true));
            case Values.Variant v -> obj("kind","variant","type",v.type(),"tag",v.tag(),"items",items(v.items()));
            case Aggregates.RangeValue r -> {
                var p=r.progression();
                yield obj("kind","range","start",freeze(p.start()),"end",freeze(p.end()),
                        "step",freeze(p.step()),"inclusive",p.inclusive());
            }
            case Aggregates.Sequence s -> obj("kind","sequence","type",s.type(),"items",items(s));
            case Set<?> s -> obj("kind","set","items",items(s));
            case List<?> l -> obj("kind","list","items",items(l));
            case Map<?,?> m -> {
                var entries=new JsonArray();
                m.forEach((k,v)->entries.add(obj("key",freeze(k),"value",freeze(v))));
                yield obj("kind","map","entries",entries);
            }
            case Pos p -> obj("kind","position","value",p);
            case Eval.Point p -> obj("kind","point","value",p);
            case Eval.Vec v -> obj("kind","vector","value",v);
            case Eval.Choice c -> obj("kind","choice","value",c);
            case Region r -> obj("kind","region","value",r);
            case JsonElement e -> obj("kind","json","value",e);
            case Numbers.Quantity q -> obj("kind","quantity","value",q);
            case Numbers.IntLiteral n -> obj("kind","literal","value",n);
            case Numbers.CharValue c -> obj("kind","char","value",c);
            case Numbers.Bits b -> obj("kind","bits","value",b);
            default -> Eval.isTypeReference(value)?obj("kind","type","value",Eval.spelling(value)):
                    obj("kind","scalar","value",Numbers.encode(value));
        };
    }

    private List<JsonObject> items(Collection<?> values) { return values.stream().map(this::freeze).toList(); }
    private List<Object> items(JsonObject row) {
        return row.getAsJsonArray("items").asList().stream().map(e->readValue(e.getAsJsonObject())).toList();
    }

    private Object readValue(JsonObject row) {
        var value=row.get("value");
        return switch(row.get("kind").getAsString()) {
            case "null" -> null;
            case "declaration" -> declaration(row);
            case "readonly" -> new Eval.ReadOnly(declaration(row));
            case "instance" -> handle(row);
            case "record" -> new Eval.Struct(row.get("type").getAsString(),read(row.getAsJsonObject("fields")));
            case "variant" -> new Values.Variant(row.get("tag").getAsString(),items(row),
                    !row.has("type") || row.get("type").isJsonNull()?null:row.get("type").getAsString());
            case "range" -> new Eval.Range(Aggregates.range(readValue(row.getAsJsonObject("start")),
                    readValue(row.getAsJsonObject("end")),row.get("inclusive").getAsBoolean(),readValue(row.getAsJsonObject("step"))));
            case "sequence" -> new Aggregates.Sequence(row.get("type").getAsString(),items(row));
            case "set" -> new LinkedHashSet<>(items(row));
            case "list" -> items(row);
            case "map" -> {
                var found=new LinkedHashMap<Object,Object>();
                for(var item:row.getAsJsonArray("entries")) {
                    var entry=item.getAsJsonObject();
                    found.put(readValue(entry.getAsJsonObject("key")),readValue(entry.getAsJsonObject("value")));
                }
                yield found;
            }
            case "position" -> Json.GSON.fromJson(value,Pos.class);
            case "point" -> Json.GSON.fromJson(value,Eval.Point.class);
            case "vector" -> Json.GSON.fromJson(value,Eval.Vec.class);
            case "choice" -> Json.GSON.fromJson(value,Eval.Choice.class);
            case "region" -> Json.GSON.fromJson(value,Region.class);
            case "json" -> value;
            case "quantity" -> Json.GSON.fromJson(value,Numbers.Quantity.class);
            case "literal" -> new Numbers.IntLiteral(value.getAsBigInteger());
            case "char" -> Json.GSON.fromJson(value,Numbers.CharValue.class);
            case "bits" -> Json.GSON.fromJson(value,Numbers.Bits.class);
            case "type" -> Eval.typeReference(value.getAsString());
            case "scalar" -> Numbers.decode(value);
            default -> throw new IllegalArgumentException("IR_VALUE "+row.get("kind"));
        };
    }

    private Decl declaration(JsonObject row) {
        String identity=row.get("name").getAsString();
        var d=expansion.definitions.defs.get(identity);
        if(d==null)throw new IllegalArgumentException("IR_DECLARATION "+identity);
        return d;
    }

    private Expansion.Handle handle(JsonObject row) {
        var location=IrState.CODEC.fromJson(row.get("location"),Expansion.Location.class);
        var construction=restored.get(location.path());
        if(construction==null) {
            var origins=new LinkedHashMap<String,Blueprint.Source>();
            row.getAsJsonObject("origins").entrySet().forEach(e->origins.put(e.getKey(),Json.GSON.fromJson(e.getValue(),Blueprint.Source.class)));
            construction=new Expansion.Construction(declaration(row),IrState.CODEC.fromJson(row.get("call"),Ast.Call.class),
                    read(row.getAsJsonObject("arguments")),origins,row.get("type").getAsString(),null);
            restored.put(location.path(),construction);
            expansion.locations.put(construction,location);
        }
        return new Expansion.Handle(construction,row.get("readonly").getAsBoolean(),Json.GSON.fromJson(row.get("element"),Expansion.Element.class));
    }
}
