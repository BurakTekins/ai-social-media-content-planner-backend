package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

@RestController
@RequestMapping("/api/studio/v1")
@ConditionalOnProperty(name={"studio.enabled","studio.video.enabled"},havingValue="true")
public class StudioVideoController {
    private final StudioController auth; private final StudioSceneStore scenes; private final StudioExportWorker exports;
    public StudioVideoController(StudioController auth,StudioSceneStore scenes,StudioExportWorker exports){this.auth=auth;this.scenes=scenes;this.exports=exports;}
    @PostMapping("/drafts/{draftId}/frame-approvals")
    public ResponseEntity<JsonNode> approve(@PathVariable UUID draftId,@RequestHeader("Idempotency-Key") String key,@RequestBody JsonNode input,HttpServletRequest req) {
        auth.checkOrigin(req);auth.checkSession(req);return ResponseEntity.status(201).body(scenes.approve(draftId,key,input));
    }
    @PostMapping("/drafts/{draftId}/exports")
    public ResponseEntity<JsonNode> render(@PathVariable UUID draftId,@RequestHeader("Idempotency-Key") String key,@RequestBody JsonNode input,HttpServletRequest req) {
        auth.checkOrigin(req); auth.checkSession(req); var job=exports.enqueue(draftId,key,input);
        return ResponseEntity.accepted().location(java.net.URI.create("/api/studio/v1/jobs/"+job.path("id").asText())).body(job);
    }
    @ExceptionHandler(DraftRevision.StaleRevisionException.class) ResponseEntity<Map<String,String>> stale(DraftRevision.StaleRevisionException e){return ResponseEntity.status(409).body(Map.of("code","STALE_REVISION","message",e.getMessage(),"currentRevisionId",e.currentRevisionId().toString()));}
    @ExceptionHandler(StudioController.StudioError.class) ResponseEntity<Map<String,String>> auth(StudioController.StudioError e){return error(e.status,e.code);}
    @ExceptionHandler(StudioIdempotency.ConflictException.class) ResponseEntity<Map<String,String>> conflict(){return error(HttpStatus.CONFLICT,"IDEMPOTENCY_CONFLICT");}
    @ExceptionHandler(DraftRevisionStore.PublicationFrozenException.class) ResponseEntity<Map<String,String>> frozen(){return error(HttpStatus.CONFLICT,"PUBLICATION_FROZEN");}
    @ExceptionHandler(StudioSceneStore.SceneException.class) ResponseEntity<Map<String,String>> scene(StudioSceneStore.SceneException e){return error(java.util.Set.of("FRAME_NOT_APPROVED","INCOMPLETE_EXPORT","IMAGE_REQUIRED").contains(e.getMessage())?HttpStatus.UNPROCESSABLE_ENTITY:HttpStatus.CONFLICT,e.getMessage());}
    @ExceptionHandler(NoSuchElementException.class) ResponseEntity<Map<String,String>> missing(){return error(HttpStatus.NOT_FOUND,"NOT_FOUND");}
    @ExceptionHandler(IllegalArgumentException.class) ResponseEntity<Map<String,String>> bad(IllegalArgumentException e){return ResponseEntity.badRequest().body(Map.of("code","INVALID_REQUEST","message",e.getMessage()));}
    private ResponseEntity<Map<String,String>> error(HttpStatus status,String code){return ResponseEntity.status(status).body(Map.of("code",code,"message",code));}
}
