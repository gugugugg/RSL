import dev.rsl.core.Json;
import dev.rsl.core.BlueprintIO;
import dev.rsl.tools.RslApi;
import java.nio.file.*;
import java.util.List;
import static dev.rsl.core.Json.obj;

/** Java API example. Only the candidate, report, frozen scenario and trace are read. */
public class ReadCandidate {
    public static void main(String[] args) throws Exception {
        Path input=Path.of(args[0]);
        Path base=Files.isDirectory(input)?input:input.resolveSibling(input.getFileName()+".files");
        Path file=args.length>2?Path.of(args[2]):Files.isDirectory(input)?BlueprintIO.forEvidence(input):input;
        if (!Files.isRegularFile(file)) throw new NoSuchFileException(file.toString());
        String bp=file.toString();
        String report=base.resolve("report.json").toString();
        try(var api=new RslApi()) {
            var request=obj("blueprint",bp,"report",report);
            var data=obj("transport","java","pid",ProcessHandle.current().pid(),
                    "design_query",api.call("design_query",obj("blueprint",bp,"report",report,"port","outB")),
                    "trace_read",api.call("trace_read",obj("report",report,"port","outB","from",0,"to",12)),
                    "trace_page",api.call("trace_read",obj("report",report,"port","outB","from",0,"to",12,"offset",5,"limit",7)),
                    "source_locate",api.call("source_locate",obj("blueprint",bp,"instance","b.path.bed","pos",List.of(2,1,0))),
                    "verified",api.call("sim_run",request));
            Json.write(Path.of(args[1]),data);
            for (String operation:List.of("design_query","trace_read","trace_page","source_locate","verified")) {
                var row=data.getAsJsonObject(operation);
                if (!row.has("candidateId") || row.has("code") && !row.has("runId"))
                    throw new IllegalStateException(operation+" "+row.get("message"));
            }
            System.out.println(data.getAsJsonObject("verified").get("status"));
        }
    }
}
