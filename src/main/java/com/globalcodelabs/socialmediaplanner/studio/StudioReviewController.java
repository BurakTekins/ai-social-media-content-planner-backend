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
@ConditionalOnProperty(name={"studio.enabled","studio.review.enabled"},havingValue="true")
public class StudioReviewController {
    private final StudioController auth; private final StudioReviewStore reviews;
    public StudioReviewController(StudioController auth,StudioReviewStore reviews){this.auth=auth;this.reviews=reviews;}
    @PostMapping("/drafts/{draftId}/reviews")
    public ResponseEntity<JsonNode> request(@PathVariable UUID draftId,@RequestHeader("Idempotency-Key") String key,@RequestBody JsonNode input,HttpServletRequest req) {
        auth.checkOrigin(req);auth.checkSession(req);return ResponseEntity.status(201).body(reviews.request(draftId,key,input));
    }
    @GetMapping("/review") public JsonNode view(@RequestHeader("Authorization") String authorization){return reviews.view(token(authorization));}
    @PostMapping("/review/decision") public JsonNode decision(@RequestHeader("Authorization") String authorization,@RequestHeader("Idempotency-Key") String key,@RequestBody JsonNode input){return reviews.decide(token(authorization),key,input);}
    @GetMapping("/review/assets/{reviewId}") public ResponseEntity<byte[]> media(@PathVariable UUID reviewId,@RequestParam long expires,@RequestParam String signature) {
        var asset=reviews.media(reviewId,expires,signature);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType(asset.mimeType())).body(asset.content());
    }
    private String token(String authorization) {
        if(authorization==null || !authorization.startsWith("Bearer ")) throw new StudioReviewStore.ReviewException("INVALID_REVIEW_TOKEN");
        return authorization.substring(7);
    }
    @ExceptionHandler(StudioReviewStore.ReviewException.class) ResponseEntity<Map<String,String>> reviewError(StudioReviewStore.ReviewException e) {
        String code=e.getMessage(); HttpStatus status=switch(code){case "INVALID_REVIEW_TOKEN" -> HttpStatus.UNAUTHORIZED;case "REVIEW_EXPIRED" -> HttpStatus.GONE;case "EMPTY_OUTPUT" -> HttpStatus.UNPROCESSABLE_ENTITY;case "INVALID_MEDIA_URL" -> HttpStatus.FORBIDDEN;default -> HttpStatus.CONFLICT;};
        return error(status,code);
    }
    @ExceptionHandler(DraftRevision.StaleRevisionException.class) ResponseEntity<Map<String,String>> stale(DraftRevision.StaleRevisionException e){return ResponseEntity.status(409).body(Map.of("code","STALE_REVISION","message",e.getMessage(),"currentRevisionId",e.currentRevisionId().toString()));}
    @ExceptionHandler(StudioController.StudioError.class) ResponseEntity<Map<String,String>> auth(StudioController.StudioError e){return error(e.status,e.code);}
    @ExceptionHandler(StudioIdempotency.ConflictException.class) ResponseEntity<Map<String,String>> conflict(){return error(HttpStatus.CONFLICT,"IDEMPOTENCY_CONFLICT");}
    @ExceptionHandler(NoSuchElementException.class) ResponseEntity<Map<String,String>> missing(){return error(HttpStatus.NOT_FOUND,"NOT_FOUND");}
    @ExceptionHandler(IllegalArgumentException.class) ResponseEntity<Map<String,String>> bad(IllegalArgumentException e){return ResponseEntity.badRequest().body(Map.of("code","INVALID_REQUEST","message",e.getMessage()));}
    @ExceptionHandler(IllegalStateException.class) ResponseEntity<Map<String,String>> unavailable(){return error(HttpStatus.SERVICE_UNAVAILABLE,"REVIEW_UNAVAILABLE");}
    private ResponseEntity<Map<String,String>> error(HttpStatus status,String code){return ResponseEntity.status(status).body(Map.of("code",code,"message",code));}
}
