package dev.rsl.logic;

import dev.rsl.route.WorkBudget;
import java.util.*;

/** One step spans six blocks horizontally and may climb or descend three.
 * Device centres reserve a horizontal step for each diode / inverter pin.
 * Inputs and register interfaces are fixed pads. Gates use the interior. */
final class LogicGrid {
    private static final int STAGES=72, SWAPS_PER_SITE=20;
    long placementAttempts() {return (long)STAGES*SWAPS_PER_SITE*sites.size();}
    record Link(int from, int to) {}
    record Sink(Site site,int pin) {}
    record Neighbour(Site site,double cost) {}
    static final class Site {
        final int id;
        final int[] inputs;
        final List<Sink> fan=new ArrayList<>();
        final List<Neighbour> neighbours=new ArrayList<>();
        final List<Link> wires=new ArrayList<>();
        final int[] inlet;
        final boolean pad;
        int center,out;
        double weight;
        Site(int id,int center,int... inputs) {
            this.id=id;
            this.center=center;
            this.pad=center>=0;
            this.inputs=inputs;
            inlet=new int[inputs.length];
        }
    }

    final int width,height,depth,area,volume;
    final int[] directions;
    final List<Site> sites=new ArrayList<>();
    final WorkBudget budget=WorkBudget.current();
    private final int nx,ny,nz;
    private final Random random=new Random(241);
    int passes;
    long visits;

    /** Use spare sites for local moves and track crossings. Keep a layer free at each face. */
    LogicGrid(int gates,int registers,int io,int widen) {
        this(gates,registers,io,widen,0);
    }

    LogicGrid(int gates,int registers,int io,int widen,int banks) {
        int span=Math.max(2,(int)Math.ceil(Math.cbrt(Math.max(1,gates)*1.35)))+widen;
        nx=Math.max(span,(int)Math.ceil(Math.sqrt(registers*2.0/3)));
        int columns=columns();
        int ioRows=Math.ceilDiv(io,columns);
        // The board extends 69 blocks below its first pad. Additional banks
        // run along the same edge, with one spare six-block track between them.
        ny=Math.max(Math.max(Math.ceilDiv(registers,columns),ioRows),banks==0?span:Math.max(17,Math.min(26,span)));
        nz=Math.max(Math.max(2,banks*9),Math.ceilDiv((int)Math.ceil(gates*1.35),nx*ny)+widen);
        width=nx*3+2;
        height=ny*3;
        depth=nz*3+2;
        area=Math.multiplyExact(width,depth);
        volume=Math.multiplyExact(area,height);
        directions=new int[]{1,width,-1,-width};
    }
    int columns() { return nx*3/2; }
    int x(int p) { return p%width; }
    int y(int p) { return p/area; }
    int z(int p) { return p/width%depth; }
    int point(int x,int y,int z) { return x+z*width+y*area; }
    int distance(int a,int b) { return Math.max(Math.abs(x(a)-x(b))+Math.abs(z(a)-z(b)),Math.abs(y(a)-y(b))); }
    private double length(int a,int b) {
        int h=Math.abs(x(a)-x(b))+Math.abs(z(a)-z(b)),v=Math.abs(y(a)-y(b));
        int steps=Math.max(h,v);
        return steps+0.20*(h+v)+0.011*steps*steps;
    }
    Site add(int id,int center,int... inputs) {
        var s=new Site(id,center,inputs);
        sites.add(s);
        return s;
    }
    void layOut(String instance) {
        var lookup=new HashMap<Integer,Site>();
        for(var site:sites)lookup.put(site.id,site);
        for(var site:sites)for(int j=0;j<site.inputs.length;j++)
            lookup.get(site.inputs[j]).fan.add(new Sink(site,j));
        if(GridRoutes.restore(instance,this))return;
        for(var site:sites) {
            site.weight=Math.pow(2.0/Math.max(2,site.fan.size()),0.74);
            for(var pin:site.fan) {
                site.neighbours.add(new Neighbour(pin.site,site.weight));
                pin.site.neighbours.add(new Neighbour(site,site.weight));
            }
        }
        int[] slots=new int[nx*ny*nz];
        var order=new ArrayList<Site>(slots.length);
        for(var site:sites)if(!site.pad)order.add(site);
        while(order.size()<slots.length)order.add(null);
        Collections.shuffle(order,random);
        for(int i=0;i<slots.length;i++) {
            slots[i]=point(2+i%nx*3,1+i/(nx*nz)*3,2+(i/nx%nz)*3);
            if(order.get(i)!=null)order.get(i).center=slots[i];
        }
        anneal(slots,order);
        for(var site:sites) {
            site.out=site.center;
            Arrays.fill(site.inlet,site.center);
        }
        for(int pass=0;pass<4;pass++) {
            Collections.shuffle(order,random);
            for(var gate:order)if(gate!=null)assignPins(gate,lookup);
        }
        new GridRouter(this).route(random);
        GridRoutes.remember(instance,this);
    }

