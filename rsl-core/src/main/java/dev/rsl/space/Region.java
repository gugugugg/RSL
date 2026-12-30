package dev.rsl.space;

import dev.rsl.core.Pos;
import java.util.*;

/** Finite set of cells in one coordinate frame, stored as disjoint inclusive boxes. */
public final class Region implements Iterable<Pos> {
    public static final Region EMPTY = new Region(List.of());
    private final List<Box> boxes;

    int boxCount() { return boxes.size(); }

    private Region(List<Box> boxes) { this.boxes = List.copyOf(boxes); }

    private static Pos lower(Pos a, Pos b) {
        return new Pos(Math.min(a.x(), b.x()), Math.min(a.y(), b.y()), Math.min(a.z(), b.z()));
    }

    private static Pos upper(Pos a, Pos b) {
        return new Pos(Math.max(a.x(), b.x()), Math.max(a.y(), b.y()), Math.max(a.z(), b.z()));
    }

    public static Region box(Pos a, Pos b) {
        return new Region(List.of(new Box(lower(a, b), upper(a, b))));
    }

    /** Origin is the offset of local zero from the minimum corner, even when outside the box. */
    public static Region fixed(Pos size, Pos origin) {
        if (size.x() <= 0 || size.y() <= 0 || size.z() <= 0)
            throw new IllegalArgumentException("Size must be positive");
        Pos min = Pos.ZERO.sub(origin);
        return box(min, min.add(size).add(-1, -1, -1));
    }

    public static Region of(Collection<Pos> cells) {
        if(cells.isEmpty())return EMPTY;
        var ordered=cells.stream().sorted().toList();
        var result=new ArrayList<Box>();
        Pos start=ordered.getFirst(), last=start;
        for(var next:ordered) {
            if(next.equals(last))continue;
            if(next.y()!=last.y() || next.z()!=last.z() || (long)last.x()+1!=next.x()) {
                result.add(new Box(start,last));
                start=next;
            }
            last=next;
        }
        result.add(new Box(start,last));
        return new Region(result);
    }

    /** Preserve source order for loops, including descending and non-unit steps. */
    public static List<Integer> range(int start, int end, boolean inclusive, int step) {
        if (step == 0 || (start < end && step < 0) || (start > end && step > 0))
            throw new IllegalArgumentException("Range step must be nonzero and point toward the end");
        long stop = (long) end + (inclusive ? Integer.signum(step) : 0);
        List<Integer> values = new ArrayList<>();
        for (long i = start; step > 0 ? i < stop : i > stop; i += step) values.add((int) i);
        return List.copyOf(values);
    }

    private record Span(int lo, int hi) {}

    private static List<Span> spans(List<Integer> values) {
        int[] sorted = values.stream().mapToInt(Integer::intValue).distinct().sorted().toArray();
        List<Span> runs = new ArrayList<>();
        for (int i = 0; i < sorted.length; i++) {
            int start = sorted[i];
            while (i + 1 < sorted.length && sorted[i + 1] == sorted[i] + 1) i++;
            runs.add(new Span(start, sorted[i]));
        }
        return runs;
    }

    /** Cartesian product of subscript selections. Adjacent indices share a box. */
    public static Region grid(List<Integer> xs, List<Integer> ys, List<Integer> zs) {
        List<Span> xx = spans(xs), yy = spans(ys), zz = spans(zs);
        List<Box> result = new ArrayList<>();
        for (Span y : yy) for (Span z : zz) for (Span x : xx)
            result.add(new Box(new Pos(x.lo, y.lo, z.lo), new Pos(x.hi, y.hi, z.hi)));
        return new Region(result);
    }

