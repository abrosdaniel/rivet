package dev.abros.rivet.client;

/** Local screenshots are optional; CI still renders and checks each UI scenario. */
final class UiCaptureHarness {
 static void grab(java.io.File directory, String name, com.mojang.blaze3d.pipeline.RenderTarget target,
                  java.util.function.Consumer<net.minecraft.network.chat.Component> callback) {
  if (!"false".equalsIgnoreCase(System.getenv("RIVET_UI_SCREENSHOTS"))) {
   if (!directory.isDirectory() && !directory.mkdirs()) throw new IllegalStateException("Cannot create screenshot directory: " + directory);
   net.minecraft.client.Screenshot.grab(directory, name, target, callback);
  }
 }
 static void failure(String suite,int step){
  var mc=net.minecraft.client.Minecraft.getInstance();
  if(mc.screen==null || !suite.matches("[A-Za-z0-9_-]+"))return;
  try(var image=net.minecraft.client.Screenshot.takeScreenshot(mc.getMainRenderTarget())){
   var dir=mc.gameDirectory.toPath().resolve("failure-captures");
   java.nio.file.Files.createDirectories(dir);
   image.writeToFile(dir.resolve(suite+"-"+step+".png"));
  }catch(Exception error){error.printStackTrace();}
 }
 private UiCaptureHarness() {}
}
