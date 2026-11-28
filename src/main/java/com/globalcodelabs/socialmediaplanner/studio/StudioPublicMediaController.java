package com.globalcodelabs.socialmediaplanner.studio;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

/** Signed capability only for the single approved file while a publication is in progress. */
@RestController
@RequestMapping("/api/studio/v1/publication-media")
public class StudioPublicMediaController {
    private final StudioPublicationGuard guard;
    public StudioPublicMediaController(StudioPublicationGuard guard){this.guard=guard;}
    @GetMapping("/{contentId}") public ResponseEntity<byte[]> read(@PathVariable UUID contentId,@RequestParam long expires,@RequestParam String signature) {
        var asset=guard.publicMedia(contentId,expires,signature);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType(asset.contentType())).body(asset.bytes());
    }
    @ExceptionHandler({com.globalcodelabs.socialmediaplanner.common.exception.DomainException.class, StudioReviewStore.ReviewException.class, java.util.NoSuchElementException.class})
    public ResponseEntity<Void> denied(){return ResponseEntity.status(HttpStatus.FORBIDDEN).build();}

}
