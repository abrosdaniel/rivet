package dev.abros.rivet.core;

import dev.abros.rivet.core.skins.PngPixels;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** The wire contains author data only. Both peers validate and compile independently. */
public record StudioPackage(Definition definition,String program,StudioAsset.Data data,int[] pixels,
                            Parameter facing,List<String> unused) {
    public StudioPackage(Definition definition,String program,StudioAsset.Data data,int[] pixels){
        this(definition,program,data,pixels,StudioFacing.SWITCH,List.of());
    }
    public boolean faces(StudioBinding binding,int ms){
        return facing!=null && (binding==null?facing.value():binding.value(facing,ms))==1;
    }
    public Definition inspector(boolean world){
        var params=new ArrayList<>(definition.parameters());
        if(facing!=null){
            params.remove(facing);
            if(world && params.size()<12)params.add(facing);
        }
        if(params.equals(definition.parameters()))return definition;
        return new Definition(definition.format,definition.id,definition.name,definition.author,definition.duration,
            definition.width,definition.height,params,definition.texture);
    }
    public record Controls(Parameter facing,List<String> unused){}
    static Controls controls(List<Parameter> params,StudioRfx.Analysis code){
        Parameter facing=params.size()<12?StudioFacing.SWITCH:null;
        var unused=new ArrayList<String>();
        for(var p:params){
            if(p.id.equals(StudioFacing.ID)){
                // An author's own shader variable takes precedence over the reserved world control.
                facing=p.type.equals("bool") && !code.referenced().contains(p.id)?p:null;
                if(facing!=null)continue;
            }
            if(!code.used().contains(p.id))unused.add(p.id);
        }
        return new Controls(facing,List.copyOf(unused));
    }
    public record Parameter(String id,String label,String type,double min,double max,double value){
        public Parameter{
            if(!id.matches("[A-Za-z][A-Za-z0-9_]{0,23}") || !validLabel(label)
                || !Set.of("number","color","bool").contains(type))throw new IllegalArgumentException("Invalid parameter");
            if(!type.equals("number")){min=0;max=type.equals("bool")?1:0xffffff;}
            if(!(min<max && min>=-1000000 && max<=0xffffff && min<=value && value<=max)
                || !type.equals("number") && value!=Math.rint(value))throw new IllegalArgumentException("Invalid range");
        }
        public double clamp(double v){
            v=Math.clamp(v,min,max);
            return type.equals("number")?v:Math.rint(v);
        }
    }
    public record Definition(int format,String id,String name,String author,int duration,double width,double height,
                             List<Parameter> parameters,String texture){
        public Definition{
            parameters=List.copyOf(parameters);
            if(format!=1 || !validId(id) || !validLabel(name) || !validLabel(author) || duration<100 || duration>StudioSequence.MAX_TIME
                || !(width>=.1 && width<=256 && height>=.1 && height<=256) || parameters.size()>12
                || texture!=null && !texture.matches("textures/[a-z0-9_-]{1,32}\\.png"))
                throw new IllegalArgumentException("Invalid material");
        }
    }
    private static boolean validId(String id){return id!=null && id.matches("[a-z][a-z0-9_-]{0,31}");}
    private static boolean validLabel(String s){return !s.isBlank() && s.matches("[^\\p{Cntrl}§]{1,40}");}
    public record Entry(String id,String name){
        public String file(){return "@fx-"+id+".rfx";}
    }
    public static boolean isFile(String file){return file!=null && file.matches("@fx-[a-z][a-z0-9_-]{0,31}\\.rfx");}
    private interface Source {InputStream open(String name)throws IOException;}
    private static byte[] read(Source source,String name,int limit)throws IOException{
        try(var stream=source.open(name)){
            if(stream==null)throw new IOException("Missing "+name);
            var bytes=stream.readNBytes(limit+1);
            if(bytes.length>limit)throw new IOException("Oversized "+name);
            return bytes;
        }
    }
    private static Definition parse(String json)throws IOException{
        var data=Json.parse(json,4096);
        if(!Set.of("format","id","name","author","duration","width","height","parameters","texture").containsAll(data.keySet()))
            throw new IOException("Unknown material field");
        for(var item:data.getAsJsonArray("parameters")){
            var p=item.getAsJsonObject();
            if(!p.has("value") || !Set.of("id","label","type","min","max","value").containsAll(p.keySet())
                || "number".equals(Json.str(p,"type")) && (!p.has("min") || !p.has("max")))
                throw new IOException("Invalid parameter fields");
        }
        return Json.GSON.fromJson(data,Definition.class);
    }
    public static Controls inspectSource(byte[] manifest,byte[] program)throws IOException{
        if(manifest.length>4096 || program.length>8192)throw new IOException("Oversized material");
        var def=parse(UTF_8.newDecoder().decode(ByteBuffer.wrap(manifest)).toString());
        var code=UTF_8.newDecoder().decode(ByteBuffer.wrap(program)).toString();
        return controls(def.parameters,StudioRfx.analyze(code,def.parameters,def.texture!=null));
    }
    private static StudioPackage load(String id,Source source)throws IOException{
        var meta=read(source,"material.json",4096);
        var code=read(source,"effect.rfx",8192);
        var def=parse(UTF_8.newDecoder().decode(ByteBuffer.wrap(meta)).toString());
        if(!id.equals(def.id))throw new IOException("Folder and id differ");
        byte[] png=def.texture==null?new byte[0]:PngPixels.pixelsOnly(read(source,def.texture,atlas(def)?8*1024*1024:256*1024));
        var bytes=ByteBuffer.allocate(8+meta.length+code.length+png.length).putInt(meta.length).putInt(code.length)
            .put(meta).put(code).put(png).array();
        var asset=new StudioAsset(new Entry(id,def.name).file(),Hashes.sha256(bytes),bytes.length,0,0);
        return decode(asset,bytes);
    }
    public static boolean atlas(Definition def){return def.id.startsWith("clip_") && "textures/frames.png".equals(def.texture);}
    public static StudioPackage decode(StudioAsset asset,byte[] bytes)throws IOException{
        if(!asset.program() || asset.size()!=bytes.length || !asset.hash().equals(Hashes.sha256(bytes)))throw new IOException("Invalid package");
        var input=ByteBuffer.wrap(bytes);
        int a=input.getInt(),b=input.getInt();
        if(a<1 || a>4096 || b<1 || b>8192 || a+b>input.remaining())throw new IOException("Invalid program length");
        var def=parse(UTF_8.newDecoder().decode(input.slice(8,a)).toString());
        if(!asset.name().equals(new Entry(def.id,def.name).file()))throw new IOException("Wrong package");
        var program=StudioRfx.analyze(UTF_8.newDecoder().decode(input.slice(8+a,b)).toString(),def.parameters,def.texture!=null);
        int[] pixels=null;
        if(def.texture!=null){
            byte[] png=Arrays.copyOfRange(bytes,8+a+b,bytes.length);
            if(png.length<33)throw new IOException("Missing texture");
            var header=ByteBuffer.wrap(png);
            int w=header.getInt(16),h=header.getInt(20);
            if(w!=h || w<1 || w>(atlas(def)?1440:512) || png.length>(atlas(def)?8*1024*1024:256*1024))throw new IOException("Invalid texture");
            pixels=new StudioAsset("fx.png",Hashes.sha256(png),png.length,w,h).decode(png);
        }else if(bytes.length!=8+a+b)throw new IOException("Trailing data");
        var controls=controls(def.parameters,program);
        return new StudioPackage(def,program.program(),new StudioAsset.Data(asset,bytes),pixels,controls.facing,controls.unused);
    }
    public static StudioPackage disk(Path root,String file)throws IOException{
        if(!isFile(file))throw new IOException("Invalid package name");
        String id=file.substring(4,file.length()-4);
        var dir=StudioMaterial.directory(root).resolve(id);
        if(!Files.isDirectory(dir,NOFOLLOW_LINKS))throw new IOException("Missing package");
        return load(id,name->{
            Path path=dir.resolve(name);
            if(!Files.isDirectory(path.getParent(),NOFOLLOW_LINKS) || !Files.isRegularFile(path,NOFOLLOW_LINKS))
                throw new IOException("Missing "+name);
            return Files.newInputStream(path,NOFOLLOW_LINKS);
        });
    }
    public static List<Entry> catalog(Path root)throws IOException{
        List<Entry> entries=new ArrayList<>();
        try(var stream=Files.list(StudioMaterial.directory(root))){
            for(String id:stream.filter(p->Files.isDirectory(p,NOFOLLOW_LINKS)).map(p->p.getFileName().toString())
                .filter(StudioPackage::validId).sorted().toList()){
                try{
                    var material=disk(root,new Entry(id,"").file());
                    var def=material.definition;
                    if(!material.unused.isEmpty())System.getLogger("Rivet").log(System.Logger.Level.WARNING,
                        "Studio material "+id+": unused "+material.unused+". Use these parameters in the effect.rfx return value or remove them.");
                    entries.add(new Entry(id,def.name));
                }catch(Exception invalid){
                    System.getLogger("Rivet").log(System.Logger.Level.WARNING,"Studio package "+id+" skipped: "+invalid.getMessage());
                }
            }
        }
        return List.copyOf(entries);
    }
    public static StudioPackage bundled(String id)throws IOException{
        if(!validId(id))throw new IOException("Invalid package");
        return load(id,name->StudioPackage.class.getResourceAsStream("/rivet/studio/materials/"+id+"/"+name));
    }
}
