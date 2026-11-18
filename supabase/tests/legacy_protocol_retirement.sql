-- Test database only. Simulates a receipt created before the protocol cutover.
BEGIN;
INSERT INTO auth.users VALUES ('11111111-1111-4111-8111-111111111111'), ('22222222-2222-4222-8222-222222222222');
INSERT INTO public.mutation_receipts(request_id,owner_id,entity_type,entity_id,request_payload,resulting_version)
VALUES('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa','11111111-1111-4111-8111-111111111111','CUSTOMER','bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',
 jsonb_build_object('entity_type','CUSTOMER','entity_id','bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb'::uuid,'base_version',NULL,'payload',jsonb_build_object('id','bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb','name','Old'),'deletion_log_id',NULL,'deletion_reason',NULL,'deletion_snapshot',NULL),7);
SET LOCAL ROLE authenticated;
SELECT set_config('request.jwt.claim.sub','11111111-1111-4111-8111-111111111111',true);
DO $$ DECLARE result jsonb; BEGIN
 result:=public.apply_ledger_mutation('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa','CUSTOMER','bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',NULL,'{"id":"bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb","name":"Old"}');
 IF result <> '{"request_id":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa","version":7}'::jsonb THEN RAISE EXCEPTION 'Known replay changed'; END IF;
 BEGIN
  PERFORM public.apply_ledger_mutation('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa','CUSTOMER','bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',NULL,'{"id":"bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb","name":"Changed"}');
  RAISE EXCEPTION 'Changed replay accepted'; EXCEPTION WHEN unique_violation THEN NULL;
 END;
 BEGIN
  PERFORM public.apply_ledger_mutation('cccccccc-cccc-4ccc-8ccc-cccccccccccc','EXPENSE','dddddddd-dddd-4ddd-8ddd-dddddddddddd',NULL,'{"id":"dddddddd-dddd-4ddd-8ddd-dddddddddddd","amount_paise":100}');
  RAISE EXCEPTION 'Unseen legacy expense accepted'; EXCEPTION WHEN SQLSTATE 'KV001' THEN NULL;
 END;
 IF EXISTS(SELECT 1 FROM public.expenses WHERE id='dddddddd-dddd-4ddd-8ddd-dddddddddddd') THEN RAISE EXCEPTION 'Rejected expense committed'; END IF;
END $$;
SELECT set_config('request.jwt.claim.sub','22222222-2222-4222-8222-222222222222',true);
DO $$ BEGIN
 BEGIN PERFORM public.apply_ledger_mutation('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa','CUSTOMER','bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',NULL,'{"id":"bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb","name":"Old"}');
  RAISE EXCEPTION 'Cross-owner receipt disclosed'; EXCEPTION WHEN unique_violation THEN NULL; END;
END $$;
RESET ROLE;
ROLLBACK;
