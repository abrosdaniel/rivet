package dev.abros.rivet.bootstrap;
import net.neoforged.neoforgespi.locating.*;
import net.neoforged.neoforgespi.ILaunchContext;
import net.neoforged.fml.loading.FMLPaths;
import java.nio.file.*;
public final class RivetLocator implements IModFileCandidateLocator {
    private static final LaunchGate GATE=new LaunchGate();
    public int getPriority(){return Integer.MAX_VALUE;}
    public void findCandidates(ILaunchContext context,IDiscoveryPipeline pipeline){
        try{
            Path game=FMLPaths.GAMEDIR.get().toRealPath();GATE.enter(game);
            Path module=GameModuleCache.materialize(game.resolve("rivet/runtime"),()->getClass().getResourceAsStream("/rivet/game.jar"));
            java.net.URI origin=getClass().getProtectionDomain().getCodeSource().getLocation().toURI();
            Path bundle=Path.of(origin);if(bundle.getFileSystem().provider().getScheme().equals("union"))bundle=(Path)bundle.getFileSystem().getClass().getMethod("getPrimaryPath").invoke(bundle.getFileSystem());
            // The outer bundle has launcher metadata, but only the extracted module is a game mod.
            context.addLocated(bundle.toAbsolutePath().normalize());
            System.setProperty("rivet.bundlePath",bundle.toAbsolutePath().toString());
            System.setProperty("rivet.launchGate","1");
            pipeline.addPath(module,ModFileDiscoveryAttributes.DEFAULT,IncompatibleFileReporting.ERROR);
        }catch(Exception e){throw new LinkageError("Rivet cannot safely start Minecraft: "+e.getMessage(),e);}
    }
}
