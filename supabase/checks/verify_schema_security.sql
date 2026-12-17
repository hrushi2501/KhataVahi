-- Read-only: run in the project's SQL Editor after applying the complete reviewed migration chain.
-- Every expected table must exist and report rls_enabled = true.
WITH expected(name) AS (
 VALUES ('customers'), ('tractors'), ('work_entries'), ('payments'), ('expenses'), ('audit_logs'), ('sync_changes'), ('deleted_logs'), ('mutation_receipts'),
 ('ledger_batch_receipts'), ('mutation_events'), ('ledger_feed_groups'), ('ledger_feed_records'),
 ('farm_fields'), ('crop_seasons'), ('expense_details'), ('expense_allocations'), ('expense_events'), ('expense_payment_allocations'),
 ('keepalive_counter')
)
SELECT e.name, c.oid IS NOT NULL AS exists,
       coalesce(c.relrowsecurity, false) AS rls_enabled
FROM expected e LEFT JOIN pg_namespace n ON n.nspname = 'public'
LEFT JOIN pg_class c ON c.relnamespace = n.oid AND c.relname = e.name AND c.relkind = 'r';

SELECT tablename, policyname, roles, cmd, qual, with_check
FROM pg_policies WHERE schemaname = 'public'
AND tablename IN ('customers','tractors','work_entries','payments','expenses','audit_logs','sync_changes','deleted_logs','mutation_receipts',
'ledger_batch_receipts','mutation_events','ledger_feed_groups','ledger_feed_records',
'farm_fields','crop_seasons','expense_details','expense_allocations','expense_events','expense_payment_allocations','keepalive_counter')
ORDER BY tablename, policyname;

SELECT table_name, grantee, privilege_type FROM information_schema.role_table_grants
WHERE table_schema = 'public' AND grantee IN ('anon', 'authenticated', 'PUBLIC')
AND table_name IN ('customers','tractors','work_entries','payments','expenses','audit_logs','sync_changes','deleted_logs','mutation_receipts',
'ledger_batch_receipts','mutation_events','ledger_feed_groups','ledger_feed_records',
'farm_fields','crop_seasons','expense_details','expense_allocations','expense_events','expense_payment_allocations','keepalive_counter')
ORDER BY table_name, grantee, privilege_type;

SELECT conrelid::regclass AS table_name, conname, pg_get_constraintdef(oid)
FROM pg_constraint WHERE connamespace = 'public'::regnamespace
AND conrelid IN ('public.customers'::regclass,'public.tractors'::regclass,
'public.work_entries'::regclass,'public.payments'::regclass,'public.expenses'::regclass,
'public.farm_fields'::regclass,'public.crop_seasons'::regclass,'public.expense_details'::regclass,
'public.expense_allocations'::regclass,'public.expense_events'::regclass,'public.expense_payment_allocations'::regclass)
ORDER BY table_name, conname;

-- Mobile write RPCs must be the only callable SECURITY DEFINER application writers.
SELECT p.oid::regprocedure AS function_name,p.prosecdef AS security_definer,p.proconfig,
 has_function_privilege('anon',p.oid,'EXECUTE') AS anon_execute,
 has_function_privilege('authenticated',p.oid,'EXECUTE') AS authenticated_execute
FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
WHERE n.nspname='public' AND p.prosecdef ORDER BY p.proname;
