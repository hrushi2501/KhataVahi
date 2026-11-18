-- ISOLATED TEST DATABASE ONLY. All fixtures roll back; never use production.
BEGIN;
INSERT INTO auth.users VALUES('11111111-1111-4111-8111-111111111111'),('22222222-2222-4222-8222-222222222222');
SET LOCAL ROLE authenticated;
SELECT set_config('request.jwt.claim.sub','11111111-1111-4111-8111-111111111111',true);
DO $$
DECLARE env jsonb; result jsonb; n bigint; event_count bigint; watermark bigint; next_cursor bigint; page jsonb; original jsonb;
BEGIN
 env:=jsonb_build_object('protocol_version',2,'changes',jsonb_build_array(
  jsonb_build_object('entity_type','CUSTOMER','entity_id','aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa','event_id','a0000000-0000-4000-8000-000000000001','operation','CREATE','expected_version',NULL,'payload',jsonb_build_object('id','aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa','name','Customer A','nickname',NULL,'father_name',NULL,'village',NULL,'phone',NULL)),
  jsonb_build_object('entity_type','TRACTOR','entity_id','bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb','event_id','a0000000-0000-4000-8000-000000000002','operation','CREATE','expected_version',NULL,'payload',jsonb_build_object('id','bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb','display_name','Tractor','model',NULL,'type','BIG'))));
 result:=public.apply_ledger_batch_v2('c0000000-0000-4000-8000-000000000001',env);
 IF jsonb_array_length(result->'changes')<>2 THEN RAISE EXCEPTION 'Incorrect batch receipt'; END IF;
 IF (SELECT count(*) FROM public.mutation_events)<>2 THEN RAISE EXCEPTION 'Canonical creation events missing'; END IF;
 IF (SELECT count(*) FROM public.ledger_feed_groups)<>1 THEN RAISE EXCEPTION 'Atomic group split'; END IF;
 SELECT count(*) INTO n FROM public.ledger_feed_records;
 PERFORM public.apply_ledger_batch_v2('c0000000-0000-4000-8000-000000000001',env);
 IF (SELECT count(*) FROM public.ledger_feed_records)<>n THEN RAISE EXCEPTION 'Replay duplicated feed'; END IF;
 BEGIN
  PERFORM public.apply_ledger_batch_v2('c0000000-0000-4000-8000-000000000001',env||'{"unexpected":true}');
  RAISE EXCEPTION 'Unknown envelope fields accepted';
 EXCEPTION WHEN invalid_parameter_value THEN NULL; END;
 BEGIN
  PERFORM public.apply_ledger_batch_v2('c0000000-0000-4000-8000-000000000001',jsonb_set(env,'{changes,0,payload,name}','"Different"'));
  RAISE EXCEPTION 'Changed replay accepted';
 EXCEPTION WHEN unique_violation THEN NULL; END;
 SELECT to_jsonb(c) INTO original FROM public.customers c;
 env:=jsonb_build_object('protocol_version',2,'changes',jsonb_build_array(
  jsonb_build_object('entity_type','CUSTOMER','entity_id',original->>'id','event_id','a0000000-0000-4000-8000-000000000003','operation','UPDATE','expected_version',1,'reason','Name correction','payload',original||'{"name":"Corrected","created_at":"2000-01-01T00:00:00Z"}')));
 result:=public.apply_ledger_batch_v2('c0000000-0000-4000-8000-000000000002',env);
 IF (SELECT created_at FROM public.customers) IS DISTINCT FROM (original->>'created_at')::timestamptz THEN RAISE EXCEPTION 'Creation time rewritten'; END IF;
 IF (SELECT before_payload->>'name' FROM public.mutation_events WHERE id='a0000000-0000-4000-8000-000000000003')<>'Customer A' THEN RAISE EXCEPTION 'Canonical before snapshot missing'; END IF;
 BEGIN
  PERFORM public.apply_ledger_batch_v2('c0000000-0000-4000-8000-000000000003',env);
  RAISE EXCEPTION 'Reused event accepted';
 EXCEPTION WHEN unique_violation THEN NULL; END;
 env:=jsonb_set(env,'{changes,0,event_id}','"a0000000-0000-4000-8000-000000000004"');
 BEGIN
  PERFORM public.apply_ledger_batch_v2('c0000000-0000-4000-8000-000000000003',env);
  RAISE EXCEPTION 'Stale expected revision accepted';
 EXCEPTION WHEN serialization_failure THEN NULL; END;
 env:=jsonb_set(env,'{changes,0,expected_version}','2') #- '{changes,0,reason}';
 BEGIN
  PERFORM public.apply_ledger_batch_v2('c0000000-0000-4000-8000-000000000003',env);
  RAISE EXCEPTION 'Missing correction reason accepted';
 EXCEPTION WHEN check_violation THEN NULL; END;
 -- Frozen snapshot must remain the original value even after subsequent edits.
 page:=public.read_ledger_changes_v2(0,NULL,1);
 watermark:=(page->>'watermark')::bigint; next_cursor:=(page->>'next_cursor')::bigint;
 IF page#>>'{groups,0,records,0,payload,name}'<>'Customer A' THEN RAISE EXCEPTION 'Historical payload changed'; END IF;
 IF (page->>'complete')::boolean THEN RAISE EXCEPTION 'Incomplete feed falsely marked complete'; END IF;
 page:=public.read_ledger_changes_v2(next_cursor,watermark,100);
 IF NOT (page->>'complete')::boolean THEN RAISE EXCEPTION 'Feed did not catch up'; END IF;
 -- A good first mutation and invalid second mutation must roll back together.
 SELECT count(*) INTO n FROM public.mutation_events;
 env:=jsonb_build_object('protocol_version',2,'changes',jsonb_build_array(
  jsonb_build_object('entity_type','CUSTOMER','entity_id','dddddddd-dddd-4ddd-8ddd-dddddddddddd','event_id','a0000000-0000-4000-8000-000000000005','operation','CREATE','payload',jsonb_build_object('id','dddddddd-dddd-4ddd-8ddd-dddddddddddd','name','Must roll back')),
  jsonb_build_object('entity_type','PAYMENT','entity_id','eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee','event_id','a0000000-0000-4000-8000-000000000006','operation','CREATE','payload',jsonb_build_object('id','eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee','customer_id','dddddddd-dddd-4ddd-8ddd-dddddddddddd','work_entry_id',NULL,'amount_paise',-1,'payment_date',now(),'payment_method','CASH'))));
 BEGIN
  PERFORM public.apply_ledger_batch_v2('c0000000-0000-4000-8000-000000000004',env);
  RAISE EXCEPTION 'Invalid child accepted';
 EXCEPTION WHEN check_violation THEN NULL; END;
 IF EXISTS(SELECT 1 FROM public.customers WHERE id='dddddddd-dddd-4ddd-8ddd-dddddddddddd') OR (SELECT count(*) FROM public.mutation_events)<>n THEN RAISE EXCEPTION 'Partial batch committed'; END IF;
 BEGIN UPDATE public.mutation_events SET reason='Forgery'; RAISE EXCEPTION 'Direct audit write accepted'; EXCEPTION WHEN insufficient_privilege THEN NULL; END;
 BEGIN DELETE FROM public.ledger_feed_groups; RAISE EXCEPTION 'Direct feed delete accepted'; EXCEPTION WHEN insufficient_privilege THEN NULL; END;
