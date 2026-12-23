package dev.abros.rivet.core;

import java.util.*;

public record StudioStore(PgDatabase db) {
    public static final class ProjectLimit extends IllegalStateException {}
    public record Entry(UUID id, String name, long revision) {}
    public List<Entry> list(UUID owner) throws Exception {
        return list(owner,1);
    }
    public List<Entry> list(UUID owner,int format) throws Exception {
        return list(owner,format,false);
    }
    public List<Entry> list(UUID owner,int format,boolean archived) throws Exception {
        return db.transaction(() -> {
            var out = new ArrayList<Entry>();
            try (var q = db.connection().prepareStatement("SELECT id,name,revision FROM studio_projects WHERE owner=? AND archived=? AND body::jsonb->>'format'=? ORDER BY id LIMIT 32")) {
                q.setObject(1,owner);q.setBoolean(2,archived);q.setString(3,Integer.toString(format));
                try (var rows=q.executeQuery()) {
                    while(rows.next()) out.add(new Entry(rows.getObject(1,UUID.class),rows.getString(2),rows.getLong(3)));
                }
            }
            return List.copyOf(out);
        });
    }
    public StudioProject open(UUID owner,UUID id)throws Exception{
        return StudioProject.decode(read(owner,id));
    }
    public StudioSequence openSequence(UUID owner,UUID id)throws Exception{
        return StudioSequence.decode(read(owner,id));
    }
    private com.google.gson.JsonObject read(UUID owner,UUID id)throws Exception{
        return db.transaction(()->{
            try(var q=db.connection().prepareStatement("SELECT body FROM studio_projects WHERE owner=? AND NOT archived AND id=?")){
                q.setObject(1,owner);
                q.setObject(2,id);
                try(var rows=q.executeQuery()){
                    if(!rows.next())throw new NoSuchElementException();
                    return Json.parse(rows.getString(1),7400);
                }
            }
        });
    }
    public StudioProject save(UUID owner,StudioProject draft)throws Exception{
        if(!owner.equals(draft.owner()))throw new SecurityException();
        var next=StudioProject.decode(draft.version(Math.incrementExact(draft.revision())).json());
        write(owner,next.id(),next.name(),draft.revision(),next.format(),next.json());
        return next;
    }
    public StudioSequence save(UUID owner,StudioSequence draft)throws Exception{
        if(!owner.equals(draft.owner()))throw new SecurityException();
        var next=StudioSequence.decode(draft.version(Math.incrementExact(draft.revision())).json());
        write(owner,next.id(),next.name(),draft.revision(),next.format(),next.storage());
        return next;
    }
    public enum Action { ARCHIVE, RESTORE, DELETE, DELETE_ACTIVE }

    /** Serialize quota checks with creates. A stale confirmation cannot affect a later revision. */
    public void manage(UUID owner,UUID id,long revision,Action action)throws Exception{
        db.transaction(()->{
            db.lock("studio:"+owner);
            boolean archived=action==Action.DELETE || action==Action.RESTORE;
            String where=" WHERE owner=? AND id=? AND revision=? AND archived=? AND body::jsonb->>'format'='2'";
            StudioSequence project;
            try(var q=db.connection().prepareStatement("SELECT body FROM studio_projects"+where+" FOR UPDATE")){
                q.setObject(1,owner);q.setObject(2,id);q.setLong(3,revision);q.setBoolean(4,archived);
                try(var rows=q.executeQuery()){
                    if(!rows.next())throw new ConcurrentModificationException();
                    project=StudioSequence.decode(Json.parse(rows.getString(1),7400));
                }
            }
            boolean delete=action==Action.DELETE || action==Action.DELETE_ACTIVE;
            if(!delete && list(owner,2,!archived).size()>=32)throw new ProjectLimit();
            String sql=delete?"DELETE FROM studio_projects":"UPDATE studio_projects SET archived=?,revision=?,body=?";
            try(var q=db.connection().prepareStatement(sql+where)){
                int i=1;
                if(!delete){
                    var next=project.version(Math.incrementExact(revision));
                    q.setBoolean(i++,!archived);q.setLong(i++,next.revision());q.setString(i++,next.storage().toString());
                }
                q.setObject(i++,owner);q.setObject(i++,id);q.setLong(i++,revision);q.setBoolean(i,archived);
                if(q.executeUpdate()!=1)throw new ConcurrentModificationException();
            }
            return true;
        });
    }

    private void write(UUID owner,UUID id,String name,long revision,int format,com.google.gson.JsonObject data)throws Exception{
        db.transaction(()->{
            db.lock("studio:"+owner);
            boolean create=revision==0;
            String sql=create
                ? "INSERT INTO studio_projects(name,body,id,owner,revision) SELECT ?,?,?,?,1 WHERE (SELECT count(*) FROM studio_projects WHERE owner=? AND NOT archived AND body::jsonb->>'format'=?)<32 ON CONFLICT DO NOTHING"
                : "UPDATE studio_projects SET name=?,body=?,revision=revision+1 WHERE id=? AND owner=? AND NOT archived AND revision=? AND body::jsonb->>'format'=?";
            try(var q=db.connection().prepareStatement(sql)){
                q.setString(1,name);
                q.setString(2,data.toString());
                q.setObject(3,id);
                q.setObject(4,owner);
                if(create){q.setObject(5,owner);q.setString(6,Integer.toString(format));}
                else {q.setLong(5,revision);q.setString(6,Integer.toString(format));}
                if(q.executeUpdate()==1)return true;
            }
            com.google.gson.JsonObject stored;
            try{stored=read(owner,id);}
            catch(NoSuchElementException missing){
                if(create && list(owner,format).size()>=32)throw new ProjectLimit();
                throw new ConcurrentModificationException();
            }
            if(data.equals(stored) || format==2 && StudioSequence.decode(data).equals(StudioSequence.decode(stored)))return true;
            throw new ConcurrentModificationException();
        });
    }
}
