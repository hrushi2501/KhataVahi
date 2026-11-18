-- Isolated test only. Verify grouped farm accounting, replay, and rollback.
BEGIN;
SET LOCAL statement_timeout = 5000;
INSERT INTO auth.users VALUES ('11111111-1111-4111-8111-111111111111');
SET LOCAL ROLE authenticated;
SELECT set_config('request.jwt.claim.sub','11111111-1111-4111-8111-111111111111',true);
DO $$
DECLARE
 bill uuid:='10000000-0000-4000-8000-000000000001'; a uuid:='20000000-0000-4000-8000-000000000001'; b uuid:='20000000-0000-4000-8000-000000000002';
 payment uuid:='30000000-0000-4000-8000-000000000001'; request uuid:='40000000-0000-4000-8000-000000000001';
 common jsonb:=jsonb_build_object('created_at','2026-01-01T00:00:00Z','updated_at','2026-01-01T00:00:00Z','version',1,'is_deleted',false);
 envelope jsonb; receipt jsonb; rec jsonb; beforecount integer;
BEGIN
 envelope:=jsonb_build_object('protocol_version',2,'changes',jsonb_build_array(
  jsonb_build_object('entity_type','EXPENSE','entity_id',bill,'event_id',gen_random_uuid(),'operation','CREATE','payload',common||jsonb_build_object('id',bill,'category','DIESEL','amount_paise',200000,'expense_date','2026-01-01T00:00:00Z','tractor_id',NULL,'notes',NULL)),
  jsonb_build_object('entity_type','EXPENSE_DETAILS','entity_id',bill,'event_id',gen_random_uuid(),'operation','CREATE','payload',common||jsonb_build_object('id',bill,'cost_class','ROUTINE','supplier',NULL,'bill_reference',NULL,'review_legacy_purpose',false)),
  jsonb_build_object('entity_type','EXPENSE_ALLOCATION','entity_id',a,'event_id',gen_random_uuid(),'operation','CREATE','payload',common||jsonb_build_object('id',a,'expense_id',bill,'purpose','TRACTOR_BUSINESS','amount_paise',120000,'tractor_id',NULL,'field_id',NULL,'season_id',NULL,'archived',false)),
  jsonb_build_object('entity_type','EXPENSE_ALLOCATION','entity_id',b,'event_id',gen_random_uuid(),'operation','CREATE','payload',common||jsonb_build_object('id',b,'expense_id',bill,'purpose','OWN_FARM','amount_paise',80000,'tractor_id',NULL,'field_id',NULL,'season_id',NULL,'archived',false)),
  jsonb_build_object('entity_type','EXPENSE_EVENT','entity_id',payment,'event_id',gen_random_uuid(),'operation','CREATE','payload',common||jsonb_build_object('id',payment,'expense_id',bill,'event_type','PAYMENT','amount_paise',50000,'event_date','2026-01-01T00:00:00Z','payment_method','CASH','referenced_event_id',NULL,'reason',NULL,'provenance',NULL)),
  jsonb_build_object('entity_type','EXPENSE_PAYMENT_ALLOCATION','entity_id','50000000-0000-4000-8000-000000000001','event_id',gen_random_uuid(),'operation','CREATE','payload',common||jsonb_build_object('id','50000000-0000-4000-8000-000000000001','event_id',payment,'allocation_id',a,'amount_paise',30000)),
  jsonb_build_object('entity_type','EXPENSE_PAYMENT_ALLOCATION','entity_id','50000000-0000-4000-8000-000000000002','event_id',gen_random_uuid(),'operation','CREATE','payload',common||jsonb_build_object('id','50000000-0000-4000-8000-000000000002','event_id',payment,'allocation_id',b,'amount_paise',20000))));
 receipt:=public.apply_ledger_batch_v2(request,envelope);
 IF jsonb_array_length(receipt->'changes')<>7 THEN RAISE EXCEPTION 'Missing grouped farm receipt'; END IF;
 SELECT count(*) INTO beforecount FROM public.mutation_events;
 PERFORM public.apply_ledger_batch_v2(request,envelope);
 IF (SELECT count(*) FROM public.mutation_events)<>beforecount THEN RAISE EXCEPTION 'Replay duplicated farm events'; END IF;
 IF (SELECT count(*) FROM public.ledger_feed_groups)<>1 THEN RAISE EXCEPTION 'Farm group split'; END IF;
 SELECT to_jsonb(e) INTO rec FROM public.expenses e WHERE id=bill;
 envelope:=jsonb_build_object('protocol_version',2,'changes',jsonb_build_array(
  jsonb_build_object('entity_type','EXPENSE','entity_id',bill,'event_id',gen_random_uuid(),'operation','UPDATE','expected_version',1,'reason','payment','payload',rec),
  jsonb_build_object('entity_type','EXPENSE_EVENT','entity_id','30000000-0000-4000-8000-000000000002','event_id',gen_random_uuid(),'operation','CREATE','payload',common||jsonb_build_object('id','30000000-0000-4000-8000-000000000002','expense_id',bill,'event_type','PAYMENT','amount_paise',200000,'event_date','2026-01-02T00:00:00Z','payment_method','CASH','referenced_event_id',NULL,'reason',NULL,'provenance',NULL)),
  jsonb_build_object('entity_type','EXPENSE_PAYMENT_ALLOCATION','entity_id','50000000-0000-4000-8000-000000000003','event_id',gen_random_uuid(),'operation','CREATE','payload',common||jsonb_build_object('id','50000000-0000-4000-8000-000000000003','event_id','30000000-0000-4000-8000-000000000002','allocation_id',a,'amount_paise',200000))));
 BEGIN
  PERFORM public.apply_ledger_batch_v2('40000000-0000-4000-8000-000000000002',envelope);
  RAISE EXCEPTION 'Overpayment accepted';
 EXCEPTION WHEN check_violation THEN NULL; END;
 IF (SELECT version FROM public.expenses WHERE id=bill)<>1 OR (SELECT count(*) FROM public.mutation_events)<>beforecount THEN RAISE EXCEPTION 'Invalid farm batch partially committed'; END IF;
END $$;
RESET ROLE;
ROLLBACK;
