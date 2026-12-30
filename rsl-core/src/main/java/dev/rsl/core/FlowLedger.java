package dev.rsl.core;

import com.google.gson.*;
import java.math.BigInteger;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.core.LogisticsWait.*;

/**
 * Integer flow through holders. Units with common provenance and delivery masks are exchangeable.
 * Only equivalent inventories AND temporal verdicts may be merged at a cut.
 */
public final class FlowLedger {
    private record Holding(String place,String item) {}
    private record Cargo(JsonElement components,String instance,int issued,int through,Holding atDeadline,BigInteger former) {
        static final Cargo LEGACY=new Cargo(null,null,-1,Integer.MAX_VALUE,null,BigInteger.ZERO);
    }
    private record Lot(String item,String batch,String place,BigInteger visited,boolean fresh,Cargo cargo) {}
    private record Outcome(Boolean truth,Number measured,int matched,int matchedSeq,boolean gap) {}
    private record World(Map<Lot,Integer> inventory,List<Integer> first,List<Outcome> results) {}
    private record Cut(int seq,int gt,String phase) {}
    private record Clause(String mode,int start,int end,String phase,int cursor,JsonObject expression) {}
    private record Check(List<Integer> clauses,boolean any) {}
    private record Query(String id,Set<String> batches,String item,Set<String> targets,int cursor,boolean dropOnly) {
        boolean selected(Lot lot) {
            return (!dropOnly || lot.cargo.issued>cursor) && (item==null || lot.item.equals(item)) &&
                    (batches.contains(lot.batch) || batches.contains("*") && lot.fresh);
        }
        boolean includes(String place) {
            if(place==null)return false;
            int slot=place.lastIndexOf('#');
            return targets.contains(place) || slot>0 && targets.contains(place.substring(0,slot));
        }
    }
    private final List<Query> queries=new ArrayList<>();
    private final Map<String,Integer> index=new LinkedHashMap<>();
    private final List<Clause> clauses=new ArrayList<>();
    private final Set<Integer> incomplete=new HashSet<>();
    private final List<Check> checks=new ArrayList<>();
    private final List<Cut> samples=new ArrayList<>();
    private final JsonArray gaps=new JsonArray();
    private final Set<String> namedSources=new HashSet<>();
    private final Map<List<Boolean>,String> representatives=new HashMap<>();
    private int[] intake;
    private int[] proven;
    private Set<World> worlds;
    private int seq,gt,initial,created,removed,external;
    private int lastGt;
    private int peak=1;
    private final AssertionRead observations;
    private final FlowCollection collection;
    private FlowEvidence evidence;
    private boolean inventoryChecked=true;
    private final Map<Integer,String> missingReasons=new HashMap<>();
    private JsonObject movement;
    private FlowLedger(AssertionRead observations,FlowCollection collection) {
        this.observations=observations;
        this.collection=collection;
    }

    public static JsonObject review(JsonObject request) {
        var output=review(request,null);
        if(Semantics.isV3(str(request,"semanticRevision",Semantics.current())))
            output.add("transport",FlowTransport.describe(request));
        return output;
    }
    static JsonObject review(JsonObject request,AssertionRead observations) {
        return review(request,observations,null);
    }
    static JsonObject review(JsonObject request,AssertionRead observations,FlowCollection collection) {
        var ledger=new FlowLedger(observations,collection);
        try { return ledger.solve(request); }
        catch(RuntimeException ex) {
            return obj("status","ERROR","reason","LOGISTICS_CONTRADICTION","seq",ledger.seq,
                    "gt",ledger.gt,"message",ex.getMessage()==null?ex.getClass().getSimpleName():ex.getMessage());
        }
    }

    private static String require(JsonObject row,String key) {
        var value=str(row,key,null);
        if(value==null || value.isBlank())throw new IllegalArgumentException("缺少 "+key);
        return value;
    }
    private static Set<String> names(JsonArray values) {
        var names=new LinkedHashSet<String>();
        for(var v:values)names.add(v.getAsString());
        return names;
    }
    private void addQuery(JsonObject q) {
        String id=require(q,"id");
        if(index.putIfAbsent(id,queries.size())!=null)throw new IllegalArgumentException("重复查询 "+id);
        var targets=names(array(q,"targets"));
        if(targets.isEmpty())throw new IllegalArgumentException("目标为空 "+id);
        var batches=q.has("batches")?names(array(q,"batches")):Set.of(str(q,"batch","*"));
        queries.add(new Query(id,batches,str(q,"item",null),targets,num(q,"cursorSeq",-1),
                collection!=null || evidence!=null && FlowEvidence.flag(q,"dropOnly")));
    }

