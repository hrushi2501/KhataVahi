-- Additive correctness fixes. Apply to an isolated database before production.
BEGIN;
ALTER TABLE public.work_entries DROP CONSTRAINT work_quantity_unit_valid;
ALTER TABLE public.work_entries ADD CONSTRAINT work_quantity_unit_valid
 CHECK (quantity_unit IN ('BIGHA','ACRE','HOUR','TRIP'));

-- Run under the same writer lock as mutations/change sequence allocation. Parent
-- deletion and child creation must never both succeed from stale snapshots.
CREATE FUNCTION public.guard_ledger_contract() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, public AS $$
DECLARE changed_link boolean; financially_changed boolean; candidate jsonb; previous jsonb;
BEGIN
 PERFORM pg_advisory_xact_lock(761934821,1);
 candidate := to_jsonb(NEW);
 IF TG_OP='UPDATE' THEN
  previous := to_jsonb(OLD);
  IF NEW.id IS DISTINCT FROM OLD.id OR NEW.owner_id IS DISTINCT FROM OLD.owner_id OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
   RAISE EXCEPTION 'Immutable record identity or creation time' USING ERRCODE='23514';
  END IF;
 ELSE previous := '{}'::jsonb;
 END IF;
 IF NEW.version<=0 THEN RAISE EXCEPTION 'Invalid record revision' USING ERRCODE='23514'; END IF;
 -- Existing long values may survive unchanged; never silently truncate history.
 IF TG_TABLE_NAME='customers' AND (TG_OP='INSERT' OR candidate->>'name' IS DISTINCT FROM previous->>'name') THEN
  IF length(btrim(candidate->>'name'))=0 OR length(candidate->>'name')>120 THEN RAISE EXCEPTION 'Invalid customer name' USING ERRCODE='23514'; END IF;
 END IF;
 IF TG_TABLE_NAME='tractors' AND (TG_OP='INSERT' OR candidate->>'display_name' IS DISTINCT FROM previous->>'display_name') THEN
  IF length(btrim(candidate->>'display_name'))=0 OR length(candidate->>'display_name')>120 THEN RAISE EXCEPTION 'Invalid tractor name' USING ERRCODE='23514'; END IF;
 END IF;
 IF NEW.is_deleted THEN RETURN NEW; END IF;
 IF TG_TABLE_NAME='work_entries' THEN
  financially_changed := TG_OP='INSERT' OR
   (candidate->'quantity_scaled',candidate->'quantity_unit',candidate->'rate_per_unit_paise',candidate->'total_paise') IS DISTINCT FROM
   (previous->'quantity_scaled',previous->'quantity_unit',previous->'rate_per_unit_paise',previous->'total_paise');
  IF financially_changed AND (NEW.quantity_scaled<=0 OR NEW.rate_per_unit_paise<=0 OR NEW.total_paise<=0) THEN
   RAISE EXCEPTION 'Positive work charge required' USING ERRCODE='23514';
  END IF;
  IF TG_OP='INSERT' OR NEW.customer_id::text IS DISTINCT FROM previous->>'customer_id' THEN
   IF NOT EXISTS(SELECT 1 FROM public.customers WHERE id=NEW.customer_id AND owner_id=NEW.owner_id AND NOT is_deleted) THEN
    RAISE EXCEPTION 'Active customer required' USING ERRCODE='23503'; END IF;
  END IF;
  IF TG_OP='INSERT' OR NEW.tractor_id::text IS DISTINCT FROM previous->>'tractor_id' THEN
   IF NOT EXISTS(SELECT 1 FROM public.tractors WHERE id=NEW.tractor_id AND owner_id=NEW.owner_id AND NOT is_deleted) THEN
    RAISE EXCEPTION 'Active tractor required' USING ERRCODE='23503'; END IF;
  END IF;
 ELSIF TG_TABLE_NAME='payments' THEN
  IF TG_OP='INSERT' OR NEW.customer_id::text IS DISTINCT FROM previous->>'customer_id' THEN
   IF NOT EXISTS(SELECT 1 FROM public.customers WHERE id=NEW.customer_id AND owner_id=NEW.owner_id AND NOT is_deleted) THEN
    RAISE EXCEPTION 'Active customer required' USING ERRCODE='23503'; END IF;
  END IF;
  IF NEW.work_entry_id IS NOT NULL AND (TG_OP='INSERT' OR
    (NEW.work_entry_id::text,NEW.customer_id::text) IS DISTINCT FROM (previous->>'work_entry_id',previous->>'customer_id')) THEN
   IF NOT EXISTS(SELECT 1 FROM public.work_entries WHERE id=NEW.work_entry_id AND customer_id=NEW.customer_id AND owner_id=NEW.owner_id AND NOT is_deleted) THEN
    RAISE EXCEPTION 'Active matching work required' USING ERRCODE='23503'; END IF;
  END IF;
 ELSIF TG_TABLE_NAME='expenses' AND candidate->>'tractor_id' IS NOT NULL AND
   (TG_OP='INSERT' OR candidate->>'tractor_id' IS DISTINCT FROM previous->>'tractor_id') THEN
  IF NOT EXISTS(SELECT 1 FROM public.tractors WHERE id=NEW.tractor_id AND owner_id=NEW.owner_id AND NOT is_deleted) THEN
   RAISE EXCEPTION 'Active tractor required' USING ERRCODE='23503'; END IF;
 END IF;
 RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION public.guard_ledger_contract() FROM PUBLIC,anon,authenticated;
DO $$ DECLARE t text; BEGIN
 FOREACH t IN ARRAY ARRAY['customers','tractors','work_entries','payments','expenses'] LOOP
  EXECUTE format('CREATE TRIGGER a_guard_ledger_contract BEFORE INSERT OR UPDATE ON public.%I FOR EACH ROW EXECUTE FUNCTION public.guard_ledger_contract()',t);
 END LOOP;
END $$;
COMMIT;
