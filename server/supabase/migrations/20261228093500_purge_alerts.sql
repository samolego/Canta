-- private.alerts copies per-package daily totals out of pkg_daily_intake, which the privacy
-- policy says are kept for 29 days, but nothing ever deleted them. Purge them daily too.

delete from private.alerts where day < (now() at time zone 'utc')::date - 29;

-- Same job as before (same name replaces it), plus the alerts delete.
select cron.schedule(
    'canta-daily-purge',
    '5 0 * * *',
    $$
    delete from private.daily_salt where day < (now() at time zone 'utc')::date;
    delete from private.rate_limit where day < (now() at time zone 'utc')::date;
    delete from private.daily_seen where day < (now() at time zone 'utc')::date;
    delete from private.weekly_seen where week < date_trunc('week', now() at time zone 'utc')::date;
    delete from private.weekly_salt where week < date_trunc('week', now() at time zone 'utc')::date;
    delete from private.used_nonces where expires_at < now();
    delete from private.alerts where day < (now() at time zone 'utc')::date - 29;
    $$
);