    private static JsonObject expression(JsonElement e) {
        if(!e.isJsonObject())return obj("op","const","value",e);
        var c=e.getAsJsonObject();
        if(c.has("expression"))return c.getAsJsonObject("expression");
        if(c.has("query")) {
            var ref=obj("op","logistics","name","quantity","id",c.get("query"));
            if(!c.has("value") && !c.has("right"))return ref;
            return obj("op",str(c,"op","=="),"left",ref,
                    "right",expression(c.has("value")?c.get("value"):c.get("right")));
        }
        if(c.has("left") && c.has("right"))
            return obj("op",require(c,"op"),"left",expression(c.get("left")),"right",expression(c.get("right")));
        return c;
    }
    private static boolean readsRate(JsonElement node) {
        if(node==null || !node.isJsonObject())return false;
        var expr=node.getAsJsonObject();
        if(expr.has("rateFrom"))return true;
        for(String key:List.of("left","right","arg","expression"))if(readsRate(expr.get(key)))return true;
        return false;
    }
    private void addCheck(JsonObject group) {
        var ids=new ArrayList<Integer>();
        boolean any=group.has("any");
        var rows=any?array(group,"any"):array(group,"all");
        if(!any && !group.has("all"))rows.add(group);
        if(rows.isEmpty())throw new IllegalArgumentException("断言组为空");
        for(var e:rows) {
            var c=e.getAsJsonObject();
            String mode=str(c,"mode","once");
            if(!Set.of("once","expect","immediate","eventually","always","report","now","instant").contains(mode))
                throw new IllegalArgumentException("未知窗口 "+mode);
            boolean timed=mode.equals("eventually") || mode.equals("always");
            int start=num(c,"fromGt",timed?0:lastGt);
            int end=num(c,"deadlineGt",num(c,"toGt",timed?lastGt:start));
            if(end<start)throw new IllegalArgumentException("窗口结束早于起点");
            if(mode.equals("always")) {
                if(start==end)throw new IllegalArgumentException("持续断言至少需要推进一个游戏刻");
                start++;
            }
            var expr=expression(c);
            String phase=str(c,"phase",readsRate(expr)?"pre":"post");
            if(timed && !phase.equals("event")) {
                long expected=start;
                for(var cut:samples)
                    if(phase.equals(cut.phase) && cut.gt==expected && cut.gt<=end)expected++;
                if(expected<=end)incomplete.add(clauses.size());
            }
            ids.add(clauses.size());
            if(evidence!=null)evidence.plan(clauses.size(),checks.size(),c);
            clauses.add(new Clause(mode,start,end,phase,num(c,"cursorSeq",0),expr));
        }
        checks.add(new Check(ids,any));
    }

    private JsonObject solve(JsonObject req) {
        String revision=str(req,"semanticRevision",Semantics.current());
        if(!Semantics.supported(revision))return obj("status","ERROR","reason","UNSUPPORTED_SEMANTIC_REVISION");
        if(Semantics.isV3(revision))evidence=new FlowEvidence(req,gaps);
        for(var q:array(req,"queries"))addQuery(q.getAsJsonObject());
        var events=array(req,"events");
        intake=new int[queries.size()];
        proven=new int[queries.size()];
        if(evidence==null)gaps.addAll(array(req,"gaps"));
        else inventoryChecked=!queries.isEmpty() || array(req,"checks").isEmpty();
        int prior=-1,time=Integer.MIN_VALUE;
        var implicit=new ArrayList<Cut>();
        var operations=new HashMap<String,JsonObject>();
        var repeated=new HashSet<Integer>();
        for(int i=0;i<events.size();i++) {
            var e=events.get(i).getAsJsonObject();
            if(e.has("batch") && (e.has("from") || e.has("at")))namedSources.add(e.get("batch").getAsString());
            seq=num(e,"seq",i+1);
            gt=num(e,"gt",i);
            if(seq<=prior || gt<time)throw new IllegalArgumentException("事件次序冲突");
            if(evidence!=null && inventoryChecked) {
                if(e.has("operation") && e.has("step")) {
                    String key=str(e,"operation","")+"/"+str(e,"step","");
                    var signature=e.deepCopy();
                    signature.remove("seq");
                    JsonObject previous=operations.putIfAbsent(key,signature);
                    if(previous!=null) {
                        if(!previous.equals(signature))throw new IllegalArgumentException("同一操作步骤的事实相矛盾 "+key);
                        repeated.add(seq);
                    }
                }
                if(!repeated.contains(seq)) {
                    evidence.event(e,seq);
                    inspect(e);
                }
            }
            if(time!=gt && prior>=0)implicit.add(new Cut(prior,time,"post"));
            prior=seq;
            time=gt;
        }
        if(prior>=0)implicit.add(new Cut(prior,time,"post"));
        if(evidence!=null)evidence.bind(array(req,"queries"));
        if(req.has("samples")) {
            for(var v:array(req,"samples")) {
                if(v.isJsonPrimitive()) {
                    int cut=v.getAsInt();
                    samples.add(new Cut(cut,cut,"post"));
                } else {
                    var c=v.getAsJsonObject();
                    samples.add(new Cut(num(c,"seq",num(c,"after",prior)),num(c,"gt",0),str(c,"phase","post")));
                }
            }
        } else samples.addAll(implicit);
        lastGt=num(req,"gt",samples.isEmpty()?Math.max(0,gt):samples.getLast().gt);
        for(var c:array(req,"checks"))addCheck(c.getAsJsonObject());
        worlds=Set.of(new World(Map.of(),Collections.nCopies(queries.size(),0),
                Collections.nCopies(clauses.size(),new Outcome(null,null,-1,-1,false))));
        int k=0;
        for(int i=0;i<events.size();i++) {
            var event=events.get(i).getAsJsonObject();
            seq=num(event,"seq",i+1);
            gt=num(event,"gt",i);
            while(k<samples.size() && samples.get(k).seq<seq)observe(samples.get(k++));
            if(inventoryChecked && !repeated.contains(seq)) {
                var priorWorlds=worlds;
                String conflict=evidence==null?null:readbackConflict(event);
                if(conflict==null)apply(event);
                if(worlds.isEmpty())conflict="数量、来源或库存与前态矛盾 "+event;
                if(conflict!=null) {
                    if(evidence==null)throw new IllegalArgumentException(conflict);
                    evidence.contradiction(seq,gt,conflict);
                    // Preserve only conclusions with an independent, closed source balance.
                    worlds=priorWorlds;
                } else if(evidence!=null)evidence.accounted(event);
            }
            if(evidence!=null && !gaps.isEmpty())for(int j=0;j<queries.size();j++) {
                if(!evidence.beforeGap(queries.get(j).id,seq))continue;
                int low=Integer.MAX_VALUE;
                for(var w:worlds)low=Math.min(low,w.first.get(j));
                proven[j]=low;
            }
            peak=Math.max(peak,worlds.size());
            observe(new Cut(seq,gt,"event"));
        }
        while(k<samples.size())observe(samples.get(k++));
        return report(revision);
    }

