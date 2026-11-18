-- Required farm spending model, additive and owner-scoped. Test before production.
BEGIN;
SELECT pg_advisory_xact_lock(761934821,1);
ALTER TABLE public.expenses ADD CONSTRAINT expenses_owner_id_id_key UNIQUE(owner_id,id);
CREATE TABLE public.farm_fields (id uuid PRIMARY KEY, name text NOT NULL CHECK(length(btrim(name)) BETWEEN 1 AND 120), area_scaled bigint CHECK(area_scaled>0), area_unit text CHECK(area_unit IN ('BIGHA','ACRE')), archived boolean NOT NULL DEFAULT false, owner_id uuid NOT NULL REFERENCES auth.users(id), created_at timestamptz NOT NULL DEFAULT clock_timestamp(), updated_at timestamptz NOT NULL DEFAULT clock_timestamp(), version bigint NOT NULL DEFAULT 1 CHECK(version>0), is_deleted boolean NOT NULL DEFAULT false, UNIQUE(id,owner_id), CHECK((area_scaled IS NULL)=(area_unit IS NULL)));
CREATE INDEX farm_fields_owner ON public.farm_fields(owner_id);
CREATE TABLE public.crop_seasons (id uuid PRIMARY KEY, name text NOT NULL CHECK(length(btrim(name)) BETWEEN 1 AND 120), crop text NOT NULL CHECK(length(btrim(crop)) BETWEEN 1 AND 120), start_date timestamptz NOT NULL, end_date timestamptz, field_id uuid, archived boolean NOT NULL DEFAULT false, owner_id uuid NOT NULL REFERENCES auth.users(id), created_at timestamptz NOT NULL DEFAULT clock_timestamp(), updated_at timestamptz NOT NULL DEFAULT clock_timestamp(), version bigint NOT NULL DEFAULT 1 CHECK(version>0), is_deleted boolean NOT NULL DEFAULT false, UNIQUE(id,owner_id), CHECK(end_date IS NULL OR end_date>=start_date), FOREIGN KEY(field_id,owner_id) REFERENCES public.farm_fields(id,owner_id));
CREATE INDEX crop_seasons_owner ON public.crop_seasons(owner_id);
CREATE TABLE public.expense_details (id uuid PRIMARY KEY, cost_class text NOT NULL CHECK(cost_class IN ('ROUTINE','IMPROVEMENT')), supplier text CHECK(length(supplier)<=120), bill_reference text CHECK(length(bill_reference)<=120), review_legacy_purpose boolean NOT NULL DEFAULT false, owner_id uuid NOT NULL REFERENCES auth.users(id), created_at timestamptz NOT NULL DEFAULT clock_timestamp(), updated_at timestamptz NOT NULL DEFAULT clock_timestamp(), version bigint NOT NULL DEFAULT 1 CHECK(version>0), is_deleted boolean NOT NULL DEFAULT false, UNIQUE(id,owner_id), FOREIGN KEY(owner_id,id) REFERENCES public.expenses(owner_id,id));
CREATE INDEX expense_details_owner ON public.expense_details(owner_id);
CREATE TABLE public.expense_allocations (id uuid PRIMARY KEY, expense_id uuid NOT NULL, purpose text NOT NULL CHECK(purpose IN ('TRACTOR_BUSINESS','OWN_FARM')), amount_paise bigint NOT NULL CHECK(amount_paise>0), tractor_id uuid, field_id uuid, season_id uuid, archived boolean NOT NULL DEFAULT false, owner_id uuid NOT NULL REFERENCES auth.users(id), created_at timestamptz NOT NULL DEFAULT clock_timestamp(), updated_at timestamptz NOT NULL DEFAULT clock_timestamp(), version bigint NOT NULL DEFAULT 1 CHECK(version>0), is_deleted boolean NOT NULL DEFAULT false, UNIQUE(id,owner_id), CHECK(purpose='OWN_FARM' OR (field_id IS NULL AND season_id IS NULL)), FOREIGN KEY(owner_id,expense_id) REFERENCES public.expenses(owner_id,id), FOREIGN KEY(owner_id,tractor_id) REFERENCES public.tractors(owner_id,id), FOREIGN KEY(field_id,owner_id) REFERENCES public.farm_fields(id,owner_id), FOREIGN KEY(season_id,owner_id) REFERENCES public.crop_seasons(id,owner_id));
CREATE INDEX expense_allocations_owner ON public.expense_allocations(owner_id);
CREATE TABLE public.expense_events (id uuid PRIMARY KEY, expense_id uuid NOT NULL, event_type text NOT NULL CHECK(event_type IN ('PAYMENT','PAYMENT_REVERSAL','CASH_REFUND','BILL_CREDIT','BILL_DEBIT','ALLOCATION_RECLASSIFICATION')), amount_paise bigint NOT NULL CHECK(amount_paise>0), event_date timestamptz NOT NULL, payment_method text, referenced_event_id uuid, reason text, provenance text, owner_id uuid NOT NULL REFERENCES auth.users(id), created_at timestamptz NOT NULL DEFAULT clock_timestamp(), updated_at timestamptz NOT NULL DEFAULT clock_timestamp(), version bigint NOT NULL DEFAULT 1 CHECK(version>0), is_deleted boolean NOT NULL DEFAULT false, UNIQUE(id,owner_id), FOREIGN KEY(owner_id,expense_id) REFERENCES public.expenses(owner_id,id), FOREIGN KEY(referenced_event_id,owner_id) REFERENCES public.expense_events(id,owner_id), CHECK(event_type='PAYMENT' OR (reason IS NOT NULL AND length(btrim(reason)) BETWEEN 1 AND 500)));
CREATE INDEX expense_events_owner ON public.expense_events(owner_id);
CREATE TABLE public.expense_payment_allocations (id uuid PRIMARY KEY, event_id uuid NOT NULL, allocation_id uuid NOT NULL, amount_paise bigint NOT NULL CHECK(amount_paise<>0), owner_id uuid NOT NULL REFERENCES auth.users(id), created_at timestamptz NOT NULL DEFAULT clock_timestamp(), updated_at timestamptz NOT NULL DEFAULT clock_timestamp(), version bigint NOT NULL DEFAULT 1 CHECK(version>0), is_deleted boolean NOT NULL DEFAULT false, UNIQUE(id,owner_id), FOREIGN KEY(event_id,owner_id) REFERENCES public.expense_events(id,owner_id), FOREIGN KEY(allocation_id,owner_id) REFERENCES public.expense_allocations(id,owner_id));
CREATE INDEX expense_payment_allocations_owner ON public.expense_payment_allocations(owner_id);
CREATE INDEX crop_seasons_field_id ON public.crop_seasons(field_id);
CREATE INDEX expense_allocations_expense_id ON public.expense_allocations(expense_id);
CREATE INDEX expense_allocations_tractor_id ON public.expense_allocations(tractor_id);
CREATE INDEX expense_allocations_field_id ON public.expense_allocations(field_id);
CREATE INDEX expense_allocations_season_id ON public.expense_allocations(season_id);
CREATE INDEX expense_events_expense_id ON public.expense_events(expense_id);
CREATE INDEX expense_events_referenced_event_id ON public.expense_events(referenced_event_id);
CREATE INDEX expense_payment_allocations_event_id ON public.expense_payment_allocations(event_id);
CREATE INDEX expense_payment_allocations_allocation_id ON public.expense_payment_allocations(allocation_id);
DO $$ DECLARE t text; BEGIN
 FOREACH t IN ARRAY ARRAY['farm_fields','crop_seasons','expense_details','expense_allocations','expense_events','expense_payment_allocations'] LOOP
  EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY',t);
  EXECUTE format('ALTER TABLE public.%I FORCE ROW LEVEL SECURITY',t);
  EXECUTE format('REVOKE ALL ON public.%I FROM PUBLIC,anon,authenticated',t);
  EXECUTE format('GRANT SELECT ON public.%I TO authenticated',t);
  EXECUTE format('CREATE POLICY %I ON public.%I FOR SELECT TO authenticated USING ((SELECT auth.uid())=owner_id)',t||'_owner',t);
  EXECUTE format('CREATE TRIGGER capture_ledger_version AFTER INSERT OR UPDATE OR DELETE ON public.%I FOR EACH ROW EXECUTE FUNCTION public.capture_ledger_version()',t);
 END LOOP;
