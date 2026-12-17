-- Security & financial audit hardening:
-- 1. Attach tombstone protection and deleted-snapshot capture to farm tables.
-- 2. Extend tractor delete/tombstone guard to check expense_allocations.tractor_id.
-- 3. Harden keepalive_ping() search_path to public only (without pg_temp).
BEGIN;
SELECT pg_advisory_xact_lock(761934821, 1);

-- Allow capture_deleted_snapshot() to record farm table tombstones in deleted_logs.
ALTER TABLE public.deleted_logs DROP CONSTRAINT IF EXISTS deleted_logs_entity_type_check;
ALTER TABLE public.deleted_logs ADD CONSTRAINT deleted_logs_entity_type_check
    CHECK (entity_type IN (
        'CUSTOMER', 'TRACTOR', 'WORK_ENTRY', 'PAYMENT', 'EXPENSE',
        'FARM_FIELD', 'CROP_SEASON', 'EXPENSE_DETAIL', 'EXPENSE_DETAILS', 'EXPENSE_ALLOCATION'
    ));

CREATE OR REPLACE FUNCTION public.keep_financial_rows_as_tombstones()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    has_active_children BOOLEAN := FALSE;
BEGIN
    IF TG_OP = 'DELETE' THEN
        IF OLD.is_deleted THEN
            RETURN NULL;
        END IF;

        IF TG_TABLE_NAME = 'customers' THEN
            SELECT EXISTS (SELECT 1 FROM public.work_entries WHERE owner_id = OLD.owner_id AND customer_id = OLD.id AND NOT is_deleted)
                OR EXISTS (SELECT 1 FROM public.payments WHERE owner_id = OLD.owner_id AND customer_id = OLD.id AND NOT is_deleted)
              INTO has_active_children;
            IF has_active_children THEN
                RAISE EXCEPTION 'Customer has active financial records; archive the customer instead'
                    USING ERRCODE = '23503';
            END IF;
        ELSIF TG_TABLE_NAME = 'tractors' THEN
            SELECT EXISTS (SELECT 1 FROM public.work_entries WHERE owner_id = OLD.owner_id AND tractor_id = OLD.id AND NOT is_deleted)
                OR EXISTS (SELECT 1 FROM public.expenses WHERE owner_id = OLD.owner_id AND tractor_id = OLD.id AND NOT is_deleted)
                OR EXISTS (SELECT 1 FROM public.expense_allocations WHERE owner_id = OLD.owner_id AND tractor_id = OLD.id AND NOT is_deleted)
              INTO has_active_children;
            IF has_active_children THEN
                RAISE EXCEPTION 'Tractor has active financial records; archive the tractor instead'
                    USING ERRCODE = '23503';
            END IF;
        END IF;

        EXECUTE format(
            'UPDATE public.%I SET is_deleted = TRUE, version = version + 1, updated_at = clock_timestamp() WHERE owner_id = $1 AND id = $2 AND NOT is_deleted',
            TG_TABLE_NAME
        ) USING OLD.owner_id, OLD.id;
        -- The UPDATE triggers record the tombstone and immutable pre-delete snapshot.
        RETURN NULL;
    END IF;

    IF TG_OP = 'UPDATE' THEN
        IF OLD.is_deleted AND NOT NEW.is_deleted THEN
            RAISE EXCEPTION 'Restoring a deleted financial record is not supported'
                USING ERRCODE = '23514';
        END IF;
        IF OLD.is_deleted AND NEW IS DISTINCT FROM OLD THEN
            RAISE EXCEPTION 'Deleted financial records are immutable'
                USING ERRCODE = '23514';
        END IF;
        IF NOT OLD.is_deleted AND NEW.is_deleted THEN
            IF TG_TABLE_NAME = 'customers' AND (
                EXISTS (SELECT 1 FROM public.work_entries WHERE owner_id = OLD.owner_id AND customer_id = OLD.id AND NOT is_deleted)
                OR EXISTS (SELECT 1 FROM public.payments WHERE owner_id = OLD.owner_id AND customer_id = OLD.id AND NOT is_deleted)) THEN
                RAISE EXCEPTION 'Customer has active financial records' USING ERRCODE = '23503';
            END IF;
            IF TG_TABLE_NAME = 'tractors' AND (
                EXISTS (SELECT 1 FROM public.work_entries WHERE owner_id = OLD.owner_id AND tractor_id = OLD.id AND NOT is_deleted)
                OR EXISTS (SELECT 1 FROM public.expenses WHERE owner_id = OLD.owner_id AND tractor_id = OLD.id AND NOT is_deleted)
                OR EXISTS (SELECT 1 FROM public.expense_allocations WHERE owner_id = OLD.owner_id AND tractor_id = OLD.id AND NOT is_deleted)) THEN
                RAISE EXCEPTION 'Tractor has active financial records' USING ERRCODE = '23503';
            END IF;
        END IF;
        IF NOT OLD.is_deleted AND NEW.is_deleted THEN
            NEW.version := GREATEST(OLD.version + 1, NEW.version);
            NEW.updated_at := clock_timestamp();
        ELSIF NEW IS DISTINCT FROM OLD THEN
            NEW.version := GREATEST(OLD.version + 1, NEW.version);
            NEW.updated_at := clock_timestamp();
        ELSIF NEW.version < OLD.version THEN
            RAISE EXCEPTION 'Financial record version cannot move backwards'
                USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION public.keep_financial_rows_as_tombstones() FROM PUBLIC, anon, authenticated;

DO $$
DECLARE business_table TEXT;
BEGIN
    FOREACH business_table IN ARRAY ARRAY['farm_fields', 'crop_seasons', 'expense_details', 'expense_allocations'] LOOP
        EXECUTE format('DROP TRIGGER IF EXISTS protect_tombstones ON public.%I', business_table);
        EXECUTE format('CREATE TRIGGER protect_tombstones BEFORE UPDATE OR DELETE ON public.%I FOR EACH ROW EXECUTE FUNCTION public.keep_financial_rows_as_tombstones()', business_table);
        EXECUTE format('DROP TRIGGER IF EXISTS capture_deleted_snapshot ON public.%I', business_table);
        EXECUTE format('CREATE TRIGGER capture_deleted_snapshot AFTER UPDATE ON public.%I FOR EACH ROW WHEN (OLD.is_deleted IS DISTINCT FROM NEW.is_deleted) EXECUTE FUNCTION public.capture_deleted_snapshot()', business_table);
    END LOOP;
END;
$$;

ALTER FUNCTION public.keepalive_ping() SET search_path = public;

COMMIT;
