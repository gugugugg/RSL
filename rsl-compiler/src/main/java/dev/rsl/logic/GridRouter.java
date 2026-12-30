package dev.rsl.logic;

import dev.rsl.route.WorkBudget;
import java.util.*;

/** Negotiated congestion router for the six-block lattice. A stair occupies the
 * horizontal track at BOTH endpoint heights, also for the opposite direction.
 * Each fan-out forms a directed tree. Only complete disjoint trees may be built. */
final class GridRouter {
    static final class Unrouted extends RuntimeException {
        Unrouted(String msg) { super(msg); }
    }
    private record Net(LogicGrid.Site source,List<Integer> targets,List<Integer> resources) {}
    private record Entry(int at,float cost,float rank) implements Comparable<Entry> {
        @Override public int compareTo(Entry b) {
            int v=Float.compare(rank,b.rank);
            if(v==0)v=Float.compare(b.cost,cost);
            return v!=0?v:Integer.compare(at,b.at);
        }
    }

    private final LogicGrid grid;
    private final boolean[] fixed;
    private final int[] users,ownership,seen,closed,step,parent;
    private final float[] penalty,cost;
    private final int[] next,first,second,ends;
    private final int area,volume;
    private int generation,search;
    private float pressure;

    GridRouter(LogicGrid grid) {
        this.grid=grid;
        area=grid.area;
        volume=grid.volume;
        fixed=new boolean[3*volume];
        users=new int[3*volume];
        penalty=new float[3*volume];
        ownership=new int[3*volume];
        step=new int[volume];
        parent=new int[volume];
        seen=new int[volume];
        closed=new int[volume];
        cost=new float[volume];
        next=new int[12*volume];
        first=new int[next.length];
        second=new int[next.length];
        ends=new int[volume];
    }
    private int track(int here,int there) {
        int a=here%area,b=there%area;
        return Math.min(a,b)+volume*(Math.abs(a-b)==1?1:2)+here/area*area;
    }
    private void pin(int at) {
        if(fixed[at])throw new IllegalStateException("Overlapping logic pins at "+at);
        fixed[at]=true;
    }
    private List<Net> prepare() {
        var nets=new ArrayList<Net>();
        for(var site:grid.sites) {
            pin(site.center);
            if(!site.pad) {
                pin(site.out);
                pin(track(site.center,site.out));
            }
            var targets=new ArrayList<Integer>();
            for(var sink:site.fan) {
                int target=sink.site().inlet[sink.pin()];
                if(!sink.site().pad) {
                    pin(target);
                    pin(track(target,sink.site().center));
                }
                targets.add(target);
            }
            if(!targets.isEmpty()) {
                targets.sort(Comparator.comparingInt(p->grid.distance(site.out,p)));
                nets.add(new Net(site,targets,new ArrayList<>()));
            }
        }
        for(int a=0;a<volume;a++) {
            int at=a*12;
            for(int d=0;d<4;d++) {
                if(d==0 && grid.x(a)==grid.width-1 || d==1 && grid.z(a)==grid.depth-1 ||
                        d==2 && grid.x(a)==0 || d==3 && grid.z(a)==0)continue;
                for(int dy=-1;dy<=1;dy++) {
                    int b=a+grid.directions[d]+area*dy;
                    if(b<0 || b>=volume)continue;
                    int r=track(a,b),s=track(b,a);
                    if(fixed[r] || fixed[s])continue;
                    next[at]=b;
                    first[at]=r;
                    second[at]=s;
                    at++;
                }
            }
            ends[a]=at;
        }
        return nets;
    }
    /** Replay every directed edge against the current pin and track reservations.
     * A cached tree must span exactly its sinks and cannot share any resource. */
    boolean verify() {
        var nets=prepare();
        for(var site:grid.sites)if(site.fan.isEmpty() && !site.wires.isEmpty())return false;
        for(var net:nets) {
            var leaves=new HashSet<Integer>();
            var remaining=new HashSet<>(net.targets);
            int root=net.source.out;
            seen[root]=++generation;
            for(var wire:net.source.wires) {
                int a=wire.from(),b=wire.to();
                if(a<0 || b<0 || a>=volume || b>=volume || seen[a]!=generation || users[b]!=0 ||
                        fixed[b] && !remaining.contains(b))return false;
                int edge=12*a;
                while(edge<ends[a] && next[edge]!=b)edge++;
                if(edge==ends[a])return false;
                int u=first[edge],v=second[edge];
                if(users[u]!=0 || users[v]!=0)return false;
                seen[b]=generation;
                users[b]=users[u]=users[v]=1;
                leaves.remove(a);
                if(!remaining.remove(b))leaves.add(b);
            }
            if(!leaves.isEmpty() || !remaining.isEmpty())return false;
        }
        return true;
    }

