package com.globalcodelabs.socialmediaplanner.studio;

import com.globalcodelabs.socialmediaplanner.infrastructure.ai.AiGenerationRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class StudioReferenceImages {
    private StudioReferenceImages() { }
    static List<AiGenerationRequest.ReferenceImage> read(DraftRevision revision,StudioAssetStore assets) {
        var result=new ArrayList<AiGenerationRequest.ReferenceImage>();
        for(var source:revision.sources()) if(source.path("kind").asText().equals("PHOTO") && source.path("use").asText().equals("REFERENCE")) {
            var asset=assets.read(UUID.fromString(source.path("assetId").asText()));result.add(new AiGenerationRequest.ReferenceImage(asset.mimeType(),asset.content()));
        }
        return List.copyOf(result);
    }
}
