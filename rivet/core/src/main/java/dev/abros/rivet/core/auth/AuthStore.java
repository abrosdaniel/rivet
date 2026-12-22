package dev.abros.rivet.core.auth;

import com.google.gson.*;
import dev.abros.rivet.core.PgDatabase;
import java.nio.file.*;
import java.sql.*;
import java.util.*;

/** Server-wide identity store. All credential revocations and password changes are atomic. */
public final class AuthStore implements AutoCloseable {
    private final PgDatabase database;
    private final AuthFactors factors;
    private volatile java.util.function.Predicate<Account> factorRequired=a->false;
    public AuthStore requireSecondFactor(java.util.function.Predicate<Account> policy){factorRequired=Objects.requireNonNull(policy);return this;}
    public boolean factorRequired(String name)throws Exception{return run(name,()->{var a=account(name);return a!=null&&factorRequired.test(a);});}
    // Unknown accounts still execute the real fixed-cost verifier; no account is
    // ever authenticated from this synthetic value, even if its digest matched.
    private static final String DUMMY_PASSWORD=Base64.getEncoder().encodeToString(new byte[16])+":"+Base64.getEncoder().encodeToString(new byte[32]);
    private final PasswordCodec passwords;
    public record Account(String name,String uuid,String type,String official,long generation,boolean blocked) {}
    public record Device(String id,String token) {}
    private final int minimumPasswordLength;
    public AuthStore(PgDatabase database){this(database,6);}
    public AuthStore(PgDatabase database,int minimumPasswordLength){this(database,minimumPasswordLength,null);}
    public AuthStore(PgDatabase database,int minimumPasswordLength,AuthFactorVault vault){this(database,minimumPasswordLength,vault,PasswordCodec.ARGON2);}
    AuthStore(PgDatabase database,int minimumPasswordLength,AuthFactorVault vault,PasswordCodec passwords){if(minimumPasswordLength<6||minimumPasswordLength>128)throw new IllegalArgumentException("Invalid minimum password length");this.database=database;this.minimumPasswordLength=minimumPasswordLength;this.factors=new AuthFactors(database,vault);this.passwords=Objects.requireNonNull(passwords);}
    public int minimumPasswordLength(){return minimumPasswordLength;}
    private Connection connection(){return database.connection();}
    private static final class RejectedCredential extends IllegalArgumentException {
        final String name;final long now;
        RejectedCredential(String name,long now,String message){super(message);this.name=name;this.now=now;}
    }
    private <T>T run(String name,PgDatabase.Work<T> work)throws Exception{
        try{return database.transaction(()->{database.lock("auth:"+name.toLowerCase(Locale.ROOT));return work.run();});}
        catch(RejectedCredential ex){if(database.inTransaction())throw ex;failure(ex.name,ex.now);throw new IllegalArgumentException(ex.getMessage());}
    }
    public static boolean validName(String name){return name!=null&&name.matches("[A-Za-z0-9_]{1,16}");}
    public static String name(String name){if(!validName(name))throw new IllegalArgumentException("Invalid player name");return name;}
    private int update(String sql,Object...args)throws Exception{try(var s=connection().prepareStatement(sql)){bind(s,args);return s.executeUpdate();}}
    private static void bind(PreparedStatement s,Object...args)throws Exception{for(int i=0;i<args.length;i++)s.setObject(i+1,args[i]);}
    public Account account(String name)throws Exception{return run(name,()->{
        try(var s=connection().prepareStatement("SELECT name,uuid,type,official,generation,blocked FROM auth_accounts WHERE lower(name)=lower(?)")){s.setString(1,name);try(var r=s.executeQuery()){return r.next()?new Account(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getLong(5),r.getBoolean(6)):null;}}
    });}
    private String password(String name)throws Exception{try(var s=connection().prepareStatement("SELECT password FROM auth_accounts WHERE lower(name)=lower(?)")){s.setString(1,name);try(var r=s.executeQuery()){return r.next()?r.getString(1):null;}}}
    private interface Work<T>{T run()throws Exception;}
    private <T>T atomic(Work<T> work)throws Exception{return work.run();}
    private void audit(String actor,String action,String target,long now)throws Exception{update("INSERT INTO auth_audit(at,actor,action,target) VALUES(?,?,?,?)",now,actor,action,target);update("DELETE FROM auth_audit WHERE id NOT IN (SELECT id FROM auth_audit ORDER BY id DESC LIMIT 10000)");}
    private static void identity(Account a,String uuid){if(a!=null&&!a.uuid.equals(uuid))throw new IllegalArgumentException(dev.abros.rivet.core.Messages.text("rivet.core.account_uuid_changed_contact_the_server_1b39819b"));}
    public void reserve(String name,String uuid)throws Exception{run(name,()->{name(name);var a=account(name);if(a==null)update("INSERT INTO auth_accounts(name,uuid,type) VALUES(?,?,'reserved')",name,uuid);return null;});}
    public Account register(String name,String uuid,char[] password,long now)throws Exception {
        outsideTransaction(); name(name);
        run(name,()->{registrationAvailable(name);return null;});
        String hash=encode(password);
        return run(name,()->{
            notInterrupted();registrationAvailable(name);
            update("INSERT INTO auth_accounts(name,uuid,type,password) VALUES(?,?,'local',?)",name,uuid,hash);
            audit(name,"register",name,now);return account(name);
        });
    }
    private void registrationAvailable(String name)throws Exception {
        if(account(name)!=null)throw new IllegalArgumentException(dev.abros.rivet.core.Messages.text("rivet.core.sign_in_is_already_configured_for_e7f9eaf1"));
    }
    /** Official proof authenticates only an already linked local account. */
    public Account official(String name,String uuid,String official,long now)throws Exception{return official(name,uuid,official,"",now);}
    public Account official(String name,String uuid,String official,String code,long now)throws Exception{return official(name,uuid,official,code,now,null);}
    /** Capture before starting an asynchronous external proof; this snapshot is not authorization. */
    public Account captureOfficial(String name,String uuid,long now)throws Exception{return run(name,()->{
        checkRate(name,now);var a=account(name);identity(a,uuid);
        if(a==null||a.blocked||!a.type.equals("local"))throw new IllegalArgumentException(dev.abros.rivet.core.Messages.text("rivet.core.access_revoked_sign_in_again_b2d0179e"));
        return a;
    });}
    /** Reject a result whose account changed while its external proof was in flight. */
    public Account officialAfterProof(String name,String uuid,String official,String code,long now,Account captured)throws Exception{
        return official(name,uuid,official,code,now,Objects.requireNonNull(captured));
    }
    private Account official(String name,String uuid,String official,String code,long now,Account captured)throws Exception{return run(name,()->{
        checkRate(name,now);var a=account(name);identity(a,uuid);
        currentOfficial(a,captured);
        if(a==null||a.blocked||!a.type.equals("local")||a.official==null||!a.official.equals(official))
            throw new RejectedCredential(name,now,dev.abros.rivet.core.Messages.text("rivet.core.this_minecraft_account_is_not_linked_595d8d6d"));
        factor(a,code,now);update("DELETE FROM auth_failures WHERE lower(name)=lower(?)",name);audit(name,"official-login",name,now);return a;
    });}
    public Account linkOfficial(String name,String uuid,String official,char[] password,long now)throws Exception{return linkOfficial(name,uuid,official,password,"",now);}
    public Account linkOfficial(String name,String uuid,String official,char[] password,String code,long now)throws Exception{return linkOfficial(name,uuid,official,password,code,now,null);}
    public Account linkOfficialAfterProof(String name,String uuid,String official,char[] password,String code,long now,Account captured)throws Exception{
        return linkOfficial(name,uuid,official,password,code,now,Objects.requireNonNull(captured));
    }
    private Account linkOfficial(String name,String uuid,String official,char[] password,String code,long now,Account captured)throws Exception{return passwordAction(name,uuid,password,now,a->{
        currentOfficial(a,captured);
        finishLogin(a,code,now);String id=UUID.fromString(official).toString();
        database.lock("official:"+id);
        if(a.official!=null)throw new IllegalArgumentException(dev.abros.rivet.core.Messages.text("rivet.core.unlink_your_current_minecraft_account_first_a6c155d2"));
        try(var q=connection().prepareStatement("SELECT 1 FROM auth_accounts WHERE official=?")){q.setString(1,id);try(var rs=q.executeQuery()){if(rs.next())throw new IllegalArgumentException(dev.abros.rivet.core.Messages.text("rivet.core.this_minecraft_account_is_already_linked_266af040"));}}
        update("UPDATE auth_accounts SET official=?,generation=generation+1 WHERE lower(name)=lower(?)",id,a.name);
        revokeCredentials(a.name);audit(a.name,"official-linked",id,now);return account(a.name);
    });}
    private static void currentOfficial(Account current,Account captured){
        if(captured!=null&&!captured.equals(current))throw new IllegalArgumentException(dev.abros.rivet.core.Messages.text("rivet.core.access_revoked_sign_in_again_b2d0179e"));
    }
    public Account unlinkOfficial(String name,String uuid,char[] password,long now)throws Exception{return unlinkOfficial(name,uuid,password,"",now);}
    public Account unlinkOfficial(String name,String uuid,char[] password,String code,long now)throws Exception{return passwordAction(name,uuid,password,now,a->{
        finishLogin(a,code,now);if(a.official==null)throw new IllegalArgumentException(dev.abros.rivet.core.Messages.text("rivet.core.minecraft_account_not_linked_2af15e4a"));
        update("UPDATE auth_accounts SET official=NULL,generation=generation+1 WHERE lower(name)=lower(?)",a.name);
        revokeCredentials(a.name);audit(a.name,"official-unlinked",a.name,now);return account(a.name);
    });}
    /** Rename the identity, never its UUID. Callers must exclude active game logins. */
    public Account rename(String actor,String oldName,String newName,String expectedUuid,long now)throws Exception{
        if(!validName(oldName)||!validName(newName))throw renameError("invalid");
        if(database.inTransaction())throw new IllegalStateException("Rename requires its own transaction");
        return database.transaction(()->{
            // Same order for concurrent A→B / B→A and ordinary name-scoped auth operations.
            var keys=new TreeSet<String>();keys.add(oldName.toLowerCase(Locale.ROOT));keys.add(newName.toLowerCase(Locale.ROOT));
            for(String key:keys)database.lock("auth:"+key);
            var previous=account(oldName);
            if(previous==null)throw renameError("missing");
            if(!previous.uuid().equals(expectedUuid))throw renameError("changed");
            if(previous.name().equals(newName))throw renameError("same");
            var occupied=account(newName);
            if(occupied!=null&&!occupied.uuid().equals(previous.uuid()))throw renameError("occupied");
            database.lock("person:"+previous.uuid());
            try(var q=connection().prepareStatement("SELECT 1 FROM people WHERE lower(name)=lower(?) AND id<>?")){
                bind(q,newName,previous.uuid());try(var rows=q.executeQuery()){if(rows.next())throw renameError("occupied");}
            }
            try(var q=connection().prepareStatement("SELECT 1 FROM records WHERE namespace='auth-rename' AND id=?")){
                bind(q,previous.uuid());try(var rows=q.executeQuery()){if(rows.next())throw renameError("busy");}
            }
            revokeCredentials(previous.name());
            update("DELETE FROM auth_failures WHERE lower(name)=lower(?) OR lower(name)=lower(?)",oldName,newName);
            update("UPDATE auth_accounts SET name=?,generation=generation+1 WHERE uuid=?",newName,previous.uuid());
            update("UPDATE people SET name=? WHERE id=?",newName,previous.uuid());
            audit(actor,"rename",previous.name()+" -> "+newName+" ["+previous.uuid()+"]",now);
            var recovery=new JsonObject();recovery.addProperty("oldName",previous.name());recovery.addProperty("newName",newName);
            update("INSERT INTO records(namespace,id,body) VALUES('auth-rename',?,?::jsonb)",previous.uuid(),recovery.toString());
            database.communityChanged();
            return account(newName);
        });
    }
    public record Rename(String uuid,String oldName,String newName){}
    public List<Rename> pendingRenames()throws Exception{return database.transaction(()->{
        var result=new ArrayList<Rename>();try(var q=connection().createStatement();var rows=q.executeQuery("SELECT id,body FROM records WHERE namespace='auth-rename' ORDER BY id")){
            while(rows.next()){var body=dev.abros.rivet.core.Json.parse(rows.getString(2));result.add(new Rename(rows.getString(1),body.get("oldName").getAsString(),body.get("newName").getAsString()));}
        }return List.copyOf(result);
    });}
    public void finishRename(Rename rename)throws Exception{database.transaction(()->{
        update("DELETE FROM records WHERE namespace='auth-rename' AND id=? AND body->>'oldName'=? AND body->>'newName'=?",rename.uuid(),rename.oldName(),rename.newName());return null;
    });}
    private static IllegalArgumentException renameError(String code){return new IllegalArgumentException(dev.abros.rivet.core.Messages.text("rivet.auth.rename."+code));}
    public record Profile(String name,UUID uuid,UUID official){public Profile(String name,UUID uuid){this(name,uuid,null);}}
    public java.util.List<Profile> profiles()throws Exception{return database.transaction(()->{
        var result=new java.util.ArrayList<Profile>();try(var q=connection().createStatement();var rs=q.executeQuery("SELECT name,uuid,official FROM auth_accounts")){while(rs.next())result.add(new Profile(rs.getString(1),UUID.fromString(rs.getString(2)),rs.getString(3)==null?null:UUID.fromString(rs.getString(3))));}return java.util.List.copyOf(result);
    });}
    public void checkRate(String name,long now)throws Exception{run(name,()->{
        try(var s=connection().prepareStatement("SELECT next FROM auth_failures WHERE lower(name)=lower(?)")){s.setString(1,name);try(var r=s.executeQuery()){if(r.next()&&now<r.getLong(1))throw new IllegalArgumentException(dev.abros.rivet.core.Messages.text("rivet.core.too_many_attempts_wait_before_signing_a555719e"));}}
    return null;});}
    public void failure(String name,long now)throws Exception{database.transaction(()->{database.lock("auth:"+name.toLowerCase(Locale.ROOT));
        update("DELETE FROM auth_failures WHERE next<?",now-86400000);
        update("DELETE FROM auth_failures WHERE name NOT IN (SELECT name FROM auth_failures ORDER BY next DESC LIMIT 10000)");
        update("INSERT INTO auth_failures VALUES(?,1,?) ON CONFLICT(name) DO UPDATE SET failures=least(auth_failures.failures+1,8),next=?+least(60000,1000*(1 << auth_failures.failures))",name.toLowerCase(Locale.ROOT),now+1000,now);
    return null;});}
    public Account login(String name,String uuid,char[] pass,long now)throws Exception{return login(name,uuid,pass,"",now);}
    public Account login(String name,String uuid,char[] pass,String code,long now)throws Exception {
        return passwordAction(name,uuid,pass,now,a->{finishLogin(a,code,now);return a;});
    }
    private record Credential(Account account,String hash) {
        @Override public String toString(){return "Credential[redacted]";}
    }
    private record Proof(Credential credential,boolean valid) {
        @Override public String toString(){return "Proof[redacted]";}
    }
    private interface AuthenticatedWork<T>{T run(Account account)throws Exception;}
    private void outsideTransaction(){if(database.inTransaction())throw new IllegalStateException("Password work requires its own transaction boundary");}
    private static void notInterrupted(){if(Thread.currentThread().isInterrupted())throw new AuthPasswordBudget.Busy();}
    private String encode(char[] password){outsideTransaction();notInterrupted();String hash=passwords.encode(password,minimumPasswordLength);notInterrupted();return hash;}
    private Proof proof(String name,char[] pass,long now)throws Exception {
        outsideTransaction();notInterrupted();
        var captured=run(name,()->{checkRate(name,now);return new Credential(account(name),password(name));});
        boolean valid=passwords.verify(pass,captured.hash()==null?DUMMY_PASSWORD:captured.hash());
        notInterrupted();return new Proof(captured,valid);
    }
    private Account primary(String name,String uuid,Proof proof,long now)throws Exception {
        notInterrupted();checkRate(name,now);
        var a=account(name);String hash=password(name);
        // Password, UUID, block, rename, linked identity and generation all belong
        // to the captured credential. Never authenticate a replacement account.
        if(!Objects.equals(a,proof.credential().account())||!Objects.equals(hash,proof.credential().hash()))
            throw new IllegalArgumentException(dev.abros.rivet.core.Messages.text("rivet.core.access_revoked_sign_in_again_b2d0179e"));
        if(!proof.valid()||a==null||a.blocked||!a.type.equals("local"))
            throw new RejectedCredential(name,now,dev.abros.rivet.core.Messages.text("rivet.core.could_not_sign_in_check_your_e6c00cb7"));
        identity(a,uuid);return a;
    }
    private <T>T passwordAction(String name,String uuid,char[] pass,long now,AuthenticatedWork<T> work)throws Exception {
        var checked=proof(name,pass,now);
        return run(name,()->work.run(primary(name,uuid,checked,now)));
    }
    private void finishLogin(Account account,String code,long now)throws Exception {
        factor(account,code,now);update("DELETE FROM auth_failures WHERE lower(name)=lower(?)",account.name());
    }
    /** External login resolves the canonical UUID internally, never from an application's input. */
    public Account apiLogin(String supplied,char[] pass,long now)throws Exception{return apiLogin(supplied,pass,"",now);}
    public Account apiLogin(String supplied,char[] pass,String code,long now)throws Exception{
        String name=name(supplied);
        var checked=proof(name,pass,now);var captured=checked.credential().account();
        return run(name,()->{var result=primary(name,captured==null?"":captured.uuid(),checked,now);finishLogin(result,code,now);audit("api","api-password-login",result.name(),now);return result;});
    }
    public boolean factorPolicySatisfied(String name)throws Exception{return run(name,()->{var a=account(name);return a!=null&&(!factorRequired.test(a)||factors.enabled(a.uuid()));});}
    public boolean secondFactor(String name)throws Exception{return run(name,()->{var a=account(name);return a!=null&&factors.enabled(a.uuid());});}
    private void factor(Account account,String code,long now)throws Exception{if(factorRequired.test(account)&&!factors.enabled(account.uuid()))throw new IllegalArgumentException(dev.abros.rivet.core.Messages.text("rivet.auth.factor.required"));if(!factors.verify(account.uuid(),code,now))throw new RejectedCredential(account.name(),now,dev.abros.rivet.core.Messages.text("rivet.auth.factor.invalid"));}
    public String beginFactor(String name,String uuid,char[] password,long now)throws Exception{return passwordAction(name,uuid,password,now,a->factors.begin(a.uuid(),now));}
    public List<String> confirmFactor(String name,String uuid,char[] password,String code,long now)throws Exception{return passwordAction(name,uuid,password,now,a->{
        var codes=factors.confirm(a.uuid(),code,now);if(codes==null)throw new RejectedCredential(name,now,dev.abros.rivet.core.Messages.text("rivet.auth.factor.invalid"));factorChanged(a,"factor-enabled",now);return codes;
    });}
    public List<String> renewBackupCodes(String name,String uuid,char[] password,String code,long now)throws Exception{return passwordAction(name,uuid,password,now,a->{
        finishLogin(a,code,now);if(!factors.enabled(a.uuid()))throw new IllegalArgumentException(dev.abros.rivet.core.Messages.text("rivet.auth.factor.disabled"));var codes=factors.backupCodes(a.uuid());factorChanged(a,"factor-codes-renewed",now);return codes;
    });}
    public void removeFactor(String name,String uuid,char[] password,String code,long now)throws Exception{passwordAction(name,uuid,password,now,a->{finishLogin(a,code,now);if(factorRequired.test(a))throw new IllegalArgumentException(dev.abros.rivet.core.Messages.text("rivet.auth.factor.required"));factors.remove(a.uuid());factorChanged(a,"factor-disabled",now);return null;});}
    /** Host recovery only; the caller must restrict this operation to the physical server console. */
    public void resetFactor(String actor,String name,long now)throws Exception{run(name,()->{var a=account(name);if(a==null)throw new IllegalArgumentException(dev.abros.rivet.core.Messages.text("rivet.core.account_not_found_45c12c65"));factors.remove(a.uuid());update("UPDATE auth_accounts SET generation=generation+1 WHERE uuid=?",a.uuid());revokeCredentials(a.name());audit(actor,"factor-reset",a.name(),now);return null;});}
    private void factorChanged(Account a,String action,long now)throws Exception{update("UPDATE auth_accounts SET generation=generation+1 WHERE uuid=?",a.uuid());revokeCredentials(a.name());update("DELETE FROM auth_failures WHERE lower(name)=lower(?)",a.name());audit(a.name(),action,a.name(),now);}
    public String invite(String actor,String name,long now)throws Exception{return run(name,()->{
        var a=account(name);if(a==null||a.blocked)throw new IllegalArgumentException(dev.abros.rivet.core.Messages.text("rivet.core.invitations_are_only_available_for_local_5ef7eb06"));
        String token=AuthSecrets.token();return atomic(()->{update("INSERT INTO auth_resets VALUES(?,?,?) ON CONFLICT(name) DO UPDATE SET hash=excluded.hash,expires=excluded.expires",a.name,AuthSecrets.digest(token),now+900000);audit(actor,"reset-invitation",a.name,now);return token;});
    });}
    public void reset(String name,String uuid,String token,char[] pass,long now)throws Exception {
        outsideTransaction();var captured=run(name,()->resetAccount(name,uuid,token,now));
        String hash=encode(pass);
        run(name,()->{
            notInterrupted();var a=resetAccount(name,uuid,token,now);
            if(!captured.equals(a))throw new IllegalArgumentException(dev.abros.rivet.core.Messages.text("rivet.core.access_revoked_sign_in_again_b2d0179e"));
            update("UPDATE auth_accounts SET password=?,type='local',official=NULL,generation=generation+1 WHERE lower(name)=lower(?)",hash,a.name);
            revokeCredentials(a.name);update("DELETE FROM auth_failures WHERE lower(name)=lower(?)",a.name);audit(a.name,"password-reset",a.name,now);return null;
        });
    }
    private Account resetAccount(String name,String uuid,String token,long now)throws Exception {
        checkRate(name,now);var a=account(name);identity(a,uuid);boolean match=false;
        if(token.length()<=128)try(var s=connection().prepareStatement("SELECT hash,expires FROM auth_resets WHERE lower(name)=lower(?)")){s.setString(1,a==null?name:a.name);try(var r=s.executeQuery()){match=r.next()&&r.getLong(2)>now&&MessageEqual(r.getString(1),AuthSecrets.digest(token));}}
        if(!match||a==null||a.blocked){throw new RejectedCredential(name,now,dev.abros.rivet.core.Messages.text("rivet.core.invitation_invalid_or_expired_65b74806"));}
        return a;
    }
    private static boolean MessageEqual(String a,String b){return java.security.MessageDigest.isEqual(a.getBytes(java.nio.charset.StandardCharsets.US_ASCII),b.getBytes(java.nio.charset.StandardCharsets.US_ASCII));}
    private void revokeCredentials(String name)throws Exception{update("DELETE FROM auth_devices WHERE lower(name)=lower(?)",name);update("DELETE FROM auth_resets WHERE lower(name)=lower(?)",name);}
    public void change(String name,String uuid,char[] oldPass,char[] newPass,long now)throws Exception{change(name,uuid,oldPass,newPass,"",now);}
    public void change(String name,String uuid,char[] oldPass,char[] newPass,String code,long now)throws Exception {
        var checked=proof(name,oldPass,now);
        // Reject a bad primary credential before spending a second KDF invocation.
        run(name,()->primary(name,uuid,checked,now));
        String hash=encode(newPass);
        run(name,()->{
            var a=primary(name,uuid,checked,now);finishLogin(a,code,now);
            update("UPDATE auth_accounts SET password=?,generation=generation+1 WHERE lower(name)=lower(?)",hash,a.name);
            revokeCredentials(a.name);audit(a.name,"password-change",a.name,now);return null;
        });
    }
    public Device remember(String name,String label,long now)throws Exception{return run(name,()->{
        var a=account(name);if(a==null||a.blocked||!a.type.equals("local"))throw new IllegalArgumentException("Unavailable");
        if(label.isBlank()||label.length()>48)throw new IllegalArgumentException(dev.abros.rivet.core.Messages.text("rivet.core.device_name_1_48_characters_62ad8b06"));
        String id=UUID.randomUUID().toString(),token=AuthSecrets.token();return atomic(()->{update("DELETE FROM auth_devices WHERE expires<=?",now);update("INSERT INTO auth_devices VALUES(?,?,?,?,?,?,?)",id,a.name,AuthSecrets.digest(token),label,now,now,now+30L*86400000);update("DELETE FROM auth_devices WHERE lower(name)=lower(?) AND id NOT IN (SELECT id FROM auth_devices WHERE lower(name)=lower(?) ORDER BY created DESC LIMIT 10)",a.name,a.name);audit(a.name,"device-added",id,now);return new Device(id,token);});
    });}
    public Account deviceLogin(String name,String uuid,String token,long now)throws Exception{return deviceLogin(name,uuid,token,"",now);}
    public Account deviceLogin(String name,String uuid,String token,String code,long now)throws Exception{return run(name,()->{
        checkRate(name,now);var a=account(name);identity(a,uuid);
        if(token.length()>128||a==null||a.blocked||!a.type.equals("local")||update("UPDATE auth_devices SET used=? WHERE lower(name)=lower(?) AND hash=? AND expires>?",now,a.name,AuthSecrets.digest(token),now)==0){throw new RejectedCredential(name,now,dev.abros.rivet.core.Messages.text("rivet.core.device_is_no_longer_authorized_enter_f3ec6f0f"));}factor(a,code,now);update("DELETE FROM auth_failures WHERE lower(name)=lower(?)",name);return a;
    });}
    public JsonArray devices(String name,long now)throws Exception{return run(name,()->{var out=new JsonArray();try(var s=connection().prepareStatement("SELECT id,label,created,used,expires FROM auth_devices WHERE lower(name)=lower(?) AND expires>? ORDER BY used DESC")){bind(s,name,now);try(var r=s.executeQuery()){while(r.next()){var j=new JsonObject();j.addProperty("id",r.getString(1));j.addProperty("label",r.getString(2));j.addProperty("created",r.getLong(3));j.addProperty("used",r.getLong(4));j.addProperty("expires",r.getLong(5));out.add(j);}}}return out;});}
    public void revoke(String name,String device,long now)throws Exception{run(name,()->{atomic(()->{if(device.equals("all")){update("DELETE FROM auth_devices WHERE lower(name)=lower(?)",name);update("UPDATE auth_accounts SET generation=generation+1 WHERE lower(name)=lower(?)",name);}else if(update("DELETE FROM auth_devices WHERE lower(name)=lower(?) AND id=?",name,device)!=1)throw new IllegalArgumentException(dev.abros.rivet.core.Messages.text("rivet.core.device_not_found_d5aa2c85"));audit(name,"device-revoked",device,now);return null;});return null;});}
    public boolean hasDevice(String name,String device,long now)throws Exception{return run(name,()->{try(var s=connection().prepareStatement("SELECT 1 FROM auth_devices WHERE lower(name)=lower(?) AND id=? AND expires>?")){bind(s,name,device,now);try(var r=s.executeQuery()){return r.next();}}});}
    public String deviceId(String name,String token)throws Exception{return run(name,()->{try(var s=connection().prepareStatement("SELECT id FROM auth_devices WHERE lower(name)=lower(?) AND hash=?")){bind(s,name,AuthSecrets.digest(token));try(var r=s.executeQuery()){return r.next()?r.getString(1):"";}}});}
    public void block(String actor,String name,boolean blocked,long now)throws Exception{run(name,()->{var a=account(name);if(a==null)throw new IllegalArgumentException(dev.abros.rivet.core.Messages.text("rivet.core.account_not_found_45c12c65"));atomic(()->{update("UPDATE auth_accounts SET blocked=?,generation=generation+1 WHERE lower(name)=lower(?)",blocked,a.name);revokeCredentials(a.name);audit(actor,blocked?"blocked":"unblocked",a.name,now);return null;});return null;});}
    public record SessionKey(String name,long generation,String device){}
    public Set<SessionKey> validSessions(Collection<SessionKey> sessions,long now)throws Exception{return database.transaction(()->{
        var accounts=new HashMap<String,Long>();var devices=new HashMap<String,String>();
        if(sessions.isEmpty())return Set.of();
        try(var q=connection().prepareStatement("SELECT lower(a.name),a.generation,a.name,a.uuid,a.type,a.official,f.secret IS NOT NULL FROM auth_accounts a LEFT JOIN auth_factors f ON f.account=a.uuid WHERE NOT a.blocked AND lower(a.name)=ANY(?)")){
            q.setArray(1,connection().createArrayOf("text",sessions.stream().map(k->k.name.toLowerCase(Locale.ROOT)).distinct().toArray()));try(var rows=q.executeQuery()){while(rows.next()){var account=new Account(rows.getString(3),rows.getString(4),rows.getString(5),rows.getString(6),rows.getLong(2),false);if(rows.getBoolean(7)||!factorRequired.test(account))accounts.put(rows.getString(1),rows.getLong(2));}}
        }
        var ids=sessions.stream().map(SessionKey::device).filter(id->!id.isEmpty()).distinct().toArray();
        if(ids.length>0)try(var q=connection().prepareStatement("SELECT id,lower(name) FROM auth_devices WHERE id=ANY(?) AND expires>?")){
            q.setArray(1,connection().createArrayOf("text",ids));q.setLong(2,now);try(var rows=q.executeQuery()){while(rows.next())devices.put(rows.getString(1),rows.getString(2));}
        }
        var valid=new HashSet<SessionKey>();for(var key:sessions){String name=key.name.toLowerCase(Locale.ROOT);if(Objects.equals(accounts.get(name),key.generation)&&(key.device.isEmpty()||name.equals(devices.get(key.device))))valid.add(key);}return valid;
    });}
    @Override public void close()throws Exception{}
}
