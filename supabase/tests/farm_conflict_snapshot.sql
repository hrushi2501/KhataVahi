-- Isolated regression: snapshot completeness, owner isolation and stale review.
BEGIN;
INSERT INTO auth.users VALUES ('11111111-1111-4111-8111-111111111111'), ('22222222-2222-4222-8222-222222222222');
INSERT INTO public.expenses(id,owner_id,category,amount_paise,expense_date,version)
VALUES('10000000-0000-4000-8000-000000000001','11111111-1111-4111-8111-111111111111','DIESEL',1000,now(),1);
INSERT INTO public.expense_details(id,owner_id,cost_class)
VALUES('10000000-0000-4000-8000-000000000001','11111111-1111-4111-8111-111111111111','ROUTINE');
INSERT INTO public.expense_allocations(id,owner_id,expense_id,purpose,amount_paise)
VALUES('20000000-0000-4000-8000-000000000001','11111111-1111-4111-8111-111111111111','10000000-0000-4000-8000-000000000001','OWN_FARM',1000);
INSERT INTO public.expense_events(id,owner_id,expense_id,event_type,amount_paise,event_date)
VALUES('30000000-0000-4000-8000-000000000001','11111111-1111-4111-8111-111111111111','10000000-0000-4000-8000-000000000001','PAYMENT',500,now());
INSERT INTO public.expense_payment_allocations(id,owner_id,event_id,allocation_id,amount_paise)
VALUES('40000000-0000-4000-8000-000000000001','11111111-1111-4111-8111-111111111111','30000000-0000-4000-8000-000000000001','20000000-0000-4000-8000-000000000001',500);
SET LOCAL ROLE authenticated;
SELECT set_config('request.jwt.claim.sub','11111111-1111-4111-8111-111111111111',true);
DO $$ DECLARE snap jsonb; change jsonb; BEGIN
 SELECT to_jsonb(d)||jsonb_build_object('supplier','New supplier') INTO change FROM public.expense_details d
  WHERE id='10000000-0000-4000-8000-000000000001';
 BEGIN
  PERFORM public.apply_ledger_batch_v2('60000000-0000-4000-8000-000000000001',jsonb_build_object('protocol_version',2,'changes',jsonb_build_array(
   jsonb_build_object('entity_type','EXPENSE_DETAILS','entity_id','10000000-0000-4000-8000-000000000001','event_id','70000000-0000-4000-8000-000000000001','operation','UPDATE','expected_version',1,'reason','Edit supplier','payload',change))));
  RAISE EXCEPTION 'Child-only mutation accepted';
 EXCEPTION WHEN check_violation THEN NULL; END;
 IF (SELECT supplier FROM public.expense_details WHERE id='10000000-0000-4000-8000-000000000001') IS NOT NULL THEN RAISE EXCEPTION 'Rejected batch committed'; END IF;
 snap:=public.read_farm_conflict_snapshot('10000000-0000-4000-8000-000000000001',1);
 IF (snap->>'version')::bigint<>1 OR (snap->>'watermark')::bigint<1 OR jsonb_array_length(snap->'allocations')<>1 OR jsonb_array_length(snap->'events')<>1 OR jsonb_array_length(snap->'payment_allocations')<>1 OR (snap->'expense'->>'amount_paise')::bigint<>1000 THEN RAISE EXCEPTION 'Snapshot incomplete'; END IF;
 BEGIN PERFORM public.read_farm_conflict_snapshot('10000000-0000-4000-8000-000000000001',2); RAISE EXCEPTION 'Stale version accepted'; EXCEPTION WHEN serialization_failure THEN NULL; END;
END $$;
SELECT set_config('request.jwt.claim.sub','22222222-2222-4222-8222-222222222222',true);
DO $$ BEGIN
 BEGIN PERFORM public.read_farm_conflict_snapshot('10000000-0000-4000-8000-000000000001',1); RAISE EXCEPTION 'Cross-owner access accepted'; EXCEPTION WHEN no_data_found THEN NULL; END;
END $$;
RESET ROLE;
SET LOCAL ROLE anon;
DO $$ BEGIN
 BEGIN PERFORM public.read_farm_conflict_snapshot('10000000-0000-4000-8000-000000000001',1); RAISE EXCEPTION 'Anonymous access accepted'; EXCEPTION WHEN insufficient_privilege THEN NULL; END;
END $$;
ROLLBACK;