END $$;
CREATE FUNCTION public.farm_legacy_id(p_expense uuid,p_role text) RETURNS uuid
LANGUAGE plpgsql IMMUTABLE STRICT SET search_path=pg_catalog,public AS $$
DECLARE b bytea:=decode(md5('khatavahi:legacy-v1:'||p_expense::text||':'||p_role),'hex');
BEGIN
 b:=set_byte(b,6,(get_byte(b,6)&15)|48); b:=set_byte(b,8,(get_byte(b,8)&63)|128);
 RETURN encode(b,'hex')::uuid;
END $$;
REVOKE ALL ON FUNCTION public.farm_legacy_id(uuid,text) FROM PUBLIC,anon,authenticated;
-- Preserve each legacy expense and its paid-outflow interpretation; no financial row is removed.
INSERT INTO public.expense_details(id,owner_id,cost_class,review_legacy_purpose,created_at,updated_at,is_deleted)
 SELECT id,owner_id,'ROUTINE',tractor_id IS NULL,created_at,updated_at,is_deleted FROM public.expenses;
INSERT INTO public.expense_allocations(id,owner_id,expense_id,purpose,amount_paise,tractor_id,created_at,updated_at,is_deleted)
 SELECT public.farm_legacy_id(id,'allocation'),owner_id,id,'TRACTOR_BUSINESS',amount_paise,tractor_id,created_at,updated_at,is_deleted FROM public.expenses;
