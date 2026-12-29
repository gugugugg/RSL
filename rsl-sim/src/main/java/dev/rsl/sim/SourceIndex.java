package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Read only the selected candidate. A missing attribute origin cannot inherit the block's origin. */
public final class SourceIndex {
    private record Address(String part, Pos pos) {}
    private final Blueprint bp;
    private final Map<Address, Blueprint.Cell> cells = new LinkedHashMap<>();
    private final Map<String, List<JsonObject>> byNetwork = new LinkedHashMap<>();
    private final Map<Address, List<JsonObject>> membership = new HashMap<>();
    private final Map<Address, JsonObject> inventories = new HashMap<>();
    private final Map<Address, List<JsonObject>> slots = new HashMap<>();
    private final Map<Address, List<JsonObject>> ports = new HashMap<>();
    private final Map<String, JsonObject> transforms = new HashMap<>();
    private final Map<String, List<JsonObject>> instances = new LinkedHashMap<>();
    private final Map<JsonElement, List<JsonObject>> chains = new HashMap<>();
    private final Set<Address> inputs = new HashSet<>();
    private final JsonObject data;

    public SourceIndex(Blueprint bp) {
        this.bp=bp;
        data=bp.metadata().getAsJsonObject("traceData");
        for (var c:bp.cells()) cells.put(new Address(c.part(),c.pos()),c);
        for (var p:bp.ports()) if (p.direction().equals("input")) inputs.add(new Address(p.part(),p.pos()));
        for (var row:bp.blockEntities()) if (row.has("inventory")) inventories.put(address(row),row);
        for (var row:rows("instances")) add(instances,text(row,"path"),row);
        for (var row:rows("transforms")) transforms.put(text(row,"instance"),row);
        if (transforms.isEmpty() && bp.metadata().has("instancePlacements"))
            for (var e:bp.metadata().getAsJsonArray("instancePlacements")) {
                var row=e.getAsJsonObject();
                if (row.has("instance")) transforms.put(text(row,"instance"),row);
            }
        for (var row:rows("ports")) if (row.has("pos")) add(ports,address(row),row);
        for (var row:rows("slots")) add(slots,address(row),row);
        for (var row:rows("chains")) if (row.has("source")) add(chains,row.get("source"),row);
        for (var row:rows("networks")) {
            String name=text(row,"name");
            if (name.isBlank()) continue;
            add(byNetwork,name,row);
            var reference=new JsonObject();
            for (var key:List.of("name","path","part","kind","from","to","using","source","indices"))
                if (row.has(key)) reference.add(key,row.get(key));
            if (row.has("points")) for (var point:row.getAsJsonArray("points"))
                add(membership,new Address(text(row,"part"),Json.GSON.fromJson(point,Pos.class)),reference);
        }
    }

    private static <K> void add(Map<K,List<JsonObject>> map,K key,JsonObject value) {
        map.computeIfAbsent(key,k->new ArrayList<>()).add(value);
    }
    private static Address address(JsonObject row) {
        return new Address(text(row,"part"),Json.GSON.fromJson(row.get("pos"),Pos.class));
    }
    private static String text(JsonObject o,String k) {
        return o.has(k) && !o.get(k).isJsonNull()?o.get(k).getAsString():"";
    }
    private List<JsonObject> rows(String key) {
        if (data==null || !data.has(key)) return List.of();
        return data.getAsJsonArray(key).asList().stream().map(JsonElement::getAsJsonObject).toList();
    }
    public Blueprint blueprint() { return bp; }
    public Blueprint.Cell cell(String part,Pos pos) { return cells.get(new Address(part,pos)); }
    boolean input(Blueprint.Cell c) { return inputs.contains(new Address(c.part(),c.pos())); }
    public Set<String> names() { return Collections.unmodifiableSet(byNetwork.keySet()); }
    public List<JsonObject> network(String name) {
        var result=byNetwork.get(name);
        if (result==null) throw new IllegalArgumentException("UNKNOWN_NETWORK "+name);
        return result;
    }
    public boolean contains(String name,String part,Pos pos) {
        return membership.getOrDefault(new Address(part,pos),List.of()).stream().anyMatch(n->text(n,"name").equals(name));
    }
    public JsonObject instance(String path) {
        var frames=instances.get(path);
        return frames==null?null:frames.getFirst();
    }
    public List<JsonObject> ports() { return rows("ports"); }
    public JsonObject transform(String path) { return transforms.get(path); }

    private static void source(JsonObject result, JsonElement value) {
        if (value!=null && value.isJsonObject() && value.getAsJsonObject().has("file") &&
                !text(value.getAsJsonObject(),"file").isBlank() && value.getAsJsonObject().has("line") &&
                value.getAsJsonObject().get("line").getAsInt()>0) {
            result.add("source",value);
            result.addProperty("sourceStatus","KNOWN");
        } else result.addProperty("sourceStatus","UNKNOWN");
    }

    /** Each input is followed by its full recorded source, including the instance-specific chain. */
    private List<JsonObject> chain(JsonElement start) {
        if (start==null || chains.isEmpty()) return List.of();
        var result=new LinkedHashSet<JsonObject>();
        var seen=new HashSet<JsonElement>();
        var pending=new ArrayDeque<JsonElement>();
        pending.add(start);
        while(!pending.isEmpty()) {
            var current=pending.removeFirst();
            if (!seen.add(current)) continue;
            for (var row:chains.getOrDefault(current,List.of())) {
                if (!result.add(row)) continue;
                if (row.has("inputs")) row.getAsJsonArray("inputs").forEach(pending::add);
            }
        }
        return List.copyOf(result);
    }

