-- private.alerts copies per-package daily totals out of pkg_daily_intake, which the privacy
-- policy says are kept for 29 days, but nothing ever deleted them. Purge them with the intake.

delete from private.alerts where day < (now() at time zone 'utc')::date - 29;

-- Same job as before (same name replaces it), plus the alerts delete.
select cron.schedule(
    'canta-daily-scores',
    '15 0 * * *',
    $$
    select private.check_spikes((now() at time zone 'utc')::date - 1);
    delete from private.pkg_daily_intake where day < (now() at time zone 'utc')::date - 29;
    delete from private.alerts where day < (now() at time zone 'utc')::date - 29;
    refresh materialized view concurrently private.package_scores;
    refresh materialized view concurrently private.package_scores_preview;
    $$
);