    private static boolean unresolved(JsonObject e) {
        int count=num(e,"count",0),out=num(e,"outCount",count);
        return count<=0 || out%count!=0 || !"inherit".equals(str(e,"mapping",""));
    }

    private void inspect(JsonObject event) {
        String kind=require(event,"kind");
        int count=num(event,"count",-1);
        if(kind.equals("convert")) {
            if(unresolved(event))evidence.missing(event,seq,"CONVERSION_ORIGIN_UNRESOLVED");
            else if(num(event,"outCount",count)!=count && queries.stream().anyMatch(q->q.item==null ||
                    q.item.equals(str(event,"item","")) && q.item.equals(str(event,"outputItem",""))))
                evidence.missing(event,seq,"MIXED_CONVERSION_UNITS");
        }
        if(FlowEvidence.flag(event,"originUnknown"))evidence.missing(event,seq,"UNOBSERVED_CREATION");
        if(kind.equals("remove") || FlowEvidence.flag(event,"destinationUnknown"))
            evidence.missing(event,seq,"UNOBSERVED_DESTINATION");
    }

    static String readbackConflict(JsonObject event) {
        int count=num(event,"count",-1);
        if(event.has("accepted") && num(event,"accepted",count)!=count)
            return "实际接收量与变动数量不一致";
        if(event.has("fromBefore") && event.has("fromAfter") &&
                num(event,"fromBefore",0)-num(event,"fromAfter",0)!=count)
            return "来源前后量与取出数量不一致";
        if(event.has("toBefore") && event.has("toAfter") &&
                num(event,"toAfter",0)-num(event,"toBefore",0)!=num(event,"outCount",count))
            return "接收前后量与转入数量不一致";
        return null;
    }

    private boolean matches(Lot lot,JsonObject e) {
        if(evidence==null)return true;
        if(e.has("components") && lot.cargo.components!=null && !lot.cargo.components.equals(e.get("components")))return false;
        String instance=str(e,"fromInstance",str(e,"instance",null));
        return instance==null || lot.cargo.instance==null || lot.cargo.instance.equals(instance);
    }

    private Cargo origin(JsonObject e,String kind) {
        if(evidence==null)return Cargo.LEGACY;
        int through=collection==null?Integer.MAX_VALUE:collection.through(seq);
        int issued=-1;
        if(kind.equals("drop") && through>=0)
            for(var q:queries)if(q.dropOnly && q.cursor<seq)issued=Math.max(issued,q.cursor+1);
        return new Cargo(e.get("components"),str(e,"toInstance",null),issued,through,null,BigInteger.ZERO);
    }

    private static boolean before(World world,JsonObject event,String endpoint,String item,JsonElement components) {
        if(!event.has(endpoint+"Before") || !event.has(endpoint))return true;
        if(endpoint.equals("to") && FlowEvidence.flag(event,"external"))return true;
        int count=0;
        String name=str(event,endpoint,null),instance=str(event,endpoint+"Instance",null);
        for(var balance:world.inventory.entrySet()) {
            Lot lot=balance.getKey();
            if(!lot.place.equals(name) || !lot.item.equals(item))continue;
            if(instance!=null && lot.cargo.instance!=null && !lot.cargo.instance.equals(instance))continue;
            if(components!=null && lot.cargo.components!=null && !lot.cargo.components.equals(components))continue;
            count=Math.addExact(count,balance.getValue());
        }
        return count==num(event,endpoint+"Before",-1);
    }

