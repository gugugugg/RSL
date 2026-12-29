package dev.rsl.bridge;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;
import dev.rsl.route.WorkBudget;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;

/** One UTF-8 JSON document per line. Tool output is isolated from the protocol stream. */
public final class Bridge {
    @FunctionalInterface
    public interface Handler {
        JsonObject call(String op, JsonObject args) throws Exception;
    }

    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT)
            .disableHtmlEscaping().serializeNulls().create();
    private static final String MODERN = "2026-07-28";
    private static final List<String> LEGACY = List.of("2025-11-25","2025-06-18","2025-03-26","2024-11-05");
    private static final String PREFIX = "io.modelcontextprotocol/";
    private static final JsonObject INFO = obj("name","rsl","version","0.1.0");
    private static final JsonObject CAPABILITIES = obj("tools",obj("listChanged",false));

    private final Handler handler;
    private final BufferedWriter out;
    private final ExecutorService calls;
    private final Map<JsonElement,FutureTask<?>> pending = new ConcurrentHashMap<>();
    private String legacy;
    private boolean initialized;

    private Bridge(Handler handler, BufferedWriter out, ExecutorService calls) {
        this.handler = handler;
        this.out = out;
        this.calls = calls;
    }

    public static void serve(boolean mcp, Handler handler) throws IOException {
        var stdin = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        var stdout = System.out;
        var writer = new BufferedWriter(new OutputStreamWriter(stdout, StandardCharsets.UTF_8));
        System.setOut(System.err);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var bridge = new Bridge(handler,writer,executor);
            for (String line; (line=stdin.readLine())!=null;) bridge.accept(mcp,line);
        } finally {
            System.setOut(stdout);
        }
    }

    static JsonObject obj(Object... fields) {
        var result = new JsonObject();
        for (int i=0;i<fields.length;i+=2) {
            Object value = fields[i+1];
            result.add((String)fields[i],value instanceof JsonElement json ? json : JSON.toJsonTree(value));
        }
        return result;
    }

    static JsonObject failure(Exception e) {
        if (e instanceof WorkBudget.Stop stop)
            return obj("code",stop.cancelled()?"CANCELLED":"BUDGET_EXHAUSTED","message",stop.getMessage());
        String code = e instanceof IllegalArgumentException ? "INVALID_ARGUMENT" :
                e instanceof UnsupportedOperationException ? "UNSUPPORTED_OPERATION" : "OPERATION_ERROR";
        String message = e.getMessage()==null ? e.getClass().getSimpleName() : e.getMessage();
        String reason = message.split(" ",2)[0];
        if (e instanceof IllegalArgumentException && reason.matches("[A-Z][A-Z_0-9]+")) code=reason;
        return obj("code",code,"message",message);
    }

    private synchronized void write(JsonObject message) {
        try {
            out.write(JSON.toJson(message));
            out.write('\n');
            out.flush();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean validId(JsonElement value) {
        if (value==null || !value.isJsonPrimitive()) return false;
        var primitive = value.getAsJsonPrimitive();
        return primitive.isString() || primitive.isNumber() && primitive.getAsString().matches("-?[0-9]+");
    }

    private void accept(boolean mcp, String line) {
        JsonElement parsed;
        try {
            parsed = JSON.fromJson(line,JsonElement.class);
            if (parsed==null) throw new JsonParseException("Empty message");
        } catch (JsonParseException e) {
            write(mcp ? rpcError(null,-32700,"Parse error") :
                    obj("schema",1,"id",null,"ok",false,"error",obj("code","PARSE_ERROR","message","Invalid JSON")));
            return;
        }
        if (!parsed.isJsonObject()) {
            write(mcp ? rpcError(null,-32600,"Invalid request") :
                    obj("schema",1,"id",null,"ok",false,"error",obj("code","INVALID_REQUEST","message","Expected object")));
            return;
        }
        JsonObject message = parsed.getAsJsonObject();
        if (mcp) rpc(message);
        else nativeRequest(message);
    }

    // A completed simulation can diagnose an erroneous test. Its verdict is still readable.
    private static boolean failed(JsonObject value) {
        if (value.has("ok") && !value.get("ok").getAsBoolean()) return true;
        if (!value.has("status") || !"ERROR".equals(value.get("status").getAsString())) return false;
        return !value.has("runId") || value.has("code") || !(value.has("checks") || value.has("members"));
    }

    private void nativeRequest(JsonObject message) {
        JsonElement id = message.get("id");
        try {
            if (id!=null && !validId(id)) throw new IllegalArgumentException("id must be a string or integer");
            if (message.has("schema") && !message.get("schema").toString().equals("1"))
                throw new IllegalArgumentException("Unsupported schema, expected 1");
            String op = string(message,"op");
            JsonObject args = object(message,"args");
            JsonObject result = handler.call(op,args);
            JsonObject response = obj("schema",1,"id",id,"ok",true,"result",result);
            if (failed(result)) response.addProperty("isError",true);
            write(response);
        } catch (Exception e) {
            write(obj("schema",1,"id",id,"ok",false,"error",failure(e)));
        }
    }

    private static String string(JsonObject fields,String name) {
        JsonElement element = fields.get(name);
        if (element==null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException("Expected string "+name);
        return element.getAsString();
    }

    private static JsonObject object(JsonObject fields,String name) {
        if (!fields.has(name)) return new JsonObject();
        if (!fields.get(name).isJsonObject()) throw new IllegalArgumentException("Expected object "+name);
        return fields.getAsJsonObject(name);
    }

    private static JsonObject rpcError(JsonElement id, int code, String message) {
        return obj("jsonrpc","2.0","id",id==null ? JsonNull.INSTANCE : id,"error",obj("code",code,"message",message));
    }

    private static JsonObject rpcResult(JsonElement id, JsonObject value, boolean modern) {
        if (modern) value.addProperty("resultType","complete");
        return obj("jsonrpc","2.0","id",id,"result",value);
    }

    private void rpc(JsonObject request) {
        JsonElement id = request.get("id");
        if (!request.has("jsonrpc") || !request.get("jsonrpc").equals(JSON.toJsonTree("2.0")) ||
                !request.has("method") || !request.get("method").isJsonPrimitive() ||
                !request.getAsJsonPrimitive("method").isString() || id!=null && !validId(id)) {
            write(rpcError(validId(id) ? id : null,-32600,"Invalid request"));
            return;
        }
        String method = string(request,"method");
        try {
            JsonObject params = object(request,"params");
            if (id==null) {
                if (method.equals("notifications/initialized") && legacy!=null) initialized = true;
                if (method.equals("notifications/cancelled") && validId(params.get("requestId"))) {
                    FutureTask<?> task = pending.remove(params.get("requestId"));
                    if (task!=null) task.cancel(true);
                }
                return;
            }
            if (method.equals("initialize")) {
                if (legacy!=null) {
                    write(rpcError(id,-32600,"Already initialized"));
                    return;
                }
                String version = string(params,"protocolVersion");
                legacy = LEGACY.contains(version) ? version : LEGACY.getFirst();
                write(rpcResult(id,obj("protocolVersion",legacy,"capabilities",CAPABILITIES,"serverInfo",INFO),false));
                return;
            }
            JsonObject meta = object(params,"_meta");
            boolean modern = meta.has(PREFIX+"protocolVersion");
            if (modern) {
                String version = string(meta,PREFIX+"protocolVersion");
                if (!MODERN.equals(version)) {
                    var error = rpcError(id,-32022,"Unsupported protocol version");
                    error.getAsJsonObject("error").add("data",obj("supported",List.of(MODERN),"requested",version));
                    write(error);
                    return;
                }
                JsonObject info = object(meta,PREFIX+"clientInfo");
                string(info,"name");
                string(info,"version");
                if (!meta.has(PREFIX+"clientCapabilities")) throw new IllegalArgumentException("Missing clientCapabilities");
                object(meta,PREFIX+"clientCapabilities");
            } else if (!initialized && !method.equals("ping")) {
                write(rpcError(id,-32600,"Expected initialize and notifications/initialized, or request metadata"));
                return;
            }
            switch (method) {
                case "ping" -> write(rpcResult(id,obj(),modern));
                case "server/discover" -> {
                    if (!modern) throw new IllegalArgumentException("Missing per-request protocol metadata");
                    write(rpcResult(id,obj("supportedVersions",List.of(MODERN),"capabilities",CAPABILITIES,
                            "_meta",obj(PREFIX+"serverInfo",INFO)),true));
                }
                case "tools/list" -> {
                    if (params.has("cursor")) throw new IllegalArgumentException("Invalid cursor");
                    write(rpcResult(id,obj("tools",Tools.list()),modern));
                }
                case "tools/call" -> {
                    String name = string(params,"name");
                    if (!Tools.known(name)) throw new IllegalArgumentException("Unknown tool "+name);
                    JsonObject args = object(params,"arguments");
                    dispatch(id,name,args,modern);
                }
                default -> write(rpcError(id,-32601,"Method not found: "+method));
            }
        } catch (IllegalArgumentException e) {
            if (id!=null) write(rpcError(id,-32602,e.getMessage()));
        }
    }

    private void dispatch(JsonElement id, String name, JsonObject args, boolean modern) {
        FutureTask<JsonObject> job = new FutureTask<>(() -> {
            JsonObject value;
            boolean failed;
            try {
                Tools.validate(name,args);
                value = handler.call(name,args);
                failed = failed(value);
            } catch (Exception e) {
                failed = true;
                value = obj("error",failure(e));
            }
            JsonArray content = new JsonArray();
            content.add(obj("type","text","text",JSON.toJson(value)));
            JsonObject response = obj("content",content,"isError",failed);
            if (modern || LEGACY.indexOf(legacy)<2) response.add("structuredContent",value);
            return rpcResult(id,response,modern);
        }) {
            @Override protected void done() {
                // A cancelled request can finish after its id has already been reused.
                if (!pending.remove(id,this) || isCancelled()) return;
                write(state()==State.SUCCESS ? resultNow() : rpcError(id,-32603,"Internal error"));
            }
        };
        if (pending.putIfAbsent(id,job)==null) calls.execute(job);
        else write(rpcError(id,-32600,"Request ID already in use"));
    }
}