INSERT INTO public.expense_events(id,owner_id,expense_id,event_type,amount_paise,event_date,provenance,created_at,updated_at)
 SELECT public.farm_legacy_id(id,'payment'),owner_id,id,'PAYMENT',amount_paise,expense_date,'LEGACY_PAID_EXPENSE_V1',created_at,updated_at FROM public.expenses;
INSERT INTO public.expense_payment_allocations(id,owner_id,event_id,allocation_id,amount_paise,created_at,updated_at)
 SELECT public.farm_legacy_id(id,'payment-allocation'),owner_id,public.farm_legacy_id(id,'payment'),public.farm_legacy_id(id,'allocation'),amount_paise,created_at,updated_at FROM public.expenses;
DO $$ DECLARE t text; BEGIN
 FOREACH t IN ARRAY ARRAY['expense_events','expense_payment_allocations'] LOOP
  EXECUTE format('CREATE TRIGGER immutable_farm_event BEFORE UPDATE OR DELETE ON public.%I FOR EACH ROW EXECUTE FUNCTION public.reject_audit_mutation()',t);
 END LOOP;
END $$;
CREATE OR REPLACE FUNCTION public.ledger_entity_table_v2(p_entity_type text) RETURNS text
LANGUAGE sql IMMUTABLE SET search_path=pg_catalog,public AS $$
 SELECT CASE p_entity_type WHEN 'CUSTOMER' THEN 'customers' WHEN 'TRACTOR' THEN 'tractors'
 WHEN 'WORK_ENTRY' THEN 'work_entries' WHEN 'PAYMENT' THEN 'payments' WHEN 'EXPENSE' THEN 'expenses'
 WHEN 'FARM_FIELD' THEN 'farm_fields' WHEN 'CROP_SEASON' THEN 'crop_seasons'
 WHEN 'EXPENSE_DETAILS' THEN 'expense_details' WHEN 'EXPENSE_ALLOCATION' THEN 'expense_allocations'
 WHEN 'EXPENSE_EVENT' THEN 'expense_events' WHEN 'EXPENSE_PAYMENT_ALLOCATION' THEN 'expense_payment_allocations' END
