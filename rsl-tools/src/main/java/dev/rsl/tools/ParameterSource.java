package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.Blueprint.Source;
import dev.rsl.core.Semantics;
import java.nio.file.Path;
import java.util.*;

/** Attach locations in the user's raw parameter object before Gson normalizes whitespace. */
final class ParameterSource {
    private ParameterSource() {}

    static Map<String,Source> locate(String file,String raw) {
        var sources=new LinkedHashMap<String,Source>();
        int depth=0, start=-1;
        String key=null;
        for (int i=0;i<raw.length();i++) {
            char ch=raw.charAt(i);
            if (Character.isWhitespace(ch)) continue;
            if (depth==1 && ch!=':' && key!=null && start<0) start=i;
            if (ch=='"') {
                int left=i++;
                while (raw.charAt(i)!='"') {
                    if (raw.charAt(i)=='\\') i++;
                    i++;
                }
                if (depth==1 && key==null) key=JsonParser.parseString(raw.substring(left,i+1)).getAsString();
            } else if (ch=='{' || ch=='[') depth++;
            else if ((ch==',' || ch=='}') && depth==1 && key!=null) {
                int end=i;
                while (end>start && Character.isWhitespace(raw.charAt(end-1))) end--;
                int line=1,column=1;
                for (int j=0;j<start;j++) {
                    char c=raw.charAt(j);
                    if (c=='\n' || c=='\r' && (j+1>=start || raw.charAt(j+1)!='\n')) { line++; column=1; }
                    else column++;
                }
                var source=new Source(file,line,column,start,end,key,"parameter",List.of(key));
                if (sources.putIfAbsent(key,source)!=null)
                    throw new IllegalArgumentException(file+":"+line+":"+column+" 重复参数 "+key);
                start=-1;
                key=null;
                if (ch=='}') depth--;
            } else if (ch=='}' || ch==']') depth--;
        }
        return sources;
    }

    static String key(String name) {
        return name.equals("testParameters")?"testParameterSources":"parameterSources";
    }

    static Map<String,Source> origins(JsonObject args) { return origins(args,"parameters"); }
    static Map<String,Source> origins(JsonObject args,String name) {
        Map<String,Source> origins=new LinkedHashMap<>();
        if (args.has(key(name))) args.getAsJsonObject(key(name)).entrySet()
                .forEach(e->origins.put(e.getKey(),dev.rsl.core.Json.GSON.fromJson(e.getValue(),Source.class)));
        else if (args.has(name)) origins.putAll(locate(name,args.get(name).toString()));
        if(Semantics.isV4() && args.has(key(name))) {
            var root=Path.of(args.has("project")?args.get("project").getAsString():".").toAbsolutePath().normalize();
            origins.replaceAll((parameter,source)->portable(source,root,name));
        }
        return origins;
    }

    /** Retain line and argument identity without embedding the invoking machine's directory. */
    private static Source portable(Source original,Path root,String name) {
        var file=original.file();
        if(file==null || file.startsWith("--"))return original;
        var path=Path.of(file);
        if(!path.isAbsolute() && !path.normalize().startsWith(".."))return original;
        path=path.toAbsolutePath().normalize();
        String location=path.startsWith(root)?root.relativize(path).toString().replace('\\','/'):
                "@"+name+"/"+path.getFileName();
        return new Source(location,original.line(),original.column(),original.start(),original.end(),
                original.path(),original.reason(),original.chain());
    }
}
