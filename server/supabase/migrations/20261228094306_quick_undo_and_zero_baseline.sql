-- Two corrections; both functions are otherwise unchanged (same signatures, so grants and views stay).
--
-- 1. record(): 'voided' was dropped when its uninstall was in the same request. The app sends both
--    together when an uninstall is undone before its 30 s send delay is over, so every quick undo
--    was left as an uninstall that never survived a reboot, which counts towards 'bootloop'.
--    Voids stay limited by s + v <= u per cell, and to one per IP, package and day.
-- 2. score_rows(): 'safe' needs a survival baseline above 0. With 0 its survival check passed for
--    packages nobody reported back on.

create or replace function public.record(payload text, challenge text, sig text, x bigint)
returns json
language plpgsql
volatile
security definer
set search_path = ''
as $$
declare
    key        bytea;
    doc        jsonb;
    events     jsonb;
    n_events   int;
    expiry     bigint;
    h          bytea;
    h_num      numeric := 0;
    target     numeric;
    ip         text;
    salt       bytea;
    week_salt  bytea;
    v_ip_hash  bytea;
    ip_bucket  text;
    batch_pkgs text[];
    today      date := (now() at time zone 'utc')::date;
    this_week  date := date_trunc('week', now() at time zone 'utc')::date;
    min_week   date;
    plat       text;
    dev        jsonb;
    d_brand    text := 'unknown';
    d_rom      text := 'unknown';
    d_rom_ver  smallint := 0;
    d_sdk      smallint := 0;
    ev         record;
    accepted   int := 0;
    rl         private.rate_limit;
