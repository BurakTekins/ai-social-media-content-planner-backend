-- Every observation belongs to one publication and retains its source and observation time.
CREATE TABLE studio_publication_metric (
    publication_id UUID NOT NULL REFERENCES studio_publication(id),
    metric TEXT NOT NULL CHECK (metric IN ('VIEWS','REACH','LIKES','COMMENTS','SHARES','SAVES')),
    value BIGINT NOT NULL CHECK (value >= 0),
    observed_at TIMESTAMPTZ NOT NULL,
    source TEXT NOT NULL CHECK (length(trim(source)) > 0 AND length(source) <= 255),
    PRIMARY KEY (publication_id,metric,observed_at,source)
);
CREATE INDEX studio_publication_metric_latest ON studio_publication_metric(publication_id,metric,observed_at DESC);
CREATE TABLE studio_metric_poll (
    publication_id UUID PRIMARY KEY REFERENCES studio_publication(id),
    attempted_at TIMESTAMPTZ NOT NULL
);
