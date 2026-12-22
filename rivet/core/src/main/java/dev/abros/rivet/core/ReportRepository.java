package dev.abros.rivet.core;

import com.google.gson.*;
import java.util.*;

/** Report persistence, administrative queries and bounded retention share the caller's transaction. */
final class ReportRepository {
    static final int CLEANUP_BATCH = 256;
    private static final String EXPIRED = "namespace='reports' AND body->>'status'='resolved'"
            + " AND coalesce((body->>'resolvedAt')::bigint,(body->>'repliedAt')::bigint,(body->>'createdAt')::bigint)<?";
    private final PgDatabase database;
    ReportRepository(PgDatabase database) { this.database = database; }

    /** Called only by server-side use cases; incoming JSON never chooses this timestamp. */
    static void state(JsonObject report, String state, long now, boolean replied) {
        if (state.equals("resolved")) {
            if (replied || !Json.opt(report,"status","").equals("resolved") || !report.has("resolvedAt"))
                report.addProperty("resolvedAt",now);
        } else report.remove("resolvedAt");
        report.addProperty("status",state);
    }

    void put(String id, JsonObject body) throws Exception {
        database.communityTransaction(() -> {
            try(var query=database.connection().prepareStatement("INSERT INTO records(namespace,id,body) VALUES('reports',?,?::jsonb) ON CONFLICT(namespace,id) DO UPDATE SET body=excluded.body")) {
                query.setString(1,id);query.setString(2,body.toString());query.executeUpdate();
            }
            changed(Set.of(Json.opt(body,"uuid","")));return null;
        });
    }

    void delete(String id) throws Exception {
        database.communityTransaction(() -> {
            try(var query=database.connection().prepareStatement("DELETE FROM records WHERE namespace='reports' AND id=? RETURNING body->>'uuid'")) {
                query.setString(1,id);
                try(var rows=query.executeQuery()) { if(rows.next())changed(Collections.singleton(rows.getString(1))); }
            }
            return null;
        });
    }

    long expired(long cutoff) throws Exception {
        try(var query=database.connection().prepareStatement("SELECT count(*) FROM records WHERE "+EXPIRED)) {
            query.setLong(1,cutoff);try(var rows=query.executeQuery()){rows.next();return rows.getLong(1);}
        }
    }

    /** Bounded mutations, not query duration. Locked/reopened rows and backlogs converge on later hourly passes. */
    int prune(long cutoff) throws Exception {
        return database.communityTransaction(() -> {
            var owners=new HashSet<String>();int deleted=0;
            try(var query=database.connection().prepareStatement("WITH expired AS (SELECT namespace,id FROM records WHERE "+EXPIRED
                    +" ORDER BY sequence LIMIT 256 FOR UPDATE SKIP LOCKED) DELETE FROM records r USING expired e WHERE r.namespace=e.namespace AND r.id=e.id RETURNING r.body->>'uuid'")) {
                query.setLong(1,cutoff);
                try(var rows=query.executeQuery()){while(rows.next()){deleted++;owners.add(rows.getString(1));}}
            }
            if(deleted>0)changed(owners);
            return deleted;
        });
    }

    private void changed(Set<String> owners) throws Exception {
        database.communityChanged(PgDatabase.ChangeScope.OTHER);
        // Staff delivery checks current permission; personal rereads retain their UUID audience.
        // No report identity, author, text, classification or revision enters these hints.
        ChangeOutbox.add(database,"reports","","");
        for(String owner:owners)if(owner!=null&&!owner.isBlank())ChangeOutbox.add(database,"myReports","",owner);
    }
 JsonObject queue(String actor,String filter,String query,String token)throws Exception{return database.communityTransaction(()->{
  if(!Set.of("all","new","mine","waiting","resolved","unassigned","high").contains(filter)||query.length()>100)throw new IllegalArgumentException(dev.abros.rivet.core.Messages.text("rivet.core.invalid_filter_77b96ae0"));
  String scope="reports:"+actor+":"+filter+":"+query;long before=Long.MAX_VALUE,ceiling=Long.MAX_VALUE;if(!token.isEmpty()){var c=CommunityCursor.decode(token,scope);before=c.sequence();ceiling=c.ceiling();}
  var rows=new JsonArray();long last=0;var out=new JsonObject();out.addProperty("nextCursor","");
  String predicate=switch(filter){case "new"->"body->>'status'='open' AND coalesce(body->>'assigned','')='' AND coalesce(body->>'reply','')=''";case "mine"->"body->>'assigned'=? AND body->>'status'<>'resolved'";case "waiting"->"body->>'status'='waiting'";case "resolved"->"body->>'status'='resolved'";case "unassigned"->"coalesce(body->>'assigned','')='' AND body->>'status'<>'resolved'";case "high"->"body->>'priority'='high' AND body->>'status'<>'resolved'";default->"TRUE";};
  try(var q=database.connection().prepareStatement("SELECT body,sequence FROM records WHERE namespace='reports' AND sequence<? AND sequence<=? AND ("+predicate+") AND strpos(lower(coalesce(body->>'player','')||' '||coalesce(body->>'message','')),lower(?))>0 ORDER BY sequence DESC LIMIT 11")){
   int n=1;q.setLong(n++,before);q.setLong(n++,ceiling);if(filter.equals("mine"))q.setString(n++,actor);q.setString(n,query);try(var rs=q.executeQuery()){while(rs.next()){if(rows.size()==10){out.addProperty("nextCursor",new CommunityCursor(last,0,ceiling,scope).encode());break;}var row=Json.parse(rs.getString(1));last=rs.getLong(2);if(rows.isEmpty()&&ceiling==Long.MAX_VALUE)ceiling=last;rows.add(row);}}
  }out.add("entries",rows);return out;
 });}
 JsonObject dashboard()throws Exception{return database.communityTransaction(()->{var result=new JsonObject();try(var q=database.connection().createStatement();var rs=q.executeQuery("SELECT count(*) FILTER(WHERE body->>'status'<>'resolved'),count(*) FILTER(WHERE body->>'status'<>'resolved' AND coalesce(body->>'assigned','')=''),count(*) FILTER(WHERE body->>'status'<>'resolved' AND body->>'priority'='high') FROM records WHERE namespace='reports'")){rs.next();result.addProperty("openReports",rs.getLong(1));result.addProperty("unassignedReports",rs.getLong(2));result.addProperty("highReports",rs.getLong(3));}var attention=new JsonArray();try(var q=database.connection().createStatement();var rs=q.executeQuery("SELECT body FROM records WHERE namespace='reports' AND body->>'status'<>'resolved' ORDER BY (body->>'priority'='high') DESC NULLS LAST,(coalesce(body->>'assigned','')='') DESC,(body->>'createdAt')::bigint ASC,id ASC LIMIT 6")){while(rs.next()){var item=JsonParser.parseString(rs.getString(1)).getAsJsonObject();String why=Json.opt(item,"priority","normal").equals("high")?Messages.text("rivet.ui.high_priority_9ad02c50"):Messages.text("rivet.ui.awaiting_response_dacc6a50");if(Json.opt(item,"assigned","").isBlank())why+=Messages.text("rivet.core.unassigned_aaf650ae");item.addProperty("attentionReason",why);attention.add(item);}}result.add("attentionReports",attention);return result;});}
}
