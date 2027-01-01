package dev.abros.rivet.core;

import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.toml.TomlParser;
import com.google.gson.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.io.*;
import java.util.*;
import java.util.function.Function;

/** Immutable, server-only startup snapshot. Never send or log this configuration. */
public final class ServerSettings {
    private final Map<String,Object> values;
    private final FeatureModules modules;
    private ServerSettings(Map<String,Object> values){
        this.values=Map.copyOf(values);
        this.modules=FeatureModules.from(this);
        validate();
    }
    @Override public String toString(){return "Rivet server settings (credentials hidden)";}
    public static String template() throws IOException {
        try(var in=ServerSettings.class.getResourceAsStream("/rivet-server.toml")){
            if(in==null)throw new IOException("Missing Rivet configuration template");
            return new String(in.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
        }
    }
    public static synchronized ServerSettings load(Path root)throws IOException {
        Path file=root.resolve("config/rivet-server.toml");
        if(Files.isSymbolicLink(file))throw invalid("файл не должен быть символической ссылкой");
        if(!Files.exists(file)){
            Files.createDirectories(file.getParent());
            try{Files.createFile(file,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));}
            catch(UnsupportedOperationException unsupported){Files.createFile(file);}
            Files.writeString(file,template());
        }
        if(Files.size(file)>65536)throw invalid("размер файла превышает 64 КиБ");
        String original=Files.readString(file);
        parse(original); // Validate before changing an owner's file.
        String expanded=expand(cleanRetired(upgradeNameplates(original)));
        if(!expanded.equals(original)){
            parse(expanded);
            if(expanded.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>65536)throw invalid("дополненный файл превышает 64 КиБ");
            if(!Files.readString(file).equals(original))throw new IOException("Rivet configuration changed while preparing update; retry startup");
            Path backup=Files.createTempFile(file.getParent(),"rivet-server-",".toml.bak");
            Files.copy(file,backup,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.COPY_ATTRIBUTES);
            Path pending=Files.createTempFile(file.getParent(),".rivet-server-",".tmp");
            try{
                Files.copy(file,pending,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.COPY_ATTRIBUTES);
                Files.writeString(pending,expanded);
                try{Files.move(pending,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
                catch(AtomicMoveNotSupportedException unsupported){Files.move(pending,file,StandardCopyOption.REPLACE_EXISTING);}
            }finally{Files.deleteIfExists(pending);}
        }
        return parse(expanded);
    }
    /** Add only absent template fields; existing text, including secrets and comments, stays intact. */
    private static String expand(String original)throws IOException{
        var present=flatten(new TomlParser().parse(original));
        var additions=new LinkedHashMap<String,StringBuilder>();
        String section="";var comments=new StringBuilder();
        for(String line:template().replace("\r\n","\n").split("\n")){
            if(line.startsWith("[")){section=line.substring(1,line.indexOf(']'));comments.setLength(0);}
            else if(line.isBlank()||line.stripLeading().startsWith("#"))comments.append(line).append('\n');
            else{
                String key=line.substring(0,line.indexOf('=')).strip();
                if(!present.containsKey(section+"."+key))additions.computeIfAbsent(section,k->new StringBuilder()).append(comments).append(line).append('\n');
                comments.setLength(0);
            }
        }
        if(additions.isEmpty())return original;
        String newline=original.contains("\r\n")?"\r\n":"\n";
        var headers=new ArrayList<ConfigHeader>();String quote="";int offset=0;
        for(String line:original.split("(?<=\n)",-1)){
            if(quote.isEmpty()){
                var match=java.util.regex.Pattern.compile("^\\s*\\[([^\\[].*)]\\s*(?:#.*)?$").matcher(line.strip());
                if(match.matches()){
                    var parsed=flatten(new TomlParser().parse("["+match.group(1)+"]\n__rivet_section_probe = true\n"));
                    String path=parsed.keySet().iterator().next();headers.add(new ConfigHeader(path.substring(0,path.lastIndexOf('.')),offset));
                }
            }
            quote=multilineQuote(line,quote);offset+=line.length();
        }
        var insertions=new TreeMap<Integer,StringBuilder>();
        for(var entry:additions.entrySet()){
            int index=-1;for(int n=0;n<headers.size();n++)if(headers.get(n).section().equals(entry.getKey())){index=n;break;}
            if(index>=0){int at=index+1<headers.size()?headers.get(index+1).offset():original.length();insertions.computeIfAbsent(at,k->new StringBuilder()).append(newline).append(entry.getValue().toString().replace("\n",newline));}
            else if(present.keySet().stream().anyMatch(key->key.startsWith(entry.getKey()+"."))){
                // A section written as root-level dotted keys must keep that TOML representation.
                int at=headers.isEmpty()?original.length():headers.getFirst().offset();
                StringBuilder text=insertions.computeIfAbsent(at,k->new StringBuilder());text.append(newline);
                for(String line:entry.getValue().toString().split("\n"))text.append(line.isBlank()||line.stripLeading().startsWith("#")?line:entry.getKey()+"."+line).append(newline);
            }else insertions.computeIfAbsent(original.length(),k->new StringBuilder()).append(newline).append('[').append(entry.getKey()).append(']').append(newline).append(entry.getValue().toString().replace("\n",newline));
        }
        var result=new StringBuilder(original);for(var entry:insertions.descendingMap().entrySet())result.insert(entry.getKey(),entry.getValue());return result.toString();
    }
    /** Preserve the meaning of older booleans and the owner's TOML formatting. */
    private static String upgradeNameplates(String original){
        var out=new StringBuilder();String section="",quote="";
        for(String line:original.split("(?<=\n)",-1)){
            if(quote.isEmpty()){
                String trimmed=line.strip();
                if(trimmed.matches("\\[([^\\[].*)]\\s*(?:#.*)?")){
                    var parsed=flatten(new TomlParser().parse(trimmed+"\n__rivet_section_probe = true\n"));
                    String path=parsed.keySet().iterator().next();section=path.substring(0,path.lastIndexOf('.'));
                }else{
                    var match=java.util.regex.Pattern.compile("^(\\s*[^=]+?\\s*=\\s*)(true|false)(\\s*(?:#.*)?(?:\\r?\\n)?)$").matcher(line);
                    if(match.matches()&&!trimmed.startsWith("#")){
                        String header=section.isEmpty()?"":"["+section+"]\n";
                        var parsed=flatten(new TomlParser().parse(header+line));
                        if(parsed.containsKey("display.nameplates")){
                            String newline=line.endsWith("\r\n")?"\r\n":"\n";
                            out.append("# nameplates: \"rivet\", \"base\" или \"hidden\" (клиенты Rivet)."+newline);
                            line=match.group(1)+"\""+(match.group(2).equals("true")?"rivet":"base")+"\""+match.group(3);
                        }
                    }
                }
            }
            out.append(line);quote=multilineQuote(line,quote);
        }
        return out.toString();
    }
    /** Edit complete TOML statements, leaving unrelated values, comments and credentials verbatim. */
    private static String cleanRetired(String original){
        var out=new StringBuilder();var statement=new StringBuilder();String header="",section="",quote="";
        String newline=original.contains("\r\n")?"\r\n":"\n";
        for(String line:original.split("(?<=\n)",-1)){
            String trimmed=line.strip();
            if(statement.isEmpty()&&(trimmed.isEmpty()||trimmed.startsWith("#"))){out.append(updateStockComment(line));continue;}
            if(statement.isEmpty()&&trimmed.matches("\\[([^\\[].*)]\\s*(?:#.*)?")){
                var parsed=flatten(new TomlParser().parse(trimmed+"\n__rivet_section_probe = true\n"));
                String path=parsed.keySet().iterator().next();section=path.substring(0,path.lastIndexOf('.'));
                header=trimmed+"\n";
                if(!RetiredFeatures.contains(section))out.append(line);
                continue;
            }
            statement.append(line);
            quote=multilineQuote(line,quote);if(!quote.isEmpty())continue;
            Map<String,Object> parsed;
            try{parsed=flatten(new TomlParser().parse(header+statement));}catch(RuntimeException incomplete){continue;}
            if(parsed.size()!=1){out.append(statement);statement.setLength(0);continue;}
            String key=parsed.keySet().iterator().next();
            boolean retired=key.equals("community.categories")||RetiredFeatures.IDS.stream().anyMatch(id->key.equals(id+".enabled"))||Set.of("tasks.maxPerOwner","tasks.maxSubtasks","tasks.maxComments").contains(key);
            if(key.equals("community.sections")&&parsed.get(key) instanceof List<?> list){
                var active=list.stream().filter(v->!(v instanceof String id)||!RetiredFeatures.contains(id)).toList();
                if(active.size()!=list.size()){
                    String prefix=statement.substring(0,statement.indexOf("=")+1);
                    out.append(prefix).append(' ').append(Json.GSON.toJson(active)).append(newline);
                }else out.append(statement);
            }else if(!retired)out.append(statement);
            statement.setLength(0);
        }
        if(!statement.isEmpty())throw invalid("не удалось обновить конфигурацию");
        return out.toString();
    }
    private static String updateStockComment(String line){
        if(line.strip().equals("# Необязательные категории доски, до 20 уникальных названий по 40 символов."))return "";
        return line
            .replace("Справочник: SERVER_GUIDE.md.","Справочник: https://abrosdaniel.github.io/rivet/server/configuration/")
            .replace("# Сохранённых скинов на игрока: 1–5.","# Сохранённых скинов на игрока: 1–8.")
            .replace("# Требуется доступная интеграция Plasmo Voice.","# Требуется доступная интеграция Plasmo Voice или Simple Voice Chat.")
            .replace("# true — включено для клиентов Rivet; false — обычное имя Minecraft.","# nameplates: \"rivet\", \"base\" или \"hidden\" (клиенты Rivet).");
    }
    private record ConfigHeader(String section,int offset){}
    private static String multilineQuote(String line,String quote){
        for(int n=0;n<line.length();n++){
            if(!quote.isEmpty()){
                if(quote.equals("\"\"\"")&&line.charAt(n)==92){n++;continue;}
                if(line.startsWith(quote,n)){n+=2;quote="";}
            }else{
                char c=line.charAt(n);if(c=='#')break;
                if(c=='\''||c=='"'){
                    String triple=String.valueOf(c).repeat(3);
                    if(line.startsWith(triple,n)){quote=triple;n+=2;}
                    else while(++n<line.length()){if(c=='"'&&line.charAt(n)==92)n++;else if(line.charAt(n)==c)break;}
                }
            }
        }return quote;
    }
    public static ServerSettings parse(String text){
        Map<String,Object> values,defaults;
        try{values=flatten(new TomlParser().parse(text));defaults=flatten(new TomlParser().parse(template()));}
        catch(Exception failure){throw invalid("ошибка TOML: проверьте кавычки, типы и повторяющиеся параметры (значения скрыты)");}
        // Preview builds used KiB. Preserve any stricter owner policy until the old keys are removed.
        // Older files may specify these budgets. Never write tuning keys to new servers.
        studioDefaults(defaults);
        for(String key:List.of("studio.mediaKiB","studio.mediaFiles"))if(values.containsKey(key))defaults.put(key,1);
        // Accept published configuration without reintroducing retired switches in new files.
        // The feature policy rejects these domains regardless of their preserved values.
        for(String id:RetiredFeatures.IDS){defaults.put(id+".enabled",false);values.put(id+".enabled",false);}
        defaults.put("community.categories",List.of());
        // Obsolete task limits are accepted for migration, but never become runtime settings.
        for(String key:List.of("tasks.maxPerOwner","tasks.maxSubtasks","tasks.maxComments"))values.remove(key);
        // Preserve old boolean semantics while the file is upgraded to explicit modes.
        if(values.get("display.nameplates") instanceof Boolean old)values.put("display.nameplates",old?"rivet":"base");
        // Obsolete punishment defaults are ignored, so existing production configs still load.
        values.remove("map.sharing");values.remove("map.shareTiles");values.remove("project.repository");values.remove("project.requirePack");
        values.remove("chat.allowItems");values.remove("integrations.luckperms");values.remove("display.chatMode");values.remove("votes.actions.banMinutes");values.remove("votes.actions.muteMinutes");
        for(var e:defaults.entrySet())if(!values.containsKey(e.getKey())&&List.of("studio.","trade.","api.","statistics.","skins.","votes.","community.","menu.","updates.","retention.","chat.","display.","tasks.","spark.","groups.","storage.","board.","events.","polls.","ideas.","reports.","server.","pack.","map.").stream().anyMatch(e.getKey()::startsWith))values.put(e.getKey(),e.getValue());
        values.putIfAbsent("auth.totp",defaults.get("auth.totp"));
        var missing=new TreeSet<>(defaults.keySet());missing.removeAll(values.keySet());
        if(!missing.isEmpty())throw invalid("отсутствуют обязательные параметры: "+String.join(", ",missing)+"; сверяйтесь с https://abrosdaniel.github.io/rivet/server/configuration/");
        var unknown=new TreeSet<>(values.keySet());unknown.removeAll(defaults.keySet());
        if(!unknown.isEmpty()){String keys=unknown.stream().limit(10).map(key->key.length()<=80&&key.matches("[A-Za-z][A-Za-z0-9_.-]*")?key:"<некорректное имя>").collect(java.util.stream.Collectors.joining(", "));throw invalid("неизвестные параметры: "+keys+"; проверьте имя параметра и заголовок [раздела]");}
        for(var e:defaults.entrySet()){
            Object v=values.get(e.getKey()),d=e.getValue();
            if(d instanceof String&&!(v instanceof String)||d instanceof Boolean&&!(v instanceof Boolean)||d instanceof Number&&!(v instanceof Integer||v instanceof Long)||d instanceof List&&!(v instanceof List))throw invalid("неверный тип поля "+e.getKey());
        }
        return new ServerSettings(values);
    }
    private static Map<String,Object> flatten(UnmodifiableConfig config){var out=new HashMap<String,Object>();flatten(config,"",out);return out;}
    private static void flatten(UnmodifiableConfig c,String prefix,Map<String,Object> out){for(var e:c.entrySet()){String key=prefix+e.getKey();Object v=e.getValue();if(v instanceof UnmodifiableConfig child)flatten(child,key+".",out);else out.put(key,v);}}
    public JsonObject preview(ServerSettings next){var result=new JsonObject();var changes=new JsonArray();for(String key:new TreeSet<>(values.keySet()))if(!Objects.equals(values.get(key),next.values.get(key))){var entry=new JsonObject();entry.addProperty("key",key);boolean live=key.startsWith("menu.")||key.startsWith("community.");entry.addProperty("live",live);if(live){entry.add("before",key.equals("menu.links")?menu().get("links"):Json.GSON.toJsonTree(values.get(key)));entry.add("after",key.equals("menu.links")?next.menu().get("links"):Json.GSON.toJsonTree(next.values.get(key)));}changes.add(entry);}result.add("changes",changes);return result;}
    public ServerSettings liveFrom(ServerSettings next){var merged=new HashMap<>(values);next.values.forEach((key,value)->{if(key.startsWith("menu.")||key.startsWith("community."))merged.put(key,value);});return new ServerSettings(merged);}
    public String text(String key){return (String)values.get(key);}
    private static void studioDefaults(Map<String,Object> defaults){
        defaults.put("studio.cameraDistance",4096);
        defaults.put("studio.maxImagePixels",8388608);
        defaults.put("studio.maxFileMiB",10);
        defaults.put("studio.modelFileMiB",64);
        defaults.put("studio.modelTriangles",2000000);
        defaults.put("studio.modelTextureSide",8192);
        defaults.put("studio.modelBones",4096);
        defaults.put("studio.modelAnimations",4096);
        defaults.put("studio.modelNodes",16384);
        defaults.put("studio.modelParts",8192);
        defaults.put("studio.modelTracks",65536);
        defaults.put("studio.modelTextures",1024);
        defaults.put("studio.modelVertices",2000000);
        defaults.put("studio.modelKeys",1000000);
        defaults.put("studio.modelDrawCalls",16384);
        defaults.put("studio.modelCacheMiB",512);
        defaults.put("studio.modelIdleSeconds",120);
        defaults.put("studio.modelDistance",1024);
        defaults.put("studio.readyHoldSeconds",120);
        defaults.put("studio.readyWorldSeconds",15);
        defaults.put("studio.modelTexturePixels",67108864);
        defaults.put("studio.projectModelMiB",512);
        defaults.put("studio.maxProjectMediaMiB",50);
        defaults.put("studio.maxProjectFiles",64);
        defaults.put("studio.maxProjectPixels",8388608);
        defaults.put("studio.maxLibraryFiles",1000);
        defaults.put("studio.maxConcurrentUploads",16);
        defaults.put("studio.uploadBufferMiB",64);
        defaults.put("studio.serverMediaCacheMiB",64);
        defaults.put("studio.serverMediaCacheFiles",512);
        defaults.put("studio.mediaBlocksPerTick",160);
        defaults.put("studio.viewerBandwidthKiBps",8192);
        defaults.put("studio.mediaIdleSeconds",60);
        defaults.put("studio.mediaCacheMiB",512);
        defaults.put("studio.mediaCacheFiles",512);
        defaults.put("studio.cameraRadius",3);
        defaults.put("studio.cameraPackets",8);
    }
    public int studioFileKiB(){return Math.min(number("studio.maxFileMiB")*1024,values.containsKey("studio.mediaKiB")?number("studio.mediaKiB"):65536);}
    public int studioLibraryFiles(){return Math.min(number("studio.maxLibraryFiles"),values.containsKey("studio.mediaFiles")?number("studio.mediaFiles"):4096);}
    public boolean flag(String key){return (Boolean)values.get(key);}
    public java.util.List<dev.abros.rivet.core.pack.PackRoutes.Route> packRoutes(){return dev.abros.rivet.core.pack.PackRoutes.config((java.util.List<?>)values.get("pack.network.routes"));}
    public java.util.List<String> strings(String key){var result=new java.util.ArrayList<String>();for(Object item:(java.util.List<?>)values.get(key)){if(!(item instanceof String value))throw invalid(key+": ожидаются строки");result.add(value);}return java.util.List.copyOf(result);}
    public java.util.List<dev.abros.rivet.core.api.TerrainProfiles.Spec> terrainProfiles(){return dev.abros.rivet.core.api.TerrainProfiles.parse((java.util.List<?>)values.get("api.terrain.profiles"));}
    public int number(String key){return Math.toIntExact(((Number)values.get(key)).longValue());}
    private void range(String key,int min,int max){long n=((Number)values.get(key)).longValue();if(n<min||n>max)throw invalid(key+": допустимо "+min+"–"+max);}
    public FeatureModules modules(){return modules;}
    private void validate(){
        if(values.containsKey("studio.mediaKiB"))range("studio.mediaKiB",1,16384);
        if(values.containsKey("studio.mediaFiles"))range("studio.mediaFiles",1,4096);
        range("studio.storageMiB",1,32768);
        range("studio.maxImagePixels",1,16777216);
        range("studio.modelFileMiB",1,64);range("studio.videoFileMiB",1,16384);range("studio.videoLibraryMiB",1,262144);
        range("studio.modelTriangles",1,2000000);
        range("studio.modelTextureSide",1,8192);
        range("studio.modelBones",0,4096);
        range("studio.modelAnimations",0,4096);
        range("studio.readyWorldSeconds",1,3600);
        range("studio.readyHoldSeconds",1,86400);
        range("studio.modelNodes",1,16384);
        range("studio.modelParts",1,8192);
        range("studio.modelTracks",0,65536);
        range("studio.modelTextures",0,1024);
        range("studio.modelVertices",3,2000000);
        range("studio.modelKeys",1,1000000);
        range("studio.modelDrawCalls",1,16384);
        range("studio.modelCacheMiB",0,1024);
        range("studio.modelIdleSeconds",1,86400);
        range("studio.modelDistance",1,30000000);
        range("studio.modelTexturePixels",1,67108864);
        range("studio.projectModelMiB",1,1024);
        range("studio.maxFileMiB",1,64);range("studio.maxProjectMediaMiB",1,256);
        range("studio.maxProjectFiles",1,64);range("studio.maxProjectPixels",1,16777216);
        range("studio.maxLibraryFiles",1,4096);range("studio.maxLibraryMiB",1,32768);
        if(number("studio.mediaBandwidthKiBps")!=0)range("studio.mediaBandwidthKiBps",64,225280);range("studio.viewerBandwidthKiBps",64,225280);
        range("studio.maxConcurrentUploads",1,16);range("studio.uploadBufferMiB",1,256);
        range("studio.serverMediaCacheMiB",0,64);range("studio.serverMediaCacheFiles",1,512);
        range("studio.mediaBlocksPerTick",1,StudioDelivery.MAX_PER_TICK);
        range("studio.mediaIdleSeconds",30,600);range("studio.mediaCacheMiB",0,512);range("studio.mediaCacheFiles",1,2048);
        range("studio.cameraDistance",0,30000000);range("studio.cameraRadius",0,5);range("studio.cameraPackets",1,32);
        range("trade.days",1,365);range("trade.maxOutgoing",1,100);range("trade.maxPositions",16,1024);range("trade.radius",0,100000);
        var terrain=dev.abros.rivet.core.api.TerrainSettings.from(this);flag("api.terrain.isometric");
        dev.abros.rivet.core.api.TerrainProfiles.masked(terrain,strings("api.terrain.publicHidden"));
        for(var profile:terrainProfiles())dev.abros.rivet.core.api.TerrainProfiles.masked(terrain,profile.hidden());
        dev.abros.rivet.core.api.RestSettings.from(this);
        dev.abros.rivet.core.api.WebSocketSettings.from(this);
        if(flag("api.http.enabled")&&flag("api.websocket.enabled")&&number("api.http.port")==number("api.websocket.port"))throw new IllegalArgumentException("API listener ports must differ");
        dev.abros.rivet.core.api.BrowserTickets.Limits.from(this);
        if(number("api.sessionHours")<1||number("api.sessionHours")>720||number("api.sessionLimit")<1||number("api.sessionLimit")>10000)throw new IllegalArgumentException("Invalid API session limits");
        range("api.keyLimit",1,4096);range("api.appKeyLimit",1,64);range("api.requestsPerMinute",1,100000);range("api.maxKeyDays",1,3650);range("api.keyRetentionDays",1,365);range("api.auditEntries",100,100000);
        range("map.nearbyRadius",1,4096);
        range("pack.protection.connectionsPerAddress",1,64);range("pack.protection.requestsPerSecond",1,1000);range("pack.protection.idleSeconds",1,300);range("pack.protection.queueSeconds",1,600);
        packRoutes();range("pack.network.port",1,65535);range("pack.network.publicPort",1,65535);
        range("pack.downloads.totalMiB",0,1000000);range("pack.downloads.clientMiB",0,1000000);range("pack.downloads.concurrent",0,Integer.MAX_VALUE);
        String packDirectory=text("pack.directory");
        if(packDirectory.isBlank()||Path.of(packDirectory).isAbsolute()||Path.of(packDirectory).normalize().startsWith(".."))throw invalid("pack.directory: ожидается относительная папка внутри сервера");
        if(text("pack.network.bind").isBlank()||text("pack.network.host").length()>253||text("pack.network.host").contains("/")||text("pack.network.host").chars().anyMatch(Character::isWhitespace))throw invalid("pack.network: ожидается адрес без протокола и пути");
        range("retention.reportDays",1,365);range("retention.trashDays",1,365);range("retention.auditEntries",100,100000);skins();range("connection.handshakeTimeout",3,60);range("auth.minPasswordLength",6,128);
        range("spark.minTps",1,20);range("spark.maxMspt",1,1000);range("spark.durationSeconds",1,3600);range("spark.cooldownSeconds",1,86400);
        range("database.port",1,65535);range("database.pool",2,32);
        if(!Set.of("optional","staff","all").contains(text("auth.totp")))throw invalid("auth.totp: optional, staff или all");
        if(!Set.of("false","base","hybrid").contains(text("auth.mode")))throw invalid("auth.mode: ожидается строка false, base или hybrid");
        if(text("menu.help").length()>2000)throw invalid("menu.help: максимум 2000 символов");
        String env=text("database.passwordEnv");if(!env.isEmpty()&&!env.matches("[A-Za-z_][A-Za-z0-9_]*"))throw invalid("database.passwordEnv: неверное имя переменной");
        for(String key:List.of("display.tab"))if(!Set.of("auto","rivet","compatible").contains(text(key)))throw invalid(key+": auto, rivet или compatible");
        if(!Set.of("rivet","base","hidden").contains(text("display.nameplates")))throw invalid("display.nameplates: rivet, base или hidden в кавычках");
        for(String key:List.of("chat.localName","chat.globalName","chat.personalName"))if(text(key).codePointCount(0,text(key).length())>40||text(key).codePoints().anyMatch(Character::isISOControl))throw invalid(key+": до 40 символов, без переводов строк");
        for(String key:List.of("chat.localColor","chat.globalColor","chat.groupColor","chat.personalColor"))if(!text(key).matches("#[0-9a-fA-F]{6}"))throw invalid(key+": ожидается цвет #RRGGBB в кавычках");
        String localEmptyMessage=text("chat.localEmptyMessage");
        if(localEmptyMessage.isBlank()||localEmptyMessage.length()>512||localEmptyMessage.codePoints().anyMatch(Character::isISOControl))throw invalid("chat.localEmptyMessage: 1–512 символов, без переводов строк");
        String globalTrigger=text("chat.globalTrigger"),groupTrigger=text("chat.groupTrigger");
        String localTrigger=text("chat.localTrigger");
        var triggers=List.of(globalTrigger,groupTrigger,localTrigger,text("chat.personalTrigger"));
        if(triggers.stream().filter(String::isEmpty).count()>1)throw invalid("только один канал чата может иметь пустой триггер");
        for(String trigger:triggers)if(trigger.length()>8||trigger.startsWith("/")||trigger.contains(":")||trigger.codePoints().anyMatch(c->Character.isWhitespace(c)||Character.isSpaceChar(c)||Character.isISOControl(c)))throw invalid("chat.globalTrigger/chat.groupTrigger/chat.localTrigger/chat.personalTrigger: пусто или 1–8 символов, без пробелов, двоеточия и начального /");
        for(int i=0;i<triggers.size();i++)for(int j=i+1;j<triggers.size();j++)if(!triggers.get(i).isEmpty()&&!triggers.get(j).isEmpty()&&(triggers.get(i).startsWith(triggers.get(j))||triggers.get(j).startsWith(triggers.get(i))))throw invalid("триггеры чата не должны совпадать или начинаться друг с друга");
        ChatFormat.parse(text("chat.format"),false);ChatFormat.parse(text("chat.channelFormat"),true);
        if(number("chat.history")<0||number("chat.history")>1000)throw invalid("chat.history: 0–1000");
        if(number("chat.historyDays")<1||number("chat.historyDays")>365)throw invalid("chat.historyDays: 1–365");
        if(number("chat.localRadius")<1||number("chat.localRadius")>1000)throw invalid("chat.localRadius: 1–1000");
        try{votes();community();menu();new DatabaseSettings(text("database.host"),number("database.port"),text("database.database"),text("database.username"),"validation",text("database.sslMode"),text("database.sslCert"),number("database.pool"));}
        catch(Exception failure){throw invalid("проверьте диапазоны votes, списки community, ссылки menu и параметры database; значения скрыты");}
    }
    public DatabaseSettings database(){return database(System::getenv);}
    DatabaseSettings database(Function<String,String> environment){
        String env=text("database.passwordEnv"),password=env.isEmpty()?text("database.password"):environment.apply(env);
        if(password==null||password.isBlank())throw invalid("заполните database.password или заданную переменную database.passwordEnv");
        return new DatabaseSettings(text("database.host"),number("database.port"),text("database.database"),text("database.username"),password,text("database.sslMode"),text("database.sslCert"),number("database.pool"));
    }
    public dev.abros.rivet.core.skins.SkinSettings skins(){return new dev.abros.rivet.core.skins.SkinSettings(flag("skins.enabled"),number("skins.maxSizeMiB"),number("skins.maxPerPlayer"),text("skins.fallback"),flag("skins.capes"),number("skins.maxCapesPerPlayer"),number("skins.maxCapeSizeKiB"),number("skins.maxOutfitsPerPlayer"),number("skins.maxResolution"),number("skins.maxCapeResolution"));}
    public SparkTimeline.AlertSettings sparkAlerts(){return new SparkTimeline.AlertSettings(number("spark.minTps"),number("spark.maxMspt"),number("spark.durationSeconds"),number("spark.cooldownSeconds"));}
    public PlayerStatistics.Settings statistics(){return new PlayerStatistics.Settings(flag("statistics.firstJoin"),flag("statistics.lastActivity"),flag("statistics.playTime"),flag("statistics.session"),flag("statistics.deaths"));}
    public ModerationVotes.Settings votes(){return new ModerationVotes.Settings(flag("votes.enabled"),number("votes.minPlayers"),number("votes.durationSeconds"),number("votes.minPlayMinutes"),number("votes.initiatorCooldownMinutes"),number("votes.targetCooldownMinutes"),flag("votes.actions.kick"),flag("votes.actions.ban"),flag("votes.actions.mute"));}
    public JsonObject community(){var j=new JsonObject();j.addProperty("groupsTitle",text("community.groupsTitle"));j.addProperty("maxMemberships",number("community.maxMemberships"));for(String key:List.of("categories","groupTypes","sections")){var a=new JsonArray();for(Object v:(List<?>)values.get("community."+key)){if(!(v instanceof String s))throw invalid("community."+key+": ожидаются строки");a.add(s);}j.add(key,a);}return CommunityStore.validateConfig(j);}
    public JsonObject menu(){var j=new JsonObject();var a=new JsonArray();for(Object v:(List<?>)values.get("menu.links")){if(!(v instanceof UnmodifiableConfig c))throw invalid("menu.links: ожидаются name и url");var link=new JsonObject();for(var e:c.entrySet()){if(!(e.getValue() instanceof String s))throw invalid("menu.links: ожидаются строки");link.addProperty(e.getKey(),s);}a.add(link);}j.add("links",a);return ServerMenuData.validate(j);}
    private static IllegalArgumentException invalid(String detail){return new IllegalArgumentException("Rivet: config/rivet-server.toml — "+detail+". Запуск остановлен.");}
}
