package dev.abros.rivet.core;

import com.google.gson.JsonObject;
import java.util.*;

/** Enabled request services; document persistence and transactions remain shared. */
final class CommunityModules {
 @FunctionalInterface interface Handler { JsonObject request(CommunityStore.Actor actor,JsonObject input,String operation,String section)throws Exception; }
 private final Map<String,Handler> documents;
 private record Route(String section,String operation){}
 private final Map<Route,Handler> operations;
 CommunityModules(CommunityStore store,FeatureModules policy,NotificationMenu notifications){
  var handlers=new LinkedHashMap<String,Handler>();
  for(String section:List.of("groups"))if(policy.enabled(section)){
   var module=new DocumentModule(section,store);handlers.put(section,module::request);
  }
  documents=Map.copyOf(handlers);
  var routes=new LinkedHashMap<Route,Handler>();
  for(String operation:NotificationMenu.OPERATIONS){
   var route=new Route("notifications",operation);
   if(routes.putIfAbsent(route,notifications::request)!=null)throw new IllegalStateException("Duplicate community route: "+route);
  }
  operations=Map.copyOf(routes);
 }
 JsonObject request(CommunityStore store,CommunityStore.Actor actor,JsonObject input,String operation,String section)throws Exception{
  if(operation.startsWith("work"))RetiredFeatures.requireActive("tasks");
  var operationHandler=operations.get(new Route(section,operation));
  if(operationHandler!=null){store.modules().require(section);return operationHandler.request(actor,input,operation,section);}
  var handler=documents.get(section);
  if(handler!=null)return handler.request(actor,input,operation,section);
  store.modules().require(section);
  return store.documentOperation(actor,input,operation,section);
 }
 Set<String> active(){return documents.keySet();}
 private record DocumentModule(String section,CommunityStore store){
  JsonObject request(CommunityStore.Actor actor,JsonObject input,String operation,String requested)throws Exception{
   if(!section.equals(requested))throw new IllegalArgumentException("Incorrect module route");
   store.modules().require(section);return store.documentOperation(actor,input,operation,section);
  }
 }
}
