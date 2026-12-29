package dev.rsl.route;

import java.util.*;
import static dev.rsl.route.Circuit.*;

/** Two corridors merge with equal direction, strength and timing. The west one touches the receiver's back. */
public final class RouteWitness {
    static Pos at(int x,int z) { return new Pos(x,1,z); }
    public static void main(String... args) {
        var free=new HashSet<Pos>();
        for(int x=1;x<=5;x++)for(int z:new int[]{0,5})free.add(at(x,z));
        for(int z=1;z<=4;z++)for(int x:new int[]{1,5})free.add(at(x,z));
        for(int z=2;z<=4;z++)free.add(at(3,z));
        Pos goal=at(2,2),source=at(3,0);
        free.add(goal);
        var net=new Net("beacon",source,List.of(source),List.of(goal),0,0,8);
        var budget=new Budget(10000,0);
        var route=Router.branch(net,new Box(6,2,5),budget,
                new Router.Channel(free::contains,p -> p.x()==5?1:0,null,Dir.WEST,15,1,false,()->{}));
        if(route==null)throw new AssertionError("the route through the east corridor was discarded");
        var positions=route.components().stream().map(Block::pos).toList();
        if(!positions.contains(at(5,2)) || positions.contains(at(1,2)) || !goal.equals(positions.getLast())
                || route.delayGt()!=0)throw new AssertionError(positions);
        System.out.println(dev.rsl.core.Json.obj("path",positions,"door",goal,"delayGt",route.delayGt(),
                "expansions",budget.expansions,"work",budget.used));
    }
}
