package dev.abros.rivet.server;

import dev.abros.rivet.core.*;
import java.util.*;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.network.chat.Component;

/** Only an explicitly armed, immutable live revision may submit commands to the server. */
final class StudioActions {
    private final MinecraftServer server;
    private final UUID author;
    private final Set<UUID> attempted=new HashSet<>();
    private final int planned;
    private int completed;
    private boolean failed;

    StudioActions(StudioPreparation preparation){
        var host=preparation.author;
        server=host.server;
        author=host.getUUID();
        if(!preparation.cast.group() || preparation.index!=0 || preparation.position!=0 || !valid(host))
            throw new IllegalArgumentException("Only a new authorized show can run commands");
        int count=0;
        var source=server.createCommandSourceStack();
        for(var scene:preparation.project.scenes())for(var cue:scene.cues()){
            if(cue.command()==null || Boolean.TRUE.equals(cue.disabled()))continue;
            if(++count>24)throw new IllegalArgumentException("Invalid action budget");
            var parse=server.getCommands().getDispatcher().parse(cue.command().line(),source);
            if(parse.getReader().canRead() || parse.getContext().getLastChild().getCommand()==null){
                report(cue.command());
                throw new IllegalArgumentException("Unavailable command");
            }
        }
        if(count==0)throw new IllegalArgumentException("No enabled actions");
        planned=count;
    }
    static boolean consoleAllowed(ServerPlayer player){
        // A level-two operator or a general Rivet moderator must not inherit full console authority.
        return player.hasPermissions(4) || ServerIntegration.luckPermsEnabled()
            && ServerPermissions.allowed(player,"rivet.studio.console");
    }
    boolean valid(ServerPlayer director){
        return author.equals(director.getUUID()) && ServerStudio.canExecute(director)
            && consoleAllowed(director) && ServerIntegration.supports(director,"studio-live-v2")
            && director.isAlive() && AuthServer.authenticated(director);
    }
    String progress(){return completed+"/"+planned;}
    boolean failed(){return failed;}
    private void report(StudioCommand cmd){
        var host=server.getPlayerList().getPlayer(author);
        if(host!=null)host.sendSystemMessage(Component.translatable("rivet.studio.commandProblem","/"+cmd.line().split(" ",2)[0]));
    }

    void drain(StudioRun run){
        StudioRun.Action action;
        while((action=run.pollAction())!=null){
            if(!attempted.add(action.execution()))continue;
            var cmd=action.command();
            boolean[] success={false};
            try{
                var source=server.createCommandSourceStack().withCallback((ok,value)->success[0]|=ok);
                server.getCommands().performPrefixedCommand(source,cmd.line());
            }catch(RuntimeException error){
                com.mojang.logging.LogUtils.getLogger().warn("Studio command failed for clip {}",action.clip(),error);
                success[0]=false;
            }
            if(success[0])completed++;
            else{failed=true;report(cmd);}
            if(!ServerStudio.running(this,run))return;
        }
    }
}
