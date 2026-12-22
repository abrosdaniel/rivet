package dev.abros.rivet.client;

import com.google.gson.JsonObject;
import java.util.ArrayDeque;

/** Draft history never rewinds the database revision. Owned by a single open project. */
final class StudioHistory {
    private static final int LIMIT=48;
    private final ArrayDeque<JsonObject> undo=new ArrayDeque<>(), redo=new ArrayDeque<>();
    private JsonObject last;
    private Object field;

    void reset(JsonObject project) {
        undo.clear();redo.clear();field=null;
        last=project.deepCopy();
    }
    void changed(JsonObject project,Object input) {
        if(last==null || !last.get("id").equals(project.get("id"))) {reset(project);return;}
        if(input==null || field!=input) {
            if(undo.size()==LIMIT)undo.removeFirst();
            undo.addLast(last);
        }
        field=input;
        redo.clear();
        last=project.deepCopy();
    }
    boolean available(boolean forward) { return !(forward?redo:undo).isEmpty(); }
    JsonObject restore(JsonObject project,boolean forward) {
        if(!available(forward))return project;
        (forward?undo:redo).addLast(last);
        last=(forward?redo:undo).removeLast();
        var copy=last.deepCopy();
        copy.add("revision",project.get("revision"));
        field=null;
        return copy;
    }
}
