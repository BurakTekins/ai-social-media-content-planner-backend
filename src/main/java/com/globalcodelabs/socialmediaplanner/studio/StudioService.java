package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

@Service
public class StudioService {
 private final StudioAssetStore assets; private final DraftRevisionStore drafts; private final StudioIdempotency keys; private final ObjectMapper json; private final String origin; private final com.globalcodelabs.socialmediaplanner.infrastructure.extraction.DefaultSourceTextExtractor extractor; private final byte[] signingKey = new byte[32];
 public StudioService(StudioAssetStore assets, DraftRevisionStore drafts, StudioIdempotency keys, ObjectMapper json, @Value("${studio.origin:http://localhost:8080}") String origin, com.globalcodelabs.socialmediaplanner.infrastructure.extraction.DefaultSourceTextExtractor extractor) {this.extractor=extractor;this.assets=assets;this.drafts=drafts;this.keys=keys;this.json=json;this.origin=origin; new java.security.SecureRandom().nextBytes(signingKey);}
 @Transactional public JsonNode upload(String key, String name, String mime, byte[] content) {
  byte[] prefix=(name.length()+":"+name+mime.length()+":"+mime+":").getBytes(StandardCharsets.UTF_8); byte[] request=new byte[prefix.length+content.length]; System.arraycopy(prefix,0,request,0,prefix.length); System.arraycopy(content,0,request,prefix.length,content.length);
  return keys.execute("operator","uploadAsset",key,request,()->asset(assets.store(name,mime,content),mime));
 }
 public JsonNode asset(UUID id,String mime) {
  long expiry=Instant.now().plusSeconds(300).getEpochSecond();
  String url=origin+"/api/studio/v1/assets/"+id+"/content?expires="+expiry+"&signature="+signature(id,expiry);
  return json.createObjectNode().put("id",id.toString()).put("mimeType",mime).put("url",url).put("expiresAt",Instant.ofEpochSecond(expiry).toString());
 }
 private String signature(UUID id,long expiry) {
  try {var mac=javax.crypto.Mac.getInstance("HmacSHA256"); mac.init(new javax.crypto.spec.SecretKeySpec(signingKey,"HmacSHA256")); return java.util.HexFormat.of().formatHex(mac.doFinal((id+":"+expiry).getBytes(StandardCharsets.UTF_8)));}
  catch (java.security.GeneralSecurityException e) {throw new IllegalStateException(e);}
 }
 @Transactional(readOnly=true) public JsonNode readAsset(UUID id) { var a=assets.read(id); return asset(a.id(),a.mimeType()); }
 @Transactional(readOnly=true) public StudioAssetStore.Asset readAssetContent(UUID id,long expires,String provided) {
  if(expires < Instant.now().getEpochSecond() || !java.security.MessageDigest.isEqual(signature(id,expires).getBytes(StandardCharsets.US_ASCII),provided.getBytes(StandardCharsets.US_ASCII))) throw new IllegalArgumentException("Invalid or expired asset URL");
  return assets.read(id);
 }

 @Transactional public JsonNode create(String key, JsonNode input) {
  if (!input.isObject() || !input.has("sources") || !input.get("sources").isArray() || input.get("sources").size()>10) throw new IllegalArgumentException("Invalid sources");
  String brief=input.path("brief").asText(""); if (brief.isBlank() && input.get("sources").isEmpty()) throw new IllegalArgumentException("Brief or source required");
  return keys.execute("operator","createDraft",key,input.toString().getBytes(StandardCharsets.UTF_8),()-> {
   var sources=(com.fasterxml.jackson.databind.node.ArrayNode)input.get("sources");
   UUID poster=validateSources(sources);
   UUID draftId=UUID.randomUUID(); var revision=new DraftRevision(UUID.randomUUID(),brief,sources,"",json.createObjectNode(),poster);
   drafts.create(draftId,revision); return view(draftId,revision);
  });
 }
 private JsonNode view(UUID draftId,DraftRevision r) {
  var out=json.createObjectNode().put("id",draftId.toString()).put("revisionId",r.id().toString()).put("brief",r.brief()).set("sources",r.sources());
  var o=(com.fasterxml.jackson.databind.node.ObjectNode) out; o.put("caption",r.caption()); o.set("overlay",r.overlay()); if(r.imageAssetId()!=null)o.put("imageAssetId",r.imageAssetId().toString()); o.putArray("scenes"); o.put("reviewState","DRAFT"); o.put("exportStatus","NONE"); return o;
 }

