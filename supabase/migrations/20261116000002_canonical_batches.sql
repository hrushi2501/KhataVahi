-- Additive v2 protocol. v1 remains available until all private clients upgrade.
BEGIN;
SELECT pg_advisory_xact_lock(761934821,1);
CREATE TABLE public.ledger_batch_receipts (
 request_id uuid PRIMARY KEY, owner_id uuid NOT NULL REFERENCES auth.users(id),
 envelope jsonb NOT NULL, result jsonb NOT NULL, created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 UNIQUE(owner_id,request_id)
);
CREATE TABLE public.mutation_events (
 id uuid PRIMARY KEY, owner_id uuid NOT NULL REFERENCES auth.users(id), request_id uuid NOT NULL,
 entity_type text NOT NULL, entity_id uuid NOT NULL,
 operation text NOT NULL CHECK(operation IN ('CREATE','UPDATE','DELETE')),
 previous_version bigint, confirmed_version bigint NOT NULL CHECK(confirmed_version>0),
 reason text, before_payload jsonb, after_payload jsonb NOT NULL,
 confirmed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 FOREIGN KEY(owner_id,request_id) REFERENCES public.ledger_batch_receipts(owner_id,request_id) DEFERRABLE INITIALLY DEFERRED,
 CHECK(operation='CREATE' OR length(btrim(reason)) BETWEEN 1 AND 500)
);
CREATE INDEX mutation_events_owner_entity ON public.mutation_events(owner_id,entity_type,entity_id,confirmed_version);
CREATE SEQUENCE public.ledger_feed_sequence AS bigint;
CREATE SEQUENCE public.ledger_feed_record_sequence AS bigint;
CREATE TABLE public.ledger_feed_groups (
 sequence_id bigint PRIMARY KEY DEFAULT nextval('public.ledger_feed_sequence'),
 owner_id uuid NOT NULL REFERENCES auth.users(id), group_id uuid NOT NULL,
 created_at timestamptz NOT NULL DEFAULT clock_timestamp(), UNIQUE(owner_id,group_id), UNIQUE(owner_id,sequence_id)
);
CREATE INDEX ledger_feed_groups_owner_sequence ON public.ledger_feed_groups(owner_id,sequence_id);
CREATE TABLE public.ledger_feed_records (
 record_sequence bigint PRIMARY KEY DEFAULT nextval('public.ledger_feed_record_sequence'),
 group_sequence bigint NOT NULL,
 owner_id uuid NOT NULL REFERENCES auth.users(id), table_name text NOT NULL,
 record_id uuid NOT NULL, operation text NOT NULL CHECK(operation IN ('INSERT','UPDATE','DELETE','BASELINE')),
 payload jsonb NOT NULL,
 FOREIGN KEY(owner_id,group_sequence) REFERENCES public.ledger_feed_groups(owner_id,sequence_id)
);
CREATE INDEX ledger_feed_records_group ON public.ledger_feed_records(group_sequence,record_sequence);

DO $$ DECLARE t text; BEGIN
 FOREACH t IN ARRAY ARRAY['ledger_batch_receipts','mutation_events','ledger_feed_groups','ledger_feed_records'] LOOP
  EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY',t);
  EXECUTE format('ALTER TABLE public.%I FORCE ROW LEVEL SECURITY',t);
  EXECUTE format('REVOKE ALL ON public.%I FROM PUBLIC,anon,authenticated',t);
  EXECUTE format('GRANT SELECT ON public.%I TO authenticated',t);
  EXECUTE format('CREATE POLICY %I ON public.%I FOR SELECT TO authenticated USING ((SELECT auth.uid())=owner_id)',t||'_owner',t);
  EXECUTE format('CREATE TRIGGER immutable_history BEFORE UPDATE OR DELETE ON public.%I FOR EACH ROW EXECUTE FUNCTION public.reject_audit_mutation()',t);
 END LOOP;
END $$;
REVOKE ALL ON SEQUENCE public.ledger_feed_sequence,public.ledger_feed_record_sequence FROM PUBLIC,anon,authenticated;

