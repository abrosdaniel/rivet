package dev.abros.rivet.core.api;

import com.google.gson.*;
import dev.abros.rivet.api.*;
import dev.abros.rivet.core.*;
import dev.abros.rivet.core.auth.AuthStore;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Transport failure semantics over real PostgreSQL; no native game/UI claim. */
@Tag("postgres")
class ApiTransportContractTest {
    @TempDir Path root;
    PgDatabase db;
    CommunityStore store;
    ApiKeys keys;
    PlayerSessions sessions;
    ServerSettings settings;
    String token, session;
    final UUID player=UUID.randomUUID();

    @BeforeEach void setup() throws Exception {
        db=TestDatabase.database(root);
        store=new CommunityStore(db,CommunityStore.defaults());
        settings=ServerSettings.parse(ServerSettings.template());
        keys=new ApiKeys(db,new ApiKeys.Limits(100,8,1000,30,30,1000),Clock.systemUTC());
        var key=keys.create(root,"contract_test",ApiKeys.SCOPES,1,1000);
        token=Files.readString(key.deliveryFile()).trim();
        var grant=keys.authorize(token,"sessions.link");
        sessions=new PlayerSessions(keys,new AuthStore(db),false,Clock.systemUTC(),24,100);
        store.seen(actor());
        var challenge=sessions.challenge(grant);
        sessions.confirm(challenge.code(),grant.application(),player.toString(),"ContractPlayer");
        session=sessions.exchange(grant,challenge.code(),challenge.pollToken()).token();
    }

    @AfterEach void close() {
        if(sessions!=null)sessions.close();
        if(keys!=null)keys.close();
    }

