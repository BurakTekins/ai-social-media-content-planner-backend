package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

@RestController
@RequestMapping("/api/studio/v1")
@ConditionalOnProperty(name="studio.enabled",havingValue="true")
public class StudioController {
 private final StudioService service; private final String password; private final String origin;
 public StudioController(StudioService service,@Value("${studio.password:}") String password,@Value("${studio.origin:}") String origin) {this.service=service;this.password=password;this.origin=origin;}
 void checkOrigin(HttpServletRequest req) { if (origin.isBlank() || !origin.equals(req.getHeader("Origin"))) throw new StudioError(HttpStatus.FORBIDDEN,"ORIGIN_DENIED"); }
 void checkSession(HttpServletRequest req) { var s=req.getSession(false); if(s==null || !Boolean.TRUE.equals(s.getAttribute("studio.operator"))) throw new StudioError(HttpStatus.UNAUTHORIZED,"UNAUTHORIZED"); }
 @PostMapping("/session") public Map<String,String> login(@RequestBody Map<String,String> body,HttpServletRequest req) {
  checkOrigin(req); String supplied=body.getOrDefault("password","");
  if(password.isBlank() || !MessageDigest.isEqual(password.getBytes(StandardCharsets.UTF_8),supplied.getBytes(StandardCharsets.UTF_8))) throw new StudioError(HttpStatus.UNAUTHORIZED,"UNAUTHORIZED");
  var old=req.getSession(false); if(old!=null) old.invalidate(); var session=req.getSession(true); session.setAttribute("studio.operator",true); session.setMaxInactiveInterval(3600); return Map.of("brandLabel","Pilot");
 }
 @PostMapping(value="/assets",consumes=MediaType.MULTIPART_FORM_DATA_VALUE) public ResponseEntity<JsonNode> upload(@RequestPart("file") MultipartFile file,@RequestHeader("Idempotency-Key") String key,HttpServletRequest req) throws IOException {
  checkOrigin(req); checkSession(req); if (file.getSize()>StudioAssetValidator.MAX_BYTES) throw new StudioError(HttpStatus.PAYLOAD_TOO_LARGE,"ASSET_TOO_LARGE"); return ResponseEntity.status(201).body(service.upload(key,file.getOriginalFilename(),file.getContentType(),file.getBytes()));
 }
 @PostMapping("/drafts") public ResponseEntity<JsonNode> create(@RequestHeader("Idempotency-Key") String key,@RequestBody JsonNode input,HttpServletRequest req) { checkOrigin(req); checkSession(req); return ResponseEntity.status(201).body(service.create(key,input)); }
 @PatchMapping("/drafts/{id}") public JsonNode edit(@PathVariable java.util.UUID id,@RequestHeader("Idempotency-Key") String key,@RequestBody JsonNode input,HttpServletRequest req) {checkOrigin(req);checkSession(req);return service.edit(id,key,input);}
 @ExceptionHandler(DraftRevision.StaleRevisionException.class) ResponseEntity<Map<String,String>> stale(DraftRevision.StaleRevisionException e) {return ResponseEntity.status(409).body(Map.of("code","STALE_REVISION","message",e.getMessage(),"currentRevisionId",e.currentRevisionId().toString()));}
 @GetMapping("/drafts/{id}") public JsonNode read(@PathVariable java.util.UUID id,HttpServletRequest req) {checkSession(req);return service.read(id);}
 @ExceptionHandler(java.util.NoSuchElementException.class) ResponseEntity<Map<String,String>> missing() {return ResponseEntity.status(404).body(Map.of("code","NOT_FOUND","message","Not found"));}
 @GetMapping("/session") public Map<String,String> session(HttpServletRequest req) {checkSession(req);return Map.of("brandLabel","Pilot");}
 @DeleteMapping("/session") public Map<String,Boolean> logout(HttpServletRequest req) {checkOrigin(req);checkSession(req);req.getSession(false).invalidate();return Map.of("signedOut",true);}
 @GetMapping("/assets/{id}") public JsonNode readAsset(@PathVariable java.util.UUID id,HttpServletRequest req) {checkSession(req);return service.readAsset(id);}
 @GetMapping("/assets/{id}/content") public ResponseEntity<byte[]> assetContent(@PathVariable java.util.UUID id,@RequestParam long expires,@RequestParam String signature,HttpServletRequest req) {checkSession(req);var a=service.readAssetContent(id,expires,signature);return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType(a.mimeType())).body(a.content());}
 @GetMapping("/drafts") public JsonNode list(HttpServletRequest req) {checkSession(req);return service.list();}
 @GetMapping("/drafts/{id}/revisions/{revisionId}") public JsonNode readRevision(@PathVariable java.util.UUID id,@PathVariable java.util.UUID revisionId,HttpServletRequest req) {checkSession(req);return service.readRevision(id,revisionId);}
 @ExceptionHandler(DraftRevisionStore.PublicationFrozenException.class) ResponseEntity<Map<String,String>> frozen() {return ResponseEntity.status(409).body(Map.of("code","PUBLICATION_FROZEN","message","Published content is frozen"));}
 @ExceptionHandler(StudioSceneStore.SceneException.class) ResponseEntity<Map<String,String>> scene(StudioSceneStore.SceneException e) {return ResponseEntity.status(409).body(Map.of("code",e.getMessage(),"message",e.getMessage()));}
 @ExceptionHandler(StudioError.class) ResponseEntity<Map<String,String>> error(StudioError e) {return ResponseEntity.status(e.status).body(Map.of("code",e.code,"message",e.code));}
 @ExceptionHandler(StudioIdempotency.ConflictException.class) ResponseEntity<Map<String,String>> conflict() {return ResponseEntity.status(409).body(Map.of("code","IDEMPOTENCY_CONFLICT","message","Key already used"));}
 @ExceptionHandler(IllegalArgumentException.class) ResponseEntity<Map<String,String>> bad(IllegalArgumentException e) {return ResponseEntity.badRequest().body(Map.of("code","INVALID_REQUEST","message",e.getMessage()));}
 static class StudioError extends RuntimeException { final HttpStatus status; final String code; StudioError(HttpStatus status,String code){this.status=status;this.code=code;} }
}