CREATE FUNCTION public.capture_ledger_version() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE body jsonb; gid uuid; seq bigint; uid uuid;
BEGIN
 IF TG_OP='UPDATE' AND NEW IS NOT DISTINCT FROM OLD THEN RETURN NEW; END IF;
 PERFORM pg_advisory_xact_lock(761934821,1);
 body := CASE WHEN TG_OP='DELETE' THEN to_jsonb(OLD) ELSE to_jsonb(NEW) END;
 uid := (body->>'owner_id')::uuid;
 gid := coalesce(nullif(current_setting('app.ledger_group_id',true),'')::uuid,gen_random_uuid());
 SELECT sequence_id INTO seq FROM public.ledger_feed_groups WHERE owner_id=uid AND group_id=gid;
 IF seq IS NULL THEN
  INSERT INTO public.ledger_feed_groups(owner_id,group_id) VALUES(uid,gid) RETURNING sequence_id INTO seq;
 END IF;
 INSERT INTO public.ledger_feed_records(group_sequence,owner_id,table_name,record_id,operation,payload)
 VALUES(seq,uid,TG_TABLE_NAME,(body->>'id')::uuid,TG_OP,body);
 IF TG_OP='DELETE' THEN RETURN OLD; ELSE RETURN NEW; END IF;
END $$;
REVOKE ALL ON FUNCTION public.capture_ledger_version() FROM PUBLIC,anon,authenticated;
DO $$ DECLARE t text; BEGIN
 FOREACH t IN ARRAY ARRAY['customers','tractors','work_entries','payments','expenses','audit_logs','deleted_logs','mutation_events'] LOOP
  EXECUTE format('CREATE TRIGGER capture_ledger_version AFTER INSERT OR UPDATE OR DELETE ON public.%I FOR EACH ROW EXECUTE FUNCTION public.capture_ledger_version()',t);
 END LOOP;
END $$;
-- Versioned baseline uses one bounded group per existing record. Group ordering
-- follows dependencies. Subsequent v1/v2 writes both capture immutable payloads.
DO $$ DECLARE t text; r record; seq bigint; BEGIN
 FOREACH t IN ARRAY ARRAY['customers','tractors','work_entries','payments','expenses','audit_logs','deleted_logs'] LOOP
  FOR r IN EXECUTE format('SELECT owner_id,id,to_jsonb(t) AS body FROM public.%I t ORDER BY owner_id,id',t) LOOP
   INSERT INTO public.ledger_feed_groups(owner_id,group_id) VALUES(r.owner_id,gen_random_uuid()) RETURNING sequence_id INTO seq;
   INSERT INTO public.ledger_feed_records(group_sequence,owner_id,table_name,record_id,operation,payload)
    VALUES(seq,r.owner_id,t,r.id,'BASELINE',r.body);
  END LOOP;
 END LOOP;
END $$;

-- Keep v1 replay semantics, while reserving request UUIDs across protocols.
ALTER FUNCTION public.apply_ledger_mutation(uuid,text,uuid,bigint,jsonb,uuid,text,text)
 RENAME TO apply_ledger_mutation_v1_internal;
REVOKE ALL ON FUNCTION public.apply_ledger_mutation_v1_internal(uuid,text,uuid,bigint,jsonb,uuid,text,text) FROM PUBLIC,anon,authenticated;
CREATE FUNCTION public.apply_ledger_mutation(p_request_id uuid,p_entity_type text,p_entity_id uuid,p_expected_version bigint,p_payload jsonb,
 p_deletion_log_id uuid DEFAULT NULL,p_deletion_reason text DEFAULT NULL,p_deletion_snapshot text DEFAULT NULL)
RETURNS jsonb LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
BEGIN
 IF auth.uid() IS NULL THEN RAISE EXCEPTION 'Sign in required' USING ERRCODE='42501'; END IF;
 PERFORM pg_advisory_xact_lock(761934821,1);
 IF EXISTS(SELECT 1 FROM public.ledger_batch_receipts WHERE request_id=p_request_id) THEN
  RAISE EXCEPTION 'Request identity belongs to another protocol' USING ERRCODE='23505'; END IF;
 RETURN public.apply_ledger_mutation_v1_internal(p_request_id,p_entity_type,p_entity_id,p_expected_version,p_payload,p_deletion_log_id,p_deletion_reason,p_deletion_snapshot);
END $$;
REVOKE ALL ON FUNCTION public.apply_ledger_mutation(uuid,text,uuid,bigint,jsonb,uuid,text,text) FROM PUBLIC,anon;
GRANT EXECUTE ON FUNCTION public.apply_ledger_mutation(uuid,text,uuid,bigint,jsonb,uuid,text,text) TO authenticated;

