-- Non-financial keepalive counter to prevent free-tier Supabase project auto-pausing.
-- Incremented once per day by a scheduled GitHub Actions workflow; never used by app logic.

CREATE TABLE IF NOT EXISTS public.keepalive_counter (
    id integer PRIMARY KEY CHECK (id = 1),
    counter bigint NOT NULL DEFAULT 0 CHECK (counter >= 0),
    updated_at timestamptz NOT NULL DEFAULT now()
);

INSERT INTO public.keepalive_counter (id, counter)
VALUES (1, 0)
ON CONFLICT (id) DO NOTHING;

ALTER TABLE public.keepalive_counter ENABLE ROW LEVEL SECURITY;

REVOKE ALL ON TABLE public.keepalive_counter FROM PUBLIC, anon, authenticated;

CREATE OR REPLACE FUNCTION public.keepalive_ping()
RETURNS bigint
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
DECLARE
    next_count bigint;
BEGIN
    INSERT INTO public.keepalive_counter (id, counter, updated_at)
    VALUES (1, 1, now())
    ON CONFLICT (id) DO UPDATE
    SET counter = public.keepalive_counter.counter + 1,
        updated_at = now()
    RETURNING counter INTO next_count;

    RETURN next_count;
END;
$$;

REVOKE ALL ON FUNCTION public.keepalive_ping() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.keepalive_ping() TO anon, authenticated;
