package dev.abros.rivet.core;

import com.google.gson.*;
import java.util.*;

/** Profile read repository. The caller supplies the transaction and module policy. */
final class PlayerProfiles {
    private final PgDatabase database;
    private final FeatureModules modules;
    PlayerProfiles(PgDatabase database, FeatureModules modules) { this.database=database; this.modules=modules; }

    void fill(JsonArray entries) throws Exception {
        var indexed=new HashMap<String,List<JsonObject>>();
        for(var entry:entries) {
            var row=entry.getAsJsonObject();
            indexed.computeIfAbsent(Json.str(row,"uuid"), key->new ArrayList<>()).add(row);
        }
        if(indexed.isEmpty())return;
        try(var query=database.connection().prepareStatement("SELECT player,about,interests FROM community_profile WHERE player=ANY(?)")) {
            query.setArray(1,database.connection().createArrayOf("text",indexed.keySet().toArray()));
            try(var rows=query.executeQuery()) {
                while(rows.next())for(var row:indexed.get(rows.getString(1))) {
                    row.addProperty("about",rows.getString(2));row.addProperty("interests",rows.getString(3));
                }
            }
        }
    }

    void filter(JsonArray entries,String viewer) throws Exception {
        var settings=new HashMap<String,JsonObject>();
        var shared=new HashSet<String>();var ids=new HashSet<String>();
        for(var entry:entries)ids.add(Json.str(entry.getAsJsonObject(),"uuid"));
        if(ids.isEmpty())return;
        try(var query=database.connection().prepareStatement(
                "SELECT id,body FROM records WHERE namespace='profile-privacy' AND id=ANY(?)")) {
            query.setArray(1,database.connection().createArrayOf("text",ids.toArray()));
            try(var rows=query.executeQuery()) {
                while(rows.next())settings.put(rows.getString(1),Json.parse(rows.getString(2)));
            }
        }
        if(modules.enabled("groups")&&settings.values().stream().anyMatch(prefs->Json.opt(prefs,"mode","public").equals("members"))) {
            try(var query=database.connection().prepareStatement(
                    "SELECT DISTINCT a.actor FROM community_relations a JOIN community_relations b ON a.document=b.document "
                    +"JOIN documents d ON d.id=a.document WHERE a.kind='members' AND b.kind='members' "
                    +"AND a.actor=ANY(?) AND b.actor=? AND d.body->>'status'='open'")) {
                query.setArray(1,database.connection().createArrayOf("text",ids.toArray()));query.setString(2,viewer);
                try(var rows=query.executeQuery()) { while(rows.next())shared.add(rows.getString(1)); }
            }
        }
        for(var entry:entries) {
            var row=entry.getAsJsonObject();String target=Json.str(row,"uuid");
            if(target.equals(viewer))continue;
            var prefs=settings.get(target);String mode=prefs==null?"public":Json.opt(prefs,"mode","public");
            boolean visible=mode.equals("public")||mode.equals("members")&&shared.contains(target);
            if(!visible) { row.remove("about");row.remove("interests"); }
            if(!visible||prefs!=null&&prefs.has("statistics")&&!prefs.get("statistics").getAsBoolean())row.remove("statistics");
        }
    }
}
