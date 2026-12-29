package dev.rsl.space;

import dev.rsl.core.Pos;
import java.util.ArrayList;
import java.util.List;

/** A signed orthonormal basis (columns) and the parent cell of the local origin. */
public record Transform(Pos xAxis, Pos yAxis, Pos zAxis, Pos offset) {
    public static final Transform IDENTITY =
            new Transform(Pos.dir("+X"), Pos.dir("+Y"), Pos.dir("+Z"), Pos.ZERO);

    private static final List<Transform> ROTATIONS = orientations(null);

    public static List<Transform> rotations() { return ROTATIONS; }

    public static List<Transform> orientations(String mirror) {
        var directions = List.of("+Y", "-Y", "+X", "-X", "+Z", "-Z");
        var result = new ArrayList<Transform>(24);
        for (String up : directions) for (String forward : directions) {
            if (Pos.dir(up).dot(Pos.dir(forward)) == 0)
                result.add(placement(Pos.ZERO, Pos.ZERO, up, forward, mirror));
        }
        return List.copyOf(result);
    }

    public Transform {
        xAxis.axis();
        yAxis.axis();
        zAxis.axis();
        if (xAxis.dot(yAxis) != 0 || xAxis.dot(zAxis) != 0 || yAxis.dot(zAxis) != 0)
            throw new IllegalArgumentException("Transform axes must be perpendicular");
    }

    /** Mirror in local coordinates, orient the basis, then align the two anchor cells. */
    public static Transform placement(Pos anchor, Pos target, String up, String forward, String mirror) {
        Pos y = Pos.dir(up != null ? up : forward != null && Pos.dir(forward).y() != 0 ? "+Z" : "+Y");
        Pos z = Pos.dir(forward != null ? forward : y.z() == 0 ? "+Z" : "+X");
        if (y.dot(z) != 0)
            throw new IllegalArgumentException("Up and forward must be perpendicular");
        Pos x = y.cross(z);
        switch (mirror) {
            case null -> {}
            case "X" -> x = x.scale(-1);
            case "Y" -> y = y.scale(-1);
            case "Z" -> z = z.scale(-1);
            default -> throw new IllegalArgumentException("Unknown mirror axis " + mirror);
        }
        Pos offset = target.sub(x.scale(anchor.x())).sub(y.scale(anchor.y())).sub(z.scale(anchor.z()));
        return new Transform(x, y, z, offset);
    }

    public boolean mirrored() { return xAxis.cross(yAxis).dot(zAxis) < 0; }

    public Pos at(Pos cell) { return vector(cell).add(offset); }

    /** Translate this basis so that the selected local anchor meets a parent cell exactly. */
    public Transform align(Pos anchor, Pos target) {
        return new Transform(xAxis, yAxis, zAxis, target.sub(vector(anchor)));
    }

    public Pos local(Pos parentCell) {
        Pos d = parentCell.sub(offset);
        return new Pos(xAxis.dot(d), yAxis.dot(d), zAxis.dot(d));
    }

    public Pos vector(Pos delta) {
        return xAxis.scale(delta.x()).add(yAxis.scale(delta.y())).add(zAxis.scale(delta.z()));
    }

    public String direction(String axis) { return vector(Pos.dir(axis)).axis(); }

    public double[] velocity(double x, double y, double z) {
        return new double[] {
            xAxis.x() * x + yAxis.x() * y + zAxis.x() * z,
            xAxis.y() * x + yAxis.y() * y + zAxis.y() * z,
            xAxis.z() * x + yAxis.z() * y + zAxis.z() * z
        };
    }

    /** Rotate about cell centers. The correction (I - M)(.5,.5,.5) is integral. */
    public double[] point(double x, double y, double z) {
        double[] result = velocity(x, y, z);
        Pos signs = xAxis.add(yAxis).add(zAxis);
        result[0] += offset.x() + (1 - signs.x()) * 0.5;
        result[1] += offset.y() + (1 - signs.y()) * 0.5;
        result[2] += offset.z() + (1 - signs.z()) * 0.5;
        return result;
    }

    public Transform inverse() {
        return new Transform(
            new Pos(xAxis.x(), yAxis.x(), zAxis.x()),
            new Pos(xAxis.y(), yAxis.y(), zAxis.y()),
            new Pos(xAxis.z(), yAxis.z(), zAxis.z()),
            new Pos(-xAxis.dot(offset), -yAxis.dot(offset), -zAxis.dot(offset)));
    }

    /** outer.compose(inner).at(p) = outer.at(inner.at(p)). */
    public Transform compose(Transform inner) {
        return new Transform(vector(inner.xAxis), vector(inner.yAxis), vector(inner.zAxis), at(inner.offset));
    }
}
