package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

@RestController
@RequestMapping("/api/studio/v1")
@ConditionalOnProperty(name={"studio.enabled","studio.review.enabled","studio.publication.enabled"},havingValue="true")
public class StudioPublicationController {
    private final StudioController auth; private final StudioPublicationStore publications;
    public StudioPublicationController(StudioController auth,StudioPublicationStore publications){this.auth=auth;this.publications=publications;}
    @PostMapping("/drafts/{draftId}/publications") public ResponseEntity<JsonNode> publish(@PathVariable UUID draftId,@RequestHeader("Idempotency-Key") String key,@RequestBody JsonNode input,HttpServletRequest req){auth.checkOrigin(req);auth.checkSession(req);return ResponseEntity.status(201).body(publications.publish(draftId,key,input));}
    @GetMapping("/drafts/{draftId}/publications") public JsonNode list(@PathVariable UUID draftId,HttpServletRequest req){auth.checkSession(req);return publications.list(draftId);}
    @GetMapping("/publications/{publicationId}") public JsonNode read(@PathVariable UUID publicationId,HttpServletRequest req){auth.checkSession(req);return publications.read(publicationId);}
    @GetMapping("/publications/{publicationId}/metrics") public JsonNode metrics(@PathVariable UUID publicationId,HttpServletRequest req){auth.checkSession(req);return publications.metrics(publicationId);}
    @ExceptionHandler(StudioController.StudioError.class) ResponseEntity<Map<String,String>> auth(StudioController.StudioError e){return error(e.status,e.code);}
    @ExceptionHandler(StudioIdempotency.ConflictException.class) ResponseEntity<Map<String,String>> conflict(){return error(HttpStatus.CONFLICT,"IDEMPOTENCY_CONFLICT");}
    @ExceptionHandler(DraftRevision.StaleRevisionException.class) ResponseEntity<Map<String,String>> stale(DraftRevision.StaleRevisionException e){return ResponseEntity.status(409).body(Map.of("code","STALE_REVISION","message",e.getMessage(),"currentRevisionId",e.currentRevisionId().toString()));}
    @ExceptionHandler(StudioReviewStore.ReviewException.class) ResponseEntity<Map<String,String>> review(StudioReviewStore.ReviewException e){return error(HttpStatus.CONFLICT,e.getMessage());}
    @ExceptionHandler(StudioPublicationStore.PublicationException.class) ResponseEntity<Map<String,String>> publication(StudioPublicationStore.PublicationException e){return error(e.getMessage().equals("PUBLICATION_EXISTS")?HttpStatus.CONFLICT:HttpStatus.UNPROCESSABLE_ENTITY,e.getMessage());}
    @ExceptionHandler(org.springframework.dao.DataIntegrityViolationException.class) ResponseEntity<Map<String,String>> duplicate(){return error(HttpStatus.CONFLICT,"PUBLICATION_CONFLICT");}
    @ExceptionHandler(NoSuchElementException.class) ResponseEntity<Map<String,String>> missing(){return error(HttpStatus.NOT_FOUND,"NOT_FOUND");}
    @ExceptionHandler(IllegalArgumentException.class) ResponseEntity<Map<String,String>> bad(IllegalArgumentException e){return ResponseEntity.badRequest().body(Map.of("code","INVALID_REQUEST","message",e.getMessage()));}
    @ExceptionHandler(IllegalStateException.class) ResponseEntity<Map<String,String>> unavailable(){return error(HttpStatus.SERVICE_UNAVAILABLE,"PUBLICATION_UNAVAILABLE");}
    private ResponseEntity<Map<String,String>> error(HttpStatus status,String code){return ResponseEntity.status(status).body(Map.of("code",code,"message",code));}
}
