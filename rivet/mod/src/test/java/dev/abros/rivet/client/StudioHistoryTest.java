package dev.abros.rivet.client;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StudioHistoryTest {
    @Test void typingCoalescesButServerRevisionNeverRollsBack() {
        var draft=new JsonObject();draft.addProperty("revision",1);draft.addProperty("id","a");draft.addProperty("name","A");
        var history=new StudioHistory();history.reset(draft);
        var field=new Object();
        for(String text:new String[]{"B","BC","BCD"}) {draft.addProperty("name",text);history.changed(draft,field);}
        draft.addProperty("revision",2);
        var first=history.restore(draft,false);
        assertEquals("A",first.get("name").getAsString());
        assertFalse(history.available(false));
        assertEquals(2,first.get("revision").getAsInt());
        var latest=history.restore(first,true);
        assertEquals("BCD",latest.get("name").getAsString());
        assertEquals(2,latest.get("revision").getAsInt());
    }
}
