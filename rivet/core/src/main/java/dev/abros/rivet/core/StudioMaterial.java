package dev.abros.rivet.core;

import java.io.*;
import java.util.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import com.google.gson.*;
import static dev.abros.rivet.core.StudioProject.*;

/** Data-only authoring source. Resolve files on a worker and snapshot the result into the project. */
public record StudioMaterial(String name,List<Cue> layers) {
    public StudioMaterial{
        layers=List.copyOf(layers);
        if(name.isBlank() || name.length()>48 || layers.isEmpty())throw new IllegalArgumentException();
    }
    static Path directory(Path root)throws IOException{
        var dir=root.toRealPath();
        for(String part:List.of("rivet","studio","materials")){
            dir=dir.resolve(part);
            if(!Files.exists(dir,LinkOption.NOFOLLOW_LINKS))Files.createDirectory(dir);
            if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS))throw new IOException("Invalid material directory");
        }
        return dir;
    }
    private static boolean valid(String name){return name.matches("[\\p{L}0-9_-][\\p{L}0-9 _-]{0,40}\\.json");}
    public static List<String> files(Path root)throws IOException{
        try(var stream=Files.list(directory(root))){
            return stream.filter(p->Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS))
                .map(p->p.getFileName().toString()).filter(StudioMaterial::valid).sorted().toList();
        }
    }
    public static StudioMaterial read(Path root,String file)throws IOException{
        if(!valid(file))throw new IOException("Invalid material name");
        var path=directory(root).resolve(file);
        if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))throw new IOException("Missing material");
        return parse(root,source(path));
    }
    public static JsonObject source(Path path)throws IOException{
        if(!valid(path.getFileName().toString()) || !Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Invalid material file");
        try(var input=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)){
            var raw=input.readNBytes(StudioSequence.DOCUMENT_BYTES+1);
            if(raw.length>StudioSequence.DOCUMENT_BYTES)throw new IOException("Oversized material");
            return Json.parse(StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(raw)).toString(),StudioSequence.DOCUMENT_BYTES);
        }
    }
    public static synchronized void install(Path root,String file,JsonObject data,boolean commands)throws IOException{
        if(!valid(file) || data.toString().getBytes(StandardCharsets.UTF_8).length>StudioSequence.DOCUMENT_BYTES)throw new IOException("Invalid material");
        var material=parse(root,data);
        if(!commands && material.layers.stream().anyMatch(c->c.command()!=null))throw new SecurityException();

        Files.writeString(directory(root).resolve(file),data.toString(),StandardOpenOption.CREATE_NEW,LinkOption.NOFOLLOW_LINKS);
    }
    /** Portable layers never expose player groups, locks, ids or client file paths. */
    public static JsonObject export(String name,List<Cue> selected){
        var material=new StudioMaterial(name,selected);
        var data=new JsonObject();data.addProperty("name",material.name);
        var list=new JsonArray();
        int origin=selected.stream().mapToInt(Cue::start).min().orElseThrow();
        for(var cue:material.layers){
            var layer=Json.GSON.toJsonTree(cue).getAsJsonObject();
            for(var key:List.of("id","group","locked","disabled","image","sound"))layer.remove(key);
            layer.addProperty("start",cue.start()-origin);
            if(cue.asset()!=null)layer.addProperty("file",cue.asset().name());
            list.add(layer);
        }
        data.add("layers",list);
        if(data.toString().getBytes(StandardCharsets.UTF_8).length>StudioSequence.DOCUMENT_BYTES)throw new IllegalArgumentException();
        return data;
    }
    public static StudioMaterial parse(Path root,JsonObject data)throws IOException{
        return parse(root,data,new HashSet<>(),new int[]{20000});
    }
    private static StudioMaterial parse(Path root,JsonObject data,Set<String> stack,int[] budget)throws IOException{
        if(!data.keySet().equals(Set.of("name","layers")))
            throw new IOException("Invalid material");
        var layers=new ArrayList<Cue>();
        for(var element:data.getAsJsonArray("layers")){
            var layer=element.getAsJsonObject().deepCopy();
            if(--budget[0]<0)throw new IOException("Composition limit");
            if(layer.has("material")){
                if(!Set.of("material","start").containsAll(layer.keySet()))throw new IOException("Invalid reference");
                var name=Json.str(layer,"material");
                if(!valid(name) || stack.size()>=5 || !stack.add(name))throw new IOException("Recursive material");
                int offset=layer.has("start")?layer.get("start").getAsBigDecimal().intValueExact():0;
                if(offset<0 || offset>StudioSequence.MAX_TIME)throw new IOException("Invalid offset");
                var child=parse(root,source(directory(root).resolve(name)),stack,budget);
                stack.remove(name);
                for(var cue:child.layers){
                    if(offset+cue.start()+cue.duration()>StudioSequence.MAX_TIME)throw new IOException("Composition limit");
                    layers.add(new StudioSequence.Clip(cue,null).at(offset+cue.start(),cue.duration(),false).cue());
                }
                continue;
            }
            if(!Set.of("kind","text","styles","start","duration","effect","file","mix","keys","command","motion","pad","source").containsAll(layer.keySet()))
                throw new IOException("Unexpected field");
            if(layer.has("effect") && layer.getAsJsonObject("effect").has("package")){
                var effect=layer.getAsJsonObject("effect");
                String id=effect.remove("package").getAsString();
                if(effect.has("binding") || effect.has("type"))throw new IOException("Conflicting effect reference");
                var file=StudioAsset.load(root,new StudioPackage.Entry(id,"").file()).asset();
                var binding=new StudioBinding(file);
                if(effect.has("values")){
                    var values=new TreeMap<String,Double>();
                    for(var value:effect.remove("values").getAsJsonObject().entrySet())values.put(value.getKey(),value.getValue().getAsDouble());
                    binding=new StudioBinding(file,values,List.of());
                }
                effect.addProperty("type","PACKAGE");
                effect.add("binding",Json.GSON.toJsonTree(binding));
                if(!effect.has("size"))effect.addProperty("size",70);
            }
            if(layer.has("file")){
                var asset=StudioAsset.load(root,layer.remove("file").getAsString()).asset();
                if(asset.video() || asset.model()){
                    if(layer.has("effect"))throw new IOException("Unexpected media effect");
                    layer.add("effect",Json.GSON.toJsonTree(new StudioEffect(StudioEffect.Type.PACKAGE,100,null,null,null,null,new StudioBinding(asset))));
                }else layer.add(asset.audio()?"sound":"image",Json.GSON.toJsonTree(asset));
            }
            if(!layer.has("text"))layer.addProperty("text","");
            if(!layer.has("start"))layer.addProperty("start",0);
            layer.addProperty("id",UUID.randomUUID().toString());
            var cue=Json.GSON.fromJson(layer,Cue.class);
            if(!Json.GSON.toJsonTree(cue).equals(layer) || cue.start()>StudioSequence.MAX_TIME-cue.duration())throw new IOException("Invalid layer");
            layers.add(cue);
        }
        var result=new StudioMaterial(Json.str(data,"name"),layers);
        if(Json.GSON.toJsonTree(result).toString().getBytes(StandardCharsets.UTF_8).length>StudioSequence.DOCUMENT_BYTES)
            throw new IOException("Oversized material");
        return result;
    }
}