    private void apply(JsonObject e) {
        movement=e;
        String kind=require(e,"kind");
        int n=num(e,"count",-1);
        if(n<0)throw new IllegalArgumentException("数量为负或缺失");
        String item=require(e,"item");
        if(kind.equals("inventory") || kind.equals("sample")) {
            String holder=require(e,"at");
            var remaining=new LinkedHashSet<World>();
            for(var w:worlds) {
                int count=w.inventory.entrySet().stream().filter(p->p.getKey().place.equals(holder) &&
                        p.getKey().item.equals(item) && matches(p.getKey(),e) &&
                        (!e.has("batch") || p.getKey().batch.equals(str(e,"batch",""))))
                        .mapToInt(Map.Entry::getValue).sum();
                if(count==n)remaining.add(w);
            }
            worlds=remaining;
            return;
        }
        boolean birth=Set.of("initial","create","inject","drop","generate").contains(kind);
        boolean loss=Set.of("consume","destroy","despawn","remove").contains(kind);
        boolean convert=kind.equals("convert");
        if(!birth && !loss && !convert && !Set.of("move","transfer","split","merge","return","pickup").contains(kind))
            throw new IllegalArgumentException("未知物流事件 "+kind);
        String from=birth?null:require(e,"from"),to=loss?null:require(e,"to");
        boolean base=kind.equals("initial");
        int output=convert?num(e,"outCount",n):n;
        if(output<0)throw new IllegalArgumentException("转换输出数量为负");
        String nextItem=convert?require(e,"outputItem"):item;
        if(base)initial=Math.addExact(initial,n);
        else if(birth)created=Math.addExact(created,n);
        else if(loss)removed=Math.addExact(removed,n);
        else if(convert) { removed=Math.addExact(removed,n); created=Math.addExact(created,output); }
        else if(evidence!=null && FlowEvidence.flag(e,"external"))external=Math.addExact(external,n);
        for(int i=0;i<queries.size();i++) {
            var q=queries.get(i);
            if(!base && q.includes(to) && !q.includes(from) && seq>q.cursor &&
                    (q.item==null || q.item.equals(nextItem)))intake[i]=Math.addExact(intake[i],output);
        }
        if(evidence==null && convert && unresolved(e))
            gaps.add(obj("seq",seq,"reason","CONVERSION_ORIGIN_UNRESOLVED","input",n,"output",output));
        var next=new LinkedHashSet<World>();
        for(var w:worlds) {
            if(evidence!=null && (!before(w,e,"from",item,e.get("components")) ||
                    !before(w,e,"to",nextItem,e.get(convert?"outputComponents":"components"))))continue;
            if(birth) {
                var sources=evidence==null?new LinkedHashSet<String>():names(array(e,"candidateBatches"));
                if(sources.isEmpty())sources.add(str(e,"batch",base?"@initial:"+seq:"@created:"+seq));
                for(String source:sources) {
                    var inv=new LinkedHashMap<>(w.inventory);
                    var deliveries=new ArrayList<>(w.first);
                    String batch=source;
                    if(!namedSources.contains(batch)) {
                        var membership=new ArrayList<Boolean>();
                        membership.add(base);
                        for(var q:queries)membership.add(q.batches.contains(batch));
                        batch=representatives.computeIfAbsent(membership,key->source);
                    }
                    boolean fresh=!base && !(evidence!=null && FlowEvidence.flag(e,"originUnknown"));
                    if(arrive(inv,deliveries,new Lot(item,batch,to,BigInteger.ZERO,fresh,origin(e,kind)),n,base))
                        next.add(new World(inv,deliveries,w.results));
                }
                continue;
            }
            var available=new ArrayList<Lot>();
            int count=0;
            for(var entry:w.inventory.entrySet()) {
                var lot=entry.getKey();
                if(lot.place.equals(from) && lot.item.equals(item) && matches(lot,e) &&
                        (!e.has("batch") || lot.batch.equals(str(e,"batch","")))) {
                    available.add(lot);
                    count=Math.addExact(count,entry.getValue());
                }
            }
            if(count<n)continue;
            int ratio=convert && n>0 && output%n==0?output/n:1;
            boolean unresolved=convert && unresolved(e);
            if(unresolved) {
                var spent=new LinkedHashSet<World>();
                allocate(w,available,0,count,n,new int[available.size()],null,nextItem,0,spent);
                for(var state:spent) {
                    var inv=new LinkedHashMap<>(state.inventory);
                    var deliveries=new ArrayList<>(state.first);
                    var cargo=evidence==null?Cargo.LEGACY:new Cargo(e.get("outputComponents"),str(e,"toInstance",null),-1,-1,null,BigInteger.ZERO);
                    if(arrive(inv,deliveries,new Lot(nextItem,"@unknown:"+seq,to,BigInteger.ZERO,evidence==null,cargo),output,false))
                        next.add(new World(inv,deliveries,w.results));
                }
            } else allocate(w,available,0,count,n,new int[available.size()],to,nextItem,ratio,next);
        }
        worlds=next;
    }

