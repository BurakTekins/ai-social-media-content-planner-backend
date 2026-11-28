-- Preserve the execution mode used to prepare each quote. Historical quotes were mock-only.
ALTER TABLE studio_quote ADD COLUMN execution_mode TEXT NOT NULL DEFAULT 'MOCK' CHECK (execution_mode IN ('MOCK','REAL'));

-- A reservation remains held until a separately evidenced charge is settled.
CREATE TABLE studio_provider_evidence (
    job_id UUID PRIMARY KEY REFERENCES studio_job(id),
    interaction_id TEXT,
    usage JSONB,
    asset_id UUID REFERENCES studio_asset(id),
    reconciled_micros BIGINT CHECK (reconciled_micros >= 0),
    reconciliation_evidence TEXT,
    reconciled_at TIMESTAMPTZ,
    CHECK ((reconciled_at IS NULL AND reconciled_micros IS NULL AND reconciliation_evidence IS NULL)
        OR (reconciled_at IS NOT NULL AND reconciled_micros IS NOT NULL AND length(trim(reconciliation_evidence)) > 0))
);

-- Restricted operational action: use a database role permitted to reconcile provider invoices.
-- Invoice evidence and actual amount are mandatory, including a confirmed zero charge.
CREATE FUNCTION studio_reconcile_provider_job(p_job UUID, p_amount BIGINT, p_evidence TEXT)
RETURNS VOID LANGUAGE plpgsql AS $$
DECLARE v_brand TEXT; v_reserved BIGINT; v_state TEXT; v_settled TIMESTAMPTZ;
BEGIN
    IF p_amount IS NULL OR p_amount < 0 OR p_evidence IS NULL OR length(trim(p_evidence)) = 0 OR length(p_evidence) > 1000 THEN
        RAISE EXCEPTION 'A nonnegative invoice amount and evidence are required';
    END IF;
    SELECT q.brand_key,j.reserved_micros,j.state,e.reconciled_at
      INTO v_brand,v_reserved,v_state,v_settled
      FROM studio_job j JOIN studio_quote q ON q.id=j.quote_id JOIN studio_provider_evidence e ON e.job_id=j.id
      WHERE j.id=p_job FOR UPDATE OF j,e;
    IF NOT FOUND THEN RAISE EXCEPTION 'Provider job not found'; END IF;
    IF v_state IN ('QUEUED','RUNNING') THEN RAISE EXCEPTION 'Provider job is still running'; END IF;
    IF v_settled IS NOT NULL THEN RAISE EXCEPTION 'Provider job already reconciled'; END IF;
    UPDATE studio_budget SET reserved_micros=reserved_micros-v_reserved,spent_micros=spent_micros+p_amount
      WHERE brand_key=v_brand AND reserved_micros>=v_reserved;
    IF NOT FOUND THEN RAISE EXCEPTION 'Reservation missing'; END IF;
    UPDATE studio_provider_evidence SET reconciled_micros=p_amount,reconciliation_evidence=trim(p_evidence),reconciled_at=now() WHERE job_id=p_job;
END;
$$;
REVOKE ALL ON FUNCTION studio_reconcile_provider_job(UUID,BIGINT,TEXT) FROM PUBLIC;