    private double energy(Site s) {
        if(s==null)return 0;
        double total=0;
        for(var edge:s.neighbours)total+=edge.cost*length(s.center,edge.site.center);
        return total;
    }
    private int near(int i,int n,int radius) {
        int low=Math.max(0,i-radius);
        return low+random.nextInt(Math.min(n,i+radius+1)-low);
    }

    /** Simulated annealing over legal slots, then choose the orientation of each pin.
     * The pseudo-random sequence depends only on ordered netlist data. */
    private void anneal(int[] slots,List<Site> order) {
        int size=Math.max(nx,Math.max(ny,nz));
        for(int stage=0;stage<STAGES;stage++) {
            double progress=stage/(double)(STAGES-1),temperature=22*Math.pow(.0025,progress);
            int radius=Math.max(1,(int)Math.round(size*Math.pow(1.0/size,progress)));
            int attempts=sites.size()*SWAPS_PER_SITE;
            if(budget!=null)budget.spend(WorkBudget.Kind.PLACEMENT,attempts,"logic site swaps");
            for(int it=0;it<attempts;it++) {
                int a=random.nextInt(slots.length),b;
                if(stage<12 || random.nextInt(30)==0)b=random.nextInt(slots.length);
                else b=near(a%nx,nx,radius)+nx*(near(a/nx%nz,nz,radius)+nz*near(a/(nx*nz),ny,radius));
                var left=order.get(a);
                var right=order.get(b);
                if(left==right)continue;
                double old=energy(left)+energy(right);
                if(left!=null)left.center=slots[b];
                if(right!=null)right.center=slots[a];
                double delta=energy(left)+energy(right)-old;
                if(delta<=0 || random.nextDouble()<Math.exp(-delta/temperature)) {
                    order.set(a,right);
                    order.set(b,left);
                } else {
                    if(left!=null)left.center=slots[a];
                    if(right!=null)right.center=slots[b];
                }
            }
        }
    }
    private void assignPins(Site gate,Map<Integer,Site> lookup) {
        double best=Double.POSITIVE_INFINITY;
        for(int out:directions) {
            int p=gate.center+out;
            double base=0;
            for(var sink:gate.fan)base+=gate.weight*length(p,sink.site.inlet[sink.pin]);
            for(int left:directions)for(int right:directions) {
                if(out==left || out==right || left==right)continue;
                double cost=base;
                for(int j=0;j<gate.inputs.length;j++) {
                    var source=lookup.get(gate.inputs[j]);
                    cost+=source.weight*length(source.out,gate.center+(j==0?left:right));
                }
                if(cost>=best)continue;
                best=cost;
                gate.out=p;
                for(int j=0;j<gate.inputs.length;j++)gate.inlet[j]=gate.center+(j==0?left:right);
            }
        }
    }
}
