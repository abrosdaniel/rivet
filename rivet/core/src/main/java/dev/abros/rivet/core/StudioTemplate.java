package dev.abros.rivet.core;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.UUID;

/** Metadata-only portable project. No archive extraction, server paths or participant identities. */
public final class StudioTemplate {
    private static final int LIMIT=StudioSequence.DOCUMENT_BYTES;
    private StudioTemplate(){}

    public static Path export(Path game,StudioProject project)throws IOException{
        if(project.hasCommands() || project.hasActorTarget() || project.hasMedia())throw new IOException("Nonportable references");
        var data=StudioProject.decode(project.json()).json();
        data.remove("id");data.remove("owner");data.remove("revision");
        return write(game,data);
    }

    /** Format 2 is a separate document. Group names survive, memberships do not. */
    public static Path export(Path game,StudioSequence project)throws IOException{
        var data=project.json();
        if(project.organization()!=null){
            var groups=data.getAsJsonObject("organization").getAsJsonObject("groups");
            for(var key:project.library().groups().keySet())groups.add(key,new com.google.gson.JsonArray());
        }
        data.remove("id");data.remove("owner");data.remove("revision");
        return write(game,data);
    }

    private static Path write(Path game,com.google.gson.JsonObject data)throws IOException{
        var folder=game.toRealPath();
        for(String part:new String[]{"rivet","studio","templates"}){
            folder=folder.resolve(part);
            if(!Files.exists(folder,LinkOption.NOFOLLOW_LINKS))Files.createDirectory(folder);
            if(!Files.isDirectory(folder,LinkOption.NOFOLLOW_LINKS))throw new IOException("Invalid template directory");
        }
        var file=folder.resolve("show-"+UUID.randomUUID()+".rivetstudio");
        return Files.writeString(file,data.toString(),StandardOpenOption.CREATE_NEW);
    }

    private static com.google.gson.JsonObject source(Path path,int limit)throws IOException{
        if(!path.getFileName().toString().endsWith(".rivetstudio") || !Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Expected a Studio file");
        byte[] bytes;
        try(var in=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)){
            bytes=in.readNBytes(limit+1);
        }
        if(bytes.length>limit)throw new IOException("Project too large");
        return Json.parse(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString(),limit);
    }
    public static StudioSequence readSequence(Path path,UUID owner)throws IOException{
        var data=source(path,StudioSequence.DOCUMENT_BYTES);
        if(!java.util.Set.of("format","name","length","anchored","anchors","tracks","camera","organization")
            .containsAll(data.keySet()))throw new IOException("Invalid template fields");
        data.addProperty("owner",owner.toString());
        data.addProperty("id",UUID.randomUUID().toString());
        data.addProperty("revision",0);
        var project=StudioSequence.decode(data);
        if(project.library().groups().values().stream().anyMatch(group->!group.isEmpty()))
            throw new IOException("Template contains participant identities");
        project.version(1).storage();
        return project;
    }

    public static StudioProject read(Path path,UUID owner)throws IOException{
        var data=source(path,LIMIT);
        if(!data.keySet().equals(java.util.Set.of("format","name","scenes")))throw new IOException("Invalid template fields");
        data.addProperty("owner",owner.toString());
        data.addProperty("id",UUID.randomUUID().toString());
        data.addProperty("revision",0);
        var project=StudioProject.decode(data);
        if(project.hasCommands() || project.hasActorTarget() || project.hasMedia())throw new IOException("External references are not supported");
        return project;
    }
}