    void route(Random random) {
        var order=prepare();
        Collections.shuffle(order,random);
        order.sort(Comparator.comparingInt((Net n)->n.targets.size()).reversed());
        int conflicts=0;
        for(int pass=0;pass<240;pass++) {
            grid.passes++;
            pressure=Math.min(80f,1.8f*(float)Math.pow(1.17,pass));
            for(var line:order) {
                boolean change=pass==0;
                if(!change)for(int r:line.resources)if(users[r]>1) { change=true; break; }
                if(change)reroute(line);
            }
            conflicts=0;
            for(int r=0;r<users.length;r++)if(users[r]>1) {
                conflicts+=users[r]-1;
                penalty[r]+=(users[r]-1)*1.25f;
            }
            if(conflicts==0)return;
            Collections.shuffle(order,random);
        }
        throw new Unrouted(conflicts+" 处线路仍竞争同一格或斜坡");
    }
    private void reroute(Net line) {
        for(int r:line.resources)users[r]--;
        line.resources.clear();
        line.source.wires.clear();
        generation++;
        var tree=new ArrayList<Integer>();
        tree.add(line.source.out);
        ownership[line.source.out]=generation;
        step[line.source.out]=0;
        for(int goal:line.targets) {
            var exclude=new ArrayList<Integer>();
            for(;;) {
                var path=path(tree,goal);
                var tracks=new HashSet<Integer>();
                int clash=-1;
                for(var edge:path) {
                    int u=track(edge.from(),edge.to()),v=track(edge.to(),edge.from());
                    if(!tracks.add(u)) { clash=u; break; }
                    if(v!=u && !tracks.add(v)) { clash=v; break; }
                }
                if(clash>=0) {
                    ownership[clash]=generation;
                    exclude.add(clash);
                    continue;
                }
                for(int r:exclude)ownership[r]=0;
                for(var edge:path.reversed()) {
                    line.source.wires.add(edge);
                    int a=edge.from(),b=edge.to();
                    tree.add(b);
                    step[b]=step[a]+1;
                    use(line,b);
                    int u=track(a,b),v=track(b,a);
                    use(line,u);
                    if(u!=v)use(line,v);
                }
                break;
            }
        }
    }
    private void use(Net line,int r) {
        ownership[r]=generation;
        if(!fixed[r]) {
            line.resources.add(r);
            users[r]++;
        }
    }
    private float bill(int r) { return penalty[r]+pressure*users[r]; }
    private List<LogicGrid.Link> path(List<Integer> tree,int goal) {
        search++;
        var queue=new PriorityQueue<Entry>();
        for(int p:tree) {
            cost[p]=step[p]*0.32f;
            seen[p]=search;
            parent[p]=-1;
            queue.add(new Entry(p,cost[p],cost[p]+1.5f*grid.distance(p,goal)));
        }
        while(!queue.isEmpty()) {
            var entry=queue.remove();
            int a=entry.at;
            if(closed[a]==search || cost[a]<entry.cost)continue;
            closed[a]=search;
            if(grid.budget!=null)grid.budget.spend(WorkBudget.Kind.EXPANSION,"logic fanout search");
            grid.visits++;
            if(a==goal)break;
            for(int j=12*a;j<ends[a];j++) {
                int b=next[j],u=first[j],v=second[j];
                if(closed[b]==search || ownership[b]==generation || fixed[b] && b!=goal)continue;
                if(ownership[u]==generation || ownership[v]==generation)continue;
                if(parent[a]!=-1 && parent[a]%area==b%area || b%area==goal%area && b!=goal)continue;
                float value=cost[a]+1f+bill(b)+bill(u);
                if(v!=u)value+=bill(v)+.145f;
                if(seen[b]==search && cost[b]<=value)continue;
                seen[b]=search;
                cost[b]=value;
                parent[b]=a;
                queue.add(new Entry(b,value,value+1.5f*grid.distance(b,goal)));
            }
        }
        if(closed[goal]!=search)throw new Unrouted("未能接入格点 "+goal);
        var path=new ArrayList<LogicGrid.Link>();
        for(int b=goal;parent[b]!=-1;b=parent[b])path.add(new LogicGrid.Link(parent[b],b));
        return path;
    }
}
