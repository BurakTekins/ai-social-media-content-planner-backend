package com.globalcodelabs.socialmediaplanner.studio;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Initializes a pilot budget once; changing configuration never silently resets its ledger. */
@Component
@ConditionalOnProperty(name={"studio.enabled","studio.generation.worker.enabled"},havingValue="true")
public class StudioBudgetConfiguration {
    private final JdbcTemplate jdbc; private final String brand; private final long limit;
    public StudioBudgetConfiguration(JdbcTemplate jdbc,@Value("${studio.generation.brand:pilot}") String brand,
                                     @Value("${studio.generation.budget-micros:-1}") long limit) {this.jdbc=jdbc;this.brand=brand;this.limit=limit;}
    @EventListener(ApplicationReadyEvent.class) public void initialize() {
        if(brand.isBlank() || limit<0) throw new IllegalStateException("Studio budget must be explicitly configured");
        jdbc.update("INSERT INTO studio_budget(brand_key,limit_micros) VALUES (?,?) ON CONFLICT (brand_key) DO NOTHING",brand,limit);
    }
}
