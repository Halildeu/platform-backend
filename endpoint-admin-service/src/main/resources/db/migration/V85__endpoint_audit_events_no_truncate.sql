-- BE-016 / AUDIT-001 — refuse TRUNCATE on endpoint_audit_events.
--
-- RELEASE NUMBER NOT FINAL: V85 is the LOCAL test number. At merge time the number is re-checked
-- against main, the open migration PRs (#1204 V83, #1207 V84) and the target environments' Flyway
-- history (out-of-order is off, so this must be applied AFTER V83/V84 wherever they exist).
--
-- V4 enforces append-only with a ROW-level BEFORE UPDATE OR DELETE trigger, but TRUNCATE fires no
-- row-level triggers: one statement emptied the whole audit history and the hash-chain verifier then
-- read an empty (= valid) chain. Same statement-level pattern as V65 / V68 / V80. The function is
-- self-contained (it does not depend on the V4 function, which some baselined environments received
-- by manual bootstrap).
--
-- Scope: this blocks TRUNCATE for any role while the trigger is enabled. It is NOT a guarantee against
-- a privileged role — the table owner or a superuser can disable or drop triggers. That threat is
-- AUDIT-001 (separate runtime role without TRUNCATE/ALTER + independent anchoring), out of scope.

CREATE OR REPLACE FUNCTION endpoint_audit_events_no_truncate()
    RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION
        'endpoint_audit_events is append-only (BE-016 audit integrity): % rejected', TG_OP
        USING ERRCODE = 'integrity_constraint_violation';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_endpoint_audit_events_no_truncate
    BEFORE TRUNCATE ON endpoint_audit_events
    FOR EACH STATEMENT
    EXECUTE FUNCTION endpoint_audit_events_no_truncate();
