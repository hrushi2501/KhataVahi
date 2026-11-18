-- Read a single, revision-bound farm aggregate for explicit conflict review.
-- The caller never chooses an owner. This function performs no mutation.
BEGIN;
CREATE FUNCTION public.read_farm_conflict_snapshot(p_expense_id uuid, p_expected_version bigint)
RETURNS jsonb
LANGUAGE plpgsql STABLE SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
 uid uuid := auth.uid();
 bill public.expenses%ROWTYPE;
 snapshot jsonb;
 watermark bigint;
 record_count bigint;
BEGIN
 IF uid IS NULL THEN RAISE EXCEPTION 'Sign in required' USING ERRCODE='42501'; END IF;
 IF p_expense_id IS NULL OR p_expected_version IS NULL OR p_expected_version < 1 THEN
  RAISE EXCEPTION 'Invalid reviewed revision' USING ERRCODE='22023';
 END IF;
 SELECT * INTO bill FROM public.expenses WHERE id=p_expense_id AND owner_id=uid;
 IF NOT FOUND THEN RAISE EXCEPTION 'Bill unavailable' USING ERRCODE='P0002'; END IF;
 IF bill.version <> p_expected_version THEN RAISE EXCEPTION 'Bill changed; review again' USING ERRCODE='40001'; END IF;
 -- Bound server memory and response size before building the JSON value.
 SELECT (SELECT count(*) FROM public.expense_allocations WHERE owner_id=uid AND expense_id=bill.id)
      + (SELECT count(*) FROM public.expense_events WHERE owner_id=uid AND expense_id=bill.id)
      + (SELECT count(*) FROM public.expense_payment_allocations a JOIN public.expense_events e ON e.id=a.event_id AND e.owner_id=a.owner_id WHERE a.owner_id=uid AND e.expense_id=bill.id)
 INTO record_count;
 IF record_count > 10000 THEN RAISE EXCEPTION 'Bill history exceeds review limit' USING ERRCODE='54000'; END IF;
 SELECT coalesce(max(sequence_id),0) INTO watermark FROM public.ledger_feed_groups WHERE owner_id=uid;
 SELECT jsonb_build_object(
  'expense', to_jsonb(bill), 'version', bill.version, 'watermark', watermark,
  'details', (SELECT to_jsonb(d) FROM public.expense_details d WHERE d.id=bill.id AND d.owner_id=uid),
  'allocations', coalesce((SELECT jsonb_agg(to_jsonb(a) ORDER BY a.id) FROM public.expense_allocations a WHERE a.expense_id=bill.id AND a.owner_id=uid),'[]'::jsonb),
  'events', coalesce((SELECT jsonb_agg(to_jsonb(e) ORDER BY e.created_at,e.id) FROM public.expense_events e WHERE e.expense_id=bill.id AND e.owner_id=uid),'[]'::jsonb),
  'payment_allocations', coalesce((SELECT jsonb_agg(to_jsonb(pa) ORDER BY pa.id) FROM public.expense_payment_allocations pa JOIN public.expense_events e ON e.id=pa.event_id AND e.owner_id=pa.owner_id WHERE pa.owner_id=uid AND e.expense_id=bill.id),'[]'::jsonb),
  'fields', coalesce((SELECT jsonb_agg(to_jsonb(f) ORDER BY f.id) FROM public.farm_fields f WHERE f.owner_id=uid AND f.id IN (SELECT a.field_id FROM public.expense_allocations a WHERE a.owner_id=uid AND a.expense_id=bill.id)),'[]'::jsonb),
  'seasons', coalesce((SELECT jsonb_agg(to_jsonb(s) ORDER BY s.id) FROM public.crop_seasons s WHERE s.owner_id=uid AND s.id IN (SELECT a.season_id FROM public.expense_allocations a WHERE a.owner_id=uid AND a.expense_id=bill.id)),'[]'::jsonb),
  'tractors', coalesce((SELECT jsonb_agg(to_jsonb(t) ORDER BY t.id) FROM public.tractors t WHERE t.owner_id=uid AND t.id IN (SELECT a.tractor_id FROM public.expense_allocations a WHERE a.owner_id=uid AND a.expense_id=bill.id)),'[]'::jsonb)
 ) INTO snapshot;
 IF octet_length(snapshot::text)>16777216 THEN RAISE EXCEPTION 'Bill history exceeds review size limit' USING ERRCODE='54000'; END IF;
 RETURN snapshot;
END $$;
REVOKE ALL ON FUNCTION public.read_farm_conflict_snapshot(uuid,bigint) FROM PUBLIC,anon;
GRANT EXECUTE ON FUNCTION public.read_farm_conflict_snapshot(uuid,bigint) TO authenticated;
-- Every aggregate mutation must advance the bill revision. This makes the
-- snapshot revision a concurrency token for all settlement/allocation changes.
ALTER FUNCTION public.validate_ledger_batch_v2(uuid,jsonb) RENAME TO validate_ledger_batch_v2_core;
REVOKE ALL ON FUNCTION public.validate_ledger_batch_v2_core(uuid,jsonb) FROM PUBLIC,anon,authenticated;
CREATE FUNCTION public.validate_ledger_batch_v2(p_owner uuid,p_envelope jsonb) RETURNS void
LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$
DECLARE change jsonb; bill uuid; prior_bill uuid; kind text; event_id uuid;
BEGIN
 PERFORM public.validate_ledger_batch_v2_core(p_owner,p_envelope);
 FOR change IN SELECT value FROM jsonb_array_elements(p_envelope->'changes') LOOP
  kind:=change->>'entity_type'; bill:=NULL; prior_bill:=NULL;
  IF kind='EXPENSE_DETAILS' THEN bill:=(change->>'entity_id')::uuid;
  ELSIF kind IN ('EXPENSE_ALLOCATION','EXPENSE_EVENT') THEN
   bill:=(change->'payload'->>'expense_id')::uuid;
   SELECT (before_payload->>'expense_id')::uuid INTO prior_bill FROM public.mutation_events
    WHERE owner_id=p_owner AND id=(change->>'event_id')::uuid;
  ELSIF kind='EXPENSE_PAYMENT_ALLOCATION' THEN
   event_id:=(change->'payload'->>'event_id')::uuid;
   SELECT expense_id INTO bill FROM public.expense_events WHERE owner_id=p_owner AND id=event_id;
  END IF;
  IF bill IS NOT NULL AND NOT EXISTS(SELECT 1 FROM jsonb_array_elements(p_envelope->'changes') c
   WHERE c->>'entity_type'='EXPENSE' AND (c->>'entity_id')::uuid=bill) THEN
   RAISE EXCEPTION 'Farm aggregate revision required' USING ERRCODE='23514';
  END IF;
  IF prior_bill IS NOT NULL AND prior_bill IS DISTINCT FROM bill AND NOT EXISTS(
   SELECT 1 FROM jsonb_array_elements(p_envelope->'changes') c
   WHERE c->>'entity_type'='EXPENSE' AND (c->>'entity_id')::uuid=prior_bill) THEN
   RAISE EXCEPTION 'Original farm aggregate revision required' USING ERRCODE='23514';
  END IF;
 END LOOP;
END $$;
REVOKE ALL ON FUNCTION public.validate_ledger_batch_v2(uuid,jsonb) FROM PUBLIC,anon,authenticated;
NOTIFY pgrst,'reload schema';
COMMIT;
