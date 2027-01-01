package dev.abros.rivet.client;

import dev.abros.rivet.core.*;
import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipFile;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Profile-local decoder. No server packet can select an executable, URL or checksum. */
final class StudioCodec {
    record Release(String url,String hash,long size,String entry,String sha256,long bytes,String version){}
    static Release release(){
        String os=System.getProperty("os.name").toLowerCase(Locale.ROOT);
        String arch=System.getProperty("os.arch").toLowerCase(Locale.ROOT);
        String platform=os.startsWith("mac")?"macos":os.startsWith("windows")?"win":os.startsWith("linux")?"linux":"other";
        String cpu=switch(arch){case "amd64","x86_64"->"x86_64";case "aarch64","arm64"->"aarch64";default->"other";};
        try(var in=StudioCodec.class.getResourceAsStream("/rivet-studio-ffmpeg.json")){
            var all=Json.parse(new String(in.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8));
            return Json.GSON.fromJson(all.get(platform+"-"+cpu),Release.class);
        }catch(IOException e){return null;}
    }
    private static Path directory(Path root)throws IOException{
        var dir=root.toRealPath();
        for(String name:List.of("rivet","tools","ffmpeg")){
            dir=dir.resolve(name);
            if(Files.notExists(dir,NOFOLLOW_LINKS))Files.createDirectory(dir);
            if(!Files.isDirectory(dir,NOFOLLOW_LINKS))throw new IOException();
        }
        return dir;
    }
    private static Path target(Path dir,Release r){
        return dir.resolve("ffmpeg-"+r.version+"-"+r.sha256.substring(0,12)+(r.entry.endsWith(".exe")?".exe":""));
    }
    private static boolean verified(Path path,Release r)throws Exception{
        if(!Files.isRegularFile(path,NOFOLLOW_LINKS) || Files.size(path)!=r.bytes)return false;
        try(var input=Files.newInputStream(path,NOFOLLOW_LINKS)){
            check(input,OutputStream.nullOutputStream(),r.bytes,r.sha256);
        }
        return true;
    }
    private static void check(InputStream in,OutputStream out,long size,String hash)throws Exception{
        var digest=MessageDigest.getInstance("SHA-256");
        byte[] buffer=new byte[65536];
        int n;
        while((n=in.read(buffer))!=-1){
            if((size-=n)<0)throw new IOException("Unexpected tool size");
            digest.update(buffer,0,n);out.write(buffer,0,n);
        }
        if(size!=0 || !HexFormat.of().formatHex(digest.digest()).equals(hash))throw new IOException("FFmpeg integrity");
    }
    static synchronized void install(Path root,Release r)throws Exception{
        Path dir=directory(root),dest=target(dir,r);
        var uri=URI.create(r.url);
        if(!"https".equals(uri.getScheme()) || !"files.pythonhosted.org".equals(uri.getHost()))throw new IOException();
        var zip=Files.createTempFile(dir,"download-",".whl");
        try{
            var connection=(javax.net.ssl.HttpsURLConnection)uri.toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(15000);connection.setReadTimeout(30000);
            try(var in=connection.getInputStream();var out=Files.newOutputStream(zip,NOFOLLOW_LINKS)){
                check(in,out,r.size,r.hash);
            }finally{connection.disconnect();}
            unpack(zip,dir,dest,r);
        }finally{Files.deleteIfExists(zip);}
    }
    static void unpack(Path zip,Path dir,Path dest,Release r)throws Exception{
        var exe=Files.createTempFile(dir,"ffmpeg-",r.entry.endsWith(".exe")?".exe":".part");
        try{
            try(var wheel=new ZipFile(zip.toFile());var in=wheel.getInputStream(wheel.getEntry(r.entry));var out=Files.newOutputStream(exe,NOFOLLOW_LINKS)){
                check(in,out,r.bytes,r.sha256);
            }
            if(!r.entry.endsWith(".exe") && !exe.toFile().setExecutable(true,true))throw new IOException("Executable permission");
            if(!version(exe).startsWith(r.version))throw new IOException("FFmpeg version");
            Files.move(exe,dest,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }finally{Files.deleteIfExists(exe);}
    }
    static String version(Path file)throws Exception{
        var p=new ProcessBuilder(file.toString(),"-version").redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try(var out=p.getInputStream()){
            if(!p.waitFor(5,TimeUnit.SECONDS) || p.exitValue()!=0)return "";
            var parts=new String(out.readNBytes(256),java.nio.charset.StandardCharsets.UTF_8).split("\\s+");
            return parts.length>2 && parts[0].equals("ffmpeg") && parts[1].equals("version")?parts[2]:"";
        }finally{if(p.isAlive())p.destroyForcibly().waitFor();}
    }
    static synchronized Path ensure(Path root)throws Exception{
        try{return find(root);}
        catch(StudioVideo.MissingCodec missing){
            var release=release();
            if(release==null)throw missing;
            install(root,release);
            return find(root);
        }
    }
    static Path find(Path root)throws Exception{
        var release=release();
        if(release!=null){
            Path installed=target(directory(root),release);
            try{if(verified(installed,release) && Files.isExecutable(installed))return installed;}
            catch(IOException corrupt){ /* allow a verified replacement */ }
        }
        var paths=System.getenv().getOrDefault("PATH","")+File.pathSeparator+"/opt/homebrew/bin"+File.pathSeparator+"/usr/local/bin";
        for(var dir:paths.split(File.pathSeparator)){
            var file=Path.of(dir,File.separatorChar=='\\'?"ffmpeg.exe":"ffmpeg");
            if(!file.isAbsolute() || !Files.isRegularFile(file) || !Files.isExecutable(file))continue;
            try{if(version(file).matches("n?([6-9]|[1-9][0-9]+)[.].*"))return file;}
            catch(IOException unavailable){ /* try next */ }
        }
        throw new StudioVideo.MissingCodec();
    }
}
