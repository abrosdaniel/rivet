package dev.abros.rivet.server;
import dev.abros.rivet.core.*;
import dev.abros.rivet.core.pack.*;
import com.google.gson.*;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.fml.ModList;
import java.nio.file.*;
import java.util.concurrent.*;

/** Server-owned pack lifecycle; signed release metadata is refreshed independently of pack serving. */
public final class ServerPack {
 private static volatile CoreRelay coreRelay;private static volatile PackServer transport;private static volatile PackPublisher publisher;private static ExecutorService publications;
 public static void start()throws Exception{var root=net.neoforged.fml.loading.FMLPaths.GAMEDIR.get();var settings=ServerDatabase.settings();publisher=new PackPublisher(root.resolve(settings.text("pack.directory")),root.resolve("rivet/pack-data"));publisher.startup();transport=new PackServer(publisher,root.resolve("rivet/pack-data/identity"),settings.text("pack.network.bind"),settings.number("pack.network.port"),settings.flag("pack.required"),settings.number("pack.downloads.concurrent"),settings.number("pack.downloads.totalMiB"),settings.number("pack.downloads.clientMiB"),new PackServer.Protection(settings.number("pack.protection.connectionsPerAddress"),settings.number("pack.protection.requestsPerSecond"),settings.number("pack.protection.idleSeconds"),settings.number("pack.protection.queueSeconds")));String loader=ModList.get().getModContainerById("neoforge").orElseThrow().getModInfo().getVersion().toString();Path bundle=System.getProperty("rivet.bundlePath")==null?ModList.get().getModFileById("rivet").getFile().getFilePath():Path.of(System.getProperty("rivet.bundlePath"));coreRelay=new CoreRelay(root.resolve("rivet/update-relay"),bundle,dev.abros.rivet.Rivet.VERSION,loader);transport.coreRelay(coreRelay);publications=new ThreadPoolExecutor(1,1,0L,TimeUnit.MILLISECONDS,new SynchronousQueue<>(),r->{var t=new Thread(r,"Rivet pack publication");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());}
 public static void stop()throws Exception{
  var relay=coreRelay;var server=transport;var executor=publications;
  coreRelay=null;transport=null;publications=null;publisher=null;
  if(relay!=null)ModuleWorkers.retain(relay,relay::terminated);
  if(server!=null)ModuleWorkers.retain(server,server::terminated);
  try{if(relay!=null)relay.close();}
  finally{
   try{if(server!=null)server.close();}
   finally{if(!ModuleWorkers.stop(java.time.Duration.ZERO,java.time.Duration.ofSeconds(5),executor))com.mojang.logging.LogUtils.getLogger().warn("Rivet: pack publication worker did not stop in time");}
  }
 }
 static PackManifest apiManifest()throws Exception{var current=publisher;if(current==null)throw new dev.abros.rivet.api.ApiException(dev.abros.rivet.api.ApiException.Code.MODULE_DISABLED,"Pack unavailable");return current.current();}
 public static JsonObject advertisement(){var server=transport;if(server==null)return null;var settings=ServerDatabase.settings();var out=new JsonObject();out.addProperty("protocol",dev.abros.rivet.core.WireProtocols.version("pack"));out.addProperty("host",settings.text("pack.network.host"));out.addProperty("port",settings.number("pack.network.publicPort"));out.addProperty("fingerprint",server.fingerprint());out.addProperty("required",server.required());out.add("routes",dev.abros.rivet.core.pack.PackRoutes.json(settings.packRoutes()));return out;}
 public static JsonObject status(){var out=new JsonObject();var service=publisher;var server=transport;out.addProperty("enabled",server!=null);out.addProperty("required",server!=null&&server.required());out.addProperty("hash","");if(server==null){out.addProperty("status","disabled");return out;}try{var manifest=service==null?null:service.current();out.addProperty("status",manifest==null?"unpublished":"published");if(manifest!=null)out.addProperty("hash",manifest.hash());}catch(Exception ex){out.addProperty("status","invalid");}return out;}
 public static String requiredHash(){try{var p=publisher;var server=transport;var current=p==null?null:p.current();return server!=null&&server.required()?(current==null?"unpublished":current.hash()):"";}catch(Exception ex){return "invalid";}}
 public static void install(){NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.RegisterCommandsEvent e)->e.getDispatcher().register(Commands.literal("rivet").then(Commands.literal("pack").requires(source->ServerCommands.allowed(source,"rivet.pack"))
  .then(Commands.literal("rollback").executes(c->rollback(c.getSource(),""))
   .then(Commands.argument("hash",com.mojang.brigadier.arguments.StringArgumentType.word()).executes(c->rollback(c.getSource(),com.mojang.brigadier.arguments.StringArgumentType.getString(c,"hash")))))
  .then(Commands.literal("check").executes(c->publish(c.getSource(),false,false)).then(Commands.literal("refresh").executes(c->publish(c.getSource(),false,false,true))))
  .then(Commands.literal("publish").executes(c->publish(c.getSource(),true,false)).then(Commands.literal("restart").executes(c->publish(c.getSource(),true,true)))))));
 }
 private static int rollback(net.minecraft.commands.CommandSourceStack source,String hash){var executor=publications;var service=publisher;if(executor==null||service==null){source.sendFailure(Component.translatable("rivet.core.modpack_module_is_disabled_34f2b70c"));return 0;}
  source.sendSuccess(()->Component.translatable("rivet.core.verifying_modpack_files_dcc5df0d"),false);
  try{executor.submit(Messages.capture(()->{try{var manifest=service.rollback(hash);source.getServer().execute(()->{if(publisher==service)source.sendSuccess(()->Component.translatable("rivet.pack.rollback.scheduled",manifest.hash()),false);});}catch(Exception error){source.getServer().execute(()->{if(publisher==service)source.sendFailure(Component.literal(java.util.Objects.toString(error.getMessage(),Messages.text("rivet.core.could_not_prepare_modpack_59a90b5f"))));});}}));}catch(RejectedExecutionException busy){source.sendFailure(Component.translatable("rivet.core.modpack_verification_is_already_running_wait_34b86ae3"));return 0;}return 1;
 }
 private static int publish(net.minecraft.commands.CommandSourceStack source,boolean activate,boolean restart){return publish(source,activate,restart,false);}
 private static int publish(net.minecraft.commands.CommandSourceStack source,boolean activate,boolean restart,boolean refreshSources){
  var executor=publications;var service=publisher;
  if(executor==null||service==null){source.sendFailure(Component.translatable("rivet.core.modpack_module_is_disabled_34f2b70c"));return 0;}
  source.sendSuccess(()->Component.translatable("rivet.core.verifying_modpack_files_dcc5df0d"),false);
  try{executor.submit(Messages.capture(()->{
   try{
    String loader=ModList.get().getModContainerById("neoforge").orElseThrow().getModInfo().getVersion().toString();
    var manifest=service.prepare("1.21.1",loader,refreshSources);if(activate)service.activate(manifest,restart);
    String answer=(activate?restart?Messages.text("rivet.core.modpack_prepared_for_next_launch_23059fa6"):Messages.text("rivet.core.modpack_published_4ec81488"):Messages.text("rivet.core.modpack_verified_d8185294"))+": "+String.format(java.util.Locale.ROOT,Messages.text("rivet.core.pack_component_counts"),manifest.files().size(),manifest.components().size(),manifest.components().stream().filter(c->!c.optional()).count(),manifest.components().stream().filter(PackManifest.Component::optional).count());
    source.getServer().execute(()->{if(publisher==service)source.sendSuccess(()->Component.literal(answer),false);});
   }catch(Exception error){
    String answer;
    if(error instanceof PackSourceException failure){
     // This exception retains only curated context; never log provider causes, headers or bodies.
     com.mojang.logging.LogUtils.getLogger().warn("Rivet Builder source check: {}",failure.getMessage());
     answer=failure.summary();
    }else answer=java.util.Objects.toString(error.getMessage(),Messages.text("rivet.core.could_not_prepare_modpack_59a90b5f"));
    source.getServer().execute(()->{if(publisher==service)source.sendFailure(Component.literal(answer));});
   }
  }));}catch(RejectedExecutionException busy){source.sendFailure(Component.translatable("rivet.core.modpack_verification_is_already_running_wait_34b86ae3"));return 0;}
  return 1;
 }
}
