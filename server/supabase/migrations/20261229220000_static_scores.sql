-- Community scores are now published once a day as static files on GitHub Pages
-- (.github/workflows/publish_scores.yml), so apps read them without touching this project:
-- downloading every score on every app start was most of its egress.
--
-- private.score_files() is what gets published, one row per file:
--   all.json                    the overall rows (as public.package_scores() returned them),
--   rom/<rom>/<version>.json    a ROM version's rows, version -1 for the whole ROM family
--                               (as public.package_scores_for() returned them).
-- Same coarse values as the functions; updated_at is left out (apps don't use it) and so are nulls.
create function private.score_files()
returns table (path text, body text)
language sql
stable
set search_path = ''
as $$
    select 'all.json',
           coalesce(json_agg(json_strip_nulls(json_build_object(
               'pkg', pkg, 'uninstalls', (uninstalls / 100) * 100, 'small_batch', small_batch,
               'verdict', verdict, 'main_rom', main_rom, 'main_rom_share', round(main_rom_share, 2)
           )) order by pkg), '[]')::text
    from private.package_scores
    where rom = 'all'
    union all
    select 'rom/' || rom || '/' || rom_version || '.json',
           json_agg(json_strip_nulls(json_build_object(
               'pkg', pkg, 'uninstalls', (uninstalls / 100) * 100, 'small_batch', small_batch,
               'verdict', verdict, 'main_version', main_version, 'main_version_share', round(main_version_share, 2)
           )) order by pkg)::text
    from private.package_scores
    -- Only names that are safe as a path; the app asks for no other.
    where rom <> 'all' and rom ~ '^[a-z0-9_]+$'
    group by rom, rom_version
$$;
revoke all on function private.score_files() from public, anon, authenticated;

-- Apps from before the static files still call these on every start. To cut that egress they
-- now return only the warnings (bootloop, breaks), which is what keeps those users safe; the
-- "unclear" rows were almost all of the data. Leaving rows out can only make an old app fall
-- back to a broader row's warning where a narrower row said "unclear", never show "safe"
-- instead of a warning. Same signatures, so the grants stay.
create or replace function public.package_scores()
returns table (
    pkg text, uninstalls bigint,
    small_batch boolean, verdict text, updated_at timestamptz,
    main_rom text, main_rom_share numeric
)
language sql
stable
security definer
set search_path = ''
as $$
    select pkg, (uninstalls / 100) * 100, small_batch, verdict, updated_at,
           main_rom, round(main_rom_share, 2)
    from private.package_scores
    where rom = 'all' and verdict in ('bootloop', 'breaks')
$$;

create or replace function public.package_scores_for(p_rom text, p_rom_version int)
returns table (
    pkg text, uninstalls bigint,
    small_batch boolean, verdict text, updated_at timestamptz,
    main_version smallint, main_version_share numeric
)
language sql
stable
security definer
set search_path = ''
as $$
    select pkg, (uninstalls / 100) * 100, small_batch, verdict, updated_at,
           main_version, round(main_version_share, 2)
    from private.package_scores
    where rom = lower(p_rom) and rom <> 'all' and rom_version = p_rom_version
      and verdict in ('bootloop', 'breaks')
$$;
