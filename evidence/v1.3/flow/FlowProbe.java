import com.google.gson.*;
import dev.rsl.core.*;
import java.io.*;
import java.nio.charset.StandardCharsets;

/** One request per line. Both release classpaths execute the same bytecode. */
public final class FlowProbe {
    public static void main(String[] args) throws IOException {
        var stream=new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8));
        var output=new PrintWriter(new OutputStreamWriter(System.out,StandardCharsets.UTF_8),true);
        for(String line;(line=stream.readLine())!=null;) {
            var x=JsonParser.parseString(line).getAsJsonObject();
            JsonObject result;
            if(x.has("clauses"))result=LogisticsWait.review(x.getAsJsonArray("clauses"),x.getAsJsonObject("history"));
            else if(x.has("collection"))result=LogisticsWait.collection(x.getAsJsonObject("history"),
                    x.getAsJsonObject("collection"),x.getAsJsonObject("window"),x.get("deadline").getAsInt());
            else result=FlowLedger.review(x);
            output.println(Json.GSON.toJson(result));
        }
    }
}
