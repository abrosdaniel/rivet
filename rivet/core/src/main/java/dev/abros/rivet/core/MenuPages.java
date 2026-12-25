package dev.abros.rivet.core;
import com.google.gson.*;
import java.util.*;
/** Shared page merging. Stable first occurrence prevents duplicates at moving cursor boundaries. */
public final class MenuPages {
 public static JsonArray merge(Collection<JsonArray> batches){var out=new JsonArray();var ids=new HashSet<String>();for(var batch:batches)for(var e:batch){if(!e.isJsonObject())throw new IllegalArgumentException("Page entry must be an object");var row=e.getAsJsonObject();String id=row.has("uuid")?Json.str(row,"uuid"):row.has("id")?Json.str(row,"id"):row.toString();if(ids.add(id))out.add(row.deepCopy());}return out;}
 private MenuPages(){}
}