    @Test void lostWebSocketReplyCanBeRecoveredOverHttpWithoutDuplicatingCommit() throws Exception {
        var committed=new CountDownLatch(1);
        var replyAllowed=new CountDownLatch(1);
        var first=new AtomicBoolean(true);
        var saved=new AtomicReference<JsonObject>();
        var domains=domains(DomainAccess.DENY);
        RestApi.Extension interruptedReply=(request,path,query)->{
            var result=domains.handle(request,path,query);
            if(request.method().equals("POST")&&path.equals("/api/v1/groups")&&first.compareAndSet(true,false)){
                saved.set(result.deepCopy());
                committed.countDown(); // DomainRest has returned after the receipt and mutation committed.
                if(!replyAllowed.await(8,TimeUnit.SECONDS))throw new IllegalStateException("Test reply gate expired");
            }
            return result;
        };
        int wsPort=RestHttpServerTest.port(),httpPort;
        do{httpPort=RestHttpServerTest.port();}while(httpPort==wsPort);
        var httpSettings=RestHttpServerTest.settings(httpPort,3,100);
        try(var feed=RestApiTest.feed();
            var wsServer=new ApiWebSocketServer(new WebSocketSettings(true,"127.0.0.1",wsPort,2,600),
                    new RestApi(feed,RestApi.authorization(keys),httpSettings,interruptedReply),feed,keys);
            var httpServer=new RestHttpServer(httpSettings,new RestApi(feed,RestApi.authorization(keys),httpSettings,domains));
            var client=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
            var javaApi=new JavaDomains(db,store,settings)){
            wsServer.start();httpServer.start();
            var listener=new DomainRestTest.WsClient();
            var ws=connect(client,wsPort,listener);
            try{
                var command=command("{\"title\":\"Committed despite lost reply\",\"description\":\"Transport recovery\",\"type\":\"Команда\"}");
                var request=new JsonObject();
                request.addProperty("type","request");request.addProperty("id","ambiguous-create");
                request.addProperty("method","POST");request.addProperty("path","/api/v1/groups");
                request.addProperty("session",session);request.add("ifMatch",JsonNull.INSTANCE);request.add("body",command);
                ws.sendText(request.toString(),true).join();
                assertTrue(committed.await(5,TimeUnit.SECONDS),"Mutation did not reach the committed reply boundary");
                assertTrue(listener.messages.isEmpty(),"The response must still be withheld");
                assertEquals(1,count("SELECT count(*) FROM documents WHERE section='groups'",null));
                assertEquals(1,receiptCount(command.get("operationId").getAsString()));
                ws.abort(); // The caller has no receipt and cannot infer failure from this disconnect.
                replyAllowed.countDown();

                var response=client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+httpPort+"/api/v1/groups"))
                        .timeout(Duration.ofSeconds(5)).header("Authorization","Bearer "+token)
                        .header("X-Rivet-Session",session).header("Content-Type","application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(command.toString())).build(),HttpResponse.BodyHandlers.ofString());
                assertEquals(200,response.statusCode(),response.body());
                var replay=Json.parse(response.body());
                assertTrue(replay.get("replayed").getAsBoolean());
                assertEquals(saved.get().get("id"),replay.get("id"));
                assertEquals(saved.get().get("revision"),replay.get("revision"));
                assertEquals(1,count("SELECT count(*) FROM documents WHERE section='groups'",null));
                assertEquals(1,receiptCount(command.get("operationId").getAsString()));
                var id=UUID.fromString(replay.get("id").getAsString());
                var typed=javaApi.connect("contract_reader",player).document(DomainData.Community.GROUPS,id).get(5,TimeUnit.SECONDS);
                assertEquals("Committed despite lost reply",typed.title());
                // This is the domain handler used by the menu, not a native client assertion.
                var menu=store.request(actor(),Json.parse("{\"section\":\"groups\",\"op\":\"detail\",\"id\":\""+id+"\"}"));
                assertEquals(typed.title(),menu.getAsJsonObject("detail").get("title").getAsString());
                assertEquals(typed.revision(),menu.getAsJsonObject("detail").get("revision").getAsLong());
            }finally{replyAllowed.countDown();ws.abort();}
        }finally{replyAllowed.countDown();}
    }

    @Test void cancellingStartedJavaMutationDoesNotPromiseRollbackAndSameReceiptRecoversIt() throws Exception {
        var entered=new CountDownLatch(1);
        var proceed=new CountDownLatch(1);
        var armed=new AtomicBoolean(false);
        var pool=new ThreadPoolExecutor(1,1,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(8));
        DomainAccess access=(who,right)->{
            if(armed.compareAndSet(true,false)){
                entered.countDown();
                if(!proceed.await(8,TimeUnit.SECONDS))throw new IllegalStateException("Test mutation gate expired");
            }
            return who.equals(player);
        };
        try(var javaApi=new JavaDomains(db,store,settings,pool).access(access)){
            var view=javaApi.connect("contract_writer",player);
            var before=view.serverControl().get(5,TimeUnit.SECONDS);
            UUID operation=UUID.randomUUID();long issuedAt=System.currentTimeMillis();
            var command=new DomainCommand.SetMaintenance(before.revision(),true,5,"Recovery after cancellation");
            armed.set(true);
            var running=view.execute(operation,issuedAt,command);
            try{
                assertTrue(entered.await(5,TimeUnit.SECONDS),"The operation must already be executing");
                assertTrue(running.cancel(false));
                proceed.countDown();
                // The single worker places this read after the running transaction, without timing guesses.
                var after=view.serverControl().get(5,TimeUnit.SECONDS);
                assertTrue(running.isCancelled());assertTrue(after.maintenance());
                assertNotEquals(before.revision(),after.revision());
                assertEquals(1,receiptCount(operation.toString()));
                var replay=view.execute(operation,issuedAt,command).get(5,TimeUnit.SECONDS);
                assertTrue(replay.replayed());assertEquals(after.revision(),replay.revision());
                assertEquals(after,view.serverControl().get(5,TimeUnit.SECONDS));
                assertEquals(1,receiptCount(operation.toString()));
                var rest=rest(domains((who,right)->true));
                var observed=json(rest.handle(read("admin/server"))).getAsJsonObject("item");
                assertEquals(after.revision(),observed.get("revision").getAsString());
                assertTrue(observed.getAsJsonObject("maintenance").get("maintenance").getAsBoolean());
            }finally{proceed.countDown();}
        }finally{proceed.countDown();pool.shutdownNow();}
    }

    @Test void revokingStaffRightsClosesLiveWebSocketAndJavaWatchesWithoutPublishingNewPrivateData() throws Exception {
        var allowed=new AtomicBoolean(true);
        DomainAccess access=(who,right)->who.equals(player)&&right.equals("rivet.reports")&&allowed.get();
        var domains=domains(access);
        var rest=rest(domains);
        var reportId=new CommunityReports(store).submit(UUID.randomUUID(),"AnotherPlayer",
                Json.parse("{\"message\":\"Staff queue entry\",\"category\":\"other\"}"),System.currentTimeMillis());
        privateNote(reportId,"visible-before-revoke");
        int port=RestHttpServerTest.port();
        try(var feed=RestApiTest.feed();
            var server=new ApiWebSocketServer(new WebSocketSettings(true,"127.0.0.1",port,2,600),rest,feed,keys,
                    new DomainSubscriptions(domains,db::communityRevision));
            var client=HttpClient.newHttpClient();
            var javaApi=new JavaDomains(db,store,settings).access(access);
            var watch=javaApi.connect("contract_staff",player).watch(new DomainWatch.StaffReports("all"))){
            server.start();var listener=new DomainRestTest.WsClient();var ws=connect(client,port,listener);
            try{
                var request=new JsonObject();request.addProperty("type","watch");request.addProperty("id","staff");
                request.addProperty("path","admin/reports");request.add("query",new JsonObject());
                request.addProperty("session",session);request.add("cursor",JsonNull.INSTANCE);
                ws.sendText(request.toString(),true).join();
                var initial=listener.next();assertEquals("resource.snapshot",initial.get("type").getAsString());
                assertTrue(initial.toString().contains("visible-before-revoke"));
                var javaInitial=assertInstanceOf(DomainSubscription.Snapshot.class,DomainRestTest.javaEvent(watch));
                assertTrue(javaInitial.value().toString().contains("visible-before-revoke"));

                allowed.set(false);
                privateNote(reportId,"must-never-be-published-after-revoke");
                var denied=listener.next();
                assertEquals("watch.closed",denied.get("type").getAsString());
                assertEquals("FORBIDDEN",denied.getAsJsonObject("data").get("code").getAsString());
                assertFalse(denied.toString().contains("must-never-be-published-after-revoke"));
                var javaClosed=assertInstanceOf(DomainSubscription.Closed.class,DomainRestTest.javaEvent(watch));
                assertEquals(Optional.of(ApiException.Code.FORBIDDEN),javaClosed.error());
                assertTrue(watch.isClosed());assertTrue(watch.poll().isEmpty());
                var deniedRead=rest.handle(read("admin/reports"));
                assertEquals(403,deniedRead.status());assertFalse(deniedRead.body().contains("must-never-be-published-after-revoke"));
                // Closure releases that watch ID. Rewatch must recheck rights rather than reuse old data/cursor.
                ws.sendText(request.toString(),true).join();
                var rewatch=listener.next();assertEquals("watch.closed",rewatch.get("type").getAsString());
                assertEquals("FORBIDDEN",rewatch.getAsJsonObject("data").get("code").getAsString());
                assertFalse(rewatch.toString().contains("must-never-be-published-after-revoke"));
                // Losing reports permission does not revoke the application or unrelated public reads.
                assertEquals(200,rest.handle(read("groups")).status());
            }finally{ws.abort();}
        }
    }

    CommunityStore.Actor actor(){return new CommunityStore.Actor(player.toString(),"ContractPlayer",false,false);}
    DomainRest domains(DomainAccess access){return new DomainRest(keys,sessions,store,
            new CommunityApiResources(db,store,settings).access(access))
            .commands(new CommunityApiCommands(db,store,settings).access(access));}
    RestApi rest(DomainRest domains){return new RestApi(RestApiTest.feed(),RestApi.authorization(keys),RestApiTest.settings(Set.of()),domains);}
    RestApi.Request read(String path){return new RestApi.Request("GET","/api/v1/"+path,
            Map.of("Authorization",List.of("Bearer "+token),"X-Rivet-Session",List.of(session)));}
    static JsonObject json(RestApi.Response response){assertEquals(200,response.status(),response.body());return JsonParser.parseString(response.body()).getAsJsonObject();}
    static JsonObject command(String data){var body=new JsonObject();body.addProperty("operationId",UUID.randomUUID().toString());body.addProperty("issuedAt",System.currentTimeMillis());body.add("data",JsonParser.parseString(data));return body;}
    WebSocket connect(HttpClient client,int port,DomainRestTest.WsClient listener)throws Exception{return client.newWebSocketBuilder()
            .header("Authorization","Bearer "+token).buildAsync(URI.create("ws://127.0.0.1:"+port+"/api/v1/ws"),listener).get(5,TimeUnit.SECONDS);}
    long receiptCount(String operation)throws Exception{return count("SELECT count(*) FROM request_receipts WHERE id=?",operation);}
    long count(String sql,String parameter)throws Exception{return db.transaction(()->{try(var query=db.connection().prepareStatement(sql)){
        if(parameter!=null)query.setString(1,parameter);try(var rows=query.executeQuery()){assertTrue(rows.next());return rows.getLong(1);}
    }});}
    void privateNote(String reportId,String text)throws Exception{
        var report=store.record("reports",reportId);var notes=new JsonArray();var note=new JsonObject();
        note.addProperty("author","Staff");note.addProperty("text",text);note.addProperty("at",System.currentTimeMillis());
        notes.add(note);report.add("internalNotes",notes);store.record("reports",reportId,report);
    }
}
