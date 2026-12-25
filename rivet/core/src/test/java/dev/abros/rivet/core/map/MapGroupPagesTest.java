package dev.abros.rivet.core.map;

import com.google.gson.*;
import dev.abros.rivet.core.Json;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MapGroupPagesTest {
    private static JsonObject snapshot(){
        var packet=new JsonObject();
        packet.addProperty("request","test");
        packet.addProperty("nextCursor","ignored");
        packet.add("territories",new JsonArray());
        return packet;
    }
    @Test void refusesAnOversizedFinalRowEvenAfterPageBreak(){
        var data=snapshot();
        var rows=data.getAsJsonArray("territories");
        rows.add("first");rows.add("я".repeat(16000));
        assertThrows(IllegalArgumentException.class,()->MapGroupPages.split(data));
    }
    @Test void preservesNestedRowsAndCountsUtf8AndPageMetadata(){
        var data=snapshot();
        var rows=data.getAsJsonArray("territories");
        assertTrue(MapGroupPages.split(data).getFirst().get("groupLast").getAsBoolean());
        for(int i=0;i<1000;i++){
            var row=new JsonObject();row.addProperty("name","Земля "+i+"🚀".repeat(50));
            row.add("points",JsonParser.parseString("[[0,5],[2,4],[25,7]]"));rows.add(row);
        }
        var pages=MapGroupPages.split(data);
        assertTrue(pages.size()>10);
        int index=0;
        for(int i=0;i<pages.size();i++){
            var page=pages.get(i);
            assertTrue(Json.GSON.toJson(page).getBytes(StandardCharsets.UTF_8).length<=30000);
            assertEquals(i,page.get("groupPage").getAsInt());
            assertEquals(i+1==pages.size(),page.get("groupLast").getAsBoolean());
            assertFalse(page.has("nextCursor"));
            for(var row:page.getAsJsonArray("territories"))assertEquals(rows.get(index++),row);
        }
        assertEquals(rows.size(),index);
    }
}
