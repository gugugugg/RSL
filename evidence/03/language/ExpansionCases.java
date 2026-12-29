import dev.rsl.compiler.RslCompiler;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Pos;
import dev.rsl.lang.SyntaxError;
import dev.rsl.profile.TargetProfile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Predicate;

public final class ExpansionCases {
    private final TargetProfile profile;
    private final String library;
    private int failures;

    private ExpansionCases() throws Exception {
        profile = TargetProfile.read(Path.of("examples/twin/profiles/lab-fabric.json"));
        library = Files.readString(Path.of("evidence/03/language/bodies.rsl"));
    }

    private static String block(Blueprint bp, int x, int z) {
        return bp.cell("main",new Pos(x,0,z)).orElseThrow().block();
    }

    private void accept(String name, String body, Predicate<Blueprint> predicate) {
        run(name,body,predicate,null);
    }
    private void reject(String name, String body, String reason) {
        run(name,body,null,reason);
    }

    private void run(String name, String body, Predicate<Blueprint> predicate, String reason) {
        String source = "module app\nimport bodies as lib\nfn helper() -> Int { return 4 }\nmachine Main {\n"+body+"\n}\n";
        var files = Map.of("entry.rsl",source,"bodies.rsl",library);
        boolean passed;
        String actual;
        try {
            var bp = new RslCompiler(files,profile).compile("app.Main").blueprint();
            passed = predicate != null && predicate.test(bp);
            actual = bp.cells().size() + " cells " + bp.parts().getFirst().min().key() +
                    " .. " + bp.parts().getFirst().max().key();
        } catch (SyntaxError e) {
            actual = e.getMessage();
            passed = reason != null && actual.contains(reason);
        }
        if (!passed) failures++;
        System.out.printf("%s\t%s\t%s\t%s\t%s%n",name,passed ? "PASS" : "FAIL",
                reason == null ? "check cells" : "reject: "+reason,actual,body.replace("\n","\\n"));
    }

    private void run() {
        System.out.println("case\tstatus\texpected\tobserved\tmain_body");
        accept("callerScope","place lib.Bed(helper()) as bed at (0,0,0)",
                b -> b.cells().size()==4 && block(b,3,0).equals("minecraft:stone"));
        accept("definitionScope","place lib.Bed() as bed at (0,0,0)", b -> b.cells().size()==2);
        accept("declarationArray","place lib.RepeaterArray(lib.Bed) as rows at (0,0,0)",
                b -> b.cells().size()==32 && block(b,1,30).equals("minecraft:stone"));
        accept("readOnlyView","place lib.Reader(lib.Bed) as r at (0,0,0)",
                b -> b.cells().size()==3 && block(b,2,0).equals("minecraft:glass"));
        accept("writableHandle","place lib.Writer(lib.Bed) as w at (0,0,0)",
                b -> block(b,0,0).equals("minecraft:glass"));
        accept("publishedNested","place lib.PublicFrame() as f at (5,0,0)\noverride f.pad[0,0,0] = mc.glass",
                b -> block(b,6,0).equals("minecraft:glass"));
        accept("capturedFactory","var n = 2\nlet bed = lib.Bed(n)\nn = 4\nplace bed at (0,0,0)",
                b -> b.cells().size()==2);
        accept("localShadow","let n = 2\nif true { let n = 5 }\nplace lib.Bed(lib.shadow(n)) as bed at (0,0,0)",
                b -> b.cells().size()==2);
        accept("loopMutation","var width: Int = 0\nfor i in 0..<4 { width = width + 1 }\nplace lib.Bed(width) as bed at (0,0,0)",
                b -> b.cells().size()==4);
        accept("compatibleInterface","place lib.Use(lib.Implements) as f at (0,0,0)", b -> b.cells().size()==2);
        accept("genericBody","place lib.Grain<Int>(3) as b at (0,0,0)", b -> b.cells().size()==3);
        reject("incompatibleInterface","place lib.Use(lib.PrivateFrame) as f at (0,0,0)","Missing compatible port SourcePort.out");
        reject("wrongBodyKind","place lib.Reader(lib.Bar) as r at (0,0,0)","expected readonly Structure");
        reject("forwardReadOnly","place lib.Relay(lib.Bed) as r at (0,0,0)","READONLY");
        reject("readOnlyAlias","readonly let first = lib.Bed()\nlet second = first\nplace second as pad at (0,0,0)\noverride pad[0,0,0] = mc.glass","READONLY");
        reject("typedReadOnly","let first: readonly Structure = lib.Bed()\nplace first at (0,0,0)\nclear first[0,1,0]","READONLY");
        reject("readOnlyRegionAlias","readonly place lib.Bed() as pad at (0,0,0)\nlet area = pad[0,1,0]\nfill area with mc.glass","READONLY");
        reject("typedReadOnlyArray","let rows: Array<readonly Structure,2> = array(2, lib.Bed())\nplace rows[1] as pad at (0,0,0)\noverride pad[0,0,0] = mc.glass","READONLY");
        reject("nestedReadOnly","place lib.VisibleFrame() as f at (0,0,0)\npatch f.pad[0,0,0] { value = 2 }","READONLY");
        reject("hiddenMember","place lib.PrivateFrame() as f at (0,0,0)\noverride f.pad[0,0,0] = mc.glass","UNKNOWN_OR_PRIVATE");
        reject("localLeak","if true { let hidden = 4 }\nplace lib.Bed(hidden) as b at (0,0,0)","Unknown name hidden");
        reject("typedMutation","var n: PositiveInt = 2\nn = 0\nplace lib.Bed(n) as b at (0,0,0)","outside");
        reject("hiddenDefinition","place lib.SourcePort() as f at (0,0,0)","UNKNOWN_OR_PRIVATE");
        reject("bodyCycle","place lib.LoopA() as a at (0,0,0)","bodies.LoopA -> bodies.LoopB -> bodies.LoopA");
        reject("placeTwice","let one = lib.Bed()\nlet two = one\nplace one at (0,0,0)\nplace two at (3,0,0)","ALREADY_PLACED");
        if (failures>0) throw new AssertionError(failures+" expansion cases failed");
    }

    public static void main(String[] args) throws Exception { new ExpansionCases().run(); }
}
