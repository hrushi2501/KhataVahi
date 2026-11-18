#!/usr/bin/env python3
"""Run SQL contracts only in a new temporary PostgreSQL cluster, never a remote DB."""
from pathlib import Path
import os
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]


def main():
    for binary in ('initdb', 'pg_ctl', 'psql', 'createdb'):
        if not shutil.which(binary):
            raise SystemExit(f'{binary} is required for isolated backend checks')
    with tempfile.TemporaryDirectory(prefix='khata-pg-') as directory:
        base = Path(directory)
        data = base / 'data'
        # Explicit local Unix socket. No .env or production connection is loaded.
        env = {key: value for key, value in os.environ.items() if not key.startswith('PG')}
        env.update(PGHOST=str(base), PGPORT='55438', PGDATABASE='postgres', PGCONNECT_TIMEOUT='10')

        def run(*args, sql=None):
            result = subprocess.run(args, input=sql, text=True, capture_output=True, env=env, check=False)
            if result.returncode:
                raise RuntimeError(f'{args[0]} failed:\n{result.stdout}\n{result.stderr}')
            return result.stdout

        def execute(path):
            run('psql', '-X', '-q', '-w', '-v', 'ON_ERROR_STOP=1', '-f', str(path))

        run('initdb', '-D', str(data), '-A', 'trust', '--no-locale', '--encoding=UTF8')
        started = False
        try:
            run('pg_ctl', '-D', str(data), '-l', str(base / 'server.log'), '-o', f'-k {base} -p 55438 -h ""', 'start')
            started = True
            execute(ROOT / 'supabase/tests/local_bootstrap.sql')
            migrations = sorted((ROOT / 'supabase/migrations').glob('*.sql'))
            for migration in migrations:
                execute(migration)
            for test in ('authority.sql', 'change_feed.sql', 'contract_guards.sql', 'canonical_batches.sql', 'farm_accounting.sql', 'farm_conflict_snapshot.sql'):
                execute(ROOT / 'supabase/tests' / test)
                print(f'PASS: {test}')
            # Candidate v1 retirement is deliberately not a deployable migration yet.
            # Exercise it only in this disposable database after the legacy tests.
            execute(ROOT / 'supabase/migrations/20261116000006_retire_legacy_business_writes.sql.pending')
            execute(ROOT / 'supabase/tests/legacy_protocol_retirement.sql')
            print('PASS: candidate v1 retirement (not enabled for deployment)')
            # Separate database for a genuine populated-schema upgrade.
            run('createdb', 'upgrade')
            env['PGDATABASE'] = 'upgrade'
            bootstrap = (ROOT / 'supabase/tests/local_bootstrap.sql').read_text()
            run('psql', '-X', '-q', '-w', '-v', 'ON_ERROR_STOP=1', sql='\n'.join(line for line in bootstrap.splitlines() if not line.startswith('CREATE ROLE ')))
            for migration in migrations:
                if migration.name < '20261116000001':
                    execute(migration)
            execute(ROOT / 'supabase/tests/baseline_upgrade.sql')
            for migration in migrations:
                if migration.name >= '20261116000001':
                    execute(migration)
            execute(ROOT / 'supabase/tests/baseline_upgrade_assert.sql')
            print('PASS: populated baseline upgrade preserves zero-charge work and tombstones')
        finally:
            if started:
                run('pg_ctl', '-D', str(data), '-m', 'immediate', 'stop')


if __name__ == '__main__':
    main()
