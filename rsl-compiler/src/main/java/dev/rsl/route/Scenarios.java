package dev.rsl.route;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static dev.rsl.route.Circuit.*;

final class Scenarios {
    private static Net lane(boolean alongX, int i, int coordinate, int span, int deadline) {
        Dir d = alongX ? Dir.EAST : Dir.SOUTH;
        Pos p = alongX ? new Pos(0, 1, coordinate) : new Pos(coordinate, 1, 0);
        Pos end = alongX ? new Pos(span, 1, coordinate) : new Pos(coordinate, 1, span);
        List<Pos> locked = alongX && i == 0 ? List.of(p, p.step(d, 0), p.step(d, 0).step(d, 0)) : List.of(p);
        return new Net((alongX ? "X" : "Z") + i, p.step(d.opposite(), 0), locked,
                List.of(end), deadline, deadline, 8);
    }

    static Job parallel(int count) {
        List<Net> nets = new ArrayList<>();
        for (int i = 0; i < count; i++) nets.add(lane(true, i, 3 * i, 41, 4));
        return new Job("parallel", new Box(41, 7, 3 * count - 3), nets, Set.of(), Set.of());
    }

    /** Every eastbound net must cross every southbound net inside one common box. */
    static Job weave(int count) {
        return weave(count, 3, 10, 2 * restorers(22 + 3 * (count / 2 - 1), 15));
    }

    static Job weave(int count, int pitch, int margin, int deadline) {
        if (count < 2 || count % 2 != 0) throw new IllegalArgumentException("even number of nets required");
        if (pitch < 2 || margin < 1 || deadline < 0) throw new IllegalArgumentException("invalid crossbar spacing or timing");
        int width = count / 2;
        int span = Math.addExact(Math.multiplyExact(2, margin), Math.multiplyExact(pitch, width - 1));
        List<Net> nets = new ArrayList<>();
        for (int i = 0; i < width; i++) nets.add(lane(true, i, margin + pitch * i, span, deadline));
        for (int i = 0; i < width; i++) nets.add(lane(false, i, margin + pitch * i, span, deadline));
        Set<Pos> sweep = new HashSet<>(), fixed = new HashSet<>();
        if (width >= 2) {
            int post = margin / 2;
            for (int y = 0; y <= 2; y++) fixed.add(new Pos(post, y, margin + pitch));
            for (int y = 0; y <= 7; y++) {
                sweep.add(new Pos(post + 1, y, margin + pitch - 1));
                sweep.add(new Pos(post + 1, y, margin + pitch));
            }
        }
        return new Job("weave", new Box(span, 7, span), nets, fixed, sweep);
    }

    /** Only one low tunnel is available to Z. X must surrender the first, flat route. */
    static Job pinch() {
        Set<Pos> sweep = new HashSet<>();
        for (int z = 0; z <= 20; z++) {
            if (z == 10) continue;
            for (int y = 0; y <= 5; y++) {
                sweep.add(new Pos(9, y, z));
                sweep.add(new Pos(11, y, z));
                if (y >= 3) sweep.add(new Pos(10, y, z));
            }
        }
        return new Job("pinch", new Box(20, 5, 20), weave(2).nets(), Set.of(), sweep);
    }

    /** A full-width bank of flat eastbound traces blocks the only low entrance of Z0. */
    static Job congested(int count) {
        Job base = weave(count);
        Set<Pos> sweep = new HashSet<>(base.sweep());
        for (int z = 0; z < 10; z++) {
            for (int y = 0; y <= base.box().yMax(); y++) {
                sweep.add(new Pos(9, y, z));
                sweep.add(new Pos(11, y, z));
                if (y >= 3) sweep.add(new Pos(10, y, z));
            }
        }
        return new Job("congested", base.box(), base.nets(), base.stone(), sweep);
    }

    /** The nearest terminal is individually legal but enclosed on every approach. */
    static Job movable() {
        Set<Pos> sweep = new HashSet<>();
        for (int y = 0; y <= 2; y++) {
            sweep.add(new Pos(9, y, 3));
            sweep.add(new Pos(10, y, 2));
            sweep.add(new Pos(10, y, 4));
        }
        Net net = new Net("M", new Pos(-1, 1, 3), List.of(new Pos(0, 1, 3)),
                List.of(new Pos(10, 1, 3), new Pos(10, 1, 6)), 0, 0, 8);
        return new Job("movable", new Box(10, 2, 6), List.of(net), Set.of(), sweep);
    }

    static Job cut() {
        return new Job("cut", new Box(10, 2, 0), List.of(lane(true, 0, 0, 10, 0)),
                Set.of(new Pos(5, 1, 0)), Set.of());
    }

    static Job impossibleTiming() {
        return new Job("timing", new Box(20, 2, 0), List.of(lane(true, 0, 0, 20, 0)), Set.of(), Set.of());
    }
}
