package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.route.WorkBudget;
import java.util.*;

import static dev.rsl.tools.Arguments.*;

/** One pending row represents a single site or the unvisited suffix of an anchor domain. */
final class SiteChoices {
    private SiteChoices() {}
    private record Bounds(Pos min,Pos max) {
        Bounds(JsonObject o) { this(pos(o.get("min")),pos(o.get("max"))); }
        long width() { return (long)max.x()-min.x()+1; }
        long depth() { return (long)max.z()-min.z()+1; }
        long size() {
            if(min.x()>max.x() || min.y()>max.y() || min.z()>max.z())
                throw new IllegalArgumentException("SITE_BOUNDS "+min.key()+".."+max.key());
            return Math.multiplyExact(Math.multiplyExact(width(),depth()),(long)max.y()-min.y()+1);
        }
        Pos at(long n) {
            return new Pos((int)(min.x()+n%width()),(int)(min.y()+n/width()/depth()),
                    (int)(min.z()+n/width()%depth()));
        }
    }
    static long count(JsonObject site) {
        if(site==null)return 1;
        if(site.has("anchors")) {
            if(site.has("anchorBounds"))throw new IllegalArgumentException("SITE_BOUNDS 同时给出 anchors 和 anchorBounds");
            return site.getAsJsonArray("anchors").size();
        }
        return site.has("anchorBounds")?new Bounds(site.getAsJsonObject("anchorBounds")).size():1;
    }
    static JsonObject current(JsonObject pending) {
        var base=pending.getAsJsonObject("site");
        if(base==null || !base.has("anchors") && !base.has("anchorBounds"))return pending;
        long n=pending.has("nextAnchor")?pending.get("nextAnchor").getAsLong():0;
        var single=new JsonObject();
        base.entrySet().forEach(e->{
            if(!e.getKey().equals("anchors") && !e.getKey().equals("anchorBounds"))single.add(e.getKey(),e.getValue());
        });
        JsonObject overrides=null;
        Pos at;
        if(base.has("anchors")) {
            var point=base.getAsJsonArray("anchors").get(Math.toIntExact(n));
            if(point.isJsonObject() && point.getAsJsonObject().has("anchor")) {
                overrides=point.getAsJsonObject();
                for(var field:overrides.entrySet())single.add(field.getKey(),field.getValue());
                at=pos(overrides.get("anchor"));
            } else at=pos(point);
        } else at=new Bounds(base.getAsJsonObject("anchorBounds")).at(n);
        single.add("anchor",Json.GSON.toJsonTree(at));
        if(overrides==null || !overrides.has("id"))single.addProperty("id",require(base,"id")+"@"+at.key());
        var result=new JsonObject();
        result.add("parameters",pending.get("parameters"));
        result.add("site",single);
        return result;
    }
    static void advance(JsonArray queue) {
        var item=queue.get(0).getAsJsonObject();
        long next=item.has("nextAnchor")?item.get("nextAnchor").getAsLong()+1:1;
        if(next>=count(item.getAsJsonObject("site")))queue.remove(0);
        else item.addProperty("nextAnchor",next);
    }
    private static Set<Pos> points(JsonObject site,String key) {
        Set<Pos> values=new HashSet<>();
        if(site.has(key))for(var item:site.getAsJsonArray(key))values.add(pos(item));
        return values;
    }
    private static boolean between(Pos a,Pos p,Pos b) {
        return Math.min(a.x(),b.x())<=p.x() && p.x()<=Math.max(a.x(),b.x())
                && Math.min(a.y(),b.y())<=p.y() && p.y()<=Math.max(a.y(),b.y())
                && Math.min(a.z(),b.z())<=p.z() && p.z()<=Math.max(a.z(),b.z());
    }
    private static long distance(Pos a,Pos b) {
        return Math.abs((long)a.x()-b.x())+Math.abs((long)a.y()-b.y())+Math.abs((long)a.z()-b.z());
    }
    static void survey(JsonObject site,Blueprint bp,JsonObject metrics,List<String> conflicts,Set<String> missing,WorkBudget budget) {
        var blocked=points(site,"occupied");
        var diggable=points(site,"diggable");
        Set<Pos> cuts=new HashSet<>();
        if(!blocked.isEmpty() || !diggable.isEmpty()) {
            var offset=site.has("anchor")?pos(site.get("anchor")).sub(bp.part(Blueprint.MAIN).anchor()):Pos.ZERO;
            budget.spend(WorkBudget.Kind.VERIFY,bp.cells().size(),"check occupied cells at "+require(site,"id"));
            for(var cell:bp.cells())if(Blueprint.MAIN.equals(cell.part())) {
                var at=cell.pos().add(offset);
                if(blocked.contains(at))conflicts.add("SITE_OCCUPIED "+at.key());
                if(diggable.contains(at))cuts.add(at);
            }
        }
        var supplied=site.has("metrics")?site.getAsJsonObject("metrics"):new JsonObject();
        for(String key:List.of("excavation","transport","transportDistance"))
            if(supplied.has(key))metrics.add(key,supplied.get(key));
        if(site.has("transportPath")) {
            long length=0;
            Pos previous=null;
            for(var waypoint:site.getAsJsonArray("transportPath")) {
                Pos to=pos(waypoint);
                if(diggable.contains(to))cuts.add(to);
                if(blocked.contains(to))conflicts.add("TRANSPORT_BLOCKED "+to.key());
                if(previous!=null) {
                    length=Math.addExact(length,distance(previous,to));
                    int axes=(previous.x()!=to.x()?1:0)+(previous.y()!=to.y()?1:0)+(previous.z()!=to.z()?1:0);
                    budget.spend(WorkBudget.Kind.VERIFY,(long)diggable.size()+blocked.size(),"check transport segment");
                    for(var p:diggable)if(!cuts.contains(p) && between(previous,p,to)) {
                        if(axes<=1)cuts.add(p);
                        else missing.add("transportPath.corners");
                    }
                    for(var p:blocked)if(!p.equals(previous) && !p.equals(to) && between(previous,p,to)) {
                        if(axes<=1)conflicts.add("TRANSPORT_BLOCKED "+p.key());
                        else missing.add("transportPath.corners");
                    }
                }
                previous=to;
            }
            metrics.addProperty("transportDistance",length);
        }
        if(site.has("diggable"))metrics.addProperty("excavation",cuts.size());
        if(metrics.has("transportDistance"))metrics.add("transport",metrics.get("transportDistance"));
        else if(metrics.has("transport"))metrics.add("transportDistance",metrics.get("transport"));
    }
}