    private void allocate(World w,List<Lot> available,int i,int rest,int wanted,int[] parts,
                          String to,String item,int ratio,Set<World> next) {
        if(wanted==0) {
            var inv=new LinkedHashMap<>(w.inventory);
            var deliveries=new ArrayList<>(w.first);
            for(int k=0;k<i;k++)if(parts[k]>0) {
                Lot lot=available.get(k);
                int left=inv.get(lot)-parts[k];
                if(left==0)inv.remove(lot); else inv.put(lot,left);
                if(evidence==null) {
                    if(to!=null)arrive(inv,deliveries,new Lot(item,lot.batch,to,lot.visited,lot.fresh,Cargo.LEGACY),Math.multiplyExact(parts[k],ratio),false);
                    else if(ratio>0)inv.merge(new Lot(item,lot.batch,"@retired",lot.visited,lot.fresh,Cargo.LEGACY),parts[k],Math::addExact);
                } else if(!transfer(inv,deliveries,lot,parts[k],to,item,ratio))return;
            }
            next.add(new World(inv,deliveries,w.results));
            return;
        }
        if(i>=available.size())return;
        int stock=w.inventory.get(available.get(i));
        int low=Math.max(0,wanted-(rest-stock)),high=Math.min(wanted,stock);
        for(int n=low;n<=high;n++) {
            parts[i]=n;
            allocate(w,available,i+1,rest-stock,wanted-n,parts,to,item,ratio,next);
            if(n==high)break;
        }
    }

    private boolean transfer(Map<Lot,Integer> inv,List<Integer> deliveries,Lot lot,int n,String to,String item,int ratio) {
        var e=movement;
        boolean converted="convert".equals(str(e,"kind",""));
        var prior=lot.cargo;
        if(collection!=null && prior.issued>=0 && seq>prior.through && prior.atDeadline==null)
            prior=new Cargo(prior.components,prior.instance,prior.issued,prior.through,new Holding(lot.place,lot.item),prior.former);
        // An inherited one-to-one conversion changes the form of the same unit. Keep its
        // prior query memberships on that unit, independently of the per-item stock ledger.
        if(to==null || ratio!=1) {
            boolean unresolved="remove".equals(str(e,"kind","")) || FlowEvidence.flag(e,"destinationUnknown") ||
                    converted && to==null;
            String retired=unresolved?"@unknown":ratio>1?"@converted":"@retired";
            inv.merge(new Lot(lot.item,lot.batch,retired,lot.visited,lot.fresh,prior),n,Math::addExact);
        }
        if(to==null)return true;
        JsonElement components=converted?e.get("outputComponents"):e.has("components")?e.get("components"):lot.cargo.components;
        BigInteger former=ratio==1?prior.former:BigInteger.ZERO;
        if(ratio==1 && !item.equals(lot.item))for(int i=0;i<queries.size();i++) {
            var q=queries.get(i);
            if(item.equals(q.item))former=former.clearBit(i);
            else if(q.item!=null && q.selected(lot))former=former.setBit(i);
        }
        // Ordinary delivery filters follow the proven origin of each product. A collection
        // numerator must still be measured in the units of the actual drops at its cutoff.
        int issued=collection!=null && ratio!=1?-1:prior.issued;
        var cargo=new Cargo(components,str(e,"toInstance",null),issued,prior.through,prior.atDeadline,former);
        return arrive(inv,deliveries,new Lot(item,lot.batch,to,lot.visited,lot.fresh,cargo),Math.multiplyExact(n,ratio),false);
    }

    private boolean arrive(Map<Lot,Integer> inventory,List<Integer> first,Lot incoming,int n,boolean base) {
        if(n==0)return true;
        boolean issued=evidence!=null && FlowEvidence.flag(movement,"external");
        if(evidence!=null && !issued && (incoming.place.contains("#") || incoming.place.startsWith("entity:"))) {
            for(var stored:inventory.keySet())if(stored.place.equals(incoming.place)) {
                var a=stored.cargo;
                var b=incoming.cargo;
                if(a.instance!=null && b.instance!=null && !a.instance.equals(b.instance))return false;
                if(!stored.item.equals(incoming.item) || a.components!=null && b.components!=null && !a.components.equals(b.components))return false;
            }
        }
        var mask=incoming.visited;
        for(int i=0;i<queries.size();i++) {
            var q=queries.get(i);
            if(!mask.testBit(i) && q.includes(incoming.place) && q.selected(incoming) &&
                    (collection==null || seq<=incoming.cargo.through)) {
                if(!base && seq>q.cursor)first.set(i,Math.addExact(first.get(i),n));
                mask=mask.setBit(i);
            }
        }
        inventory.merge(new Lot(incoming.item,incoming.batch,issued?"@external":incoming.place,mask,incoming.fresh,incoming.cargo),n,Math::addExact);
        return true;
    }

    private static final class Missing extends RuntimeException {
        @java.io.Serial private static final long serialVersionUID=1L;
    }