$$;
REVOKE ALL ON FUNCTION public.ledger_entity_table_v2(text) FROM PUBLIC,anon,authenticated;
-- Exact monotone ticket targets: same bounded algorithm as Android (2^128 grid).
CREATE FUNCTION public.farm_paid_targets(p_owner uuid,p_expense uuid,p_paid bigint) RETURNS jsonb
LANGUAGE plpgsql STABLE SET search_path=pg_catalog,public AS $$
DECLARE ids uuid[]; weights bigint[]; counts bigint[]:=ARRAY[]::bigint[];
 lo numeric:=0; hi numeric:=340282366920938463463374607431768211456;
 scale numeric:=340282366920938463463374607431768211456; mid numeric; n integer; i integer; j integer;
 c numeric; selected numeric:=0; remaining integer; best integer; result jsonb:='{}'::jsonb;
BEGIN
 SELECT array_agg(id ORDER BY id),array_agg(amount_paise ORDER BY id) INTO ids,weights
 FROM public.expense_allocations WHERE expense_id=p_expense AND owner_id=p_owner AND NOT archived AND NOT is_deleted;
 n:=coalesce(array_length(ids,1),0);
 IF p_paid<0 OR n>64 THEN RAISE EXCEPTION 'Invalid allocation target' USING ERRCODE='23514'; END IF;
 IF n=0 THEN IF p_paid<>0 THEN RAISE EXCEPTION 'Paid bill needs allocations' USING ERRCODE='23514'; END IF; RETURN result; END IF;
 IF p_paid=0 THEN
  FOR i IN 1..n LOOP result:=result||jsonb_build_object(ids[i]::text,0); END LOOP; RETURN result;
 END IF;
 WHILE lo<hi LOOP
  mid:=floor((lo+hi)/2); c:=0;
  FOR i IN 1..n LOOP c:=c+floor(mid*weights[i]::numeric/scale); END LOOP;
  IF c>=p_paid THEN hi:=mid; ELSE lo:=mid+1; END IF;
 END LOOP;
 FOR i IN 1..n LOOP counts:=array_append(counts,floor((lo-1)*weights[i]::numeric/scale)::bigint); selected:=selected+counts[i]; END LOOP;
 remaining:=(p_paid-selected)::integer;
 IF remaining NOT BETWEEN 1 AND n THEN RAISE EXCEPTION 'Allocation threshold failed' USING ERRCODE='23514'; END IF;
 -- Remove a selected candidate from this at-most-n-way tied boundary after selection.
 FOR j IN 1..remaining LOOP
  best:=NULL;
  FOR i IN 1..n LOOP
   IF weights[i]>0 AND (best IS NULL OR (counts[i]+1)::numeric*weights[best]::numeric < (counts[best]+1)::numeric*weights[i]::numeric OR
    ((counts[i]+1)::numeric*weights[best]::numeric = (counts[best]+1)::numeric*weights[i]::numeric AND ids[i]<ids[best])) THEN best:=i; END IF;
  END LOOP;
  IF best IS NULL THEN RAISE EXCEPTION 'Allocation target failed' USING ERRCODE='23514'; END IF;
  counts[best]:=counts[best]+1; weights[best]:=-weights[best];
 END LOOP;
 FOR i IN 1..n LOOP result:=result||jsonb_build_object(ids[i]::text,counts[i]); END LOOP;
 RETURN result;
END $$;
REVOKE ALL ON FUNCTION public.farm_paid_targets(uuid,uuid,bigint) FROM PUBLIC,anon,authenticated;