    public static Pos floor(double x, double y, double z) {
        return new Pos((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
    }

    /** Half-open entity bounds. An integral upper face does not occupy the next cell. */
    public static Region occupied(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        if (minX > maxX || minY > maxY || minZ > maxZ)
            throw new IllegalArgumentException("Inverted entity bounds");
        if (minX == maxX || minY == maxY || minZ == maxZ) return EMPTY;
        return box(floor(minX, minY, minZ), new Pos((int) (Math.ceil(maxX) - 1),
                (int) (Math.ceil(maxY) - 1), (int) (Math.ceil(maxZ) - 1)));
    }

    public boolean isEmpty() { return boxes.isEmpty(); }
    public Pos min() { return boxes.stream().map(Box::lo).reduce(Region::lower).orElseThrow(); }
    public Pos max() { return boxes.stream().map(Box::hi).reduce(Region::upper).orElseThrow(); }
    public long size() { return boxes.stream().mapToLong(Box::size).reduce(0L, Math::addExact); }
    public boolean contains(Pos p) { return boxes.stream().anyMatch(b -> b.contains(p)); }

    @Override public Iterator<Pos> iterator() {
        return new Iterator<>() {
            int index;
            Pos next = boxes.isEmpty() ? null : boxes.getFirst().lo;

            @Override public boolean hasNext() { return next != null; }

            @Override public Pos next() {
                if (next == null) throw new NoSuchElementException();
                Box b = boxes.get(index);
                Pos p = next;
                if (p.x() < b.hi.x()) next = p.add(1, 0, 0);
                else if (p.z() < b.hi.z()) next = new Pos(b.lo.x(), p.y(), p.z() + 1);
                else if (p.y() < b.hi.y()) next = new Pos(b.lo.x(), p.y() + 1, b.lo.z());
                else next = ++index < boxes.size() ? boxes.get(index).lo : null;
                return p;
            }
        };
    }

    public Region union(Region other) {
        List<Box> result = new ArrayList<>(boxes);
        result.addAll(other.subtract(this).boxes);
        return new Region(result);
    }

    public Region intersect(Region other) {
        List<Box> result = new ArrayList<>();
        for (Box a : boxes) for (Box b : other.boxes) {
            Box overlap = a.overlap(b);
            if (overlap != null) result.add(overlap);
        }
        return new Region(result);
    }

    public Region subtract(Region other) {
        List<Box> remaining = boxes;
        for (Box removed : other.boxes) {
            if (remaining.isEmpty()) break;
            List<Box> next = new ArrayList<>();
            for (Box b : remaining) b.subtract(removed, next);
            remaining = next;
        }
        return new Region(remaining);
    }

    public Region translate(Pos delta) {
        return new Region(boxes.stream().map(b -> new Box(b.lo.add(delta), b.hi.add(delta))).toList());
    }

    public Region transform(Transform t) {
        return new Region(boxes.stream().map(b -> {
            Pos a = t.at(b.lo), c = t.at(b.hi);
            return new Box(lower(a, c), upper(a, c));
        }).toList());
    }

    /** Expand by radius cells along each axis, merging overlaps. */
    public Region inflate(int radius) {
        if (radius < 0) throw new IllegalArgumentException("Inflation radius must be nonnegative");
        if (radius == 0) return this;
        Pos d = new Pos(radius, radius, radius);
        Region result = EMPTY;
        for (Box b : boxes) result = result.union(box(b.lo.sub(d), b.hi.add(d)));
        return result;
    }

    private record Box(Pos lo, Pos hi) {
        long size() {
            return Math.multiplyExact(Math.multiplyExact(1L + hi.x() - lo.x(), 1L + hi.y() - lo.y()),
                    1L + hi.z() - lo.z());
        }

        boolean contains(Pos p) {
            return lo.x() <= p.x() && p.x() <= hi.x() && lo.y() <= p.y() && p.y() <= hi.y()
                    && lo.z() <= p.z() && p.z() <= hi.z();
        }

        Box overlap(Box other) {
            Pos a = upper(lo, other.lo), b = lower(hi, other.hi);
            return a.x() <= b.x() && a.y() <= b.y() && a.z() <= b.z() ? new Box(a, b) : null;
        }

        /** Peel opposite slabs in X, Y, Z order. Each pair spans only what the prior pair left. */
        void subtract(Box removed, List<Box> out) {
            Box common = overlap(removed);
            if (common == null) {
                out.add(this);
                return;
            }
            Pos a = common.lo, b = common.hi;
            if (lo.x() < a.x()) out.add(new Box(lo, new Pos(a.x() - 1, hi.y(), hi.z())));
            if (b.x() < hi.x()) out.add(new Box(new Pos(b.x() + 1, lo.y(), lo.z()), hi));
            if (lo.y() < a.y()) out.add(new Box(new Pos(a.x(), lo.y(), lo.z()), new Pos(b.x(), a.y() - 1, hi.z())));
            if (b.y() < hi.y()) out.add(new Box(new Pos(a.x(), b.y() + 1, lo.z()), new Pos(b.x(), hi.y(), hi.z())));
            if (lo.z() < a.z()) out.add(new Box(new Pos(a.x(), a.y(), lo.z()), new Pos(b.x(), b.y(), a.z() - 1)));
            if (b.z() < hi.z()) out.add(new Box(new Pos(a.x(), a.y(), b.z() + 1), new Pos(b.x(), b.y(), hi.z())));
        }
    }
}