    private final class Evaluation extends ValueProgram {
        final World world;
        Clause clause;
        int clauseIndex;
        int throughSeq;
        int matchedSeq;
        Boolean independentlyKnown;
        Evaluation(World w) { world=w; }
        Object read(int index,Clause c,Cut cut) {
            clauseIndex=index;
            throughSeq=cut.seq;
            clause=c;
            matchedSeq=-1;
            independentlyKnown=null;
            try { return evaluate(c.expression,cut.gt,cut.phase); }
            catch(Missing missing) {
                if(independentlyKnown!=null)return independentlyKnown;
                throw missing;
            }
        }
        private Boolean compareBound(JsonObject read,int lower,Integer upper) {
            var e=clause.expression;
            if(read.has("rateFrom") || !e.has("left") || !e.has("right"))return null;
            boolean reversed=read.equals(e.get("right"));
            if(!reversed && !read.equals(e.get("left")))return null;
            var other=e.getAsJsonObject(reversed?"left":"right");
            if(!"const".equals(str(other,"op","")) || !other.has("value") || !other.get("value").isJsonPrimitive()
                    || !other.getAsJsonPrimitive("value").isNumber())return null;
            var target=other.get("value").getAsBigDecimal();
            int lo=java.math.BigDecimal.valueOf(lower).compareTo(target);
            int hi=upper==null?1:java.math.BigDecimal.valueOf(upper).compareTo(target);
            if(reversed) {
                int old=lo;
                lo=-hi;
                hi=-old;
            }
            return switch(str(e,"op","")) {
                case "==" -> lo>0 || hi<0?Boolean.FALSE:null;
                case "!=" -> lo>0 || hi<0?Boolean.TRUE:null;
                case ">" -> lo>0?Boolean.TRUE:hi<=0?Boolean.FALSE:null;
                case ">=" -> lo>=0?Boolean.TRUE:hi<0?Boolean.FALSE:null;
                case "<" -> hi<0?Boolean.TRUE:lo>=0?Boolean.FALSE:null;
                case "<=" -> hi<=0?Boolean.TRUE:lo>0?Boolean.FALSE:null;
                default -> null;
            };
        }
        @Override protected Object observation(JsonObject e,int t,String phase) {
            Object value=reading(e,t,phase);
            if(evidence!=null)evidence.observed(value);
            return value;
        }
        private Object reading(JsonObject e,int t,String phase) {
            if(evidence!=null && !evidence.read(clauseIndex,e,t,throughSeq,phase)) {
                if("quantity".equals(str(e,"name",""))) {
                    String id=require(e,"id");
                    if(evidence.contradicted(id))throw new Missing();
                    int low=proven[index.get(id)];
                    Integer high=evidence.maximum(id);
                    if(high!=null && low==high) {
                        evidence.proof(low,high);
                        if(e.has("rateFrom")) {
                            int elapsed=t-num(e,"rateFrom",0);
                            if(elapsed<=0)throw new Missing();
                            return 72000.0*low/elapsed;
                        }
                        return new Numbers.IntLiteral(BigInteger.valueOf(low));
                    }
                    independentlyKnown=compareBound(e,low,high);
                    if(independentlyKnown!=null)evidence.proof(low,high);
                }
                throw new Missing();
            }
            if(!"logistics".equals(str(e,"op",""))) {
                if(observations==null)throw new Missing();
                observations.cursor(Math.max(0,clause.cursor));
                observations.start(clause.start);
                // The rate operand reads pre(t), while the enclosing test still samples
                // ordinary ports and inventories at its specified assertion boundary.
                String at=readsRate(clause.expression)?"post":phase;
                var read=observations.evaluateAt(e,t,at);
                if(read.status().equals("ERROR"))throw new IllegalArgumentException(read.gap());
                if(read.status().equals("INCONCLUSIVE") || read.value()==null)throw new Missing();
                if(read.matchedSeq()!=null)matchedSeq=Math.max(matchedSeq,read.matchedSeq());
                return read.value();
            }
            int n;
            switch(require(e,"name")) {
                case "missing" -> {
                    missingReasons.putIfAbsent(clauseIndex,str(e,"reason","MISSING_LOGISTICS_HISTORY"));
                    throw new Missing();
                }
                case "injectedCount" -> n=num(e,"value",0);
                case "witness" -> {
                    boolean seen=t>=num(e,"gt",Integer.MAX_VALUE) && (evidence==null || num(e,"seq",-1)<=throughSeq);
                    if(seen)matchedSeq=Math.max(matchedSeq,num(e,"seq",-1));
                    return seen;
                }
                case "settledCount" -> {
                    if(t<num(e,"gt",Integer.MAX_VALUE) || evidence!=null && num(e,"seq",-1)>throughSeq)throw new Missing();
                    n=num(e,"value",0);
                }
                case "quantity" -> {
                    Integer id=index.get(require(e,"id"));
                    if(id==null)throw new IllegalArgumentException("引用未声明的查询 "+e);
                    n=world.first.get(id);
                }
                case "spawnCount" -> {
                    n=0;
                    for(var time:array(e,"times")) {
                        if(time.isJsonObject()) {
                            var birth=time.getAsJsonObject();
                            if(num(birth,"gt",Integer.MAX_VALUE)<=t && num(birth,"seq",Integer.MAX_VALUE)<=throughSeq)n++;
                        } else if(time.getAsInt()<=t)n++;
                    }
                }
                default -> throw new Missing();
            }
            if(e.has("rateFrom")) {
                int elapsed=t-e.get("rateFrom").getAsInt();
                if(elapsed<=0)throw new Missing();
                return 72000.0*n/elapsed;
            }
            return new Numbers.IntLiteral(BigInteger.valueOf(n));
        }
    }