CREATE FUNCTION public.guard_farm_links() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE body jsonb:=to_jsonb(NEW); old_body jsonb:='{}'::jsonb;
BEGIN
 PERFORM pg_advisory_xact_lock(761934821,1);
 IF TG_OP='UPDATE' THEN
  old_body:=to_jsonb(OLD);
  IF NEW.id IS DISTINCT FROM OLD.id OR NEW.owner_id IS DISTINCT FROM OLD.owner_id OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
   RAISE EXCEPTION 'Immutable farm identity' USING ERRCODE='23514'; END IF;
 END IF;
 IF TG_TABLE_NAME IN ('expense_details','expense_allocations','expense_events') AND
   (TG_OP='INSERT' OR body->>'expense_id' IS DISTINCT FROM old_body->>'expense_id') THEN
  IF NOT EXISTS(SELECT 1 FROM public.expenses WHERE id=CASE WHEN TG_TABLE_NAME='expense_details' THEN NEW.id ELSE (body->>'expense_id')::uuid END AND owner_id=NEW.owner_id AND NOT is_deleted) THEN
   RAISE EXCEPTION 'Active bill required' USING ERRCODE='23503'; END IF;
 END IF;
 IF body->>'tractor_id' IS NOT NULL AND (TG_OP='INSERT' OR body->>'tractor_id' IS DISTINCT FROM old_body->>'tractor_id') THEN
  IF NOT EXISTS(SELECT 1 FROM public.tractors WHERE id=(body->>'tractor_id')::uuid AND owner_id=NEW.owner_id AND NOT is_deleted) THEN RAISE EXCEPTION 'Active tractor required' USING ERRCODE='23503'; END IF;
 END IF;
 IF body->>'field_id' IS NOT NULL AND (TG_OP='INSERT' OR body->>'field_id' IS DISTINCT FROM old_body->>'field_id') THEN
  IF NOT EXISTS(SELECT 1 FROM public.farm_fields WHERE id=(body->>'field_id')::uuid AND owner_id=NEW.owner_id AND NOT is_deleted AND NOT archived) THEN RAISE EXCEPTION 'Active field required' USING ERRCODE='23503'; END IF;
 END IF;
 IF body->>'season_id' IS NOT NULL AND (TG_OP='INSERT' OR body->>'season_id' IS DISTINCT FROM old_body->>'season_id') THEN
  IF NOT EXISTS(SELECT 1 FROM public.crop_seasons WHERE id=(body->>'season_id')::uuid AND owner_id=NEW.owner_id AND NOT is_deleted AND NOT archived AND (body->>'field_id' IS NULL OR field_id IS NULL OR field_id=(body->>'field_id')::uuid)) THEN RAISE EXCEPTION 'Active matching season required' USING ERRCODE='23503'; END IF;
 END IF;
 RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION public.guard_farm_links() FROM PUBLIC,anon,authenticated;
DO $$ DECLARE t text; BEGIN
 FOREACH t IN ARRAY ARRAY['farm_fields','crop_seasons','expense_details','expense_allocations','expense_events','expense_payment_allocations'] LOOP
  EXECUTE format('CREATE TRIGGER a_guard_farm_links BEFORE INSERT OR UPDATE ON public.%I FOR EACH ROW EXECUTE FUNCTION public.guard_farm_links()',t);
 END LOOP;
END $$;

CREATE OR REPLACE FUNCTION public.validate_ledger_batch_v2(p_owner uuid,p_envelope jsonb) RETURNS void
LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
DECLARE change jsonb; bill uuid; kind text; bills uuid[]:=ARRAY[]::uuid[]; cost numeric; paid numeric; allocation_sum numeric;
 e record; a record; distributed numeric; reversed numeric; target jsonb; actual numeric;
