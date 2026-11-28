package com.globalcodelabs.socialmediaplanner.studio;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertThrows;

class StudioReviewOriginTest {
    @Test void rejectsReviewPageOnAnotherOriginBeforeIssuingToken() {
        var store=new StudioReviewStore(null,new ObjectMapper(),null,null,null,null,"https://planner.example","https://elsewhere.example/review","");
        var input=new ObjectMapper().createObjectNode().put("revisionId",UUID.randomUUID().toString());
        assertThrows(IllegalStateException.class,()->store.request(UUID.randomUUID(),"review-key-01",input));
    }
    @Test void rejectsNonLocalPlainHttpReviewPage() {
        var store=new StudioReviewStore(null,new ObjectMapper(),null,null,null,null,"http://planner.example","http://planner.example/review","");
        var input=new ObjectMapper().createObjectNode().put("revisionId",UUID.randomUUID().toString());
        assertThrows(IllegalStateException.class,()->store.request(UUID.randomUUID(),"review-key-02",input));
    }
}
