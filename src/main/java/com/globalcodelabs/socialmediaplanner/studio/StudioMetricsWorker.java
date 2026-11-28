package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.globalcodelabs.socialmediaplanner.application.service.ApiCredentialService;
import com.globalcodelabs.socialmediaplanner.domain.enums.CredentialType;
import com.globalcodelabs.socialmediaplanner.infrastructure.IntegrationMode;
import com.globalcodelabs.socialmediaplanner.infrastructure.publishing.PublishingProperties;
import com.globalcodelabs.socialmediaplanner.infrastructure.publishing.PublishingRestClientFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.util.Map;
import java.util.UUID;

/** Collects only metrics actually returned for the exact published Instagram media. */
@Component
@ConditionalOnProperty(name={"studio.enabled","studio.publication.enabled","studio.metrics.enabled"},havingValue="true")
public class StudioMetricsWorker {
    private final JdbcTemplate jdbc; private final PublishingProperties properties; private final PublishingRestClientFactory clients;
    private final ApiCredentialService credentials; private final ObjectMapper json;
    public StudioMetricsWorker(JdbcTemplate jdbc,PublishingProperties properties,PublishingRestClientFactory clients,ApiCredentialService credentials,ObjectMapper json){this.jdbc=jdbc;this.properties=properties;this.clients=clients;this.credentials=credentials;this.json=json;}
    @Scheduled(fixedDelayString="${studio.metrics.delay-ms:60000}")
    public void run() {
        if(properties.getMode()!=IntegrationMode.REAL)return;
        var rows=jdbc.query("SELECT p.id,COALESCE(c.external_post_id,p.verified_media_id),r.account_identifier,p.mode,p.permalink,t.search_cursor FROM studio_publication p JOIN content c ON c.id=p.content_id JOIN studio_review r ON r.id=p.review_id LEFT JOIN studio_metric_poll t ON t.publication_id=p.id WHERE c.status='PUBLISHED' AND (c.external_post_id IS NOT NULL OR p.verified_media_id IS NOT NULL OR (p.mode='MANUAL' AND p.permalink IS NOT NULL)) AND (t.attempted_at IS NULL OR t.attempted_at<now()-interval '6 hours') ORDER BY COALESCE(t.attempted_at,'epoch'::timestamptz),p.id LIMIT 10",(rs,n)->new Target(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6)));
        for(var target:rows) {
            int claimed=jdbc.update("INSERT INTO studio_metric_poll(publication_id,attempted_at) VALUES (?,now()) ON CONFLICT(publication_id) DO UPDATE SET attempted_at=excluded.attempted_at WHERE studio_metric_poll.attempted_at<now()-interval '6 hours'",target.publication());
            if(claimed!=1)continue;
            try {collect(target);} catch(RuntimeException ignored) { /* Keep earlier observations and retry after the polling interval. */ }
        }
    }
    private void collect(Target target) {
        var credential=credentials.resolveActive(CredentialType.SOCIAL_PLATFORM,"instagram");
        if(!java.util.Objects.equals(credential.accountIdentifier(),target.account()))return;
        String base=properties.requireBaseUrl("instagram"), version=properties.requireVersion("instagram");
        var uri=java.net.URI.create(base);
        if(!"https".equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo()!=null || uri.getQuery()!=null || uri.getFragment()!=null || uri.getPort()!=-1 || !java.util.Set.of("graph.facebook.com","graph.instagram.com").contains(uri.getHost()) || !version.matches("v[0-9]+\\.[0-9]+"))throw new IllegalStateException("Invalid Instagram metrics endpoint");
        String mediaId=target.externalId();
        if(mediaId==null && target.mode().equals("MANUAL")) {
            mediaId=resolveManualMedia(base,version,credential.accessToken(),target);
            if(mediaId==null)return;
            int saved=jdbc.update("UPDATE studio_publication SET verified_media_id=? WHERE id=? AND mode='MANUAL' AND permalink=? AND (verified_media_id IS NULL OR verified_media_id=?)",mediaId,target.publication(),target.permalink(),mediaId);
            if(saved!=1)return;
        }
        if(mediaId==null || !mediaId.matches("[0-9]{1,30}"))return;
        JsonNode fields=request(base,version+"/"+mediaId+"?fields=like_count,comments_count",credential.accessToken());
        if(fields!=null) {record(target.publication(),"LIKES",fields.path("like_count"));record(target.publication(),"COMMENTS",fields.path("comments_count"));}
        for(var entry:Map.of("reach","REACH","views","VIEWS","shares","SHARES","saved","SAVES").entrySet()) {
            JsonNode data=request(base,version+"/"+mediaId+"/insights?metric="+entry.getKey(),credential.accessToken());
            if(data==null)continue;var items=data.path("data");if(!items.isArray())continue;
            for(var item:items)if(entry.getKey().equals(item.path("name").asText()) && item.path("values").isArray() && !item.path("values").isEmpty())record(target.publication(),entry.getValue(),item.path("values").get(0).path("value"));
        }
    }
    private String resolveManualMedia(String base,String version,String token,Target target) {
        String account=target.account(),permalink=target.permalink();
        if(account==null || !account.matches("[0-9]{1,30}") || permalink==null)return null;
        String cursor=target.cursor();var seen=new java.util.HashSet<String>();String expected=normalizedPermalink(permalink);
        if(expected==null)return null;
        for(int page=0;page<10;page++) {
            String path=version+"/"+account+"/media?fields=id,permalink&limit=100"+(cursor==null?"":"&after="+java.net.URLEncoder.encode(cursor,java.nio.charset.StandardCharsets.UTF_8));
            JsonNode response=request(base,path,token);if(response==null || !response.path("data").isArray())return null;
            String match=null;
            for(var item:response.path("data")) {
                String id=item.path("id").asText(),candidate=normalizedPermalink(item.path("permalink").asText());
                if(expected.equals(candidate) && id.matches("[0-9]{1,30}")) {if(match!=null && !match.equals(id))return null;match=id;}
            }
            if(match!=null) {jdbc.update("UPDATE studio_metric_poll SET search_cursor=NULL WHERE publication_id=?",target.publication());return match;}
            String next=response.path("paging").path("cursors").path("after").asText("");
            if(!response.path("paging").hasNonNull("next") || !next.matches("[A-Za-z0-9_+/=-]{1,512}") || !seen.add(next)) {jdbc.update("UPDATE studio_metric_poll SET search_cursor=NULL WHERE publication_id=?",target.publication());return null;}
            cursor=next;jdbc.update("UPDATE studio_metric_poll SET search_cursor=? WHERE publication_id=?",cursor,target.publication());
        }
        return null;
    }
    private String normalizedPermalink(String value) {
        try {var uri=java.net.URI.create(value);if(!"https".equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo()!=null || uri.getPort()!=-1 || uri.getHost()==null || !java.util.Set.of("instagram.com","www.instagram.com").contains(uri.getHost().toLowerCase(java.util.Locale.ROOT)))return null;
            String path=uri.getPath();if(path==null || !path.matches("/(p|reel)/[A-Za-z0-9_-]+/?"))return null;return path.replaceAll("/$","");}
        catch(IllegalArgumentException invalid){return null;}
    }
    private JsonNode request(String base,String path,String token) {
        try {String body=clients.forBaseUrl(base).get().uri(clients.endpoint(base,path)).header("Authorization","Bearer "+token).retrieve().body(String.class);return json.readTree(body);}
        catch(Exception unavailable){return null;}
    }
    private void record(UUID publication,String metric,JsonNode value) {
        if(!value.isIntegralNumber() || !value.canConvertToLong() || value.asLong()<0)return;
        jdbc.update("INSERT INTO studio_publication_metric(publication_id,metric,value,observed_at,source) VALUES (?,?,?,now(),'instagram_graph')",publication,metric,value.asLong());
    }
    private record Target(UUID publication,String externalId,String account,String mode,String permalink,String cursor) { }
}