-- Private reviewed dispatch hooks allow additive domain migrations without
-- replacing or weakening the transaction/receipt protocol.
CREATE FUNCTION public.ledger_entity_table_v2(p_entity_type text) RETURNS text
LANGUAGE sql IMMUTABLE SET search_path=pg_catalog,public AS $$
 SELECT CASE p_entity_type WHEN 'CUSTOMER' THEN 'customers' WHEN 'TRACTOR' THEN 'tractors'
  WHEN 'WORK_ENTRY' THEN 'work_entries' WHEN 'PAYMENT' THEN 'payments' WHEN 'EXPENSE' THEN 'expenses' END
$$;
REVOKE ALL ON FUNCTION public.ledger_entity_table_v2(text) FROM PUBLIC,anon,authenticated;
CREATE FUNCTION public.validate_ledger_batch_v2(p_owner uuid,p_envelope jsonb) RETURNS void
LANGUAGE plpgsql SET search_path=pg_catalog,public AS $$ BEGIN RETURN; END $$;
REVOKE ALL ON FUNCTION public.validate_ledger_batch_v2(uuid,jsonb) FROM PUBLIC,anon,authenticated;

CREATE FUNCTION public.apply_ledger_batch_v2(p_request_id uuid,p_envelope jsonb)
RETURNS jsonb LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE
 uid uuid:=auth.uid(); prior public.ledger_batch_receipts%ROWTYPE; change jsonb;
 table_name text; kind text; operation text; entity_id uuid; event_id uuid;
 old_row jsonb; candidate jsonb; actual jsonb; expected bigint; confirmed bigint;
 reason text; cols text; result jsonb:='[]'::jsonb; receipt jsonb;
 previous_group text:=current_setting('app.ledger_group_id',true);
 previous_log text:=current_setting('app.deletion_log_id',true);
 previous_reason text:=current_setting('app.deletion_reason',true);