begin
    -- Size and shape.
    if payload is null or length(payload) > 65536 then
        raise exception 'invalid payload' using errcode = '22023';
    end if;
    begin
        doc := payload::jsonb;
    exception when others then
        raise exception 'invalid payload' using errcode = '22023';
    end;
    if (doc ->> 'v') is distinct from '1' then
        raise exception 'unsupported version' using errcode = '22023';
    end if;
    plat := doc ->> 'platform';
    if plat is null or plat not in ('android', 'desktop', 'web') then
        raise exception 'invalid platform' using errcode = '22023';
    end if;
    -- Coarse device context: brand and ROM mapped onto fixed lists, versions range-checked.
    dev := doc -> 'device';
    if jsonb_typeof(dev) = 'object' then
        d_brand := lower(coalesce(dev ->> 'brand', 'unknown'));
        if d_brand <> 'unknown' and not (d_brand = any (private.known_brands())) then
            d_brand := 'other';
        end if;
        d_rom := lower(coalesce(dev ->> 'rom', 'unknown'));
        if d_rom <> 'unknown' and not (d_rom = any (private.known_roms())) then
            d_rom := 'other';
        end if;
        if jsonb_typeof(dev -> 'romVersion') = 'number'
           and (dev ->> 'romVersion') ~ '^\d{1,2}$' then
            d_rom_ver := (dev ->> 'romVersion')::smallint;
        end if;
        if jsonb_typeof(dev -> 'sdk') = 'number'
           and (dev ->> 'sdk') ~ '^\d{2}$' and (dev ->> 'sdk')::int between 21 and 60 then
            d_sdk := (dev ->> 'sdk')::smallint;
        end if;
    end if;

    events := doc -> 'events';
    if jsonb_typeof(events) is distinct from 'array' then
        raise exception 'invalid events' using errcode = '22023';
    end if;
    n_events := jsonb_array_length(events);
    if n_events < 1 or n_events > private.max_events() then
        raise exception 'invalid event count' using errcode = '22023';
    end if;

    -- Challenge signature and expiry.
    select value into key from private.secrets where name = 'pow_hmac';
    if challenge is null or sig is null
       or encode(extensions.hmac(convert_to(challenge, 'UTF8'), key, 'sha256'), 'hex') <> sig then
        raise exception 'invalid challenge' using errcode = '22023';
    end if;
    begin
        expiry := split_part(challenge, '.', 2)::bigint;
    exception when others then
        raise exception 'invalid challenge' using errcode = '22023';
    end;
    if expiry < extract(epoch from now())::bigint then
        raise exception 'challenge expired' using errcode = '22023';
    end if;

    -- Proof of work.
    h := extensions.digest(
        challenge || ':' || encode(extensions.digest(payload, 'sha256'), 'hex') || ':' || x::text,
        'sha256'
    );
    for i in 0..7 loop
        h_num := h_num * 256 + get_byte(h, i);
    end loop;
    target := floor(power(2::numeric, 64) / (private.pow_k() * n_events));
    if h_num >= target then
        raise exception 'insufficient proof of work' using errcode = '22023';
    end if;

    -- Replay protection.
    insert into private.used_nonces (nonce, expires_at)
    values (challenge, to_timestamp(expiry))
    on conflict do nothing;
    if not found then
        raise exception 'challenge already used' using errcode = '22023';
    end if;

    -- Rate limit by hmac(ip, daily salt). The raw IP is never stored.
    -- Client IP as seen by the proxy. Not x-forwarded-for: its first entry is whatever
    -- the client sent. IPv6 is grouped by /48: free tunnel brokers hand out whole /48s,
    -- and home ISPs give each customer a /56 or /48, so real users rarely share a group.
    ip := coalesce(
        nullif(trim((current_setting('request.headers', true)::json) ->> 'cf-connecting-ip'), ''),
        nullif(trim((current_setting('request.headers', true)::json) ->> 'sb-forwarded-for'), ''),
        'unknown'
    );
    begin
        if family(ip::inet) = 6 then
            ip_bucket := host(network(set_masklen(ip::inet, 48))) || '/48';
        else
            ip_bucket := host(ip::inet);
        end if;
    exception when others then
        ip_bucket := 'unknown';
    end;
    -- Fail loudly: without a client IP every request would share one rate-limit group.
    if ip_bucket = 'unknown' then
        raise exception 'no client ip' using errcode = '22023';
    end if;
    insert into private.daily_salt (day, salt)
    values (today, extensions.gen_random_bytes(32))
    on conflict do nothing;
    select s.salt into salt from private.daily_salt s where s.day = today;
    insert into private.weekly_salt (week, salt)
    values (this_week, extensions.gen_random_bytes(32))
    on conflict do nothing;
    select s.salt into week_salt from private.weekly_salt s where s.week = this_week;
    v_ip_hash := extensions.hmac(convert_to(ip_bucket, 'UTF8'), salt, 'sha256');

    insert into private.rate_limit as r (ip_hash, day, calls, pkgs)
    values (v_ip_hash, today, 1, n_events)
    on conflict (ip_hash, day) do update
        set calls = r.calls + 1, pkgs = r.pkgs + excluded.pkgs
    returning * into rl;
    if rl.calls > private.max_calls_per_day() or rl.pkgs > private.max_pkgs_per_day() then
        raise exception 'rate limited' using errcode = '22023';
    end if;

    -- Apply events. At most +1 per (event, package) per batch.
    min_week := this_week - (private.cohort_weeks() * 7);
    -- A reboot can't happen inside one request: survived_reboot is dropped for packages
    -- uninstalled in the same batch. Voided isn't: a quick undo sends both together.
    select coalesce(array_agg(e ->> 'p'), '{}') into batch_pkgs
    from jsonb_array_elements(events) as e
    where jsonb_typeof(e) = 'object' and e ->> 'e' = 'uninstalled';

    for ev in
        -- Uninstalls first, so a reinstall in the same batch finds its uninstall.
        select * from (
            select distinct on (e ->> 'e', e ->> 'p')
                e ->> 'e' as event,
                e ->> 'p' as pkg,
                e ->> 'w' as week,
                e ->> 'b' as bucket
            from jsonb_array_elements(events) as e
            where jsonb_typeof(e) = 'object'
        ) d
        order by d.event <> 'uninstalled'
    loop
        if ev.event is null or ev.event not in ('uninstalled', 'survived_reboot', 'reinstalled', 'voided')
           or ev.bucket is null or ev.bucket not in ('1', '2-10', '11+')
           or ev.pkg is null or length(ev.pkg) > 255
           or ev.pkg !~ '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$'
           or ev.week is null or ev.week !~ '^\d{4}-\d{2}-\d{2}$' then
            continue;
        end if;
        declare
            w   date;
        begin
            w := ev.week::date;
            if w <> date_trunc('week', w)::date or w < min_week or w > this_week then
                continue;
            end if;
            -- Clients send uninstalls within seconds, so their cohort week is the current
            -- (or, just after midnight on Monday, the previous) week. This makes the
            -- cohort week the week the server received the report, so the "spread over
            -- weeks" rules measure real time. survived / reinstalled must match an
            -- existing uninstall cell, so they inherit this limit.
            if ev.event = 'uninstalled' and w < this_week - 7 then
                continue;
            end if;
            if ev.event = 'survived_reboot' and ev.pkg = any (batch_pkgs) then
                continue;
            end if;
            if exists (select 1 from private.pkg_flags f where f.pkg = ev.pkg and f.mode = 'ignore') then
                continue;
            end if;
            -- One uninstall report per (IP, package) per week; one report per (IP, event,
            -- package) per day for the other events. Survived, reinstalled and voided can
            -- never exceed the uninstalls of their cell, so limiting uninstalls bounds them.
            if ev.event = 'uninstalled' then
                insert into private.weekly_seen (h, week)
                values (substring(extensions.hmac(convert_to(ip_bucket || '|' || ev.event || '|' || ev.pkg, 'UTF8'),
                                                  week_salt, 'sha256') from 1 for 16), this_week)
                on conflict do nothing;
                if not found then
                    continue;
                end if;
            else
                insert into private.daily_seen (h, day)
                values (extensions.hmac(convert_to(ip_bucket || '|' || ev.event || '|' || ev.pkg, 'UTF8'),
                                        salt, 'sha256'), today)
                on conflict do nothing;
                if not found then
                    continue;
                end if;
            end if;

            if ev.event = 'uninstalled' then
                -- Accepted uninstalls are at most 1 week old, so their cell is never inside
                -- a merged block (span = 4) and the upsert only ever meets span = 1 rows.
                insert into private.pkg_counts as c
                    (pkg, cohort_week, batch_bucket, brand, rom, rom_version, sdk, u)
                values (ev.pkg, w, ev.bucket, d_brand, d_rom, d_rom_ver, d_sdk, 1)
                on conflict (pkg, cohort_week, batch_bucket, brand, rom, rom_version, sdk)
                do update set u = c.u + 1;
                accepted := accepted + 1;
                insert into private.pkg_daily_intake as i (day, pkg, event, n)
                values (today, ev.pkg, ev.event, 1)
                on conflict (day, pkg, event) do update set n = i.n + 1;
            else
                -- survived_reboot + voided, and reinstalled, may never exceed uninstalled in
                -- the same cell (a void takes an uninstall out of the survival denominator,
                -- so it counts against the same budget as a survival). The cell must exist,
                -- which means it has an uninstall; only weekly rows (span = 1) are updated.
                if ev.event = 'survived_reboot' then
                    update private.pkg_counts c
                    set s = c.s + 1
                    where c.pkg = ev.pkg and c.cohort_week = w and c.batch_bucket = ev.bucket
                      and c.brand = d_brand and c.rom = d_rom
                      and c.rom_version = d_rom_ver and c.sdk = d_sdk
                      and c.span = 1 and c.s + c.v < c.u;
                elsif ev.event = 'voided' then
                    update private.pkg_counts c
                    set v = c.v + 1
                    where c.pkg = ev.pkg and c.cohort_week = w and c.batch_bucket = ev.bucket
                      and c.brand = d_brand and c.rom = d_rom
                      and c.rom_version = d_rom_ver and c.sdk = d_sdk
                      and c.span = 1 and c.s + c.v < c.u;
                else
                    update private.pkg_counts c
                    set r = c.r + 1
                    where c.pkg = ev.pkg and c.cohort_week = w and c.batch_bucket = ev.bucket
                      and c.brand = d_brand and c.rom = d_rom
                      and c.rom_version = d_rom_ver and c.sdk = d_sdk
                      and c.span = 1 and c.r < c.u;
                end if;
                if found then
                    accepted := accepted + 1;
                    insert into private.pkg_daily_intake as i (day, pkg, event, n)
                    values (today, ev.pkg, ev.event, 1)
                    on conflict (day, pkg, event) do update set n = i.n + 1;
                end if;
            end if;
        exception when others then
            continue;
        end;
    end loop;

    insert into private.contributions as c (week, platform, n)
    values (this_week, plat, 1)
    on conflict (week, platform) do update set n = c.n + 1;

    return json_build_object('accepted', accepted);
