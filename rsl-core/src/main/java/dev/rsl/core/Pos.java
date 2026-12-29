package dev.rsl.core;

public record Pos(int x, int y, int z) implements Comparable<Pos> {
    public static final Pos ZERO = new Pos(0,0,0);
    public Pos add(Pos d) { return new Pos(x + d.x, y + d.y, z + d.z); }
    public Pos add(int dx, int dy, int dz) { return new Pos(x+dx, y+dy, z+dz); }
    public Pos sub(Pos p) { return new Pos(x-p.x, y-p.y, z-p.z); }
    public Pos scale(int n) { return new Pos(x*n, y*n, z*n); }
    public int dot(Pos p) { return x*p.x+y*p.y+z*p.z; }
    public Pos cross(Pos p) { return new Pos(y*p.z-z*p.y,z*p.x-x*p.z,x*p.y-y*p.x); }
    public static Pos dir(String axis) {
        return switch (axis) {
            case "+X","east" -> new Pos(1,0,0);
            case "-X","west" -> new Pos(-1,0,0);
            case "+Y","up" -> new Pos(0,1,0);
            case "-Y","down" -> new Pos(0,-1,0);
            case "+Z","south" -> new Pos(0,0,1);
            case "-Z","north" -> new Pos(0,0,-1);
            default -> throw new IllegalArgumentException("Unknown direction " + axis);
        };
    }
    public String axis() {
        for (String a : new String[]{"+X","-X","+Y","-Y","+Z","-Z"}) if (dir(a).equals(this)) return a;
        throw new IllegalArgumentException("Expected a unit axis, got " + this);
    }
    public int compareTo(Pos p) {
        int a = Integer.compare(y,p.y);
        if (a == 0) a = Integer.compare(z,p.z);
        if (a == 0) a = Integer.compare(x,p.x);
        return a;
    }
    public String key() { return x+","+y+","+z; }
}
