package dev.abros.rivet.core;
import java.nio.charset.StandardCharsets;
import java.util.*;
/** Ordered, checksummed migrations. All pending steps commit together or roll back. */
final class DatabaseMigrations {
 private static final List<String> FILES=List.of("001.sql","002.sql","003.sql","004.sql","005.sql","006.sql","007.sql","008.sql","009.sql","010.sql","011.sql","012.sql","013.sql","014.sql","015.sql","016.sql");
 static void apply(PgDatabase db)throws Exception{
  db.lock("rivet-schema");
  try(var statement=db.connection().createStatement()){
   boolean exists;try(var row=statement.executeQuery("SELECT 1 FROM pg_namespace WHERE nspname='rivet'")){exists=row.next();}if(!exists)statement.execute("CREATE SCHEMA rivet");
   statement.execute("CREATE TABLE IF NOT EXISTS schema_versions(version INTEGER PRIMARY KEY,checksum TEXT NOT NULL,applied TIMESTAMPTZ NOT NULL DEFAULT now())");
   try(var row=statement.executeQuery("SELECT coalesce(max(version),0) FROM schema_versions")){row.next();if(row.getInt(1)>FILES.size())throw new IllegalStateException("Database was created by a newer Rivet version");}
   try(var row=statement.executeQuery("SELECT count(*),coalesce(max(version),0),coalesce(min(version),1) FROM schema_versions")){row.next();if(row.getInt(1)!=row.getInt(2)||row.getInt(3)!=1)throw new IllegalStateException("Non-contiguous Rivet migration history");}
   for(int i=0;i<FILES.size();i++){
    String ddl;try(var input=DatabaseMigrations.class.getResourceAsStream("/rivet/migrations/"+FILES.get(i))){ddl=new String(Objects.requireNonNull(input).readAllBytes(),StandardCharsets.UTF_8);}String hash=Hashes.sha256(ddl.getBytes(StandardCharsets.UTF_8));
    try(var q=db.connection().prepareStatement("SELECT checksum FROM schema_versions WHERE version=?")){q.setInt(1,i+1);try(var row=q.executeQuery()){if(row.next()){if(!hash.equals(row.getString(1)))throw new IllegalStateException("Applied migration was modified: "+FILES.get(i));continue;}}}
    for(String sql:ddl.split(";"))if(!sql.isBlank())statement.execute(sql);
    try(var q=db.connection().prepareStatement("INSERT INTO schema_versions(version,checksum) VALUES(?,?)")){q.setInt(1,i+1);q.setString(2,hash);q.executeUpdate();}
   }
   // Verify applied history against the actual structure, without rewriting existing data.
   for(String projection:List.of("project,part,data FROM studio_project_parts","id,owner,revision,name,body,archived FROM studio_projects","account,secret,pending,pending_until,last_step FROM auth_factors","account,digest FROM auth_backup_codes","id,app,digest,scopes,created,expires,revoked,disabled,used,requests_per_minute,bucket,requests FROM api_keys","id,requests_per_minute,bucket,requests FROM api_apps","id,at,action,app,key_id FROM api_key_audit","id,channel,at,body,recipients FROM chat_history","document,kind,actor,value FROM community_relations","player,about,interests FROM community_profile","id,group_id,kind,body,revision,owner,task_status,task_archived,task_search FROM community_group_items","task_id,code FROM community_task_codes","location,task_id,body FROM community_task_stocks","hash,png FROM skin_images","id,owner,hash,name,slim,position FROM skin_library","owner,active,fallback,slim,source,checked FROM skin_profiles","version,checksum,applied FROM schema_versions","id,section,body,sequence FROM documents","id,name,seen,role FROM people","id,recipient,body,read,expires_at FROM notices","namespace,id,body,sequence FROM records","id,body FROM preferences","name,uuid,type,official,password,generation,blocked FROM auth_accounts","id,name,hash,label,created,used,expires FROM auth_devices","name,hash,expires FROM auth_resets","id,at,actor,action,target FROM auth_audit","name,failures,next FROM auth_failures","actor,id,digest,response,created FROM request_receipts","id,topic,entity,recipient,created,delivered FROM community_events"))try(var ignored=statement.executeQuery("SELECT "+projection+" WHERE FALSE")){}
  }
 }
}