BEGIN
 IF uid IS NULL THEN RAISE EXCEPTION 'Sign in required' USING ERRCODE='42501'; END IF;
 IF p_request_id IS NULL OR jsonb_typeof(p_envelope) IS DISTINCT FROM 'object'
  OR p_envelope->>'protocol_version' IS DISTINCT FROM '2'
  OR jsonb_typeof(p_envelope->'changes') IS DISTINCT FROM 'array'
  OR jsonb_array_length(p_envelope->'changes') NOT BETWEEN 1 AND 256
  OR octet_length(p_envelope::text)>1048576
  OR EXISTS(SELECT 1 FROM jsonb_object_keys(p_envelope) k WHERE k NOT IN ('protocol_version','changes')) THEN
  RAISE EXCEPTION 'Invalid batch envelope' USING ERRCODE='22023';
 END IF;
 PERFORM pg_advisory_xact_lock(761934821,1);
 SELECT * INTO prior FROM public.ledger_batch_receipts WHERE request_id=p_request_id;
 IF FOUND THEN
  IF prior.owner_id<>uid OR prior.envelope<>p_envelope THEN RAISE EXCEPTION 'Request identity conflict' USING ERRCODE='23505'; END IF;
  RETURN prior.result;
 END IF;
 IF EXISTS(SELECT 1 FROM public.mutation_receipts WHERE request_id=p_request_id) THEN
  RAISE EXCEPTION 'Request identity belongs to another protocol' USING ERRCODE='23505'; END IF;
 IF EXISTS(SELECT 1 FROM jsonb_array_elements(p_envelope->'changes') c
  GROUP BY c->>'entity_type',c->>'entity_id' HAVING count(*)>1) OR
 EXISTS(SELECT 1 FROM jsonb_array_elements(p_envelope->'changes') c GROUP BY c->>'event_id' HAVING count(*)>1) THEN
  RAISE EXCEPTION 'Repeated batch identity' USING ERRCODE='22023'; END IF;
 PERFORM set_config('app.ledger_group_id',p_request_id::text,true);
 FOR change IN SELECT value FROM jsonb_array_elements(p_envelope->'changes') LOOP
  IF jsonb_typeof(change) IS DISTINCT FROM 'object' OR EXISTS(SELECT 1 FROM jsonb_object_keys(change) k
   WHERE k NOT IN ('entity_type','entity_id','event_id','expected_version','operation','reason','payload','deletion_log_id')) THEN
   RAISE EXCEPTION 'Invalid change fields' USING ERRCODE='22023'; END IF;
  kind:=change->>'entity_type'; operation:=change->>'operation';
  entity_id:=(change->>'entity_id')::uuid; event_id:=(change->>'event_id')::uuid;
  expected:=(change->>'expected_version')::bigint; reason:=change->>'reason';
  table_name:=public.ledger_entity_table_v2(kind);
  IF table_name IS NULL OR entity_id IS NULL OR event_id IS NULL OR operation IS NULL OR operation NOT IN ('CREATE','UPDATE','DELETE') OR
   jsonb_typeof(change->'payload') IS DISTINCT FROM 'object' OR change->'payload'->>'id' IS DISTINCT FROM entity_id::text THEN
   RAISE EXCEPTION 'Invalid change identity' USING ERRCODE='22023'; END IF;
  IF operation<>'CREATE' AND (reason IS NULL OR length(btrim(reason)) NOT BETWEEN 1 AND 500) THEN
   RAISE EXCEPTION 'Correction reason required' USING ERRCODE='23514'; END IF;
  IF EXISTS(SELECT 1 FROM public.mutation_events WHERE id=event_id) THEN
   RAISE EXCEPTION 'Event identity already used' USING ERRCODE='23505'; END IF;
  IF change->'payload' ? 'owner_id' AND change->'payload'->>'owner_id' IS DISTINCT FROM uid::text THEN
   RAISE EXCEPTION 'Owner mismatch' USING ERRCODE='42501'; END IF;
  IF EXISTS(SELECT 1 FROM jsonb_object_keys(change->'payload') k WHERE NOT EXISTS(
   SELECT 1 FROM pg_attribute a WHERE a.attrelid=format('public.%I',table_name)::regclass
    AND a.attnum>0 AND NOT a.attisdropped AND a.attname=k)) THEN
   RAISE EXCEPTION 'Unknown payload field' USING ERRCODE='22023'; END IF;
  EXECUTE format('SELECT to_jsonb(t) FROM public.%I t WHERE id=$1 AND owner_id=$2 FOR UPDATE',table_name) INTO old_row USING entity_id,uid;
  IF (operation='CREATE' AND (old_row IS NOT NULL OR expected IS NOT NULL)) OR
   (operation<>'CREATE' AND (old_row IS NULL OR expected IS NULL OR (old_row->>'version')::bigint<>expected)) THEN
   RAISE EXCEPTION 'Revision conflict' USING ERRCODE='40001'; END IF;
  IF old_row IS NOT NULL AND (old_row->>'is_deleted')::boolean THEN
   RAISE EXCEPTION 'Deleted record is immutable' USING ERRCODE='23514'; END IF;
  confirmed:=CASE WHEN old_row IS NULL THEN 1 ELSE (old_row->>'version')::bigint+1 END;
  candidate:=change->'payload'||jsonb_build_object('owner_id',uid,'version',confirmed,'updated_at',clock_timestamp(),'is_deleted',operation='DELETE');
  IF old_row IS NOT NULL THEN candidate:=candidate||jsonb_build_object('created_at',old_row->'created_at');
  ELSIF NOT candidate ? 'created_at' THEN candidate:=candidate||jsonb_build_object('created_at',clock_timestamp()); END IF;
  IF operation='DELETE' THEN
   IF change->>'deletion_log_id' IS NULL THEN RAISE EXCEPTION 'Deletion history identity required' USING ERRCODE='22023'; END IF;
   PERFORM set_config('app.deletion_log_id',(change->>'deletion_log_id')::uuid::text,true);
   PERFORM set_config('app.deletion_reason',reason,true);
  ELSE
   PERFORM set_config('app.deletion_log_id','',true); PERFORM set_config('app.deletion_reason','',true);
  END IF;
  IF old_row IS NULL THEN
   EXECUTE format('INSERT INTO public.%I SELECT (jsonb_populate_record(NULL::public.%I,$1)).* RETURNING to_jsonb(%I.*)',table_name,table_name,table_name)
    INTO actual USING candidate;
  ELSE
   SELECT string_agg(format('%I=v.%I',a.attname,a.attname),',') INTO cols FROM pg_attribute a
    WHERE a.attrelid=format('public.%I',table_name)::regclass AND a.attnum>0 AND NOT a.attisdropped AND a.attname NOT IN ('id','owner_id','created_at');
   EXECUTE format('UPDATE public.%I t SET %s FROM jsonb_populate_record(NULL::public.%I,$1) v WHERE t.id=$2 AND t.owner_id=$3 RETURNING to_jsonb(t.*)',table_name,cols,table_name)
    INTO actual USING candidate,entity_id,uid;
  END IF;
  INSERT INTO public.mutation_events(id,owner_id,request_id,entity_type,entity_id,operation,previous_version,confirmed_version,reason,before_payload,after_payload)
   VALUES(event_id,uid,p_request_id,kind,entity_id,operation,(old_row->>'version')::bigint,(actual->>'version')::bigint,reason,old_row,actual);
  result:=result||jsonb_build_array(jsonb_build_object('entity_type',kind,'entity_id',entity_id,'event_id',event_id,'version',(actual->>'version')::bigint));
 END LOOP;
 PERFORM public.validate_ledger_batch_v2(uid,p_envelope);
 receipt:=jsonb_build_object('request_id',p_request_id,'protocol_version',2,'changes',result);
 INSERT INTO public.ledger_batch_receipts(request_id,owner_id,envelope,result) VALUES(p_request_id,uid,p_envelope,receipt);
 PERFORM set_config('app.ledger_group_id',coalesce(previous_group,''),true);
 PERFORM set_config('app.deletion_log_id',coalesce(previous_log,''),true);
 PERFORM set_config('app.deletion_reason',coalesce(previous_reason,''),true);
 RETURN receipt;