BEGIN
 FOR change IN SELECT value FROM jsonb_array_elements(p_envelope->'changes') LOOP
  kind:=change->>'entity_type'; bill:=NULL;
  IF kind IN ('EXPENSE','EXPENSE_DETAILS') THEN bill:=(change->>'entity_id')::uuid;
  ELSIF kind IN ('EXPENSE_ALLOCATION','EXPENSE_EVENT') THEN bill:=(change->'payload'->>'expense_id')::uuid;
  ELSIF kind='EXPENSE_PAYMENT_ALLOCATION' THEN SELECT expense_id INTO bill FROM public.expense_events WHERE id=(change->'payload'->>'event_id')::uuid AND owner_id=p_owner;
  END IF;
  IF bill IS NOT NULL AND NOT bill=ANY(bills) THEN bills:=array_append(bills,bill); END IF;
 END LOOP;
 FOREACH bill IN ARRAY bills LOOP
  SELECT amount_paise::numeric INTO cost FROM public.expenses WHERE id=bill AND owner_id=p_owner;
  IF cost IS NULL OR NOT EXISTS(SELECT 1 FROM public.expense_details WHERE id=bill AND owner_id=p_owner) THEN RAISE EXCEPTION 'Bill details required' USING ERRCODE='23514'; END IF;
  SELECT cost+coalesce(sum(CASE event_type WHEN 'BILL_DEBIT' THEN amount_paise::numeric WHEN 'BILL_CREDIT' THEN -amount_paise::numeric ELSE 0 END),0),
   coalesce(sum(CASE event_type WHEN 'PAYMENT' THEN amount_paise::numeric WHEN 'PAYMENT_REVERSAL' THEN -amount_paise::numeric WHEN 'CASH_REFUND' THEN -amount_paise::numeric ELSE 0 END),0)
  INTO cost,paid FROM public.expense_events WHERE expense_id=bill AND owner_id=p_owner AND NOT is_deleted;
  SELECT coalesce(sum(amount_paise::numeric),0) INTO allocation_sum FROM public.expense_allocations WHERE expense_id=bill AND owner_id=p_owner AND NOT archived AND NOT is_deleted;
  IF paid<0 OR cost<paid OR cost>9223372036854775807 OR allocation_sum<>cost OR
   (SELECT count(*) FROM public.expense_allocations WHERE expense_id=bill AND owner_id=p_owner AND NOT archived AND NOT is_deleted)>64 THEN RAISE EXCEPTION 'Bill accounting invariant failed' USING ERRCODE='23514'; END IF;
  FOR e IN SELECT * FROM public.expense_events WHERE expense_id=bill AND owner_id=p_owner LOOP
   SELECT coalesce(sum(amount_paise::numeric),0) INTO distributed FROM public.expense_payment_allocations WHERE event_id=e.id AND owner_id=p_owner;
   IF distributed<>(CASE e.event_type WHEN 'PAYMENT' THEN e.amount_paise WHEN 'PAYMENT_REVERSAL' THEN -e.amount_paise WHEN 'CASH_REFUND' THEN -e.amount_paise ELSE 0 END) THEN RAISE EXCEPTION 'Payment allocation sum failed' USING ERRCODE='23514'; END IF;
   IF e.event_type IN ('PAYMENT_REVERSAL','CASH_REFUND') THEN
    IF NOT EXISTS(SELECT 1 FROM public.expense_events WHERE id=e.referenced_event_id AND expense_id=bill AND owner_id=p_owner AND event_type='PAYMENT') THEN RAISE EXCEPTION 'Payment adjustment reference failed' USING ERRCODE='23514'; END IF;
   END IF;
   IF e.event_type='PAYMENT' THEN
    SELECT coalesce(sum(amount_paise::numeric),0) INTO reversed FROM public.expense_events WHERE referenced_event_id=e.id AND owner_id=p_owner AND event_type IN ('PAYMENT_REVERSAL','CASH_REFUND');
    IF reversed>e.amount_paise THEN RAISE EXCEPTION 'Payment already reversed or refunded' USING ERRCODE='23514'; END IF;
   END IF;
  END LOOP;
  IF EXISTS(SELECT 1 FROM public.expense_payment_allocations pa JOIN public.expense_events ev ON ev.id=pa.event_id JOIN public.expense_allocations al ON al.id=pa.allocation_id WHERE ev.expense_id=bill AND (al.expense_id<>bill OR al.owner_id<>p_owner)) THEN RAISE EXCEPTION 'Cross-bill allocation' USING ERRCODE='23514'; END IF;
  target:=public.farm_paid_targets(p_owner,bill,paid::bigint);
  FOR a IN SELECT id FROM public.expense_allocations WHERE expense_id=bill AND owner_id=p_owner LOOP
   SELECT coalesce(sum(amount_paise::numeric),0) INTO actual FROM public.expense_payment_allocations WHERE allocation_id=a.id AND owner_id=p_owner;
   IF actual<>coalesce((target->>a.id::text)::numeric,0) THEN RAISE EXCEPTION 'Cumulative allocation target failed' USING ERRCODE='23514'; END IF;
  END LOOP;
 END LOOP;
END $$;
REVOKE ALL ON FUNCTION public.validate_ledger_batch_v2(uuid,jsonb) FROM PUBLIC,anon,authenticated;
NOTIFY pgrst,'reload schema';
COMMIT;