    private void observe(Cut cut) {
        if(clauses.stream().noneMatch(c->c.phase.equals(cut.phase) && cut.gt>=c.start && cut.gt<=c.end))return;
        var next=new LinkedHashSet<World>();
        for(var w:worlds) {
            var results=new ArrayList<>(w.results);
            var eval=new Evaluation(w);
            for(int i=0;i<clauses.size();i++) {
                var c=clauses.get(i);
                if(!cut.phase.equals(c.phase) || cut.gt<c.start || cut.gt>c.end)continue;
                var prior=results.get(i);
                boolean eventually=c.mode.equals("eventually"),always=c.mode.equals("always");
                if(eventually && Boolean.TRUE.equals(prior.truth) || always && Boolean.FALSE.equals(prior.truth))continue;
                try {
                    Object value=eval.read(i,c,cut);
                    if(value instanceof Boolean b) {
                        boolean decisive=eventually && b || always && !b;
                        results.set(i,new Outcome(b,null,decisive?cut.gt:-1,decisive?eval.matchedSeq:-1,prior.gap && !decisive));
                    } else if(value instanceof Number n)results.set(i,new Outcome(true,n,-1,-1,false));
                    else throw new Missing();
                } catch(Missing ex) { results.set(i,new Outcome(null,null,-1,-1,true)); }
            }
            next.add(new World(w.inventory,w.first,results));
        }
        worlds=next;
    }

    private Boolean truth(World w,int i) {
        var out=w.results.get(i);
        if(out.gap || out.truth==null)return null;
        var c=clauses.get(i);
        if((lastGt<c.end || incomplete.contains(i)) && out.matched<0)return null;
        return out.truth;
    }
    private Boolean verdict(World w,Check check) {
        boolean unknown=false;
        for(int i:check.clauses) {
            Boolean value=truth(w,i);
            if(value==null)unknown=true;
            else if(value==check.any)return check.any;
        }
        if(unknown)return null;
        return !check.any;
    }

