package dev.rsl.core;

import com.google.gson.*;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** A read-only view of the existing observation format. Identical consecutive
 * signal maps may share storage, but boundaries, omissions and events never do. */
public final class ObservationJson {
    private static final JsonPrimitive TRUE=new JsonPrimitive(true),FALSE=new JsonPrimitive(false);
    private final JsonReader in;
    private final TypeAdapter<JsonElement> element=Json.GSON.getAdapter(JsonElement.class);
    private final Map<String,JsonElement> numbers=new HashMap<>(),strings=new HashMap<>();
    private final Map<String,String> names=new HashMap<>();

    private ObservationJson(Reader input) {
        in=Json.GSON.newJsonReader(input);
    }

    public static JsonObject read(Path file) throws IOException {
        try(var input=Files.newBufferedReader(file)) { return read(input); }
    }

    public static JsonObject read(Reader input) throws IOException {
        var reader=new ObservationJson(input);
        // As in Gson.fromJson, leniency applies only to the value itself.
        // The trailing-data check uses the application's original strictness.
        var strictness=reader.in.getStrictness();
        reader.in.setStrictness(Strictness.LENIENT);
        try {
            try { reader.in.peek(); }
            catch(EOFException empty) { return null; }
            var data=reader.document();
            reader.in.setStrictness(strictness);
            if(reader.in.peek()!=JsonToken.END_DOCUMENT)throw new JsonSyntaxException("Trailing observation data");
            return data;
        } catch(EOFException | com.google.gson.stream.MalformedJsonException | IllegalStateException | NumberFormatException invalid) {
            // Match Gson.fromJson for interrupted server receipts.
            throw new JsonSyntaxException(invalid);
        }
    }

    private String name() throws IOException {
        return canonical(in.nextName());
    }

    private String canonical(String key) {
        var known=names.putIfAbsent(key,key);
        return known==null?key:known;
    }

    private JsonObject document() throws IOException {
        var result=new JsonObject();
        in.beginObject();
        while(in.hasNext()) {
            String key=name();
            var value=switch(key) {
                case "observations" -> in.peek()==JsonToken.BEGIN_OBJECT?document():element.read(in);
                case "trials" -> in.peek()==JsonToken.BEGIN_ARRAY?trials():element.read(in);
                case "cells" -> in.peek()==JsonToken.BEGIN_ARRAY?cells():element.read(in);
                default -> element.read(in);
            };
            result.add(key,value);
        }
        in.endObject();
        return result;
    }

    private JsonElement number() throws IOException {
        // Keep the original number token, including fractions and exponent notation.
        return numbers.computeIfAbsent(in.nextString(),JsonParser::parseString);
    }

    private JsonArray cells() throws IOException {
        var rows=new JsonArray();
        in.beginArray();
        while(in.hasNext())rows.add(in.peek()==JsonToken.BEGIN_OBJECT?cell(false):element.read(in));
        in.endArray();
        return rows;
    }

    private JsonObject cell(boolean position) throws IOException {
        var data=new JsonObject();
        in.beginObject();
        while(in.hasNext()) {
            String key=name();
            JsonElement value;
            if(position && in.peek()==JsonToken.NUMBER)value=number();
            else if(in.peek()==JsonToken.BOOLEAN)value=in.nextBoolean()?TRUE:FALSE;
            else if(!position && (key.equals("local") || key.equals("world")) && in.peek()==JsonToken.BEGIN_OBJECT)
                value=cell(true);
            else if(in.peek()==JsonToken.STRING)value=strings.computeIfAbsent(in.nextString(),JsonPrimitive::new);
            else value=element.read(in);
            data.add(key,value);
        }
        in.endObject();
        return data;
    }

    private JsonArray trials() throws IOException {
        var rows=new JsonArray();
        in.beginArray();
        while(in.hasNext()) {
            if(in.peek()!=JsonToken.BEGIN_OBJECT) { rows.add(element.read(in)); continue; }
            var trial=new JsonObject();
            in.beginObject();
            while(in.hasNext()) {
                String key=name();
                if((key.equals("samples") || key.equals("setupSamples")) && in.peek()==JsonToken.BEGIN_ARRAY)
                    trial.add(key,samples());
                else if(key.equals("events") && in.peek()==JsonToken.BEGIN_ARRAY)trial.add(key,events());
                else trial.add(key,element.read(in));
            }
            in.endObject();
            rows.add(trial);
        }
        in.endArray();
        return rows;
    }

    private JsonArray events() throws IOException {
        var rows=new JsonArray();
        // Compare adjacent before/after maps across event boundaries as well.
        // Sequence, time, location and the event objects themselves stay distinct.
        var pins=new Pins();
        in.beginArray();
        while(in.hasNext()) {
            if(in.peek()!=JsonToken.BEGIN_OBJECT) { rows.add(element.read(in)); continue; }
            var event=new JsonObject();
            in.beginObject();
            while(in.hasNext()) {
                String key=name();
                event.add(key,switch(key) {
                    case "beforeValues","afterValues" -> pins.read();
                    case "phase","stage","kind","dimension","part","block","port" ->
                            in.peek()==JsonToken.STRING?strings.computeIfAbsent(in.nextString(),JsonPrimitive::new):element.read(in);
                    case "world" -> in.peek()==JsonToken.BEGIN_OBJECT?cell(true):element.read(in);
                    default -> element.read(in);
                });
            }
            in.endObject();
            rows.add(event);
        }
        in.endArray();
        return rows;
    }

    private JsonArray samples() throws IOException {
        var rows=new JsonArray();
        var values=new Pins();
        var contacts=new Pins();
        var drivers=new Pins();
        in.beginArray();
        while(in.hasNext()) {
            if(in.peek()!=JsonToken.BEGIN_OBJECT) { rows.add(element.read(in)); continue; }
            var sample=new JsonObject();
            in.beginObject();
            while(in.hasNext()) {
                String key=name();
                sample.add(key,switch(key) {
                    case "values" -> values.read();
                    case "contacts" -> contacts.read();
                    case "drivers" -> drivers.read();
                    case "phase" -> in.peek()==JsonToken.STRING?
                            strings.computeIfAbsent(in.nextString(),JsonPrimitive::new):element.read(in);
                    default -> element.read(in);
                });
            }
            in.endObject();
            rows.add(sample);
        }
        in.endArray();
        return rows;
    }

    private final class Pins {
        private JsonObject last=new JsonObject();
        private String[] keys=new String[0];
        private JsonElement[] levels=new JsonElement[0];

        private JsonObject prefix(int length) {
            var copy=new JsonObject();
            for(int i=0;i<length;i++)copy.add(keys[i],levels[i]);
            return copy;
        }

        JsonElement read() throws IOException {
            if(in.peek()!=JsonToken.BEGIN_OBJECT)return element.read(in);
            JsonObject changed=null;
            int matched=0;
            in.beginObject();
            while(in.hasNext()) {
                String pin=in.nextName();
                var value=in.peek()==JsonToken.NUMBER?number():element.read(in);
                if(changed==null) {
                    if(matched<keys.length && keys[matched].equals(pin) && levels[matched]==value) {
                        matched++;
                        continue;
                    }
                    changed=prefix(matched);
                }
                changed.add(canonical(pin),value);
            }
            in.endObject();
            if(changed==null && matched==keys.length)return last;
            last=changed==null?prefix(matched):changed;
            keys=last.keySet().toArray(String[]::new);
            levels=last.asMap().values().toArray(JsonElement[]::new);
            return last;
        }
    }
}
