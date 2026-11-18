-- Bound midpoint and target arithmetic with exact integral division.
BEGIN;
CREATE OR REPLACE FUNCTION public.farm_paid_targets(p_owner uuid,p_expense uuid,p_paid bigint) RETURNS jsonb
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
  mid:=div(lo+hi,2); c:=0;
  FOR i IN 1..n LOOP c:=c+div(mid*weights[i]::numeric,scale); END LOOP;
  IF c>=p_paid THEN hi:=mid; ELSE lo:=mid+1; END IF;
 END LOOP;
 FOR i IN 1..n LOOP counts:=array_append(counts,div((lo-1)*weights[i]::numeric,scale)::bigint); selected:=selected+counts[i]; END LOOP;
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
COMMIT;