end;
$$;

create or replace function private.score_rows(p_before date, p_spread boolean)
returns table (
    pkg text, rom text, rom_version smallint, uninstalls bigint,
    survival numeric, reinstall numeric, small_batch boolean, verdict text,
    updated_at timestamptz, main_rom text, main_rom_share numeric,
    main_version smallint, main_version_share numeric
)
language sql
stable
set search_path = ''
as $fn$
with mature as (
    select c.* from private.pkg_counts c
    where c.cohort_week < p_before
      and not exists (select 1 from private.pkg_flags f where f.pkg = c.pkg and f.mode = 'hide')
),
scoped as (
    select pkg, 'all'::text as rom, 0::smallint as rom_version, cohort_week, span, batch_bucket, u, s, r, v from mature
    union all
    select pkg, rom, rom_version, cohort_week, span, batch_bucket, u, s, r, v from mature
    where rom not in ('unknown', 'other')
    union all
    select pkg, rom, -1::smallint, cohort_week, span, batch_bucket, u, s, r, v from mature
    where rom not in ('unknown', 'other')
),
rom_mix as (
    select distinct on (pkg)
        pkg,
        rom                                                  as main_rom,
        u_rom / sum(u_rom) over (partition by pkg)           as main_rom_share
    from (
        select pkg, rom, sum(u)::numeric as u_rom
        from mature
        where u > 0 and rom not in ('unknown', 'other')
        group by pkg, rom
    ) r
    order by pkg, u_rom desc, rom
),
version_mix as (
    select distinct on (pkg, rom)
        pkg, rom,
        rom_version                                           as main_version,
        u_ver / sum(u_ver) over (partition by pkg, rom)       as main_version_share
    from (
        select pkg, rom, rom_version, sum(u)::numeric as u_ver
        from mature
        where u > 0 and rom not in ('unknown', 'other')
        group by pkg, rom, rom_version
    ) v
    order by pkg, rom, u_ver desc, rom_version
),
-- Weekly uninstalls of the weeks that are still separate rows.
per_week as (
    select pkg, rom, rom_version, cohort_week, sum(u) as u_week
    from scoped where span = 1
    group by pkg, rom, rom_version, cohort_week
    having sum(u) > 0
),
-- All uninstalls of a scope, merged blocks included.
scope_total as (
    select pkg, rom, rom_version, sum(u) as total
    from scoped
    group by pkg, rom, rom_version
    having sum(u) > 0
),
spread as (
    select t.pkg, t.rom, t.rom_version,
           coalesce(w.weeks, 0) + coalesce(b.weeks, 0)                    as weeks,
           greatest(w.max_u, b.max_u)::numeric / t.total                  as max_week_share
    from scope_total t
    left join (
        select pkg, rom, rom_version, count(*) as weeks, max(u_week) as max_u
        from per_week
        group by pkg, rom, rom_version
    ) w using (pkg, rom, rom_version)
    left join (
        select pkg, rom, rom_version, sum(weeks) as weeks, max(max_week_u) as max_u
        from private.pkg_block_spread
        group by pkg, rom, rom_version
    ) b using (pkg, rom, rom_version)
),
per_pkg as (
    select
        pkg, rom, rom_version,
        sum(u)                                                          as u_all,
        sum(s)                                                          as s_all,
        sum(r)                                                          as r_all,
        sum(u) filter (where batch_bucket <> '11+')                     as u_small,
        sum(s) filter (where batch_bucket <> '11+')                     as s_small,
        sum(r) filter (where batch_bucket <> '11+')                     as r_small,
        coalesce(sum(v), 0)                                             as v_all,
        coalesce(sum(v) filter (where batch_bucket <> '11+'), 0)        as v_small
    from scoped
    group by pkg, rom, rom_version
),
-- Effective uninstalls U' = U - V.
eff as (
    select *,
        coalesce(u_all, 0) - v_all     as ue_all,
        coalesce(u_small, 0) - v_small as ue_small
    from per_pkg
),
baseline as (
    select
        rom, rom_version,
        coalesce(sum(s_all), 0) / nullif(sum(ue_all), 0)                                      as s_all,
        coalesce(sum(r_all), 0) / nullif(sum(u_all), 0)                                       as q_all,
        coalesce(sum(s_small) filter (where ue_small >= 30), 0)
            / nullif(sum(ue_small) filter (where ue_small >= 30), 0)                          as s_small,
        coalesce(sum(r_small) filter (where ue_small >= 30), 0)
            / nullif(sum(u_small) filter (where ue_small >= 30), 0)                           as q_small
    from eff
    where ue_all >= 30
    group by rom, rom_version
),
-- How often a "survived reboot" comes back differs a lot per ROM (One UI ~80%, MIUI and
-- Funtouch ~40%, probably background limits on the boot check). Compared with the average over
-- all devices, a package removed mostly on such ROMs looks like a bootloop. So the 'all' scope
-- compares each package with the average of the ROM families it was removed on, weighted by its
-- uninstalls there (survival by effective uninstalls, reinstalls by uninstalls). Unknown / other
-- ROMs, and families without a baseline, use the overall average. The per-ROM scopes already
-- have their own baselines and are unchanged.
mix as (
    select pkg,
        case when rom in ('unknown', 'other') then null else rom end                       as fam,
        sum(u) - sum(v)                                                                      as ue_all,
        sum(u)                                                                               as u_all,
        coalesce(sum(u - v) filter (where batch_bucket <> '11+'), 0)                         as ue_small,
        coalesce(sum(u) filter (where batch_bucket <> '11+'), 0)                             as u_small
    from mature
    group by 1, 2
),
mix_baseline as (
    select x.pkg,
        sum(x.ue_all * coalesce(f.s_all, g.s_all))
            / nullif(sum(x.ue_all) filter (where coalesce(f.s_all, g.s_all) is not null), 0)       as s_all,
        sum(x.u_all * coalesce(f.q_all, g.q_all))
            / nullif(sum(x.u_all) filter (where coalesce(f.q_all, g.q_all) is not null), 0)        as q_all,
        sum(x.ue_small * coalesce(f.s_small, g.s_small))
            / nullif(sum(x.ue_small) filter (where coalesce(f.s_small, g.s_small) is not null), 0) as s_small,
        sum(x.u_small * coalesce(f.q_small, g.q_small))
            / nullif(sum(x.u_small) filter (where coalesce(f.q_small, g.q_small) is not null), 0)  as q_small
    from mix x
    left join (select * from baseline where rom = 'all') g on true
    left join baseline f on f.rom = x.fam and f.rom_version = -1
    group by x.pkg
),
chosen as (
    select
        p.pkg, p.rom, p.rom_version,
        p.ue_small >= 30 as small_batch,
        case when p.ue_small >= 30 then p.ue_small else p.ue_all end::numeric as u,
        case when p.ue_small >= 30 then coalesce(p.u_small, 0) else coalesce(p.u_all, 0) end::numeric as u_raw,
        case when p.ue_small >= 30 then coalesce(p.s_small, 0) else coalesce(p.s_all, 0) end::numeric as s,
        case when p.ue_small >= 30 then coalesce(p.r_small, 0) else coalesce(p.r_all, 0) end::numeric as r,
        -- The 'all' scope compares with the average of the package's own ROM mix (see mix_baseline).
        case when p.ue_small >= 30 then coalesce(mb.s_small, b.s_small) else coalesce(mb.s_all, b.s_all) end as s_base,
        case when p.ue_small >= 30 then coalesce(mb.q_small, b.q_small) else coalesce(mb.q_all, b.q_all) end as q_base,
        coalesce(sp.weeks, 0)            as weeks,
        coalesce(sp.max_week_share, 1)   as max_week_share
    from eff p
    left join baseline b using (rom, rom_version)
    left join spread sp using (pkg, rom, rom_version)
    left join mix_baseline mb on mb.pkg = p.pkg and p.rom = 'all'
)
select
    c.pkg,
    c.rom,
    c.rom_version,
    u::bigint                         as uninstalls,
    round(s / nullif(u, 0), 4)        as survival,
    round(r / nullif(u_raw, 0), 4)    as reinstall,
    small_batch,
    case
        when u < 30 then 'insufficient'
        when s_base is null or q_base is null
             or (p_spread and (weeks < 2 or max_week_share > 0.6)) then 'unclear'
        when private.wilson_high(s, u) < 0.7 * s_base then 'bootloop'
        -- Reinstalls have a per-ROM noise floor (automatic restores reported as reinstalls; e.g.
        -- com.android.egg comes back at about the ROM's own rate), so 'breaks' asks for 15 points
        -- of reinstalls above it, not a multiple of it.
        when private.wilson_low(r, u_raw) > q_base + 0.15 then 'breaks'
        when u >= 200 and (not p_spread or (weeks >= 3 and max_week_share <= 0.5))
             -- A baseline of 0 (nobody reported back) would let any survival pass.
             and s_base > 0
             and private.wilson_low(s, u) >= 0.9 * s_base
             and private.wilson_high(r, u_raw) < greatest(1.5 * q_base, 0.02) then 'safe'
        else 'unclear'
    end                               as verdict,
    now()                             as updated_at,
    case when c.rom = 'all' then m.main_rom end                       as main_rom,
    case when c.rom = 'all' then round(m.main_rom_share, 4) end       as main_rom_share,
    case when c.rom_version = -1 then vm.main_version end             as main_version,
    case when c.rom_version = -1 then round(vm.main_version_share, 4) end as main_version_share
from chosen c
left join rom_mix m on m.pkg = c.pkg
left join version_mix vm on vm.pkg = c.pkg and vm.rom = c.rom
where u >= 30
$fn$;

refresh materialized view private.package_scores;
refresh materialized view private.package_scores_preview;
