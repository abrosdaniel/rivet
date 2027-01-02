package dev.abros.rivet.client;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.Json;
import dev.abros.rivet.core.StudioSequence;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.GameShuttingDownEvent;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Opt-in, single-flight local adapter. Only dispatch touches game state. */
final class RivetMcpClient {
    private static final int LIMIT=3*1024*1024;
    private final SecretKeySpec key;
    private final boolean write="1".equals(System.getenv("RIVET_MCP_WRITE"));
    private final SecureRandom random=new SecureRandom();
    private volatile ServerSocket listener;
    private volatile Socket current;
    private volatile boolean stopped;
    private Screen view;
    private Object connection;
    private static final Set<String> PRIVATE=Set.of("api","auth","link","unlink");
    private void reset(){
        token=null;view=null;controls=null;connection=null;
    }
    private String token;
    private List<Control> controls;
    private record Control(AbstractWidget widget,String label,int x,int y,int width,int height,boolean enabled,boolean field) {}

    static void install(){
        String secret=System.getenv("RIVET_MCP_KEY");
        if(secret==null || !secret.matches("[0-9a-fA-F]{64}"))return;
        var adapter=new RivetMcpClient(secret);
        NeoForge.EVENT_BUS.addListener((GameShuttingDownEvent e)->adapter.close());
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.ClientTickEvent.Post e)->{
            var mc=Minecraft.getInstance();
            if(mc.screen!=adapter.view || mc.getConnection()!=adapter.connection)adapter.reset();
        });
        Thread.ofPlatform().daemon().name("Rivet MCP").start(adapter::listen);
    }
    private RivetMcpClient(String secret){
        key=new SecretKeySpec(HexFormat.of().parseHex(secret),"HmacSHA256");
    }
    private void close(){
        stopped=true;
        try{var s=listener;if(s!=null)s.close();}catch(IOException ignored){}
        try{var s=current;if(s!=null)s.close();}catch(IOException ignored){}
    }
    private void listen(){
        try(var server=new ServerSocket()){
            listener=server;
            int port=Integer.parseInt(System.getenv().getOrDefault("RIVET_MCP_PORT","37841"));
            server.bind(new InetSocketAddress("127.0.0.1",port),4);
            while(!stopped){
                try(var socket=server.accept()){
                    current=socket;
                    if(stopped)return;
                    socket.setSoTimeout(3500);
                    serve(socket);
                }catch(Exception ignored){
                    // Reject unauthenticated, malformed and disconnected peers without logging payloads.
                }finally{current=null;}
            }
        }catch(Exception failure){
            if(!stopped)com.mojang.logging.LogUtils.getLogger().warn("Rivet MCP listener unavailable. Check port.");
        }
    }
    private byte[] sign(char direction,byte[] nonce,byte[] body) throws GeneralSecurityException {
        var mac=Mac.getInstance("HmacSHA256");
        mac.init(key);mac.update((byte)direction);mac.update(nonce);
        return mac.doFinal(body);
    }
    private void serve(Socket socket) throws Exception {
        var input=new DataInputStream(socket.getInputStream());
        var output=new DataOutputStream(socket.getOutputStream());
        byte[] nonce=new byte[64];random.nextBytes(nonce);input.readFully(nonce,0,32);
        output.write(nonce,32,32);output.write(sign('S',nonce,new byte[0]));
        int count=input.readInt();
        if(count<2 || count>LIMIT)return;
        byte[] signature=new byte[32],body=new byte[count];
        input.readFully(signature);input.readFully(body);
        if(!MessageDigest.isEqual(signature,sign('Q',nonce,body)))return;
        JsonObject result=new JsonObject();
        try{
            var request=Json.parse(new String(body,UTF_8),LIMIT);
            StudioSequence replacement=null;
            if(write && "replace".equals(request.get("op").getAsString()))
                replacement=StudioSequence.decode(request.getAsJsonObject("document"));
            var next=replacement;
            Path source=null;
            if(write && "import".equals(request.get("op").getAsString())){
                String name=request.get("file").getAsString();
                if(name.isBlank() || name.contains("/") || name.contains("\\") || name.contains(":"))
                    throw new IllegalArgumentException();
                var root=Path.of(Objects.requireNonNull(System.getenv("RIVET_MCP_IMPORTS")));
                if(!root.isAbsolute())throw new IllegalArgumentException();
                source=root.resolve(name);
                if(!Files.isRegularFile(source,LinkOption.NOFOLLOW_LINKS))throw new IllegalArgumentException();
            }
            var file=source;
            var task=new FutureTask<Object>(()->{
                if(!"capture".equals(request.get("op").getAsString()))return dispatch(request,next,file);
                var mc=Minecraft.getInstance();
                if(!"1".equals(System.getenv("RIVET_MCP_CAPTURE")) || !ServerMenuClient.available()
                    || !supported(mc.screen) || mc.getOverlay()!=null || !mc.isWindowActive())
                    throw new IllegalStateException();
                return net.minecraft.client.Screenshot.takeScreenshot(mc.getMainRenderTarget());
            });
            Minecraft.getInstance().execute(task);
            try{
                Object answer=task.get(5,TimeUnit.SECONDS);
                if(answer instanceof com.mojang.blaze3d.platform.NativeImage image){
                    try(image){
                        var png=image.asByteArray();
                        if(png.length>LIMIT*3/4-100)throw new IllegalArgumentException();
                        result.addProperty("png",Base64.getEncoder().encodeToString(png));
                    }
                }else result=(JsonObject)answer;
            }
            catch(TimeoutException timeout){task.cancel(false);result.addProperty("error","Timeout. Read state before retrying.");}
        }catch(Exception invalid){result.addProperty("error","Invalid operation, document or stale state. Read again.");}
        byte[] data=result.toString().getBytes(UTF_8);
        if(data.length>LIMIT)return;
        output.writeInt(data.length);output.write(sign('R',nonce,data));output.write(data);
    }
    private static boolean supported(Screen screen){
        if(screen==null || !(UiTheme.owns(screen) || screen instanceof TradeScreen))return false;
        if(screen instanceof AuthScreen || screen instanceof AuthAccountScreen || screen instanceof AuthApplicationsScreen
            || screen instanceof AuthFactorScreen || screen instanceof RestartScreen || screen instanceof PackPausedScreen)return false;
        if(screen instanceof UiParentScreen child){
            var parent=child.parentScreen();
            if(parent instanceof AuthScreen || parent instanceof AuthAccountScreen || parent instanceof AuthApplicationsScreen
                || parent instanceof AuthFactorScreen)return false;
        }
        return true;
    }
    private static boolean inside(Screen screen,int x,int y){
        return x>=0 && y>=0 && x<screen.width && y<screen.height;
    }
    private static void pointer(Screen screen,JsonObject q){
        int x=q.get("x").getAsInt(),y=q.get("y").getAsInt();
        int tx=q.get("toX").getAsInt(),ty=q.get("toY").getAsInt();
        int button=q.get("button").getAsInt(),scroll=q.get("scroll").getAsInt();
        if(!inside(screen,x,y) || !inside(screen,tx,ty) || button<0 || button>1 || scroll< -12 || scroll>12)
            throw new IllegalArgumentException();
        if(scroll!=0){screen.mouseScrolled(x,y,0,scroll);return;}
        screen.mouseClicked(x,y,button);
        if(Minecraft.getInstance().screen!=screen)return;
        try{
            if(tx!=x || ty!=y)screen.mouseDragged(tx,ty,button,tx-x,ty-y);
        }finally{
            if(Minecraft.getInstance().screen==screen)screen.mouseReleased(tx,ty,button);
        }
    }
    private List<Control> widgets(Screen screen){
        if(!supported(screen))return List.of();
        return screen.children().stream().filter(AbstractWidget.class::isInstance).map(AbstractWidget.class::cast)
            .filter(w->w.visible).map(w->new Control(w,w instanceof EditBox?"":w.getMessage().getString(),
                w.getX(),w.getY(),w.getWidth(),w.getHeight(),w.active,w instanceof EditBox)).toList();
    }
    private JsonObject dispatch(JsonObject q,StudioSequence next,Path file){
        var mc=Minecraft.getInstance();
        var screen=mc.screen;
        var result=new JsonObject();
        String op=q.get("op").getAsString();
        if(stopped || mc.player==null || mc.level==null || !ServerMenuClient.available()){
            result.addProperty("error","Join a Rivet server first");return result;
        }
        if(op.equals("state")){
            connection=mc.getConnection();view=screen;token=UUID.randomUUID().toString();controls=widgets(screen);
            result.addProperty("snapshot",token);result.addProperty("write",write);
            result.addProperty("screen",screen==null?"game":screen.getClass().getSimpleName());
            result.addProperty("studio",ClientStudio.available());
            result.addProperty("supported",supported(screen));
            if(screen!=null){result.addProperty("width",screen.width);result.addProperty("height",screen.height);}
            var commands=new com.google.gson.JsonArray();
            var root=mc.getConnection().getCommands().getRoot().getChild("rivet");
            if(root!=null)for(var child:root.getChildren())if(!PRIVATE.contains(child.getName()))commands.add(child.getName());
            result.add("commands",commands);
            var items=new com.google.gson.JsonArray();
            for(var c:controls){
                var row=new JsonObject();row.addProperty("id",items.size());row.addProperty("label",c.label);
                row.addProperty("x",c.x);row.addProperty("y",c.y);row.addProperty("width",c.width);
                row.addProperty("height",c.height);row.addProperty("enabled",c.enabled);row.addProperty("field",c.field);
                items.add(row);
            }
            result.add("controls",items);return result;
        }
        if(screen instanceof StudioWorkbench bench && ClientStudio.available() && op.equals("project"))
            return bench.mcpProject();
        if(!write)throw new IllegalStateException();
        if(screen instanceof StudioWorkbench bench && ClientStudio.available() && (op.equals("seek") || op.equals("replace"))){
            return bench.mcpEdit(q,next);
        }
        if(connection!=mc.getConnection() || view!=screen || !q.get("snapshot").getAsString().equals(token) || !controls.equals(widgets(screen)))
            throw new IllegalStateException();
        token=null;view=null;
        if(file!=null && screen instanceof StudioWorkbench bench && ClientStudio.available()){
            bench.onFilesDrop(List.of(file));
        }else if(op.equals("command") && (screen==null || supported(screen))){
            String args=q.get("args").getAsString();
            String name=args.split(" ",2)[0];
            var root=mc.getConnection().getCommands().getRoot().getChild("rivet");
            if(root==null || !name.matches("[a-zA-Z0-9_-]+") || PRIVATE.contains(name) || root.getChild(name)==null
                    || args.length()>249 || args.chars().anyMatch(Character::isISOControl))throw new IllegalArgumentException();
            mc.getConnection().sendCommand("rivet "+args);
        }else if(screen==null && op.equals("menu"))ServerMenuClient.open();
        else if((screen==null || screen instanceof MenuView) && op.equals("studio") && ClientStudio.available())ClientStudio.open(screen);
        else if(supported(screen) && op.equals("pointer"))pointer(screen,q);
        else if(supported(screen) && op.equals("key")){
            int code=q.get("code").getAsInt();
            if(!Set.of(256,257,258,259,261,262,263,264,265,266,267,268,269,32).contains(code))
                throw new IllegalArgumentException();
            screen.keyPressed(code,0,0);
            if(mc.screen==screen)screen.keyReleased(code,0,0);
        }else if(supported(screen)){
            var c=controls.get(q.get("id").getAsInt());
            if(!c.enabled)throw new IllegalStateException();
            if(op.equals("click") && c.widget instanceof net.minecraft.client.gui.components.AbstractButton){
                int x=c.x+c.width/2,y=c.y+c.height/2;
                if(!inside(screen,x,y) || !c.widget.isMouseOver(x,y))throw new IllegalArgumentException();
                screen.mouseClicked(x,y,0);
                if(mc.screen==screen)screen.mouseReleased(x,y,0);
            }else if(op.equals("fill") && c.widget instanceof EditBox box && box.isActive()){
                screen.setFocused(box);
                box.setValue(q.get("text").getAsString());
            }else throw new IllegalArgumentException();
        }else throw new IllegalStateException();
        controls=null;
        result.addProperty("submitted",true);return result;
    }
}