END $$;
SELECT set_config('request.jwt.claim.sub','22222222-2222-4222-8222-222222222222',true);
DO $$ BEGIN
 IF EXISTS(SELECT 1 FROM public.customers) OR EXISTS(SELECT 1 FROM public.mutation_events) OR EXISTS(SELECT 1 FROM public.ledger_batch_receipts) OR EXISTS(SELECT 1 FROM public.ledger_feed_records) THEN RAISE EXCEPTION 'Owner isolation failed'; END IF;
 IF jsonb_array_length(public.read_ledger_changes_v2()->'groups')<>0 THEN RAISE EXCEPTION 'Feed RPC leaked owner'; END IF;
END $$;
RESET ROLE;
SET LOCAL ROLE anon;
DO $$ BEGIN
 BEGIN PERFORM public.apply_ledger_batch_v2(gen_random_uuid(),'{"protocol_version":2,"changes":[]}'); RAISE EXCEPTION 'Anonymous RPC allowed'; EXCEPTION WHEN insufficient_privilege THEN NULL; END;
 BEGIN PERFORM public.read_ledger_changes_v2(); RAISE EXCEPTION 'Anonymous feed allowed'; EXCEPTION WHEN insufficient_privilege THEN NULL; END;
END $$;
ROLLBACK;