    private JsonObject report(String revision) {
        var rows=new JsonArray();
        var results=new JsonArray();
        int severity=evidence!=null || gaps.isEmpty()?0:1;
        if(evidence!=null && evidence.contradicted() && checks.isEmpty() && queries.isEmpty())severity=3;
        for(int i=0;i<queries.size();i++) {
            var q=queries.get(i);
            if(evidence!=null && evidence.contradicted(q.id)) {
                if(checks.isEmpty())severity=3;
                var row=obj("id",q.id,"targets",q.targets,"batches",q.batches,"cursorSeq",q.cursor);
                if(q.item!=null)row.addProperty("item",q.item);
                evidence.query(row,q.id);
                row.addProperty("status","ERROR");
                row.addProperty("reason","LOGISTICS_CONTRADICTION");
                rows.add(row);
                continue;
            }
            int minimum=Integer.MAX_VALUE,maximum=0;
            var transit=new IntSummaryStatistics();
            var transformed=new IntSummaryStatistics();
            var lost=new IntSummaryStatistics();
            var unresolved=new IntSummaryStatistics();
            var handedOff=new IntSummaryStatistics();
            var total=new IntSummaryStatistics();
            var retained=new IntSummaryStatistics();
            for(var w:worlds) {
                minimum=Math.min(minimum,w.first.get(i));
                maximum=Math.max(maximum,w.first.get(i));
                int outside=0,missing=0,inside=0,unknown=0,issued=0,released=0,otherForm=0;
                for(var entry:w.inventory.entrySet()) {
                    var lot=entry.getKey();
                    if(!q.selected(lot) && !lot.cargo.former.testBit(i))continue;
                    if(evidence!=null && collection==null && lot.place.equals("@converted") && q.item==null)continue;
                    issued=Math.addExact(issued,entry.getValue());
                    var holding=lot.cargo.atDeadline;
                    String at=holding==null?lot.place:holding.place;
                    boolean sameItem=q.item==null || q.item.equals(holding==null?lot.item:holding.item);
                    boolean inTarget=q.includes(at) && sameItem;
                    if(inTarget)inside+=entry.getValue();
                    if(!lot.visited.testBit(i) && !inTarget) {
                        if(evidence!=null && at.equals("@external")) {
                            released+=entry.getValue();
                            missing+=entry.getValue();
                        } else if(at.equals("@retired"))missing+=entry.getValue();
                        else if(evidence!=null && (at.equals("@unknown") || at.equals("@converted")))unknown+=entry.getValue();
                        else {
                            outside+=entry.getValue();
                            if(!sameItem)otherForm+=entry.getValue();
                        }
                    }
                }
                if(collection!=null)collection.accept(w.first.get(i),issued);
                total.accept(issued);
                transit.accept(outside);
                transformed.accept(otherForm);
                lost.accept(missing);
                unresolved.accept(unknown);
                handedOff.accept(released);
                retained.accept(inside);
            }
            var row=obj("id",q.id,"targets",q.targets,"batches",q.batches,"cursorSeq",q.cursor,
                    "intake",intake[i],"minimum",minimum,"maximum",maximum,
                    "firstDelivery",obj("minimum",minimum,"maximum",maximum),
                    "inTransit",obj("minimum",transit.getMin(),"maximum",transit.getMax()),
                    "lossBeforeDelivery",obj("minimum",lost.getMin(),"maximum",lost.getMax()),
                    "inTarget",obj("minimum",retained.getMin(),"maximum",retained.getMax()),
                    "unknown",maximum-minimum);
            if(q.item!=null)row.addProperty("item",q.item);
            if(evidence!=null) {
                if(q.dropOnly)row.addProperty("dropOnly",true);
                if(transformed.getMax()>0)row.add("convertedInTransit",obj("minimum",transformed.getMin(),
                        "maximum",transformed.getMax(),"includedIn","inTransit"));
                row.add("externalBeforeDelivery",obj("minimum",handedOff.getMin(),"maximum",handedOff.getMax(),
                        "includedIn","lossBeforeDelivery"));
                row.add("unknownDestination",obj("minimum",unresolved.getMin(),"maximum",unresolved.getMax()));
                row.add("selectedUnits",obj("minimum",total.getMin(),"maximum",total.getMax()));
                row.addProperty("unknownMeaning","intervalWidth");
                if(!evidence.query(row,q.id)) {
                    if(checks.isEmpty())severity=Math.max(severity,1);
                    row.add("observedFirstDelivery",row.get("firstDelivery"));
                    // Unresolved endpoints may still have visited a target outside the observed legs.
                    Integer upper=evidence.maximum(q.id);
                    int lower=proven[i];
                    if(upper!=null && upper<lower)throw new IllegalArgumentException("已证送达量超过批次发行量");
                    row.addProperty("minimum",lower);
                    row.addProperty("maximum",upper);
                    row.addProperty("unknown",upper==null?null:Integer.valueOf(upper-lower));
                    row.add("firstDelivery",obj("minimum",lower,"maximum",upper,"conservative",true));
                }
            }
            rows.add(row);
        }
        for(var check:checks) {
            boolean yes=false,no=false,unknown=evidence==null && !gaps.isEmpty();
            Number low=null,high=null;
            var times=new TreeSet<Integer>();
            var sequences=new TreeSet<Integer>();
            for(var w:worlds) {
                var value=verdict(w,check);
                if(value==null)unknown=true; else if(value)yes=true; else no=true;
                if(check.clauses.size()==1) {
                    var out=w.results.get(check.clauses.getFirst());
                    if(out.matched>=0)times.add(out.matched);
                    sequences.add(out.matchedSeq);
                    Number n=out.measured;
                    if(n!=null) {
                        if(low==null || low.doubleValue()>n.doubleValue())low=n;
                        if(high==null || high.doubleValue()<n.doubleValue())high=n;
                    }
                }
            }
            boolean range=low!=null && low.doubleValue()!=high.doubleValue();
            boolean metric=check.clauses.size()==1 && clauses.get(check.clauses.getFirst()).mode.equals("report");
            String status=unknown || yes && no || range && !metric?"INCONCLUSIVE":yes?"PASS":"FAIL";
            if(evidence!=null && evidence.contradictionRead(check.clauses))status="ERROR";
            var result=obj("status",status,"clauses",check.clauses);
            if(evidence!=null)evidence.check(result,check.clauses,check.clauses.size()==1 && times.size()<=1?
                    clauses.get(check.clauses.getFirst()).expression:null);
            if(low!=null) {
                result.add("minimum",Json.GSON.toJsonTree(low));
                result.add("maximum",Json.GSON.toJsonTree(high));
                if(!range && !unknown)result.add("value",Json.GSON.toJsonTree(low));
            }
            if(times.size()==1 && !unknown && (evidence==null || !yes || !no)) {
                result.addProperty("matchedGt",times.first());
                if(sequences.size()==1 && sequences.first()>=0)result.addProperty("matchedSeq",sequences.first());
                if("FAIL".equals(status) && check.clauses.size()==1 &&
                        clauses.get(check.clauses.getFirst()).mode.equals("always"))
                    result.addProperty("firstViolationGt",times.first());
            }
            if(unknown) {
                boolean gap=evidence==null?!gaps.isEmpty():!array(result,"gapIndexes").isEmpty();
                String reason=gap?"LOGISTICS_GAP":"SAMPLE_MISSING";
                if(evidence!=null && !gap)for(int id:check.clauses)if(missingReasons.containsKey(id)) {
                    reason=missingReasons.get(id);
                    break;
                }
                result.addProperty("reason",reason);
            }
            else if(yes && no || range && !metric)result.addProperty("reason","MIXED_HISTORIES");
            if(status.equals("ERROR")) {
                result.addProperty("reason","LOGISTICS_CONTRADICTION");
                severity=3;
            } else if(!metric || evidence!=null && unknown)severity=Math.max(severity,status.equals("PASS")?0:status.equals("FAIL")?2:1);
            results.add(result);
        }
        var output=obj("status",List.of("PASS","INCONCLUSIVE","FAIL","ERROR").get(severity),"queries",rows,
                "checks",results,"initial",initial,"created",created,"removed",removed,"net",created-removed-external,
                "ending",initial+created-removed-external,"states",worlds.size(),"peakStates",peak,"gaps",gaps);
        if(evidence!=null) {
            if(evidence.contradicted())inventoryChecked=false;
            if(inventoryChecked)output.addProperty("externalReceipts",external);
            boolean pre=!samples.isEmpty() && lastGt==samples.getLast().gt && samples.getLast().phase.equals("pre");
            output.addProperty("semanticRevision",revision);
            evidence.finish(output,lastGt,pre,inventoryChecked);
            output.add("gaps",gaps);
            output.addProperty("inventoryEvaluated",inventoryChecked);
            if(!inventoryChecked)for(String k:List.of("initial","created","removed","net","ending"))output.remove(k);
        }
        return output;
    }
}
