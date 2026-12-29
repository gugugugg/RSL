import dev.rsl.core.Json;
import dev.rsl.tools.RslApi;
import java.nio.file.*;
import java.util.List;
import static dev.rsl.core.Json.obj;

/** Java API example. Only the candidate, report, frozen scenario and trace are read. */
public class ReadCandidate {
    public static void main(String[] args) throws Exception {
        Path input=Path.of(args[0]);
        Path base=Files.isDirectory(input)?input:input.resolveSibling(input.getFileName()+".files");
        String bp=(Files.isDirectory(input)?base.resolve("candidate.rsbp"):input).toString();
        String report=base.resolve("report.json").toString();
        try(var api=new RslApi()) {
            var request=obj("blueprint",bp,"report",report);
            var data=obj("transport","java","pid",ProcessHandle.current().pid(),
                    "design_query",api.call("design_query",obj("blueprint",bp,"report",report,"port","outB")),
                    "trace_read",api.call("trace_read",obj("report",report,"port","outB","from",0,"to",12)),
                    "source_locate",api.call("source_locate",obj("blueprint",bp,"instance","b.path.bed","pos",List.of(2,1,0))),
                    "verified",api.call("sim_run",request));
            Json.write(Path.of(args[1]),data);
            System.out.println(data.getAsJsonObject("verified").get("status"));
        }
    }
}
