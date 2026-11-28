package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.JsonNode;
import com.globalcodelabs.socialmediaplanner.infrastructure.IntegrationMode;
import com.globalcodelabs.socialmediaplanner.infrastructure.ai.AiProviderProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

@RestController
@RequestMapping("/api/studio/v1")
@ConditionalOnProperty(name="studio.enabled",havingValue="true")
public class StudioGenerationController {
    private final StudioController auth;
    private final StudioQuoteStore quotes;
    private final StudioJobStore jobs;
    private final AiProviderProperties properties;
    private final boolean workerEnabled;
    private final boolean liveEnabled;
    public StudioGenerationController(StudioController auth, StudioQuoteStore quotes, StudioJobStore jobs,
                                      AiProviderProperties properties, @Value("${studio.generation.worker.enabled:false}") boolean workerEnabled, @Value("${studio.generation.live.enabled:false}") boolean liveEnabled) {
        this.auth=auth; this.quotes=quotes; this.jobs=jobs; this.properties=properties; this.workerEnabled=workerEnabled; this.liveEnabled=liveEnabled;
    }
    @PostMapping("/drafts/{draftId}/quotes")
    public ResponseEntity<JsonNode> quote(@PathVariable UUID draftId,@RequestHeader("Idempotency-Key") String key,@RequestBody JsonNode input,HttpServletRequest req) {
        auth.checkOrigin(req); auth.checkSession(req);
        return ResponseEntity.status(201).body(quotes.quoteCaption(draftId,key,input));
    }
    @PostMapping("/drafts/{draftId}/jobs")
    public ResponseEntity<JsonNode> accept(@PathVariable UUID draftId,@RequestHeader("Idempotency-Key") String key,@RequestBody JsonNode input,HttpServletRequest req) {
        auth.checkOrigin(req); auth.checkSession(req);
        var job=jobs.accept(draftId,key,input,step->workerEnabled && (properties.getMode()==IntegrationMode.MOCK || (properties.getMode()==IntegrationMode.REAL && liveEnabled && java.util.Set.of("CAPTION","IMAGE","STORYBOARD","KEYFRAME","CLIP").contains(step))), properties.getMode().name());
        return ResponseEntity.accepted().location(URI.create("/api/studio/v1/jobs/"+job.path("id").asText())).body(job);
    }
    @GetMapping("/drafts/{draftId}/jobs") public JsonNode list(@PathVariable UUID draftId,HttpServletRequest req) {auth.checkSession(req);return jobs.list(draftId);}
    @GetMapping("/jobs/{jobId}") public JsonNode read(@PathVariable UUID jobId,HttpServletRequest req) {auth.checkSession(req);return jobs.read(jobId);}
    @ExceptionHandler(StudioController.StudioError.class) ResponseEntity<Map<String,String>> auth(StudioController.StudioError e) {return ResponseEntity.status(e.status).body(Map.of("code",e.code,"message",e.code));}
    @ExceptionHandler(StudioIdempotency.ConflictException.class) ResponseEntity<Map<String,String>> conflict() {return error(HttpStatus.CONFLICT,"IDEMPOTENCY_CONFLICT");}
    @ExceptionHandler(DraftRevision.StaleRevisionException.class) ResponseEntity<Map<String,String>> stale(DraftRevision.StaleRevisionException e) {return ResponseEntity.status(409).body(Map.of("code","STALE_REVISION","message",e.getMessage(),"currentRevisionId",e.currentRevisionId().toString()));}
    @ExceptionHandler(StudioReservationStore.ReservationException.class) ResponseEntity<Map<String,String>> reserve(StudioReservationStore.ReservationException e) {return error(e.code().equals("BUDGET_EXCEEDED")?HttpStatus.UNPROCESSABLE_ENTITY:HttpStatus.CONFLICT,e.code());}
    @ExceptionHandler(StudioSceneStore.SceneException.class) ResponseEntity<Map<String,String>> scene(StudioSceneStore.SceneException e) {return error(e.getMessage().equals("FRAME_NOT_APPROVED")?HttpStatus.UNPROCESSABLE_ENTITY:HttpStatus.CONFLICT,e.getMessage());}
    @ExceptionHandler(NoSuchElementException.class) ResponseEntity<Map<String,String>> missing() {return error(HttpStatus.NOT_FOUND,"NOT_FOUND");}
    @ExceptionHandler(IllegalArgumentException.class) ResponseEntity<Map<String,String>> bad(IllegalArgumentException e) {return ResponseEntity.badRequest().body(Map.of("code","INVALID_REQUEST","message",e.getMessage()));}
    @ExceptionHandler({Unavailable.class,IllegalStateException.class}) ResponseEntity<Map<String,String>> unavailable() {return error(HttpStatus.SERVICE_UNAVAILABLE,"GENERATION_UNAVAILABLE");}
    private ResponseEntity<Map<String,String>> error(HttpStatus status,String code){return ResponseEntity.status(status).body(Map.of("code",code,"message",code));}
    static final class Unavailable extends RuntimeException { }
}