    public JsonObject context(String path, String part, Pos pos, JsonElement origin) {
        var stack=new ArrayDeque<JsonObject>();
        var placement=new ArrayDeque<JsonObject>();
        String current=path==null?"":path;
        while (true) {
            var frames=instances.get(current);
            if (frames!=null) for (var frame:frames.reversed()) {
                var active=frame.deepCopy();
                active.remove("defaults");
                stack.addFirst(active);
            }
            var transform=transforms.get(current);
            if (transform!=null && text(transform,"part").equals(part)) placement.addFirst(transform);
            if (current.isEmpty()) break;
            int dot=current.lastIndexOf('.');
            current=dot<0?"":current.substring(0,dot);
        }
        var arguments=chain(origin);
        var result=obj("expansionStack",stack,"transforms",placement,"argumentChain",arguments);
        if (!arguments.isEmpty()) {
            var write=arguments.getFirst();
            if (write.has("indices")) result.add("indices",write.get("indices"));
            if (write.has("use")) result.add("lastUse",write.get("use"));
            if (write.has("ordinal")) {
                result.add("operation",write.get("ordinal"));
                var operations=bp.metadata().getAsJsonArray("operations");
                int n=write.get("ordinal").getAsInt();
                if (operations!=null && n>=0 && n<operations.size()) {
                    var operation=operations.get(n).getAsJsonObject();
                    if (Objects.equals(write.get("path"),operation.get("path")) &&
                            Objects.equals(write.get("ordinal"),operation.get("ordinal"))) {
                        var statement=new JsonObject();
                        for (String k:List.of("path","kind","policy","source","text","indices","owner","intent"))
                            if (operation.has(k)) statement.add(k,operation.get(k));
                        result.add("statement",statement);
                    }
                }
            }
        }
        if (pos!=null) {
            var key=new Address(part,pos);
            result.add("networks",Json.GSON.toJsonTree(membership.getOrDefault(key,List.of())));
            result.add("ports",Json.GSON.toJsonTree(ports.getOrDefault(key,List.of())));
        }
        if (origin!=null && origin.isJsonObject() && path!=null && (path.startsWith("connect[")||path.contains(".connect["))) {
            var s=origin.getAsJsonObject();
            result.add("automaticDecision",obj("reason",s.get("reason"),"connection",s,"stage","layout"));
        }
        return result;
    }

    public JsonObject describe(Blueprint.Cell cell,String field,Integer slot) {
        var result=obj("partId",cell.part(),"machinePos",cell.pos(),"owner",cell.owner());
        if (slot!=null) {
            var key=new Address(cell.part(),cell.pos());
            result.addProperty("slot",slot);
            var inventory=inventories.get(key);
            if (inventory!=null) for (var item:inventory.getAsJsonArray("inventory")) {
                var stack=item.getAsJsonObject();
                if (stack.get("slot").getAsInt()==slot) result.add("stack",stack);
            }
            JsonObject record=!result.has("stack")?null:slots.getOrDefault(key,List.of()).stream()
                    .filter(row->row.get("slot").getAsInt()==slot).findFirst().orElse(null);
            if (record!=null) {
                result.add("slotOrigin",record);
                attributes(result,record);
            }
            source(result,record==null?null:record.get("source"));
        } else {
            String key=field==null?"block":field;
            result.addProperty("field",key);
            String value=key.equals("block")?cell.block():cell.state().get(key);
            if (value!=null) result.addProperty("effectiveValue",key.equals("delay")&&cell.block().equals("minecraft:repeater")?value+"rt":value);
            source(result,value==null?null:Json.GSON.toJsonTree(cell.sources().get(key)));
        }
        result.add("provenance",context(cell.owner(),cell.part(),cell.pos(),result.get("source")));
        return result;
    }

    private void attributes(JsonObject result, JsonObject record) {
        if (!record.has("sources")) return;
        var inputs=new JsonObject();
        record.getAsJsonObject("sources").entrySet().forEach(e->inputs.add(e.getKey(),Json.GSON.toJsonTree(chain(e.getValue()))));
        result.add("attributeChains",inputs);
    }

    public JsonObject entity(int index) {
        if (index<0 || index>=bp.entities().size()) throw new IllegalArgumentException("UNKNOWN_ENTITY "+index);
        var entity=bp.entities().get(index);
        var result=obj("entity",entity,"index",index,"partId",entity.get("part"));
        var record=rows("entities").stream().filter(row->row.get("index").getAsInt()==index &&
                Objects.equals(row.get("part"),entity.get("part")) && Objects.equals(row.get("pos"),entity.get("pos")) &&
                Objects.equals(row.get("name"),entity.get("name"))).findFirst().orElse(null);
        if (record!=null) {
            result.add("entityOrigin",record);
            attributes(result,record);
        }
        source(result,record==null?null:record.get("source"));
        result.add("provenance",context(text(entity,"name"),text(entity,"part"),null,result.get("source")));
        return result;
    }
}
