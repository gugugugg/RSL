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
    private record Lot(String item,String batch,String place,BigInteger visited,boolean fresh) {}
    private record Outcome(Boolean truth,Number measured,int matched,int matchedSeq,boolean gap) {}
    private record World(Map<Lot,Integer> inventory,List<Integer> first,List<Outcome> results) {}
    private record Cut(int seq,int gt,String phase) {}
    private record Clause(String mode,int start,int end,String phase,int cursor,JsonObject expression) {}
    private record Check(List<Integer> clauses,boolean any) {}
    private record Query(String id,Set<String> batches,String item,Set<String> targets,int cursor) {
        boolean selected(Lot lot) {
            return (item==null || lot.item.equals(item)) &&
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
    private Set<World> worlds;
    private int seq,gt,initial,created,removed;
    private int lastGt;
    private int peak=1;
    private final AssertionRead observations;
    private FlowLedger(AssertionRead observations) { this.observations=observations; }

    public static JsonObject review(JsonObject request) {
        return review(request,null);
    }
    static JsonObject review(JsonObject request,AssertionRead observations) {
        var ledger=new FlowLedger(observations);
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
        queries.add(new Query(id,batches,str(q,"item",null),targets,num(q,"cursorSeq",-1)));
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
            clauses.add(new Clause(mode,start,end,phase,num(c,"cursorSeq",0),expr));
        }
        checks.add(new Check(ids,any));
    }

    private JsonObject solve(JsonObject req) {
        for(var q:array(req,"queries"))addQuery(q.getAsJsonObject());
        var events=array(req,"events");
        intake=new int[queries.size()];
        gaps.addAll(array(req,"gaps"));
        int prior=-1,time=Integer.MIN_VALUE;
        var implicit=new ArrayList<Cut>();
        for(int i=0;i<events.size();i++) {
            var e=events.get(i).getAsJsonObject();
            if(e.has("batch") && (e.has("from") || e.has("at")))namedSources.add(e.get("batch").getAsString());
            seq=num(e,"seq",i+1);
            gt=num(e,"gt",i);
            if(seq<=prior || gt<time)throw new IllegalArgumentException("事件次序冲突");
            if(time!=gt && prior>=0)implicit.add(new Cut(prior,time,"post"));
            prior=seq;
            time=gt;
        }
        if(prior>=0)implicit.add(new Cut(prior,time,"post"));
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
            apply(event);
            if(worlds.isEmpty())throw new IllegalArgumentException("数量、来源或库存与前态矛盾 "+event);
            peak=Math.max(peak,worlds.size());
            observe(new Cut(seq,gt,"event"));
        }
        while(k<samples.size())observe(samples.get(k++));
        return report();
    }

    private void apply(JsonObject e) {
        String kind=require(e,"kind");
        int n=num(e,"count",-1);
        if(n<0)throw new IllegalArgumentException("数量为负或缺失");
        String item=require(e,"item");
        if(kind.equals("inventory") || kind.equals("sample")) {
            String holder=require(e,"at");
            var remaining=new LinkedHashSet<World>();
            for(var w:worlds) {
                int count=w.inventory.entrySet().stream().filter(p->p.getKey().place.equals(holder) &&
                        p.getKey().item.equals(item) && (!e.has("batch") || p.getKey().batch.equals(str(e,"batch",""))))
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
        for(int i=0;i<queries.size();i++) {
            var q=queries.get(i);
            if(!base && q.includes(to) && !q.includes(from) && seq>q.cursor &&
                    (q.item==null || q.item.equals(nextItem)))intake[i]=Math.addExact(intake[i],output);
        }
        if(convert && (n==0 || output%n!=0 || !"inherit".equals(str(e,"mapping",""))))
            gaps.add(obj("seq",seq,"reason","CONVERSION_ORIGIN_UNRESOLVED","input",n,"output",output));
        var next=new LinkedHashSet<World>();
        for(var w:worlds) {
            if(birth) {
                var inv=new LinkedHashMap<>(w.inventory);
                var deliveries=new ArrayList<>(w.first);
                String batch=str(e,"batch",base?"@initial:"+seq:"@created:"+seq);
                if(!namedSources.contains(batch)) {
                    var membership=new ArrayList<Boolean>();
                    membership.add(base);
                    for(var q:queries)membership.add(q.batches.contains(batch));
                    String source=batch;
                    batch=representatives.computeIfAbsent(membership,key->source);
                }
                arrive(inv,deliveries,new Lot(item,batch,to,BigInteger.ZERO,!base),n,base);
                next.add(new World(inv,deliveries,w.results));
                continue;
            }
            var available=new ArrayList<Lot>();
            int count=0;
            for(var entry:w.inventory.entrySet()) {
                var lot=entry.getKey();
                if(lot.place.equals(from) && lot.item.equals(item) &&
                        (!e.has("batch") || lot.batch.equals(str(e,"batch","")))) {
                    available.add(lot);
                    count=Math.addExact(count,entry.getValue());
                }
            }
            if(count<n)continue;
            int ratio=convert && n>0 && output%n==0?output/n:1;
            boolean unresolved=convert && (n==0 || output%n!=0 || !"inherit".equals(str(e,"mapping","")));
            if(unresolved) {
                var spent=new LinkedHashSet<World>();
                allocate(w,available,0,count,n,new int[available.size()],null,nextItem,0,spent);
                for(var state:spent) {
                    var inv=new LinkedHashMap<>(state.inventory);
                    var deliveries=new ArrayList<>(state.first);
                    arrive(inv,deliveries,new Lot(nextItem,"@unknown:"+seq,to,BigInteger.ZERO,true),output,false);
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
                if(to!=null)arrive(inv,deliveries,new Lot(item,lot.batch,to,lot.visited,lot.fresh),Math.multiplyExact(parts[k],ratio),false);
                else if(ratio>0)inv.merge(new Lot(item,lot.batch,"@retired",lot.visited,lot.fresh),parts[k],Math::addExact);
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

    private void arrive(Map<Lot,Integer> inventory,List<Integer> first,Lot incoming,int n,boolean base) {
        if(n==0)return;
        var mask=incoming.visited;
        for(int i=0;i<queries.size();i++) {
            var q=queries.get(i);
            if(!mask.testBit(i) && q.includes(incoming.place) && q.selected(incoming)) {
                if(!base && seq>q.cursor)first.set(i,Math.addExact(first.get(i),n));
                mask=mask.setBit(i);
            }
        }
        inventory.merge(new Lot(incoming.item,incoming.batch,incoming.place,mask,incoming.fresh),n,Math::addExact);
    }

    private static final class Missing extends RuntimeException {
        @java.io.Serial private static final long serialVersionUID=1L;
    }

    private final class Evaluation extends ValueProgram {
        final World world;
        Clause clause;
        int matchedSeq;
        Evaluation(World w) { world=w; }
        Object read(Clause c,Cut cut) {
            clause=c;
            matchedSeq=-1;
            return evaluate(c.expression,cut.gt,cut.phase);
        }
        @Override protected Object observation(JsonObject e,int t,String phase) {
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
                case "witness" -> {
                    boolean seen=t>=num(e,"gt",Integer.MAX_VALUE);
                    if(seen)matchedSeq=Math.max(matchedSeq,num(e,"seq",-1));
                    return seen;
                }
                case "settledCount" -> {
                    if(t<num(e,"gt",Integer.MAX_VALUE))throw new Missing();
                    n=num(e,"value",0);
                }
                case "quantity" -> {
                    Integer id=index.get(require(e,"id"));
                    if(id==null)throw new IllegalArgumentException("引用未声明的查询 "+e);
                    n=world.first.get(id);
                }
                case "spawnCount" -> {
                    n=0;
                    for(var time:array(e,"times"))if(time.getAsInt()<=t)n++;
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
                    Object value=eval.read(c,cut);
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

    private JsonObject report() {
        var rows=new JsonArray();
        var results=new JsonArray();
        int severity=gaps.isEmpty()?0:1;
        for(int i=0;i<queries.size();i++) {
            var q=queries.get(i);
            int minimum=Integer.MAX_VALUE,maximum=0;
            var transit=new IntSummaryStatistics();
            var lost=new IntSummaryStatistics();
            var retained=new IntSummaryStatistics();
            for(var w:worlds) {
                minimum=Math.min(minimum,w.first.get(i));
                maximum=Math.max(maximum,w.first.get(i));
                int outside=0,missing=0,inside=0;
                for(var entry:w.inventory.entrySet()) {
                    var lot=entry.getKey();
                    if(!q.selected(lot))continue;
                    if(q.includes(lot.place))inside+=entry.getValue();
                    else if(!lot.visited.testBit(i)) {
                        if(lot.place.equals("@retired"))missing+=entry.getValue();
                        else outside+=entry.getValue();
                    }
                }
                transit.accept(outside);
                lost.accept(missing);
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
            rows.add(row);
        }
        for(var check:checks) {
            boolean yes=false,no=false,unknown=!gaps.isEmpty();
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
            var result=obj("status",status,"clauses",check.clauses);
            if(low!=null) {
                result.add("minimum",Json.GSON.toJsonTree(low));
                result.add("maximum",Json.GSON.toJsonTree(high));
                if(!range && !unknown)result.add("value",Json.GSON.toJsonTree(low));
            }
            if(times.size()==1 && !unknown) {
                result.addProperty("matchedGt",times.first());
                if(sequences.size()==1 && sequences.first()>=0)result.addProperty("matchedSeq",sequences.first());
                if("FAIL".equals(status) && check.clauses.size()==1 &&
                        clauses.get(check.clauses.getFirst()).mode.equals("always"))
                    result.addProperty("firstViolationGt",times.first());
            }
            if(unknown)result.addProperty("reason",gaps.isEmpty()?"SAMPLE_MISSING":"LOGISTICS_GAP");
            else if(yes && no || range && !metric)result.addProperty("reason","MIXED_HISTORIES");
            if(!metric)severity=Math.max(severity,status.equals("PASS")?0:status.equals("FAIL")?2:1);
            results.add(result);
        }
        return obj("status",List.of("PASS","INCONCLUSIVE","FAIL").get(severity),"queries",rows,
                "checks",results,"initial",initial,"created",created,"removed",removed,"net",created-removed,
                "ending",initial+created-removed,"states",worlds.size(),"peakStates",peak,"gaps",gaps);
    }
}
