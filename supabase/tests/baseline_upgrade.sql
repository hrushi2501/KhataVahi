-- Executed by the isolated runner AFTER old migrations and BEFORE v2 migrations.
INSERT INTO auth.users VALUES('33333333-3333-4333-8333-333333333333');
INSERT INTO public.customers(id,owner_id,name) VALUES('aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa','33333333-3333-4333-8333-333333333333','Historical');
INSERT INTO public.tractors(id,owner_id,display_name,type) VALUES('bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb','33333333-3333-4333-8333-333333333333','Legacy tractor','BIG');
INSERT INTO public.work_entries(id,owner_id,customer_id,tractor_id,work_type,date,quantity_scaled,quantity_unit,rate_per_unit_paise,total_paise)
 VALUES('cccccccc-cccc-4ccc-8ccc-cccccccccccc','33333333-3333-4333-8333-333333333333','aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa','bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb','OTHER',now(),1000,'HOUR',0,0);
INSERT INTO public.expenses(id,owner_id,category,amount_paise,expense_date,is_deleted)
 VALUES('dddddddd-dddd-4ddd-8ddd-dddddddddddd','33333333-3333-4333-8333-333333333333','DIESEL',1234,now(),true);
