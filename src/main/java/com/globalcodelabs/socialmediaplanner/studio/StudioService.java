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
 private final StudioAssetStore assets; private final StudioSceneStore scenes; private final org.springframework.jdbc.core.JdbcTemplate jdbc; private final DraftRevisionStore drafts; private final StudioIdempotency keys; private final ObjectMapper json; private final String origin; private final String targetAccount; private final com.globalcodelabs.socialmediaplanner.infrastructure.extraction.DefaultSourceTextExtractor extractor; private final byte[] signingKey = new byte[32];
 public StudioService(StudioAssetStore assets, StudioSceneStore scenes, org.springframework.jdbc.core.JdbcTemplate jdbc, DraftRevisionStore drafts, StudioIdempotency keys, ObjectMapper json, @Value("${studio.origin:http://localhost:8080}") String origin, @Value("${studio.target-account:}") String targetAccount, com.globalcodelabs.socialmediaplanner.infrastructure.extraction.DefaultSourceTextExtractor extractor) {this.extractor=extractor;this.assets=assets;this.scenes=scenes;this.jdbc=jdbc;this.drafts=drafts;this.keys=keys;this.json=json;this.origin=origin;this.targetAccount=targetAccount.trim(); new java.security.SecureRandom().nextBytes(signingKey);}
 @Transactional public JsonNode upload(String key, String name, String mime, byte[] content) {
  if(name==null || mime==null || content==null) throw new IllegalArgumentException("File type and contents are required");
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
  return keys.executeJson("operator","createDraft",key,input,()-> {
   var sources=(com.fasterxml.jackson.databind.node.ArrayNode)input.get("sources");
   UUID poster=validateSources(sources); UUID video=singleCanvaVideo(sources);
   UUID draftId=UUID.randomUUID(); var revision=new DraftRevision(UUID.randomUUID(),brief,sources,"",json.createObjectNode(),poster,video,video,video==null?"NONE":"READY");
   drafts.create(draftId,revision); return view(draftId,revision);
  });
 }
 private JsonNode view(UUID draftId,DraftRevision r) {
  var out=json.createObjectNode().put("id",draftId.toString()).put("revisionId",r.id().toString()).put("brief",r.brief()).set("sources",r.sources());
  var o=(com.fasterxml.jackson.databind.node.ObjectNode) out; o.put("caption",r.caption()); o.set("overlay",r.overlay()); if(r.imageAssetId()!=null)o.put("imageAssetId",r.imageAssetId().toString()); o.set("scenes",scenes.list(draftId,r.id()));
  var reviews=jdbc.query("SELECT decision,note FROM studio_review WHERE draft_id=? AND revision_id=? AND revoked_at IS NULL AND expires_at>now() AND account_identifier=COALESCE(NULLIF(?,''),(SELECT min(account_identifier) FROM api_credential WHERE credential_type='SOCIAL_PLATFORM' AND provider_name='instagram' AND is_active=true AND account_identifier IS NOT NULL HAVING count(*)=1))",(rs,n)->new String[]{rs.getString(1),rs.getString(2)},draftId,r.id(),targetAccount);
  if(reviews.isEmpty()) o.put("reviewState","DRAFT"); else {var review=reviews.getFirst();o.put("reviewState",review[0].equals("PENDING")?"IN_REVIEW":review[0]);if(review[1]!=null)o.put("reviewNote",review[1]);}
  var publication=jdbc.query("SELECT content_id FROM studio_publication WHERE draft_id=? AND revision_id=?",(rs,n)->rs.getObject(1,UUID.class),draftId,r.id());
  if(!publication.isEmpty()) o.put("contentId",publication.getFirst().toString());
  if(r.exportAssetId()!=null) o.put("exportAssetId",r.exportAssetId().toString()); o.put("exportStatus",r.exportStatus()); return o;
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
     if(source.has("assetId")) {UUID id=UUID.fromString(source.path("assetId").asText()); String mime=assets.read(id).mimeType(); if(mime.startsWith("image/")){selected=id;candidates++;} else if(!mime.equals("video/mp4")) throw new IllegalArgumentException("Invalid Canva asset");}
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
 private UUID singleCanvaVideo(com.fasterxml.jackson.databind.node.ArrayNode sources) {
  UUID video=null;int count=0;
  for(JsonNode source:sources) if(source.path("kind").asText().equals("CANVA") && source.hasNonNull("assetId")) {
   UUID id=UUID.fromString(source.path("assetId").asText());if(assets.read(id).mimeType().equals("video/mp4")){video=id;count++;}
  }
  return count==1?video:null;
 }
 @Transactional public JsonNode edit(UUID id, String key, JsonNode input) {
  if (!input.isObject() || input.size()<2 || !input.hasNonNull("revisionId")) throw new IllegalArgumentException("revisionId and an edit are required");
  var allowed=java.util.Set.of("revisionId","brief","sources","caption","overlay","imageAssetId","finalVideoAssetId","sceneEdits","sceneOrder");
  input.fieldNames().forEachRemaining(name->{if(!allowed.contains(name)) throw new IllegalArgumentException("Unsupported edit: "+name);});
  UUID expected=UUID.fromString(input.get("revisionId").asText());
  return keys.executeJson("operator","editDraft:"+id,key,input,()->{ var edited=drafts.edit(id,expected,current->{
   String brief=current.brief(); String caption=current.caption(); var sources=current.sources(); var overlay=current.overlay(); UUID image=current.imageAssetId(); UUID video=current.finalVideoAssetId(); UUID export=current.exportAssetId(); String exportStatus=current.exportStatus();
   if(input.has("brief")) {if(!input.get("brief").isTextual()) throw new IllegalArgumentException("Invalid brief"); brief=input.get("brief").asText();}
   if(input.has("caption")) {if(!input.get("caption").isTextual()) throw new IllegalArgumentException("Invalid caption"); caption=input.get("caption").asText();}
   if(input.has("sources")) {if(!input.get("sources").isArray()) throw new IllegalArgumentException("Invalid sources"); sources=(com.fasterxml.jackson.databind.node.ArrayNode)input.get("sources"); validateSources(sources);}
   if(input.has("overlay")) {if(!input.get("overlay").isObject()) throw new IllegalArgumentException("Invalid overlay"); overlay=(com.fasterxml.jackson.databind.node.ObjectNode)input.get("overlay");
    var names=java.util.Set.of("title","dateText","timeText","logoAssetId"); var fields=overlay.fields(); while(fields.hasNext()) {var field=fields.next(); if(!names.contains(field.getKey()) || !field.getValue().isTextual()) throw new IllegalArgumentException("Invalid overlay field"); if(field.getKey().equals("logoAssetId") && !assets.read(UUID.fromString(field.getValue().asText())).mimeType().startsWith("image/")) throw new IllegalArgumentException("Invalid logo");}
   }
   if(input.has("imageAssetId")) {if(input.get("imageAssetId").isNull()) image=null; else {if(!input.get("imageAssetId").isTextual()) throw new IllegalArgumentException("Invalid image"); image=UUID.fromString(input.get("imageAssetId").asText()); if(!assets.read(image).mimeType().startsWith("image/")) throw new IllegalArgumentException("Invalid image");}}
   if(input.has("finalVideoAssetId")) { if(input.get("finalVideoAssetId").isNull()) { video=null; export=null; exportStatus="NONE"; } else { if(!input.get("finalVideoAssetId").isTextual()) throw new IllegalArgumentException("Invalid video"); video=UUID.fromString(input.get("finalVideoAssetId").asText()); if(!assets.read(video).mimeType().equals("video/mp4")) throw new IllegalArgumentException("Invalid video"); export=video; exportStatus="READY"; } }
   if((input.has("brief") || input.has("sources") || input.has("sceneEdits") || input.has("sceneOrder") || input.has("overlay") || input.has("imageAssetId")) && video==null && export!=null) exportStatus="STALE";
   return new DraftRevision(UUID.randomUUID(),brief,sources,caption,overlay,image,video,export,exportStatus);
  }); if(input.has("sceneEdits")) scenes.editScenes(id,edited.id(),input.get("sceneEdits")); if(input.has("sceneOrder")) scenes.reorder(id,edited.id(),input.get("sceneOrder")); return view(id,edited); });
 }

 @Transactional(readOnly=true) public JsonNode read(UUID id) { return view(id,drafts.read(id)); }

 @Transactional(readOnly=true) public JsonNode list() {var result=json.createArrayNode(); for(UUID id:drafts.listIds()) result.add(view(id,drafts.read(id))); return result;}
 @Transactional(readOnly=true) public JsonNode readRevision(UUID id,UUID revisionId) {return view(id,drafts.readRevision(id,revisionId));}


}
