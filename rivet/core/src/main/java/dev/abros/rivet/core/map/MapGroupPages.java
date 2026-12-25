package dev.abros.rivet.core.map;

import com.google.gson.*;
import dev.abros.rivet.core.Json;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** A single request delivers a bounded snapshot without inter-page request throttling. */
public final class MapGroupPages {
    public static final String FEATURE="group-map-pages";
    private static final int PAGE_BYTES=30000;

    public static List<JsonObject> split(JsonObject result){
        var rows=result.getAsJsonArray("territories");
        if(rows.size()>4096)throw new IllegalArgumentException("Too many groups");
        var envelope=new JsonObject();
        for(var field:result.entrySet()){
            String name=field.getKey();
            if(!name.equals("territories") && !name.equals("nextCursor"))envelope.add(name,field.getValue());
        }
        // Reserve the widest page index and flag before filling the array.
        envelope.add("territories",new JsonArray());
        envelope.addProperty("groupPage",Math.max(0,rows.size()-1));
        envelope.addProperty("groupLast",false);
        int available=PAGE_BYTES-Json.GSON.toJson(envelope).getBytes(StandardCharsets.UTF_8).length;
        if(available<0)throw new IllegalArgumentException("Group metadata too large");
        var pages=new ArrayList<JsonObject>();
        var packet=envelope.deepCopy();
        var page=packet.getAsJsonArray("territories");
        int used=0;
        for(var row:rows){
            // Gson pretty-prints two additional levels inside the array.
            // First row adds two newlines and six spaces, later rows a comma, newline and four spaces.
            byte[] encoded=Json.GSON.toJson(row).getBytes(StandardCharsets.UTF_8);
            int bytes=encoded.length;
            for(byte b:encoded)if(b=='\n')bytes+=4;
            if(bytes+8>available)throw new IllegalArgumentException("Territory too large");
            if(used+bytes+6>available){
                packet.addProperty("groupPage",pages.size());
                pages.add(packet);
                packet=envelope.deepCopy();
                page=packet.getAsJsonArray("territories");
                used=0;
            }
            used+=bytes+(page.isEmpty()?8:6);
            page.add(row.deepCopy());
        }
        packet.addProperty("groupPage",pages.size());
        packet.addProperty("groupLast",true);
        pages.add(packet);
        return List.copyOf(pages);
    }
    private MapGroupPages(){}
}
