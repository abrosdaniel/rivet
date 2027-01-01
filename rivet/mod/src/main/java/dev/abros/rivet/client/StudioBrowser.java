package dev.abros.rivet.client;

import dev.abros.rivet.core.StudioSequence.Organization;
import java.util.*;

/** A filtered tree of source materials and per-project shortcuts. */
final class StudioBrowser {
    record Item(String id,String name,String icon,Runnable add){}
    record Row(String path,String label,int depth,Item item,int count,boolean open){
        boolean folder(){return item==null;}
        boolean custom(){return path.startsWith("/");}
    }
    private final Map<String,List<Item>> types=new LinkedHashMap<>();
    private final Map<String,Item> byId=new LinkedHashMap<>();
    private final Set<String> expanded=new HashSet<>(Set.of("effects"));
    String query="",selected="";
    int top;

    private List<Item> spatial;
    List<Item> worldItems(){
        if(spatial==null)spatial=java.util.stream.Stream.of("effects","particlesBin","videoBin","modelsBin","audioBin","serverFiles")
            .flatMap(type->types.getOrDefault(type,List.of()).stream())
            .filter(i->i.add()!=null && (!i.id().startsWith("fx.") ||
                !dev.abros.rivet.core.StudioEffect.Type.valueOf(i.id().substring(3)).screenOnly())).toList();
        return spatial;
    }
    void clear(){spatial=null;types.clear();byId.clear();}
    void add(String type,Item item){
        spatial=null;
        types.computeIfAbsent(type,k->new ArrayList<>()).add(item);
        byId.put(item.id,item);
    }
    void expand(String key){expanded.add(key);}
    void toggle(String path){
        if(!expanded.add(path))expanded.remove(path);
        selected=path.startsWith("/")?path.substring(1):"";
    }
    void reveal(String path){
        selected=path;
        while(!path.isEmpty()){
            expanded.add("/"+path);
            int i=path.lastIndexOf('/');
            path=i<0?"":path.substring(0,i);
        }
    }
    final Map<String,String> tags=new HashMap<>();
    private boolean tagged(Item item){return matches(tags.getOrDefault(item.id,""));}
    private boolean matches(String name){return name.toLowerCase(Locale.ROOT).contains(query.strip().toLowerCase(Locale.ROOT));}
    List<Row> rows(Organization org){
        var rows=new ArrayList<Row>();
        for(var entry:org.folders().entrySet()){
            String path=entry.getKey();
            int slash=path.lastIndexOf('/');
            if(query.isBlank() && slash>=0 && !visible(path.substring(0,slash)))continue;
            var items=entry.getValue().stream().map(id->byId.getOrDefault(id,new Item(id,Client.text("studio.missingRef")+" "+id,UiIcons.FOLDER,null))).toList();
            append(rows,"/"+path,path.substring(slash+1),path.split("/").length-1,items);
        }
        types.forEach((type,items)->append(rows,type,Client.text("studio."+type),0,items));
        for(int i=0;i<rows.size();i++){
            var row=rows.get(i);
            if(!row.custom() || !row.folder())continue;
            int children=0;
            for(var key:org.folders().keySet()){
                int slash=key.lastIndexOf('/');
                if(slash>=0 && row.path.equals("/"+key.substring(0,slash)))children++;
            }
            if(children>0)rows.set(i,new Row(row.path,row.label,row.depth,null,row.count+children,row.open));
        }
        return rows;
    }
    List<Row> subset(Collection<String> ids){
        var rows=new ArrayList<Row>();
        for(var id:ids){
            var item=byId.get(id);
            if(item!=null && (matches(item.name)||matches(id)||tagged(item)))rows.add(new Row("",item.name,0,item,0,false));
        }
        return rows;
    }
    private boolean visible(String path){
        int slash=path.lastIndexOf('/');
        return expanded.contains("/"+path) && (slash<0 || visible(path.substring(0,slash)));
    }
    private void append(List<Row> rows,String path,String name,int depth,List<Item> items){
        var filtered=matches(name)?items:items.stream().filter(item->matches(item.name)||matches(item.id)||tagged(item)).toList();
        if(filtered.isEmpty() && !matches(name))return;
        boolean open=!query.isBlank() || expanded.contains(path);
        rows.add(new Row(path,name,depth,null,filtered.size(),open));
        if(open)for(var item:filtered)rows.add(new Row(path,item.name,depth+1,item,0,false));
    }
}
