SET ROLE authenticated;
SELECT set_config('request.jwt.claim.sub','33333333-3333-4333-8333-333333333333',false);
DO $$ DECLARE page jsonb; BEGIN
 page:=public.read_ledger_changes_v2();
 IF jsonb_array_length(page->'groups')<4 OR NOT (page->>'complete')::boolean THEN RAISE EXCEPTION 'Upgrade baseline incomplete'; END IF;
 IF (SELECT count(*) FROM public.work_entries WHERE rate_per_unit_paise=0 AND total_paise=0)<>1 THEN RAISE EXCEPTION 'Historical zero charge lost'; END IF;
 IF NOT EXISTS(SELECT 1 FROM public.ledger_feed_records WHERE payload->>'id'='dddddddd-dddd-4ddd-8ddd-dddddddddddd' AND (payload->>'is_deleted')::boolean) THEN RAISE EXCEPTION 'Baseline tombstone lost'; END IF;
END $$;
RESET ROLE;
