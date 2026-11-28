package com.globalcodelabs.socialmediaplanner.infrastructure.ai;

import com.globalcodelabs.socialmediaplanner.domain.enums.AiCapability;

import java.util.Locale;
import java.util.Objects;

public record AiGenerationRequest(
        String provider,
        AiCapability capability,
        String prompt,
        String model,
        Integer videoDurationSeconds,
        java.util.List<ReferenceImage> referenceImages
) {
    public AiGenerationRequest(
            String provider,
            AiCapability capability,
            String prompt,
            String model
    ) {
        this(provider, capability, prompt, model, null, java.util.List.of());
    }

    public AiGenerationRequest(String provider,AiCapability capability,String prompt,String model,Integer videoDurationSeconds) {
        this(provider,capability,prompt,model,videoDurationSeconds,java.util.List.of());
    }
    public AiGenerationRequest {
        if (provider == null || provider.isBlank()) {
            throw new IllegalArgumentException("AI provider cannot be blank");
        }
        Objects.requireNonNull(capability, "AI capability cannot be null");
        referenceImages=referenceImages==null?java.util.List.of():java.util.List.copyOf(referenceImages);
        if(referenceImages.size()>4 || (capability==AiCapability.VIDEO && !referenceImages.isEmpty()) || referenceImages.stream().mapToLong(image->image.bytes.length).sum()>20L*1024*1024)throw new IllegalArgumentException("Invalid reference images");
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("AI prompt cannot be blank");
        }
        if (model == null || model.isBlank()) {
            throw new IllegalArgumentException("AI model cannot be blank");
        }
        provider = provider.trim().toLowerCase(Locale.ROOT);
        prompt = prompt.trim();
        model = model.trim();
        if (capability == AiCapability.VIDEO
                && (videoDurationSeconds == null || videoDurationSeconds <= 0)) {
            throw new IllegalArgumentException("Video duration must be greater than zero");
        }
        if (capability != AiCapability.VIDEO && videoDurationSeconds != null) {
            throw new IllegalArgumentException("Video duration is only valid for video generation");
        }
    }
    public record ReferenceImage(String mimeType,byte[] bytes) {
        public ReferenceImage {if(!java.util.Set.of("image/png","image/jpeg","image/webp").contains(mimeType) || bytes==null || bytes.length==0 || bytes.length>20*1024*1024)throw new IllegalArgumentException("Invalid reference image");bytes=bytes.clone();}
        @Override public byte[] bytes(){return bytes.clone();}
    }
}
