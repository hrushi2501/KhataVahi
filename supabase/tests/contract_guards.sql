-- ISOLATED DATABASE ONLY; fixtures and tests roll back.
BEGIN;
INSERT INTO auth.users VALUES('11111111-1111-4111-8111-111111111111');
INSERT INTO public.customers(id,owner_id,name) VALUES('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa','11111111-1111-4111-8111-111111111111','Active');
INSERT INTO public.tractors(id,owner_id,display_name,type) VALUES('bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb','11111111-1111-4111-8111-111111111111','Tractor','BIG');
DO $$ DECLARE id uuid; unit text; BEGIN
 FOREACH unit IN ARRAY ARRAY['BIGHA','ACRE','HOUR','TRIP'] LOOP
  INSERT INTO public.work_entries(id,owner_id,customer_id,tractor_id,work_type,date,quantity_scaled,quantity_unit,rate_per_unit_paise,total_paise)
   VALUES(gen_random_uuid(),'11111111-1111-4111-8111-111111111111','aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa','bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb','PLOWING',now(),1000,unit,100,100) RETURNING work_entries.id INTO id;
 END LOOP;
 BEGIN
  INSERT INTO public.work_entries(id,owner_id,customer_id,tractor_id,work_type,date,quantity_scaled,quantity_unit,rate_per_unit_paise,total_paise)
   VALUES(gen_random_uuid(),'11111111-1111-4111-8111-111111111111','aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa','bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb','PLOWING',now(),1000,'ACRE',0,0);
  RAISE EXCEPTION 'New zero charge accepted';
 EXCEPTION WHEN check_violation THEN NULL; END;
 BEGIN
  UPDATE public.customers SET created_at='2000-01-01';
  RAISE EXCEPTION 'Creation date rewritten';
 EXCEPTION WHEN check_violation THEN NULL; END;
END $$;
-- Simulate a legitimate record accepted before the new-command positivity rule.
ALTER TABLE public.work_entries DISABLE TRIGGER a_guard_ledger_contract;
INSERT INTO public.work_entries(id,owner_id,customer_id,tractor_id,work_type,date,quantity_scaled,quantity_unit,rate_per_unit_paise,total_paise)
 VALUES('cccccccc-cccc-4ccc-8ccc-cccccccccccc','11111111-1111-4111-8111-111111111111','aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa','bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb','PLOWING',now(),1000,'ACRE',0,0);
ALTER TABLE public.work_entries ENABLE TRIGGER a_guard_ledger_contract;
UPDATE public.work_entries SET notes='Historical free work retained' WHERE id='cccccccc-cccc-4ccc-8ccc-cccccccccccc';
INSERT INTO public.customers(id,owner_id,name,is_deleted) VALUES('dddddddd-dddd-4ddd-8ddd-dddddddddddd','11111111-1111-4111-8111-111111111111','Deleted',true);
INSERT INTO public.tractors(id,owner_id,display_name,type,is_deleted) VALUES('eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee','11111111-1111-4111-8111-111111111111','Deleted tractor','BIG',true);
DO $$ BEGIN
 BEGIN
  INSERT INTO public.payments(id,owner_id,customer_id,amount_paise,payment_date,payment_method)
   VALUES(gen_random_uuid(),'11111111-1111-4111-8111-111111111111','dddddddd-dddd-4ddd-8ddd-dddddddddddd',100,now(),'CASH');
  RAISE EXCEPTION 'Payment linked deleted customer';
 EXCEPTION WHEN foreign_key_violation THEN NULL; END;
 BEGIN
  INSERT INTO public.expenses(id,owner_id,tractor_id,category,amount_paise,expense_date)
   VALUES(gen_random_uuid(),'11111111-1111-4111-8111-111111111111','eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee','DIESEL',100,now());
  RAISE EXCEPTION 'Expense linked deleted tractor';
 EXCEPTION WHEN foreign_key_violation THEN NULL; END;
 BEGIN
  INSERT INTO public.work_entries(id,owner_id,customer_id,tractor_id,work_type,date,quantity_scaled,quantity_unit,rate_per_unit_paise,total_paise)
   VALUES(gen_random_uuid(),'11111111-1111-4111-8111-111111111111','dddddddd-dddd-4ddd-8ddd-dddddddddddd','bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb','PLOWING',now(),1000,'ACRE',100,100);
  RAISE EXCEPTION 'Work linked deleted customer';
 EXCEPTION WHEN foreign_key_violation THEN NULL; END;
END $$;
ROLLBACK;
