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
 private final StudioAssetStore assets; private final DraftRevisionStore drafts; private final StudioIdempotency keys; private final ObjectMapper json; private final String origin;
 public StudioService(StudioAssetStore assets, DraftRevisionStore drafts, StudioIdempotency keys, ObjectMapper json, @Value("${studio.origin:http://localhost:8080}") String origin) {this.assets=assets;this.drafts=drafts;this.keys=keys;this.json=json;this.origin=origin;}
 @Transactional public JsonNode upload(String key, String name, String mime, byte[] content) {
  byte[] prefix=(name.length()+":"+name+mime.length()+":"+mime+":").getBytes(StandardCharsets.UTF_8); byte[] request=new byte[prefix.length+content.length]; System.arraycopy(prefix,0,request,0,prefix.length); System.arraycopy(content,0,request,prefix.length,content.length);
  return keys.execute("operator","uploadAsset",key,request,()->asset(assets.store(name,mime,content),mime));
 }
 private JsonNode asset(UUID id,String mime) {return json.createObjectNode().put("id",id.toString()).put("mimeType",mime).put("url",origin+"/api/studio/v1/assets/"+id+"/content").put("expiresAt",Instant.now().plusSeconds(300).toString());}
 @Transactional public JsonNode create(String key, JsonNode input) {
  if (!input.isObject() || !input.has("sources") || !input.get("sources").isArray() || input.get("sources").size()>10) throw new IllegalArgumentException("Invalid sources");
  String brief=input.path("brief").asText(""); if (brief.isBlank() && input.get("sources").isEmpty()) throw new IllegalArgumentException("Brief or source required");
  return keys.execute("operator","createDraft",key,input.toString().getBytes(StandardCharsets.UTF_8),()-> {
   UUID poster=null; int candidates=0;
   for (JsonNode src:input.get("sources")) {
    String kind=src.path("kind").asText();
    if (kind.equals("DOCUMENT") || kind.equals("CANVA")) {
     if (kind.equals("CANVA") && !src.path("designUrl").asText().startsWith("https://www.canva.com/")) throw new IllegalArgumentException("Invalid Canva URL");
     if (src.has("assetId")) { UUID id=UUID.fromString(src.get("assetId").asText()); String mime=assets.read(id).mimeType();
      if (kind.equals("DOCUMENT") && !mime.equals("application/pdf")) throw new IllegalArgumentException("Invalid document asset");
      if (kind.equals("CANVA")) { if(!mime.startsWith("image/")) throw new IllegalArgumentException("Invalid poster asset"); poster=id; candidates++; }
     } else if(kind.equals("DOCUMENT")) throw new IllegalArgumentException("Document asset required");
    } else if (!kind.equals("TEXT") || !src.hasNonNull("text")) throw new IllegalArgumentException("Unsupported source");
   }
   UUID draftId=UUID.randomUUID(); var revision=new DraftRevision(UUID.randomUUID(),brief,(com.fasterxml.jackson.databind.node.ArrayNode)input.get("sources"),"",json.createObjectNode(),candidates==1?poster:null);
   drafts.create(draftId,revision); return view(draftId,revision);
  });
 }
 private JsonNode view(UUID draftId,DraftRevision r) {
  var out=json.createObjectNode().put("id",draftId.toString()).put("revisionId",r.id().toString()).put("brief",r.brief()).set("sources",r.sources());
  var o=(com.fasterxml.jackson.databind.node.ObjectNode) out; o.put("caption",r.caption()); o.set("overlay",r.overlay()); if(r.imageAssetId()!=null)o.put("imageAssetId",r.imageAssetId().toString()); o.putArray("scenes"); o.put("reviewState","DRAFT"); o.put("exportStatus","NONE"); return o;
 }

 @Transactional public JsonNode edit(UUID id, String key, JsonNode input) {
  if (!input.isObject() || input.size()!=2 || !input.hasNonNull("revisionId") || !input.path("caption").isTextual()) throw new IllegalArgumentException("revisionId and caption required");
  UUID expected=UUID.fromString(input.get("revisionId").asText());
  return keys.execute("operator","editDraft:"+id,key,input.toString().getBytes(StandardCharsets.UTF_8),()->view(id,drafts.editCaption(id,expected,input.get("caption").asText())));
 }

 @Transactional(readOnly=true) public JsonNode read(UUID id) { return view(id,drafts.read(id)); }

}
