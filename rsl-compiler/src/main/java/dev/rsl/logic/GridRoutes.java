package dev.rsl.logic;

import com.google.gson.*;
import dev.rsl.core.Json;
import dev.rsl.route.WorkBudget;
import java.util.*;

/** A layout-stage checkpoint, outside the executable blueprint. Only integer
 * lattice coordinates are cached. Cell states, source spans, ROM data, timing,
 * material estimates and the implementation choice are always regenerated. */
public final class GridRoutes implements AutoCloseable {
    private static final ThreadLocal<GridRoutes> ACTIVE=new ThreadLocal<>();
    private final GridRoutes enclosing=ACTIVE.get();
    private final JsonObject previous;
    private final JsonObject selected=new JsonObject();
    private final JsonArray hits=new JsonArray();

    public GridRoutes(JsonObject previous) {
        this.previous=previous;
        ACTIVE.set(this);
    }

    @Override public void close() {
        if(enclosing==null)ACTIVE.remove(); else ACTIVE.set(enclosing);
    }

    public void publish(JsonObject layout) {
        if(!selected.isEmpty())layout.add("gridRoutes",selected);
        if(!hits.isEmpty())layout.add("reusedGrids",hits);
    }

    static void remember(String instance,LogicGrid grid) {
        var cache=ACTIVE.get();
        if(cache==null)return;
        var sites=new JsonArray(grid.sites.size());
        for(var site:grid.sites) {
            var row=new JsonArray(5+site.inputs.length*2+site.wires.size()*2);
            row.add(site.id);
            row.add(site.pad?site.center:-1);
            row.add(site.inputs.length);
            for(int input:site.inputs)row.add(input);
            row.add(site.center);
            row.add(site.out);
            for(int pin:site.inlet)row.add(pin);
            for(var wire:site.wires) {row.add(wire.from());row.add(wire.to());}
            sites.add(row);
        }
        cache.selected.add(instance,Json.obj("width",grid.width,"height",grid.height,"depth",grid.depth,
                "passes",grid.passes,"visits",grid.visits,"sites",sites));
    }

    static boolean restore(String instance,LogicGrid grid) {
        var cache=ACTIVE.get();
        if(cache==null || cache.previous==null || !cache.previous.has(instance))return false;
        int wires=0;
        boolean accepted=false;
        try {
            var data=cache.previous.getAsJsonObject(instance);
            if(number(data,"width")!=grid.width || number(data,"height")!=grid.height ||
                    number(data,"depth")!=grid.depth)return false;
            var rows=data.getAsJsonArray("sites");
            if(rows==null || rows.size()!=grid.sites.size())return false;
            for(int i=0;i<rows.size();i++) {
                var row=rows.get(i).getAsJsonArray();
                var site=grid.sites.get(i);
                int k=0;
                if(value(row,k++)!=site.id || value(row,k++)!=site.center || value(row,k++)!=site.inputs.length)return false;
                for(int input:site.inputs)if(value(row,k++)!=input)return false;
                int center=value(row,k++),out=value(row,k++);
                if(site.pad ? site.center!=center || center!=out :
                        !gate(grid,center) || !neighbour(grid,center,out))return false;
                site.center=center;
                site.out=out;
                for(int j=0;j<site.inlet.length;j++) {
                    int p=value(row,k++);
                    if(site.pad ? center!=p : !neighbour(grid,center,p))return false;
                    site.inlet[j]=p;
                }
                if((row.size()-k)%2!=0 || (row.size()-k)/2>=grid.volume)return false;
                while(k<row.size())site.wires.add(new LogicGrid.Link(value(row,k++),value(row,k++)));
                wires+=site.wires.size();
            }
            int passes=number(data,"passes");
            long visits=integer(data.get("visits"));
            if(passes<1 || visits<0 || !new GridRouter(grid).verify())return false;
            grid.passes=passes;
            grid.visits=visits;
            cache.selected.add(instance,data);
            cache.hits.add(Json.obj("instance",instance,"verifiedSites",rows.size(),"verifiedSegments",wires,
                    "savedSearchVisits",visits,"savedPlacementAttempts",grid.placementAttempts()));
            accepted=true;
        } catch(IllegalArgumentException | IllegalStateException | ArithmeticException |
                IndexOutOfBoundsException | NullPointerException | ClassCastException malformed) {
            return false;
        } finally {
            if(!accepted)for(var site:grid.sites) {
                if(!site.pad)site.center=-1;
                site.wires.clear();
            }
        }
        if(grid.budget!=null)grid.budget.spend(WorkBudget.Kind.VERIFY,grid.sites.size()+wires,"verify logic grid "+instance);
        return true;
    }

    private static long integer(JsonElement element) {
        if(element==null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException("expected numeric grid field");
        return element.getAsBigDecimal().longValueExact();
    }
    private static int value(JsonArray row,int i) {return Math.toIntExact(integer(row.get(i)));}
    private static int number(JsonObject obj,String key) {return Math.toIntExact(integer(obj.get(key)));}
    private static boolean gate(LogicGrid grid,int p) {
        return p>=0 && p<grid.volume && grid.x(p)%3==2 && grid.y(p)%3==1 && grid.z(p)%3==2;
    }
    private static boolean neighbour(LogicGrid grid,int a,int b) {
        return b>=0 && b<grid.volume && grid.y(a)==grid.y(b) && grid.distance(a,b)==1;
    }
}
