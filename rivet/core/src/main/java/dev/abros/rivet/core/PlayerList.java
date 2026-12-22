package dev.abros.rivet.core;

import com.google.gson.*;
import java.util.*;

/** Player-list use case over captured online state and server-owned repositories. */
public final class PlayerList {
    public record Query(String name, String cursor, boolean onlineOnly) {
        public Query {
            Objects.requireNonNull(name);Objects.requireNonNull(cursor);
            if(name.length()>32)throw new IllegalArgumentException(Messages.text("rivet.message.error_f7725b9809ed"));
        }
    }
    public record Online(UUID id, String name, String prefix, String suffix) {}

    private final CommunityStore people;
    private final PlayerStatistics statistics;

    public PlayerList(CommunityStore people, PlayerStatistics statistics) {
        this.people=Objects.requireNonNull(people);this.statistics=statistics;
    }

    public JsonObject read(UUID viewer, Query query, List<Online> captured, Map<UUID,Long> liveStatistics) throws Exception {
        var online=new HashMap<String,Online>();
        for(var player:captured)online.put(player.id().toString(),player);
        JsonObject page;
        if(query.onlineOnly()) {
            String scope="online:"+query.name(), after=PlayerCursor.after(query.cursor(),scope);
            String search=query.name().toLowerCase(Locale.ROOT);
            var source=new JsonArray();
            online.entrySet().stream().filter(entry->entry.getKey().compareTo(after)>0
                    &&entry.getValue().name().toLowerCase(Locale.ROOT).contains(search))
                .sorted(Map.Entry.comparingByKey()).limit(21).forEach(entry->{
                    var row=new JsonObject();row.addProperty("uuid",entry.getKey());
                    row.addProperty("name",entry.getValue().name());source.add(row);
                });
            page=PlayerCursor.page(source,scope);
        } else page=people.peopleCursor(query.name(),query.cursor());
        var rows=page.getAsJsonArray("entries");
        var ids=new ArrayList<UUID>();
        for(var entry:rows) {
            var row=entry.getAsJsonObject();String id=Json.str(row,"uuid");
            var presence=online.get(id);row.addProperty("online",presence!=null);
            if(presence!=null&&presence.prefix()!=null) {
                row.addProperty("prefix",presence.prefix());row.addProperty("suffix",presence.suffix());
            }
            ids.add(UUID.fromString(id));
        }
        if(statistics!=null) {
            var values=statistics.read(ids,liveStatistics);
            for(var entry:rows) {
                var row=entry.getAsJsonObject();var value=values.get(UUID.fromString(Json.str(row,"uuid")));
                if(value!=null)row.add("statistics",value);
            }
        }
        people.playerProfiles(rows,viewer.toString());
        return page;
    }
}
