package dev.abros.rivet.core;

import java.util.*;

public record StudioStore(PgDatabase db,int storageMiB) {
    public StudioStore(PgDatabase db){this(db,256);}
    private static final int PART=16384;
    // Small rows remain readable as before. Large documents use a short header and
    // ordered raw UTF-8 parts so edits do not invalidate a whole compressed stream.
    private record Body(String header,byte[] parts) {
        static Body of(com.google.gson.JsonObject data){
            String json=data.toString();
            byte[] raw=json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if(raw.length<=7400)return new Body(json,new byte[0]);
            if(raw.length>StudioSequence.DOCUMENT_BYTES)throw new IllegalArgumentException();
            var header=new com.google.gson.JsonObject();
            header.add("format",data.get("format"));
            header.addProperty("partBytes",raw.length);
            return new Body(header.toString(),raw);
        }
    }
    private com.google.gson.JsonObject load(UUID id,String header)throws Exception{
        var meta=Json.parse(header,7400);
        if(!meta.has("partBytes"))return meta;
        int n=meta.get("partBytes").getAsInt();
        if(n<1 || n>StudioSequence.DOCUMENT_BYTES)throw new IllegalStateException("Invalid Studio size");
        var raw=java.nio.ByteBuffer.allocate(n);
        try(var q=db.connection().prepareStatement("SELECT part,data FROM studio_project_parts WHERE project=? ORDER BY part")){
            q.setObject(1,id);
            try(var rows=q.executeQuery()){
                int index=0;
                while(rows.next()){
                    if(rows.getInt(1)!=index++)throw new IllegalStateException("Missing Studio part");
                    raw.put(rows.getBytes(2));
                }
            }
        }
        if(raw.hasRemaining())throw new IllegalStateException("Incomplete Studio document");
        return Json.parse(java.nio.charset.StandardCharsets.UTF_8.newDecoder().decode(raw.flip()).toString(),n);
    }
    private void parts(UUID owner,UUID id,Body body)throws Exception{
        byte[] raw=body.parts();
        int count=(raw.length+PART-1)/PART;
        try(var q=db.connection().prepareStatement("DELETE FROM studio_project_parts WHERE project=? AND part>=?")){
            q.setObject(1,id);q.setInt(2,count);q.executeUpdate();
        }
        if(count>0)try(var q=db.connection().prepareStatement("""
                INSERT INTO studio_project_parts(project,part,data) VALUES(?,?,?)
                ON CONFLICT(project,part) DO UPDATE SET data=excluded.data
                WHERE studio_project_parts.data IS DISTINCT FROM excluded.data""")){
            for(int i=0;i<count;i++){
                q.setObject(1,id);q.setInt(2,i);
                q.setBytes(3,Arrays.copyOfRange(raw,i*PART,Math.min((i+1)*PART,raw.length)));q.addBatch();
            }
            q.executeBatch();
        }
        try(var q=db.connection().prepareStatement("""
                SELECT sum(octet_length(body)+coalesce((body::jsonb->>'partBytes')::int,0))
                FROM studio_projects WHERE owner=?""")){
            q.setObject(1,owner);
            try(var rows=q.executeQuery()){
                rows.next();
                if(rows.getLong(1)>storageMiB*1048576L)throw new ProjectLimit();
            }
        }
    }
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
            try (var q = db.connection().prepareStatement("SELECT id,name,revision FROM studio_projects WHERE owner=? AND archived=? AND body::jsonb->>'format'=? ORDER BY id")) {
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
            try(var q=db.connection().prepareStatement("SELECT body FROM studio_projects WHERE owner=? AND NOT archived AND id=? FOR SHARE")){
                q.setObject(1,owner);
                q.setObject(2,id);
                try(var rows=q.executeQuery()){
                    if(!rows.next())throw new NoSuchElementException();
                    return load(id,rows.getString(1));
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
        write(owner,next.id(),next.name(),draft.revision(),next.format(),next.json());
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
                    project=StudioSequence.decode(load(id,rows.getString(1)));
                }
            }
            boolean delete=action==Action.DELETE || action==Action.DELETE_ACTIVE;
            Body body=delete?null:Body.of(project.version(Math.incrementExact(revision)).json());
            String sql=delete?"DELETE FROM studio_projects":"UPDATE studio_projects SET archived=?,revision=?,body=?";
            try(var q=db.connection().prepareStatement(sql+where)){
                int i=1;
                if(!delete){

                    q.setBoolean(i++,!archived);q.setLong(i++,revision+1);q.setString(i++,body.header());
                }
                q.setObject(i++,owner);q.setObject(i++,id);q.setLong(i++,revision);q.setBoolean(i,archived);
                if(q.executeUpdate()!=1)throw new ConcurrentModificationException();
                if(!delete)parts(owner,id,body);
            }
            return true;
        });
    }

    private void write(UUID owner,UUID id,String name,long revision,int format,com.google.gson.JsonObject data)throws Exception{
        db.transaction(()->{
            db.lock("studio:"+owner);
            boolean create=revision==0;
            var body=Body.of(data);
            String sql=create
                ? "INSERT INTO studio_projects(name,body,id,owner,revision) VALUES(?,?,?,?,1) ON CONFLICT DO NOTHING"
                : "UPDATE studio_projects SET name=?,body=?,revision=revision+1 WHERE id=? AND owner=? AND NOT archived AND revision=? AND body::jsonb->>'format'=?";
            try(var q=db.connection().prepareStatement(sql)){
                q.setString(1,name);
                q.setString(2,body.header());
                q.setObject(3,id);
                q.setObject(4,owner);
                if(!create) {q.setLong(5,revision);q.setString(6,Integer.toString(format));}
                if(q.executeUpdate()==1){parts(owner,id,body);return true;}
            }
            com.google.gson.JsonObject stored;
            try{stored=read(owner,id);}
            catch(NoSuchElementException missing){

                throw new ConcurrentModificationException();
            }
            if(data.equals(stored) || format==2 && StudioSequence.decode(data).equals(StudioSequence.decode(stored)))return true;
            throw new ConcurrentModificationException();
        });
    }
}