END $$;
REVOKE ALL ON FUNCTION public.apply_ledger_batch_v2(uuid,jsonb) FROM PUBLIC,anon;
GRANT EXECUTE ON FUNCTION public.apply_ledger_batch_v2(uuid,jsonb) TO authenticated;

CREATE FUNCTION public.read_ledger_changes_v2(p_after bigint DEFAULT 0,p_watermark bigint DEFAULT NULL,p_limit integer DEFAULT 100)
RETURNS jsonb LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,public AS $$
DECLARE uid uuid:=auth.uid(); watermark bigint; next_cursor bigint:=p_after; groups jsonb:='[]'::jsonb; item jsonb; g record; bytes integer:=0;
BEGIN
 IF uid IS NULL THEN RAISE EXCEPTION 'Sign in required' USING ERRCODE='42501'; END IF;
 IF p_after<0 OR p_limit NOT BETWEEN 1 AND 100 OR (p_watermark IS NOT NULL AND p_watermark<p_after) THEN
  RAISE EXCEPTION 'Invalid feed cursor' USING ERRCODE='22023'; END IF;
 -- One statement snapshot captures watermark; immutable versions make subsequent
 -- pages through this watermark stable despite intervening writes.
 SELECT coalesce(max(sequence_id),0) INTO watermark FROM public.ledger_feed_groups WHERE owner_id=uid;
 IF p_watermark IS NOT NULL THEN watermark:=least(watermark,p_watermark); END IF;
 FOR g IN SELECT sequence_id,group_id FROM public.ledger_feed_groups WHERE owner_id=uid AND sequence_id>p_after AND sequence_id<=watermark ORDER BY sequence_id LIMIT p_limit LOOP
  SELECT jsonb_build_object('sequence_id',g.sequence_id,'group_id',g.group_id,'records',jsonb_agg(jsonb_build_object('table_name',table_name,'record_id',record_id,'operation',operation,'payload',payload) ORDER BY record_sequence)) INTO item
   FROM public.ledger_feed_records WHERE owner_id=uid AND group_sequence=g.sequence_id;
  IF octet_length(item::text)>16777216 THEN RAISE EXCEPTION 'Feed group exceeds supported size' USING ERRCODE='54000'; END IF;
  EXIT WHEN bytes+octet_length(item::text)>16777216;
  groups:=groups||jsonb_build_array(item); bytes:=bytes+octet_length(item::text); next_cursor:=g.sequence_id;
 END LOOP;
 RETURN jsonb_build_object('generation','ledger-v2-20261116','watermark',watermark,'next_cursor',next_cursor,'complete',NOT EXISTS(SELECT 1 FROM public.ledger_feed_groups WHERE owner_id=uid AND sequence_id>next_cursor AND sequence_id<=watermark),'groups',groups);
END $$;
REVOKE ALL ON FUNCTION public.read_ledger_changes_v2(bigint,bigint,integer) FROM PUBLIC,anon;
GRANT EXECUTE ON FUNCTION public.read_ledger_changes_v2(bigint,bigint,integer) TO authenticated;
NOTIFY pgrst,'reload schema';
COMMIT;
