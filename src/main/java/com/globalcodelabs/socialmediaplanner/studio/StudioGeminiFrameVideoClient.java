package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.globalcodelabs.socialmediaplanner.application.service.ApiCredentialService;
import com.globalcodelabs.socialmediaplanner.domain.enums.CredentialType;
import com.globalcodelabs.socialmediaplanner.infrastructure.ai.AiProviderProperties;
import com.globalcodelabs.socialmediaplanner.infrastructure.ai.AiRestClientFactory;
import org.springframework.stereotype.Component;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/** Gemini Interactions adapter. Call only after committing a paid job claim. */
@Component
public class StudioGeminiFrameVideoClient {
    private final AiProviderProperties properties;
    private final AiRestClientFactory clients;
    private final ApiCredentialService credentials;
    private final ObjectMapper json;
    public StudioGeminiFrameVideoClient(AiProviderProperties properties,AiRestClientFactory clients,ApiCredentialService credentials,ObjectMapper json) {
        this.properties=properties;this.clients=clients;this.credentials=credentials;this.json=json;
    }
    public Result generate(String model,String prompt,int duration,String mime,byte[] frame) {
        if(!"gemini-omni-1.2-flash".equals(model) || prompt==null || prompt.isBlank() || duration<3 || duration>15 || frame==null || frame.length==0 || frame.length>StudioAssetValidator.MAX_BYTES || !List.of("image/png","image/jpeg","image/webp").contains(mime)) throw new IllegalArgumentException("Unsupported video request");
        String base=properties.requireBaseUrl("gemini");
        java.net.URI endpoint=clients.endpoint(base,"interactions");
        if(!"https".equalsIgnoreCase(endpoint.getScheme()) || !"generativelanguage.googleapis.com".equalsIgnoreCase(endpoint.getHost()) || endpoint.getUserInfo()!=null || endpoint.getPort()!=-1 || endpoint.getQuery()!=null || endpoint.getFragment()!=null) throw new IllegalStateException("Invalid Gemini endpoint");
        var http=java.net.http.HttpClient.newBuilder().connectTimeout(properties.getConnectTimeout()).followRedirects(java.net.http.HttpClient.Redirect.NEVER).build();
        var requestFactory=new org.springframework.http.client.JdkClientHttpRequestFactory(http);requestFactory.setReadTimeout(properties.getReadTimeout());
        var client=org.springframework.web.client.RestClient.builder().requestFactory(requestFactory).build();
        String token=credentials.resolveActive(CredentialType.AI_PROVIDER,"gemini").accessToken();
        var body=Map.of("model",model,
                "input",List.of(Map.of("type","image","data",Base64.getEncoder().encodeToString(frame),"mime_type",mime),Map.of("type","text","text","Use the supplied image as the opening frame. Continue it as video: "+prompt)),
                "generation_config",Map.of("video_config",Map.of("task","image_to_video")),
                "response_format",Map.of("type","video","aspect_ratio","9:16","resolution","720p","duration",duration+"s","delivery","uri"));
        String response=client.post().uri(endpoint)
                .header("x-goog-api-key",token).body(body).retrieve().body(String.class);
        try {
            JsonNode root=json.readTree(response); if(root==null || !root.isObject()) throw new IllegalStateException("Invalid provider response");
            JsonNode video=root.path("output_video");
            if(video.isMissingNode()) for(var step:root.path("steps")) if(step.path("type").asText().equals("model_output")) for(var content:step.path("content")) if(content.path("type").asText().equals("video")) video=content;
            String encoded=video.path("data").asText("");String fileId=extractFileId(video.path("uri").asText(""));
            byte[] bytes=null;
            if(!encoded.isBlank() && encoded.length()<=((long)StudioAssetValidator.MAX_BYTES*4/3+8)) {bytes=Base64.getDecoder().decode(encoded); if(bytes.length==0 || bytes.length>StudioAssetValidator.MAX_BYTES) bytes=null;}
            JsonNode usage=root.path("usage"); if(usage.isMissingNode()) usage=json.nullNode();
            return new Result(root.path("id").asText(null),bytes,usage.deepCopy(),fileId);
        } catch(java.io.IOException | IllegalArgumentException e) {throw new IllegalStateException("Invalid video response",e);}
    }
    private String extractFileId(String value) {
        if(value==null || value.isBlank())return null;
        String path;
        if(value.startsWith("files/")) path="/v1beta/"+value;
        else {java.net.URI uri=java.net.URI.create(value);if(!"https".equalsIgnoreCase(uri.getScheme()) || !"generativelanguage.googleapis.com".equalsIgnoreCase(uri.getHost()) || uri.getUserInfo()!=null || uri.getPort()!=-1 || uri.getFragment()!=null)throw new IllegalStateException("Invalid provider file URI");path=uri.getPath();}
        var matcher=java.util.regex.Pattern.compile("^/v1beta/files/([A-Za-z0-9_-]{1,128})(?::download)?$").matcher(path);
        if(!matcher.matches())throw new IllegalStateException("Invalid provider file ID");return matcher.group(1);
    }
    /** GET-only recovery. This method never creates another provider interaction. */
    public byte[] download(String fileId) {
        if(fileId==null || !fileId.matches("[A-Za-z0-9_-]{1,128}"))throw new IllegalArgumentException("Invalid provider file ID");
        var http=java.net.http.HttpClient.newBuilder().connectTimeout(properties.getConnectTimeout()).followRedirects(java.net.http.HttpClient.Redirect.NEVER).build();
        var requestFactory=new org.springframework.http.client.JdkClientHttpRequestFactory(http);requestFactory.setReadTimeout(properties.getReadTimeout());
        var client=org.springframework.web.client.RestClient.builder().requestFactory(requestFactory).build();
        String token=credentials.resolveActive(CredentialType.AI_PROVIDER,"gemini").accessToken();
        String base="https://generativelanguage.googleapis.com/v1beta/files/"+fileId;
        long deadline=System.nanoTime()+java.time.Duration.ofMinutes(2).toNanos();
        while(true) {
            String metadata=client.get().uri(base).header("x-goog-api-key",token).retrieve().body(String.class);
            try {var body=json.readTree(metadata);String state=body.path("state").asText();if(state.equals("ACTIVE"))break;if(state.equals("FAILED"))throw new IllegalStateException("Provider file processing failed");}
            catch(java.io.IOException e){throw new IllegalStateException("Invalid provider file metadata",e);}
            if(System.nanoTime()>=deadline)throw new IllegalStateException("Provider file is not ready");
            try {Thread.sleep(3000);}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException("File polling interrupted",e);}
        }
        return client.get().uri(base+":download?alt=media").header("x-goog-api-key",token).exchange((request,response)->{
            if(!response.getStatusCode().is2xxSuccessful())throw new IllegalStateException("Provider file download failed");
            long declared=response.getHeaders().getContentLength();if(declared>StudioAssetValidator.MAX_BYTES)throw new IllegalStateException("Provider file exceeds asset limit");
            byte[] bytes=response.getBody().readNBytes(StudioAssetValidator.MAX_BYTES+1);
            if(bytes.length==0 || bytes.length>StudioAssetValidator.MAX_BYTES)throw new IllegalStateException("Invalid provider file size");return bytes;
        });
    }
    public record Result(String interactionId,byte[] bytes,JsonNode usage,String fileId) {
        public Result {bytes=bytes==null?null:bytes.clone(); usage=usage.deepCopy();}
        @Override public byte[] bytes(){return bytes==null?null:bytes.clone();}
        @Override public JsonNode usage(){return usage.deepCopy();}
    }
}
