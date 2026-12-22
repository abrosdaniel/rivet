package dev.abros.rivet.server;

import dev.abros.rivet.core.*;
import java.util.*;
import net.minecraft.server.level.ServerPlayer;

/** A single immutable live run. Only validated commands from a frozen revision reach the server dispatcher. */
final class StudioActions {
    private final Map<UUID,String> outcomes=new LinkedHashMap<>();
    private final StudioCast cast;
    private final ServerPlayer author;
    private final StudioPreparation preparation;
    // Snapshot the initial recipients. Late joiners must never hold up a running show.
    static final class Recipients {
        private final Set<UUID> targets=new HashSet<>();
        void include(StudioCommand command,UUID id,String name){
            if(command.matches(name))targets.add(id);
        }
        boolean waiting(Set<UUID> ready,long now,long deadline){
            return now<deadline && !ready.containsAll(targets);
        }
    }
    private final Recipients recipients=new Recipients();
    private boolean skipped;
    private final int planned;
    private int completed;
    private boolean failed;

    StudioActions(StudioPreparation preparation){
        author=preparation.author;
        this.preparation=preparation;
        cast=preparation.cast;
        if(!cast.group() || preparation.index!=0 || preparation.position!=0 || !ServerStudio.canExecute(author))
            throw new IllegalArgumentException("Only a new live show can run commands");
        int count=0;
        for(var scene:preparation.project.scenes())for(var cue:scene.cues()){
            if(cue.command()==null || Boolean.TRUE.equals(cue.disabled()))continue;
            if(++count>24)throw new IllegalArgumentException("Invalid action budget");
            preparation.participants.forEach((id,player)->{
                if(cast.accepts(id))recipients.include(cue.command(),id,player.getGameProfile().getName());
            });
            var text=cue.command().resolve(author.getGameProfile().getName());
            var parse=author.server.getCommands().getDispatcher().parse(text,author.server.createCommandSourceStack().withPermission(2));
            if(parse.getReader().canRead() || parse.getContext().getLastChild().getCommand()==null)
                throw new IllegalArgumentException("Unavailable command");
        }
        if(count==0)throw new IllegalArgumentException("No enabled actions");
        planned=count;
    }
    boolean waitingForRecipients(long now){
        return recipients.waiting(preparation.ready,now,preparation.deadline);
    }

    boolean valid(ServerPlayer director){
        return (director==author || preparation.timeline!=null && director.getUUID().equals(author.getUUID()))
            && ServerFeatures.currentPlayer(director) && ServerStudio.canExecute(director) && director.isAlive() && AuthServer.authenticated(director);
    }
    String progress(){return completed+"/"+planned;}
    boolean failed(){return failed || skipped;}

    private record Due(StudioRun.Action action,List<ServerPlayer> audience){}
    private final ArrayDeque<Due> queue=new ArrayDeque<>();
    private boolean checking;

    void drain(StudioRun run,ServerPlayer director){
        StudioRun.Action action;
        while((action=run.pollAction())!=null){
            if(failed || outcomes.putIfAbsent(action.execution(),"queued")!=null)continue;
            var cmd=action.command();
            List<ServerPlayer> audience=cmd.target().isEmpty()?List.of():preparation.ready.stream()
                .filter(cast::accepts)
                .filter(id->preparation.timeline==null || cast.everyone() || !cast.director().equals(id))
                .filter(id->{
                    var player=preparation.participants.get(id);
                    return player!=null && ServerFeatures.currentPlayer(player) && AuthServer.authenticated(player)
                        && cmd.matches(player.getGameProfile().getName());
                }).sorted().map(preparation.participants::get).toList();
            queue.addLast(new Due(action,audience));
        }
        while(!queue.isEmpty() && !checking && !failed){
            if(valid(director))execute(queue.removeFirst());
            else if(preparation.timeline!=null && !ServerFeatures.currentPlayer(director))authorizeOffline(run);
            else failed=true;
        }
    }

    // Keep the game thread free while Rivet checks offline LuckPerms contexts.
    private void authorizeOffline(StudioRun run){
        checking=true;
        var id=cast.director();
        try{
            ServerDataRuntime.workers().execute(ServerWorkQueues.Lane.READ,()->{
                boolean ok=false;
                try{
                    ok=ServerDomainAccess.allowed(id,"rivet.admin") ||
                        ServerDomainAccess.allowed(id,"rivet.studio.access") && ServerDomainAccess.allowed(id,"rivet.studio.direct")
                        && ServerDomainAccess.allowed(id,"rivet.studio.execute");
                }catch(Exception unavailable){ /* deny */ }
                boolean granted=ok;
                author.server.execute(()->{
                    checking=false;
                    if(!ServerStudio.running(this,run))return;
                    var online=author.server.getPlayerList().getPlayer(id);
                    if(online==null?granted:valid(online))execute(queue.removeFirst());
                    else failed=true;
                });
            });
        }catch(RuntimeException busy){checking=false;failed=true;}
    }

    private void execute(Due due){
        var action=due.action();
        var cmd=action.command();
        int count=cmd.target().isEmpty()?1:due.audience().size();
        boolean delivered=false;
        try{
            for(int i=0;i<count;i++){
                var source=author.server.createCommandSourceStack().withPermission(2).withSuppressedOutput();
                String text=cmd.line();
                if(!cmd.target().isEmpty()){
                    var target=due.audience().get(i);
                    if(preparation.participants.get(target.getUUID())!=target || !ServerFeatures.currentPlayer(target) || !target.isAlive() || !AuthServer.authenticated(target))continue;
                    if(cmd.message()){
                        String prefix=cmd.line().startsWith("say ")?"[Server] ":"* Server ";
                        target.sendSystemMessage(net.minecraft.network.chat.Component.literal(prefix+cmd.line().substring(cmd.line().indexOf(' ')+1)));
                        delivered=true;continue;
                    }
                    text=cmd.resolve(target.getGameProfile().getName());
                }
                outcomes.put(action.execution(),"unknown");
                boolean[] result={false};
                author.server.getCommands().performPrefixedCommand(source.withCallback((success,value)->result[0]=success),text);
                if(!result[0]){failed=true;return;}
                delivered=true;
            }
            outcomes.put(action.execution(),delivered?"completed":"skipped");
            if(delivered)completed++;else skipped=true;
        }catch(RuntimeException unknown){failed=true;}
    }
}