 private UUID validateSources(com.fasterxml.jackson.databind.node.ArrayNode sources) {
  if(sources.size()>10) throw new IllegalArgumentException("At most ten sources are allowed");
  UUID selected=null; int candidates=0;
  for(JsonNode source:sources) {
   if(!source.isObject()) throw new IllegalArgumentException("Invalid source");
   String kind=source.path("kind").asText();
   switch(kind) {
    case "TEXT" -> { if(!source.path("text").isTextual()) throw new IllegalArgumentException("Text required"); }
    case "CANVA" -> {
     if(!source.path("designUrl").asText().startsWith("https://www.canva.com/")) throw new IllegalArgumentException("Invalid Canva URL");
     if(source.has("assetId")) {UUID id=UUID.fromString(source.path("assetId").asText()); if(!assets.read(id).mimeType().startsWith("image/")) throw new IllegalArgumentException("Invalid poster asset"); selected=id; candidates++;}
    }
    case "DOCUMENT" -> {
     UUID id=UUID.fromString(source.path("assetId").asText()); var asset=assets.read(id);
     String extension=switch(asset.mimeType()) {case "application/pdf" -> "pdf"; case "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx"; case "text/plain" -> "txt"; default -> throw new IllegalArgumentException("Invalid document asset");};
     extractor.extractDocumentBytes(extension,asset.content());
    }
    case "WEB_URL" -> {
     if(!source.path("url").isTextual()) throw new IllegalArgumentException("URL required");
     extractor.extract(com.globalcodelabs.socialmediaplanner.domain.enums.ContentSourceType.LINK,source.path("url").asText());
    }
    case "PHOTO" -> {
     UUID id=UUID.fromString(source.path("assetId").asText());
     if(!assets.read(id).mimeType().startsWith("image/")) throw new IllegalArgumentException("Invalid photo asset");
     String use=source.path("use").asText();
     if(!java.util.Set.of("ORIGINAL","REFERENCE","FINAL_DESIGN").contains(use)) throw new IllegalArgumentException("Invalid photo use");
     if(!use.equals("REFERENCE")) {selected=id; candidates++;}
    }
    default -> throw new IllegalArgumentException("Unsupported source");
   }
  }
  return candidates==1?selected:null;
 }
 @Transactional public JsonNode edit(UUID id, String key, JsonNode input) {
  if (!input.isObject() || input.size()<2 || !input.hasNonNull("revisionId")) throw new IllegalArgumentException("revisionId and an edit are required");
  var allowed=java.util.Set.of("revisionId","brief","sources","caption","overlay","imageAssetId");
  input.fieldNames().forEachRemaining(name->{if(!allowed.contains(name)) throw new IllegalArgumentException("Unsupported edit: "+name);});
  UUID expected=UUID.fromString(input.get("revisionId").asText());
  return keys.execute("operator","editDraft:"+id,key,input.toString().getBytes(StandardCharsets.UTF_8),()->view(id,drafts.edit(id,expected,current->{
   String brief=current.brief(); String caption=current.caption(); var sources=current.sources(); var overlay=current.overlay(); UUID image=current.imageAssetId();
   if(input.has("brief")) {if(!input.get("brief").isTextual()) throw new IllegalArgumentException("Invalid brief"); brief=input.get("brief").asText();}
   if(input.has("caption")) {if(!input.get("caption").isTextual()) throw new IllegalArgumentException("Invalid caption"); caption=input.get("caption").asText();}
   if(input.has("sources")) {if(!input.get("sources").isArray()) throw new IllegalArgumentException("Invalid sources"); sources=(com.fasterxml.jackson.databind.node.ArrayNode)input.get("sources"); validateSources(sources);}
   if(input.has("overlay")) {if(!input.get("overlay").isObject()) throw new IllegalArgumentException("Invalid overlay"); overlay=(com.fasterxml.jackson.databind.node.ObjectNode)input.get("overlay");
    var names=java.util.Set.of("title","dateText","timeText","logoAssetId"); var fields=overlay.fields(); while(fields.hasNext()) {var field=fields.next(); if(!names.contains(field.getKey()) || !field.getValue().isTextual()) throw new IllegalArgumentException("Invalid overlay field"); if(field.getKey().equals("logoAssetId") && !assets.read(UUID.fromString(field.getValue().asText())).mimeType().startsWith("image/")) throw new IllegalArgumentException("Invalid logo");}
   }
   if(input.has("imageAssetId")) {if(input.get("imageAssetId").isNull()) image=null; else {if(!input.get("imageAssetId").isTextual()) throw new IllegalArgumentException("Invalid image"); image=UUID.fromString(input.get("imageAssetId").asText()); if(!assets.read(image).mimeType().startsWith("image/")) throw new IllegalArgumentException("Invalid image");}}
   return new DraftRevision(UUID.randomUUID(),brief,sources,caption,overlay,image);
  })));
 }

 @Transactional(readOnly=true) public JsonNode read(UUID id) { return view(id,drafts.read(id)); }

 @Transactional(readOnly=true) public JsonNode list() {var result=json.createArrayNode(); for(UUID id:drafts.listIds()) result.add(view(id,drafts.read(id))); return result;}
 @Transactional(readOnly=true) public JsonNode readRevision(UUID id,UUID revisionId) {return view(id,drafts.readRevision(id,revisionId));}

}
