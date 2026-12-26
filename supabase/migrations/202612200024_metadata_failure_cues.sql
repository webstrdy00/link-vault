-- A terminal metadata failure, or a completion that adds no new text, left
-- item_search.cue_state at the "pending" placeholder forever. Those items never
-- reached the "needs cues" search filter even though they need cues the most.

-- Adds one cue flag, keeping the order item-preparation.ts emits.
create function private.cue_flags_with(p_flags jsonb, p_flag text)
returns jsonb
language sql
immutable
parallel safe
set search_path = ''
as $$
  select coalesce(
    pg_catalog.jsonb_agg(
      pg_catalog.to_jsonb(flag.value)
      order by pg_catalog.array_position(
        array['generic_title', 'metadata_failed', 'ocr_failed', 'truncated', 'short_text']::text[],
        flag.value
      )
    ),
    '[]'::jsonb
  )
  from (
    select element.value #>> '{}' as value
    from pg_catalog.jsonb_array_elements(p_flags) as element(value)
    union
    select p_flag
  ) as flag;
$$;

revoke all on function private.cue_flags_with(jsonb, text) from public, anon, authenticated, service_role;

create or replace function public.library_complete_metadata_job(
  p_job_id uuid,
  p_lease_token uuid,
  p_expected_version integer,
  p_result jsonb,
  p_prepared jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = ''
as $$
declare
  initial_owner_id uuid;
  initial_item_id uuid;
  current_job public.processing_jobs%rowtype;
  current_item public.items%rowtype;
  current_search public.item_search%rowtype;
  current_classification public.item_classification%rowtype;
  current_controls public.item_category_controls%rowtype;
  profile_state text;
  member_enabled boolean;
  member_approved_at timestamptz;
  new_fetched_title text;
  new_description text;
  new_body_text text;
  new_metadata_state text;
  new_extraction_meta jsonb;
  raw_changed boolean;
  flags_changed boolean;
  new_text_revision integer;
  has_classification_text boolean;
  result_item jsonb;
begin
  if p_job_id is null or p_lease_token is null then
    return pg_catalog.jsonb_build_object('state', 'discarded_stale');
  end if;

  select job.owner_id, job.item_id
  into initial_owner_id, initial_item_id
  from public.processing_jobs as job
  where job.id = p_job_id
    and job.kind = 'metadata';

  if not found then
    return pg_catalog.jsonb_build_object('state', 'discarded_stale');
  end if;

  select profile.state
  into profile_state
  from public.profiles as profile
  where profile.id = initial_owner_id
  for share;

  select member.enabled, member.approved_at
  into member_enabled, member_approved_at
  from public.beta_members as member
  where member.owner_id = initial_owner_id
  for share;

  select item.*
  into current_item
  from public.items as item
  where item.owner_id = initial_owner_id
    and item.id = initial_item_id
  for update;

  if found then
    select search_record.*
    into current_search
    from public.item_search as search_record
    where search_record.owner_id = initial_owner_id
      and search_record.item_id = initial_item_id
    for update;

    select classification.*
    into current_classification
    from public.item_classification as classification
    where classification.owner_id = initial_owner_id
      and classification.item_id = initial_item_id
    for update;

    select controls.*
    into current_controls
    from public.item_category_controls as controls
    where controls.owner_id = initial_owner_id
      and controls.item_id = initial_item_id
    for update;
  end if;

  select job.*
  into current_job
  from public.processing_jobs as job
  where job.id = p_job_id
  for update;

  if not found
    or current_job.kind <> 'metadata'
    or current_job.owner_id <> initial_owner_id
    or current_job.item_id <> initial_item_id
    or current_job.state <> 'running'
    or current_job.lease_token <> p_lease_token
    or current_job.lease_until <= pg_catalog.clock_timestamp() then
    return pg_catalog.jsonb_build_object('state', 'discarded_stale');
  end if;

  if current_item.id is null
    or current_item.deleted_at is not null
    or profile_state is distinct from 'active'
    or member_enabled is distinct from true
    or member_approved_at is null
    or current_search.item_id is null
    or current_classification.item_id is null
    or current_controls.item_id is null then
    update public.processing_jobs
    set state = 'cancelled',
        lease_until = null,
        lease_token = null,
        last_error_code = null,
        updated_at = pg_catalog.clock_timestamp()
    where id = current_job.id;

    return pg_catalog.jsonb_build_object('state', 'discarded_stale');
  end if;

  if current_item.text_revision <> current_job.target_revision
    or current_search.text_revision <> current_job.target_revision
    or current_classification.target_revision <> current_job.target_revision then
    update public.processing_jobs
    set state = 'cancelled',
        lease_until = null,
        lease_token = null,
        last_error_code = null,
        updated_at = pg_catalog.clock_timestamp()
    where id = current_job.id;

    if current_item.metadata_state in ('queued', 'running')
      and private.metadata_url_allowed(current_item.original_url)
      and current_search.text_revision = current_item.text_revision
      and current_classification.target_revision = current_item.text_revision then
      if current_item.metadata_state <> 'queued' then
        update public.items
        set metadata_state = 'queued',
            version = version + 1,
            updated_at = pg_catalog.clock_timestamp()
        where owner_id = current_item.owner_id
          and id = current_item.id;
      end if;
      perform private.ensure_current_metadata_job(
        current_item.owner_id,
        current_item.id,
        current_item.text_revision
      );
    end if;

    return pg_catalog.jsonb_build_object('state', 'discarded_stale');
  end if;

  if not private.valid_metadata_result(p_result) then
    raise exception using errcode = 'P0001', message = 'INVALID_METADATA_RESULT';
  end if;

  if p_expected_version is null or p_expected_version < 1 then
    raise exception using errcode = 'P0001', message = 'INVALID_EXPECTED_VERSION';
  end if;

  if p_expected_version <> current_item.version then
    result_item := private.library_item_json(
      current_job.owner_id,
      current_job.item_id,
      true
    );
    if result_item is null then
      return pg_catalog.jsonb_build_object('state', 'discarded_stale');
    end if;

    return pg_catalog.jsonb_build_object(
      'state', 'version_conflict',
      'item', result_item
    );
  end if;

  new_fetched_title := coalesce(p_result ->> 'fetched_title', current_item.fetched_title);
  new_description := coalesce(p_result ->> 'description', current_item.description);
  new_body_text := coalesce(p_result ->> 'body_text', current_item.body_text);

  if not private.valid_metadata_prepared(p_prepared, current_item.version)
    or p_prepared #>> '{normalized_fields,user_title}'
      <> current_search.normalized_fields ->> 'user_title'
    or p_prepared #>> '{normalized_fields,note}'
      <> current_search.normalized_fields ->> 'note'
    or p_prepared #>> '{normalized_fields,ocr}'
      <> current_search.normalized_fields ->> 'ocr'
    or p_prepared #>> '{normalized_fields,shared}'
      <> current_search.normalized_fields ->> 'shared'
    or p_prepared #>> '{normalized_fields,categories}'
      <> current_search.normalized_fields ->> 'categories'
    or p_prepared #>> '{normalized_fields,url}'
      <> current_search.normalized_fields ->> 'url'
    or p_prepared #>> '{normalized_fields,fetched_title}' <>
      pg_catalog.btrim(
        pg_catalog.regexp_replace(
          pg_catalog.lower(normalize(coalesce(new_fetched_title, ''), NFKC)),
          '[[:space:]]+',
          ' ',
          'g'
        )
      )
    or p_prepared #>> '{normalized_fields,description}' <>
      pg_catalog.btrim(
        pg_catalog.regexp_replace(
          pg_catalog.lower(normalize(coalesce(new_description, ''), NFKC)),
          '[[:space:]]+',
          ' ',
          'g'
        )
      )
    or p_prepared #>> '{normalized_fields,body}' <>
      pg_catalog.btrim(
        pg_catalog.regexp_replace(
          pg_catalog.lower(normalize(coalesce(new_body_text, ''), NFKC)),
          '[[:space:]]+',
          ' ',
          'g'
        )
      )
    or p_prepared #> '{alias_concepts,user_title}'
      <> current_search.alias_concepts -> 'user_title'
    or p_prepared #> '{alias_concepts,note}'
      <> current_search.alias_concepts -> 'note'
    or p_prepared #> '{alias_concepts,ocr}'
      <> current_search.alias_concepts -> 'ocr'
    or p_prepared #> '{alias_concepts,shared}'
      <> current_search.alias_concepts -> 'shared' then
    raise exception using errcode = 'P0001', message = 'INVALID_PREPARED';
  end if;

  new_metadata_state := p_result ->> 'metadata_state';
  new_extraction_meta := p_result -> 'extraction_meta';
  raw_changed := new_fetched_title is distinct from current_item.fetched_title
    or new_description is distinct from current_item.description
    or new_body_text is distinct from current_item.body_text;
  flags_changed := new_metadata_state is distinct from current_item.metadata_state
    or new_extraction_meta is distinct from current_item.extraction_meta;
  new_text_revision := current_item.text_revision + case when raw_changed then 1 else 0 end;

  if raw_changed then
    has_classification_text := exists (
      select 1
      from pg_catalog.jsonb_each_text(p_prepared -> 'normalized_fields') as field(key, value)
      where field.key in (
        'user_title',
        'fetched_title',
        'note',
        'ocr',
        'shared',
        'description',
        'body'
      )
        and pg_catalog.btrim(field.value) <> ''
    );

    update public.processing_jobs
    set state = 'cancelled',
        lease_until = null,
        lease_token = null,
        updated_at = pg_catalog.clock_timestamp()
    where owner_id = current_job.owner_id
      and item_id = current_job.item_id
      and id <> current_job.id
      and kind in ('metadata', 'classify')
      and state in ('queued', 'running', 'retry');

    update public.item_search
    set text_revision = new_text_revision,
        normalized_fields = p_prepared -> 'normalized_fields',
        alias_concepts = p_prepared -> 'alias_concepts',
        cue_version = 'cues-v1.0.0',
        cue_state = p_prepared ->> 'cue_state',
        cue_flags = p_prepared -> 'cue_flags',
        updated_at = pg_catalog.clock_timestamp()
    where owner_id = current_job.owner_id
      and item_id = current_job.item_id;

    update public.item_classification
    set target_revision = new_text_revision,
        state = case
          when current_controls.manual_override then 'manual'
          when has_classification_text then 'pending'
          else 'unclassified'
        end,
        reasons = '[]'::jsonb,
        updated_at = pg_catalog.clock_timestamp()
    where owner_id = current_job.owner_id
      and item_id = current_job.item_id;

    if not current_controls.manual_override and has_classification_text then
      insert into public.processing_jobs (
        owner_id,
        item_id,
        kind,
        target_revision,
        state
      )
      values (
        current_job.owner_id,
        current_job.item_id,
        'classify',
        new_text_revision,
        'queued'
      )
      on conflict (owner_id, item_id, kind, target_revision)
        where state in ('queued', 'running', 'retry')
      do nothing;
    end if;
  elsif current_search.cue_state is distinct from p_prepared ->> 'cue_state'
    or current_search.cue_flags is distinct from p_prepared -> 'cue_flags' then
    update public.item_search
    set cue_state = p_prepared ->> 'cue_state',
        cue_flags = p_prepared -> 'cue_flags',
        updated_at = pg_catalog.clock_timestamp()
    where owner_id = current_job.owner_id
      and item_id = current_job.item_id;
    flags_changed := true;
  end if;

  update public.items
  set fetched_title = new_fetched_title,
      description = new_description,
      body_text = new_body_text,
      metadata_state = new_metadata_state,
      extraction_meta = new_extraction_meta,
      text_revision = new_text_revision,
      version = version + case when raw_changed or flags_changed then 1 else 0 end,
      updated_at = case
        when raw_changed or flags_changed then pg_catalog.clock_timestamp()
        else updated_at
      end
  where owner_id = current_job.owner_id
    and id = current_job.item_id;

  update public.processing_jobs
  set state = 'succeeded',
      lease_until = null,
      lease_token = null,
      last_error_code = null,
      updated_at = pg_catalog.clock_timestamp()
  where id = current_job.id
    and state = 'running'
    and lease_token = p_lease_token
    and lease_until > pg_catalog.clock_timestamp();

  if not found then
    raise exception using errcode = '40001', message = 'METADATA_COMMIT_CONFLICT';
  end if;

  result_item := private.library_item_json(
    current_job.owner_id,
    current_job.item_id,
    true
  );
  if result_item is null then
    raise exception using errcode = '40001', message = 'METADATA_COMMIT_CONFLICT';
  end if;

  return pg_catalog.jsonb_build_object(
    'state', 'succeeded',
    'item', result_item
  );
end;
$$;

create or replace function public.library_fail_metadata_job(
  p_job_id uuid,
  p_lease_token uuid,
  p_error_code text,
  p_retry_after_seconds integer default null
)
returns jsonb
language plpgsql
security definer
set search_path = ''
as $$
declare
  initial_owner_id uuid;
  initial_item_id uuid;
  failed_job public.processing_jobs%rowtype;
  current_item public.items%rowtype;
  profile_state text;
  member_enabled boolean;
  member_approved_at timestamptz;
  should_retry boolean;
  next_state text;
  item_state text;
  base_delay_seconds integer;
  retry_delay_seconds integer;
  transition_at timestamptz;
  retry_at timestamptz;
  new_extraction_meta jsonb;
  flags_changed boolean;
  cue_changed boolean := false;
begin
  if p_job_id is null or p_lease_token is null then
    return pg_catalog.jsonb_build_object('state', 'discarded_stale');
  end if;

  if p_error_code is null
    or p_error_code not in (
      'METADATA_TIMEOUT',
      'NETWORK_ERROR',
      'RATE_LIMITED',
      'ACCESS_DENIED',
      'INVALID_CONTENT',
      'RESPONSE_TOO_LARGE',
      'METADATA_BUDGET_EXHAUSTED',
      'INVALID_RESULT',
      'RETRY_AFTER_EXCEEDED',
      'INTERNAL_ERROR'
    )
    or p_retry_after_seconds < 0 then
    raise exception using errcode = 'P0001', message = 'INVALID_FAILURE';
  end if;

  select job.owner_id, job.item_id
  into initial_owner_id, initial_item_id
  from public.processing_jobs as job
  where job.id = p_job_id
    and job.kind = 'metadata';

  if not found then
    return pg_catalog.jsonb_build_object('state', 'discarded_stale');
  end if;

  select profile.state
  into profile_state
  from public.profiles as profile
  where profile.id = initial_owner_id
  for share;

  select member.enabled, member.approved_at
  into member_enabled, member_approved_at
  from public.beta_members as member
  where member.owner_id = initial_owner_id
  for share;

  select item.*
  into current_item
  from public.items as item
  where item.owner_id = initial_owner_id
    and item.id = initial_item_id
  for update;

  select job.*
  into failed_job
  from public.processing_jobs as job
  where job.id = p_job_id
  for update;

  if not found
    or failed_job.kind <> 'metadata'
    or failed_job.state <> 'running'
    or failed_job.lease_token <> p_lease_token
    or failed_job.lease_until <= pg_catalog.clock_timestamp() then
    return pg_catalog.jsonb_build_object('state', 'discarded_stale');
  end if;

  if current_item.id is null
    or current_item.deleted_at is not null
    or profile_state is distinct from 'active'
    or member_enabled is distinct from true
    or member_approved_at is null then
    update public.processing_jobs
    set state = 'cancelled',
        lease_until = null,
        lease_token = null,
        last_error_code = null,
        updated_at = pg_catalog.clock_timestamp()
    where id = failed_job.id;
    return pg_catalog.jsonb_build_object('state', 'discarded_stale');
  end if;

  if current_item.text_revision <> failed_job.target_revision then
    update public.processing_jobs
    set state = 'cancelled',
        lease_until = null,
        lease_token = null,
        last_error_code = null,
        updated_at = pg_catalog.clock_timestamp()
    where id = failed_job.id;

    if current_item.metadata_state in ('queued', 'running')
      and private.metadata_url_allowed(current_item.original_url) then
      if current_item.metadata_state <> 'queued' then
        update public.items
        set metadata_state = 'queued',
            version = version + 1,
            updated_at = pg_catalog.clock_timestamp()
        where owner_id = current_item.owner_id
          and id = current_item.id;
      end if;
      perform private.ensure_current_metadata_job(
        current_item.owner_id,
        current_item.id,
        current_item.text_revision
      );
    end if;

    return pg_catalog.jsonb_build_object('state', 'discarded_stale');
  end if;

  transition_at := pg_catalog.clock_timestamp();
  should_retry := private.metadata_error_retryable(p_error_code)
    and failed_job.attempts < 4;
  next_state := case when should_retry then 'retry' else 'failed' end;
  item_state := case
    when should_retry then 'queued'
    when current_item.fetched_title is not null
      or current_item.description is not null
      or current_item.body_text is not null then 'partial'
    else 'failed'
  end;
  base_delay_seconds := case failed_job.attempts
    when 1 then 60
    when 2 then 300
    else 1800
  end;
  retry_delay_seconds := greatest(base_delay_seconds, coalesce(p_retry_after_seconds, 0));
  retry_at := case
    when should_retry
      then transition_at + pg_catalog.make_interval(secs => retry_delay_seconds)
    else failed_job.next_run_at
  end;
  new_extraction_meta := current_item.extraction_meta || pg_catalog.jsonb_build_object(
    'last_checked_at', transition_at,
    'error_code', p_error_code
  );
  flags_changed := current_item.metadata_state is distinct from item_state
    or current_item.extraction_meta is distinct from new_extraction_meta;

  update public.processing_jobs
  set state = next_state,
      next_run_at = retry_at,
      lease_until = null,
      lease_token = null,
      last_error_code = p_error_code,
      updated_at = transition_at
  where id = failed_job.id
    and state = 'running'
    and lease_token = p_lease_token
    and lease_until > transition_at;

  if not found then
    return pg_catalog.jsonb_build_object('state', 'discarded_stale');
  end if;

  if not should_retry then
    -- Terminal failure ends processing: an item with no usable text now needs cues.
    update public.item_search
    set cue_state = case when cue_state = 'pending' then 'missing' else cue_state end,
        cue_flags = private.cue_flags_with(cue_flags, 'metadata_failed'),
        updated_at = transition_at
    where owner_id = failed_job.owner_id
      and item_id = failed_job.item_id
      and text_revision = current_item.text_revision
      and (cue_state = 'pending' or not cue_flags ? 'metadata_failed');
    cue_changed := found;
    flags_changed := flags_changed or cue_changed;
  end if;

  update public.items
  set metadata_state = item_state,
      extraction_meta = new_extraction_meta,
      version = version + case when flags_changed then 1 else 0 end,
      updated_at = case when flags_changed then transition_at else updated_at end
  where owner_id = failed_job.owner_id
    and id = failed_job.item_id;

  if should_retry then
    return pg_catalog.jsonb_build_object(
      'state', 'retry',
      'next_run_at', retry_at
    );
  end if;

  return pg_catalog.jsonb_build_object('state', 'failed');
end;
$$;

-- Items whose metadata processing already ended before this fix.
with repaired as (
  update public.item_search as search_record
  set cue_state = case
        when search_record.cue_state = 'pending' then 'missing'
        else search_record.cue_state
      end,
      cue_flags = case
        when item.metadata_state = 'failed'
          then private.cue_flags_with(search_record.cue_flags, 'metadata_failed')
        else search_record.cue_flags
      end,
      updated_at = pg_catalog.clock_timestamp()
  from public.items as item
  where item.owner_id = search_record.owner_id
    and item.id = search_record.item_id
    and item.deleted_at is null
    and item.metadata_state in ('partial', 'failed', 'unsupported')
    and search_record.text_revision = item.text_revision
    and (
      search_record.cue_state = 'pending'
      or (
        item.metadata_state = 'failed'
        and not search_record.cue_flags ? 'metadata_failed'
      )
    )
  returning search_record.owner_id, search_record.item_id
)
update public.items as item
set version = item.version + 1,
    updated_at = pg_catalog.clock_timestamp()
from repaired
where item.owner_id = repaired.owner_id
  and item.id = repaired.item_id;
