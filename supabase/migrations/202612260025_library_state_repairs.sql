-- Deletes the automatic categories of an item that has no text left to classify,
-- and returns the remaining category names in index order.
create function private.clear_automatic_categories(p_owner_id uuid, p_item_id uuid)
returns text
language plpgsql
security definer
set search_path = ''
as $$
declare
  remaining_names text;
begin
  delete from public.item_categories as selected
  using public.categories as category
  where selected.owner_id = p_owner_id
    and selected.item_id = p_item_id
    and category.owner_id = selected.owner_id
    and category.id = selected.category_id
    and category.kind = 'system';

  select coalesce(
    pg_catalog.string_agg(
      category.normalized_name,
      ' '
      order by selected.created_at, selected.category_id
    ),
    ''
  )
  into remaining_names
  from public.item_categories as selected
  join public.categories as category
    on category.owner_id = selected.owner_id
    and category.id = selected.category_id
  where selected.owner_id = p_owner_id
    and selected.item_id = p_item_id;

  return remaining_names;
end;
$$;

-- Ends the pending state after the last classification attempt failed.
-- The caller must hold the item lock.
create function private.settle_failed_classification(
  p_owner_id uuid,
  p_item_id uuid,
  p_target_revision integer
)
returns void
language plpgsql
security definer
set search_path = ''
as $$
begin
  update public.item_classification as classification
  set state = case
        when exists (
          select 1
          from public.item_categories as selected
          where selected.owner_id = classification.owner_id
            and selected.item_id = classification.item_id
            and selected.origin = 'auto'
        ) then 'automatic'
        else 'unclassified'
      end,
      updated_at = pg_catalog.clock_timestamp()
  where classification.owner_id = p_owner_id
    and classification.item_id = p_item_id
    and classification.target_revision = p_target_revision
    and classification.state = 'pending';

  if found then
    update public.items
    set version = version + 1,
        updated_at = pg_catalog.clock_timestamp()
    where owner_id = p_owner_id
      and id = p_item_id
      and deleted_at is null;
  end if;
end;
$$;

-- Ends the pending cue state after metadata processing failed for good.
-- The caller must hold the item lock and raise the item version when this returns true.
create function private.settle_failed_metadata_cues(
  p_owner_id uuid,
  p_item_id uuid,
  p_target_revision integer
)
returns boolean
language plpgsql
security definer
set search_path = ''
as $$
begin
  update public.item_search
  set cue_state = case when cue_state = 'pending' then 'missing' else cue_state end,
      cue_flags = private.cue_flags_with(cue_flags, 'metadata_failed'),
      updated_at = pg_catalog.clock_timestamp()
  where owner_id = p_owner_id
    and item_id = p_item_id
    and text_revision = p_target_revision
    and (cue_state = 'pending' or not cue_flags ? 'metadata_failed');
  return found;
end;
$$;

-- An expired challenge that was never used can neither be proven nor replayed,
-- so it must not count toward the retained-row cap for the rest of the day.
create or replace function private.web_account_cleanup()
returns void
language plpgsql security definer
set search_path = ''
as $$
begin
  delete from private.web_account_challenges
  where retain_until <= pg_catalog.clock_timestamp()
    or (consumed_request_id is null and expires_at <= pg_catalog.clock_timestamp());
  delete from private.web_account_subject_jobs where expires_at <= pg_catalog.clock_timestamp();
end;
$$;

-- Queues work for items that still show as processing but have no active job.
create function private.resume_item_jobs(p_owner_id uuid)
returns void
language sql
security definer
set search_path = ''
as $$
  insert into public.processing_jobs (owner_id, item_id, kind, target_revision, state)
  select item.owner_id, item.id, 'metadata', item.text_revision, 'queued'
  from public.items as item
  where item.owner_id = p_owner_id
    and item.deleted_at is null
    and item.metadata_state in ('queued', 'running')
    and private.metadata_url_allowed(item.original_url)
  on conflict (owner_id, item_id, kind, target_revision)
    where state in ('queued', 'running', 'retry')
  do nothing;

  insert into public.processing_jobs (owner_id, item_id, kind, target_revision, state)
  select item.owner_id, item.id, 'classify', item.text_revision, 'queued'
  from public.items as item
  join public.item_classification as classification
    on classification.owner_id = item.owner_id
    and classification.item_id = item.id
    and classification.target_revision = item.text_revision
    and classification.state = 'pending'
  join public.item_category_controls as controls
    on controls.owner_id = item.owner_id
    and controls.item_id = item.id
    and not controls.manual_override
  where item.owner_id = p_owner_id
    and item.deleted_at is null
  on conflict (owner_id, item_id, kind, target_revision)
    where state in ('queued', 'running', 'retry')
  do nothing;
$$;

create function private.resume_member_jobs()
returns trigger
language plpgsql
security definer
set search_path = ''
as $$
begin
  perform private.resume_item_jobs(new.owner_id);
  return null;
end;
$$;

-- Workers cancel the jobs of a disabled member, so queue them again on return.
create trigger beta_members_resume_jobs
after update of enabled, approved_at on public.beta_members
for each row
when (
  new.enabled
  and new.approved_at is not null
  and not (old.enabled and old.approved_at is not null)
)
execute function private.resume_member_jobs();

create or replace function public.library_create_item(
  p_owner_id uuid,
  p_request_id uuid,
  p_body jsonb,
  p_prepared jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = ''
as $$
declare
  profile_state text;
  member_enabled boolean;
  member_approved_at timestamptz;
  usage_count integer;
  request_hash_value text;
  previous_request public.api_requests%rowtype;
  previous_item_id uuid;
  previous_item_deleted_at timestamptz;
  raw_url text;
  raw_title text;
  raw_note text;
  raw_shared_text text;
  normalized_url_value text;
  url_hash_value text;
  source_value text;
  display_fallback_value text;
  metadata_allowed_value boolean;
  selected_category_count integer := 0;
  owned_category_count integer := 0;
  distinct_category_count integer := 0;
  expected_normalized_categories text := '';
  existing_item_id uuid;
  existing_normalized_url text;
  created_item_id uuid;
  classification_state_value text;
  has_classification_text boolean;
  current_window timestamptz;
  current_rate_count integer;
  result_item jsonb;
begin
  if p_owner_id is null then
    raise exception using errcode = 'P0001', message = 'UNAUTHENTICATED';
  end if;

  if p_request_id is null then
    raise exception using errcode = 'P0001', message = 'INVALID_REQUEST_ID';
  end if;

  select profile.state
  into profile_state
  from public.profiles as profile
  where profile.id = p_owner_id
  for share;

  if not found then
    raise exception using errcode = 'P0001', message = 'BETA_ACCESS_REQUIRED';
  end if;

  if profile_state = 'deleting' then
    raise exception using errcode = 'P0001', message = 'ACCOUNT_DELETING';
  end if;

  select member.enabled, member.approved_at
  into member_enabled, member_approved_at
  from public.beta_members as member
  where member.owner_id = p_owner_id
  for share;

  if profile_state <> 'active'
    or not found
    or not member_enabled
    or member_approved_at is null then
    raise exception using errcode = 'P0001', message = 'BETA_ACCESS_REQUIRED';
  end if;

  select usage.active_item_count
  into usage_count
  from public.library_usage as usage
  where usage.owner_id = p_owner_id
  for update;

  if not found then
    raise exception using errcode = 'P0001', message = 'BETA_ACCESS_REQUIRED';
  end if;

  request_hash_value := pg_catalog.encode(
    extensions.digest(
      pg_catalog.convert_to(
        'POST /items' || pg_catalog.chr(10) || coalesce(p_body::text, 'null'),
        'UTF8'
      ),
      'sha256'
    ),
    'hex'
  );

  select request.*
  into previous_request
  from public.api_requests as request
  where request.owner_id = p_owner_id
    and request.request_id = p_request_id
  for update;

  if found then
    if previous_request.method_path <> 'POST /items'
      or previous_request.request_hash <> request_hash_value then
      raise exception using errcode = 'P0001', message = 'IDEMPOTENCY_MISMATCH';
    end if;

    if previous_request.response_code = 409 then
      return pg_catalog.jsonb_build_object(
        'http_status', 409,
        'error_code', previous_request.response_body ->> 'error_code'
      );
    end if;

    previous_item_id := (previous_request.response_body ->> 'item_id')::uuid;

    select item.deleted_at
    into previous_item_deleted_at
    from public.items as item
    where item.owner_id = p_owner_id
      and item.id = previous_item_id;

    if not found then
      raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
    end if;

    if previous_item_deleted_at is not null then
      raise exception using errcode = 'P0001', message = 'ITEM_DELETED';
    end if;

    result_item := private.library_item_json(p_owner_id, previous_item_id, true);
    if result_item is null then
      raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
    end if;

    return pg_catalog.jsonb_build_object(
      'http_status', previous_request.response_code,
      'duplicate', (previous_request.response_body ->> 'duplicate')::boolean,
      'item', result_item
    );
  end if;

  if p_body is null or pg_catalog.jsonb_typeof(p_body) <> 'object'
    or not (p_body ? 'url')
    or exists (
      select 1
      from pg_catalog.jsonb_object_keys(p_body) as property(key)
      where property.key not in ('url', 'title', 'note', 'shared_text', 'category_ids')
    ) then
    raise exception using errcode = 'P0001', message = 'INVALID_BODY';
  end if;

  if pg_catalog.jsonb_typeof(p_body -> 'url') <> 'string' then
    raise exception using errcode = 'P0001', message = 'INVALID_BODY';
  end if;

  raw_url := p_body ->> 'url';
  if pg_catalog.char_length(raw_url) not between 1 and 4096
    or raw_url <> pg_catalog.btrim(raw_url)
    or raw_url !~* '^https?://[^/?#[:space:]]+([/?#][^[:space:]]*)?$'
    or pg_catalog.strpos(
      pg_catalog.split_part(
        pg_catalog.split_part(
          pg_catalog.split_part(
            pg_catalog.regexp_replace(raw_url, '^[^:]+://', '', 'i'),
            '/',
            1
          ),
          '?',
          1
        ),
        '#',
        1
      ),
      '@'
    ) <> 0 then
    raise exception using errcode = 'P0001', message = 'INVALID_BODY';
  end if;

  if (p_body ? 'title' and pg_catalog.jsonb_typeof(p_body -> 'title') not in ('string', 'null'))
    or (p_body ? 'note' and pg_catalog.jsonb_typeof(p_body -> 'note') not in ('string', 'null'))
    or (
      p_body ? 'shared_text'
      and pg_catalog.jsonb_typeof(p_body -> 'shared_text') not in ('string', 'null')
    ) then
    raise exception using errcode = 'P0001', message = 'INVALID_BODY';
  end if;

  raw_title := p_body ->> 'title';
  raw_note := p_body ->> 'note';
  raw_shared_text := p_body ->> 'shared_text';

  if pg_catalog.char_length(raw_title) > 300
    or pg_catalog.char_length(raw_note) > 4000
    or pg_catalog.char_length(raw_shared_text) > 4000 then
    raise exception using errcode = 'P0001', message = 'INVALID_BODY';
  end if;

  if p_body ? 'category_ids' then
    if pg_catalog.jsonb_typeof(p_body -> 'category_ids') <> 'array' then
      raise exception using errcode = 'P0001', message = 'INVALID_BODY';
    end if;

    selected_category_count := pg_catalog.jsonb_array_length(p_body -> 'category_ids');
    if selected_category_count > 5 then
      raise exception using errcode = 'P0001', message = 'CATEGORY_LIMIT_REACHED';
    end if;

    if exists (
      select 1
      from pg_catalog.jsonb_array_elements(p_body -> 'category_ids') as category_id(value)
      where pg_catalog.jsonb_typeof(category_id.value) <> 'string'
        or category_id.value #>> '{}' !~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    ) then
      raise exception using errcode = 'P0001', message = 'INVALID_BODY';
    end if;

    select count(*)::integer, count(distinct category_id.value #>> '{}')::integer
    into owned_category_count, distinct_category_count
    from pg_catalog.jsonb_array_elements(p_body -> 'category_ids') as category_id(value);

    if owned_category_count <> distinct_category_count then
      raise exception using errcode = 'P0001', message = 'INVALID_BODY';
    end if;

    select
      count(category.id)::integer,
      coalesce(
        pg_catalog.string_agg(
          category.normalized_name,
          ' '
          order by category.id
        ),
        ''
      )
    into owned_category_count, expected_normalized_categories
    from pg_catalog.jsonb_array_elements_text(p_body -> 'category_ids')
      as requested(category_id)
    left join public.categories as category
      on category.owner_id = p_owner_id
      and category.id = requested.category_id::uuid;

    if owned_category_count <> selected_category_count then
      raise exception using errcode = 'P0001', message = 'INVALID_CATEGORY_IDS';
    end if;
  end if;

  if not private.jsonb_has_exact_keys(
    p_prepared,
    array[
      'normalized_url',
      'url_hash',
      'source',
      'display_fallback',
      'normalized_fields',
      'alias_concepts',
      'cue_state',
      'cue_flags',
      'metadata_allowed'
    ]::text[]
  )
    or pg_catalog.jsonb_typeof(p_prepared -> 'normalized_url') <> 'string'
    or pg_catalog.jsonb_typeof(p_prepared -> 'url_hash') <> 'string'
    or pg_catalog.jsonb_typeof(p_prepared -> 'source') <> 'string'
    or pg_catalog.jsonb_typeof(p_prepared -> 'display_fallback') <> 'string'
    or pg_catalog.jsonb_typeof(p_prepared -> 'cue_state') <> 'string'
    or pg_catalog.jsonb_typeof(p_prepared -> 'metadata_allowed') <> 'boolean'
    or not private.valid_normalized_fields(p_prepared -> 'normalized_fields')
    or not private.valid_alias_concepts(p_prepared -> 'alias_concepts')
    or not private.valid_cue_flags(p_prepared -> 'cue_flags') then
    raise exception using errcode = 'P0001', message = 'INVALID_PREPARED';
  end if;

  normalized_url_value := p_prepared ->> 'normalized_url';
  url_hash_value := p_prepared ->> 'url_hash';
  source_value := p_prepared ->> 'source';
  display_fallback_value := p_prepared ->> 'display_fallback';
  metadata_allowed_value := (p_prepared ->> 'metadata_allowed')::boolean;

  if pg_catalog.char_length(normalized_url_value) not between 1 and 4096
    or normalized_url_value <> pg_catalog.btrim(normalized_url_value)
    or normalized_url_value !~ '^https?://[^/?#[:space:]]+([/?#][^[:space:]]*)?$'
    or pg_catalog.strpos(
      pg_catalog.split_part(
        pg_catalog.split_part(
          pg_catalog.split_part(
            pg_catalog.regexp_replace(normalized_url_value, '^[^:]+://', '', 'i'),
            '/',
            1
          ),
          '?',
          1
        ),
        '#',
        1
      ),
      '@'
    ) <> 0
    or url_hash_value !~ '^[0-9a-f]{64}$'
    or url_hash_value <> pg_catalog.encode(
      extensions.digest(pg_catalog.convert_to(normalized_url_value, 'UTF8'), 'sha256'),
      'hex'
    )
    or source_value not in ('instagram', 'threads', 'naver_blog', 'other')
    or pg_catalog.char_length(pg_catalog.btrim(display_fallback_value)) not between 1 and 300
    or p_prepared ->> 'cue_state' not in ('pending', 'missing', 'limited', 'available')
    or p_prepared #>> '{normalized_fields,fetched_title}' <> ''
    or p_prepared #>> '{normalized_fields,ocr}' <> ''
    or p_prepared #>> '{normalized_fields,description}' <> ''
    or p_prepared #>> '{normalized_fields,body}' <> '' then
    raise exception using errcode = 'P0001', message = 'INVALID_PREPARED';
  end if;

  select item.id, item.normalized_url
  into existing_item_id, existing_normalized_url
  from public.items as item
  where item.owner_id = p_owner_id
    and item.url_hash = url_hash_value
    and item.deleted_at is null
  for update;

  if found then
    if existing_normalized_url <> normalized_url_value then
      insert into public.api_requests (
        owner_id,
        request_id,
        method_path,
        request_hash,
        response_code,
        response_body
      )
      values (
        p_owner_id,
        p_request_id,
        'POST /items',
        request_hash_value,
        409,
        pg_catalog.jsonb_build_object('error_code', 'URL_HASH_COLLISION')
      );

      return pg_catalog.jsonb_build_object(
        'http_status', 409,
        'error_code', 'URL_HASH_COLLISION'
      );
    end if;

    result_item := private.library_item_json(p_owner_id, existing_item_id, true);
    if result_item is null then
      raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
    end if;

    insert into public.api_requests (
      owner_id,
      request_id,
      method_path,
      request_hash,
      response_code,
      response_body
    )
    values (
      p_owner_id,
      p_request_id,
      'POST /items',
      request_hash_value,
      200,
      pg_catalog.jsonb_build_object(
        'item_id', existing_item_id,
        'duplicate', true,
        'http_status', 200
      )
    );

    return pg_catalog.jsonb_build_object(
      'http_status', 200,
      'duplicate', true,
      'item', result_item
    );
  end if;

  if usage_count >= 100 then
    insert into public.api_requests (
      owner_id,
      request_id,
      method_path,
      request_hash,
      response_code,
      response_body
    )
    values (
      p_owner_id,
      p_request_id,
      'POST /items',
      request_hash_value,
      409,
      pg_catalog.jsonb_build_object('error_code', 'ITEM_LIMIT_REACHED')
    );

    return pg_catalog.jsonb_build_object(
      'http_status', 409,
      'error_code', 'ITEM_LIMIT_REACHED'
    );
  end if;

  current_window := pg_catalog.date_trunc('minute', pg_catalog.clock_timestamp());

  insert into public.api_rate_buckets (owner_id, operation, window_start, request_count)
  values (p_owner_id, 'create_item', current_window, 1)
  on conflict (owner_id, operation, window_start)
  do update set request_count = public.api_rate_buckets.request_count + 1
  returning request_count into current_rate_count;

  if current_rate_count > 10 then
    raise exception using errcode = 'P0001', message = 'RATE_LIMITED';
  end if;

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

  classification_state_value := case
    when selected_category_count > 0 then 'manual'
    when has_classification_text then 'pending'
    else 'unclassified'
  end;

  insert into public.items (
    owner_id,
    original_url,
    normalized_url,
    url_hash,
    source,
    display_fallback,
    shared_text,
    user_title,
    fetched_title,
    description,
    body_text,
    note,
    extraction_meta,
    text_revision,
    version,
    metadata_state
  )
  values (
    p_owner_id,
    raw_url,
    normalized_url_value,
    url_hash_value,
    source_value,
    display_fallback_value,
    raw_shared_text,
    raw_title,
    null,
    null,
    null,
    raw_note,
    '{}'::jsonb,
    1,
    1,
    case when metadata_allowed_value then 'queued' else 'unsupported' end
  )
  returning id into created_item_id;

  insert into public.item_search (
    owner_id,
    item_id,
    text_revision,
    search_version,
    normalized_fields,
    alias_concepts,
    cue_version,
    cue_state,
    cue_flags
  )
  values (
    p_owner_id,
    created_item_id,
    1,
    'search-v2.0.0',
    pg_catalog.jsonb_set(
      p_prepared -> 'normalized_fields',
      '{categories}'::text[],
      pg_catalog.to_jsonb(expected_normalized_categories),
      false
    ),
    p_prepared -> 'alias_concepts',
    'cues-v1.0.0',
    p_prepared ->> 'cue_state',
    p_prepared -> 'cue_flags'
  );

  insert into public.item_classification (
    owner_id,
    item_id,
    rules_version,
    target_revision,
    state,
    reasons
  )
  values (
    p_owner_id,
    created_item_id,
    'rules-v2.0.0',
    1,
    classification_state_value,
    '[]'::jsonb
  );

  insert into public.item_category_controls (
    owner_id,
    item_id,
    manual_override,
    cue_dismissed_revision
  )
  values (
    p_owner_id,
    created_item_id,
    selected_category_count > 0,
    null
  );

  if selected_category_count > 0 then
    insert into public.item_categories (owner_id, item_id, category_id, origin)
    select p_owner_id, created_item_id, requested.category_id::uuid, 'manual'
    from pg_catalog.jsonb_array_elements_text(p_body -> 'category_ids')
      as requested(category_id);
  end if;

  if metadata_allowed_value then
    insert into public.processing_jobs (
      owner_id,
      item_id,
      kind,
      target_revision,
      state
    )
    values (p_owner_id, created_item_id, 'metadata', 1, 'queued');
  end if;

  if selected_category_count = 0 and has_classification_text then
    insert into public.processing_jobs (
      owner_id,
      item_id,
      kind,
      target_revision,
      state
    )
    values (p_owner_id, created_item_id, 'classify', 1, 'queued');
  end if;

  update public.library_usage
  set active_item_count = active_item_count + 1,
      updated_at = pg_catalog.now()
  where owner_id = p_owner_id;

  insert into public.api_requests (
    owner_id,
    request_id,
    method_path,
    request_hash,
    response_code,
    response_body
  )
  values (
    p_owner_id,
    p_request_id,
    'POST /items',
    request_hash_value,
    201,
    pg_catalog.jsonb_build_object(
      'item_id', created_item_id,
      'duplicate', false,
      'http_status', 201
    )
  );

  result_item := private.library_item_json(p_owner_id, created_item_id, true);
  if result_item is null then
    raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
  end if;

  return pg_catalog.jsonb_build_object(
    'http_status', 201,
    'duplicate', false,
    'item', result_item
  );
end;
$$;

create or replace function public.library_update_item(
  p_owner_id uuid,
  p_item_id uuid,
  p_request_id uuid,
  p_body jsonb,
  p_prepared jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = ''
as $$
declare
  profile_state text;
  member_enabled boolean;
  member_approved_at timestamptz;
  usage_count integer;
  method_path_value text;
  request_hash_value text;
  previous_request public.api_requests%rowtype;
  replay_item public.items%rowtype;
  current_item public.items%rowtype;
  current_search public.item_search%rowtype;
  current_classification public.item_classification%rowtype;
  current_controls public.item_category_controls%rowtype;
  expected_version_value integer;
  snapshot_version_value integer;
  raw_title text;
  raw_note text;
  new_title text;
  new_note text;
  title_changed boolean;
  note_changed boolean;
  text_changed boolean;
  categories_supplied boolean;
  selected_category_count integer := 0;
  owned_category_count integer := 0;
  distinct_category_count integer := 0;
  normalized_category_names text := '';
  new_text_revision integer;
  new_normalized_fields jsonb;
  new_alias_concepts jsonb;
  has_classification_text boolean;
  metadata_was_active boolean;
  manual_override_value boolean;
  result_item jsonb;
begin
  if p_owner_id is null then
    raise exception using errcode = 'P0001', message = 'UNAUTHENTICATED';
  end if;

  if p_item_id is null then
    raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
  end if;

  if p_request_id is null then
    raise exception using errcode = 'P0001', message = 'INVALID_REQUEST_ID';
  end if;

  select profile.state
  into profile_state
  from public.profiles as profile
  where profile.id = p_owner_id
  for share;

  if not found then
    raise exception using errcode = 'P0001', message = 'BETA_ACCESS_REQUIRED';
  end if;

  if profile_state = 'deleting' then
    raise exception using errcode = 'P0001', message = 'ACCOUNT_DELETING';
  end if;

  select member.enabled, member.approved_at
  into member_enabled, member_approved_at
  from public.beta_members as member
  where member.owner_id = p_owner_id
  for share;

  if profile_state <> 'active'
    or not found
    or not member_enabled
    or member_approved_at is null then
    raise exception using errcode = 'P0001', message = 'BETA_ACCESS_REQUIRED';
  end if;

  select usage.active_item_count
  into usage_count
  from public.library_usage as usage
  where usage.owner_id = p_owner_id
  for update;

  if not found then
    raise exception using errcode = 'P0001', message = 'BETA_ACCESS_REQUIRED';
  end if;

  method_path_value := 'PATCH /items/' || p_item_id::text;
  request_hash_value := pg_catalog.encode(
    extensions.digest(
      pg_catalog.convert_to(
        method_path_value || pg_catalog.chr(10) || coalesce(p_body::text, 'null'),
        'UTF8'
      ),
      'sha256'
    ),
    'hex'
  );

  select request.*
  into previous_request
  from public.api_requests as request
  where request.owner_id = p_owner_id
    and request.request_id = p_request_id
  for update;

  if found then
    if previous_request.method_path <> method_path_value
      or previous_request.request_hash <> request_hash_value then
      raise exception using errcode = 'P0001', message = 'IDEMPOTENCY_MISMATCH';
    end if;

    if previous_request.response_code = 409 then
      return pg_catalog.jsonb_build_object(
        'http_status', 409,
        'error_code', 'VERSION_CONFLICT'
      );
    end if;

    select item.*
    into replay_item
    from public.items as item
    where item.owner_id = p_owner_id
      and item.id = (previous_request.response_body ->> 'item_id')::uuid
    for update;

    if not found then
      raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
    end if;

    if replay_item.deleted_at is not null then
      raise exception using errcode = 'P0001', message = 'ITEM_DELETED';
    end if;

    result_item := private.library_item_json(p_owner_id, replay_item.id, true);
    if result_item is null then
      raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
    end if;

    return pg_catalog.jsonb_build_object(
      'http_status', 200,
      'item', result_item
    );
  end if;

  if p_body is null or pg_catalog.jsonb_typeof(p_body) <> 'object' then
    raise exception using errcode = 'P0001', message = 'INVALID_BODY';
  end if;

  if not (p_body ? 'expected_version')
    or not (
      p_body ? 'title'
      or p_body ? 'note'
      or p_body ? 'category_ids'
    )
    or exists (
      select 1
      from pg_catalog.jsonb_object_keys(p_body) as property(key)
      where property.key not in ('expected_version', 'title', 'note', 'category_ids')
    ) then
    raise exception using errcode = 'P0001', message = 'INVALID_BODY';
  end if;

  if pg_catalog.jsonb_typeof(p_body -> 'expected_version') <> 'number' then
    raise exception using errcode = 'P0001', message = 'INVALID_BODY';
  end if;

  if p_body ->> 'expected_version' !~ '^[1-9][0-9]*$'
    or pg_catalog.char_length(p_body ->> 'expected_version') > 10
    or (p_body ->> 'expected_version')::numeric > 2147483647 then
    raise exception using errcode = 'P0001', message = 'INVALID_BODY';
  end if;
  expected_version_value := (p_body ->> 'expected_version')::integer;

  if (p_body ? 'title' and pg_catalog.jsonb_typeof(p_body -> 'title') not in ('string', 'null'))
    or (p_body ? 'note' and pg_catalog.jsonb_typeof(p_body -> 'note') not in ('string', 'null')) then
    raise exception using errcode = 'P0001', message = 'INVALID_BODY';
  end if;

  raw_title := p_body ->> 'title';
  raw_note := p_body ->> 'note';
  if pg_catalog.char_length(raw_title) > 300
    or pg_catalog.char_length(raw_note) > 4000 then
    raise exception using errcode = 'P0001', message = 'INVALID_BODY';
  end if;

  categories_supplied := p_body ? 'category_ids';
  if categories_supplied then
    if pg_catalog.jsonb_typeof(p_body -> 'category_ids') <> 'array' then
      raise exception using errcode = 'P0001', message = 'INVALID_BODY';
    end if;

    selected_category_count := pg_catalog.jsonb_array_length(p_body -> 'category_ids');
    if selected_category_count > 5 then
      raise exception using errcode = 'P0001', message = 'CATEGORY_LIMIT_REACHED';
    end if;

    if exists (
      select 1
      from pg_catalog.jsonb_array_elements(p_body -> 'category_ids') as category_id(value)
      where pg_catalog.jsonb_typeof(category_id.value) <> 'string'
        or category_id.value #>> '{}' !~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    ) then
      raise exception using errcode = 'P0001', message = 'INVALID_BODY';
    end if;

    select count(*)::integer, count(distinct category_id.value #>> '{}')::integer
    into owned_category_count, distinct_category_count
    from pg_catalog.jsonb_array_elements(p_body -> 'category_ids') as category_id(value);

    if owned_category_count <> distinct_category_count then
      raise exception using errcode = 'P0001', message = 'INVALID_BODY';
    end if;
  end if;

  select item.*
  into current_item
  from public.items as item
  where item.owner_id = p_owner_id
    and item.id = p_item_id
  for update;

  if not found then
    raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
  end if;

  if current_item.deleted_at is not null then
    raise exception using errcode = 'P0001', message = 'ITEM_DELETED';
  end if;

  select search_record.*
  into current_search
  from public.item_search as search_record
  where search_record.owner_id = p_owner_id
    and search_record.item_id = p_item_id
  for update;

  select classification.*
  into current_classification
  from public.item_classification as classification
  where classification.owner_id = p_owner_id
    and classification.item_id = p_item_id
  for update;

  select controls.*
  into current_controls
  from public.item_category_controls as controls
  where controls.owner_id = p_owner_id
    and controls.item_id = p_item_id
  for update;

  if current_search.item_id is null
    or current_classification.item_id is null
    or current_controls.item_id is null then
    raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
  end if;

  if categories_supplied then
    select
      count(category.id)::integer,
      coalesce(
        pg_catalog.string_agg(
          category.normalized_name,
          ' '
          order by category.id
        ),
        ''
      )
    into owned_category_count, normalized_category_names
    from pg_catalog.jsonb_array_elements_text(p_body -> 'category_ids')
      as requested(category_id)
    left join public.categories as category
      on category.owner_id = p_owner_id
      and category.id = requested.category_id::uuid;

    if owned_category_count <> selected_category_count then
      raise exception using errcode = 'P0001', message = 'INVALID_CATEGORY_IDS';
    end if;
  else
    select coalesce(
      pg_catalog.string_agg(
        category.normalized_name,
        ' '
        order by selected.created_at, selected.category_id
      ),
      ''
    )
    into normalized_category_names
    from public.item_categories as selected
    join public.categories as category
      on category.owner_id = selected.owner_id
      and category.id = selected.category_id
    where selected.owner_id = p_owner_id
      and selected.item_id = p_item_id;
  end if;

  if not private.jsonb_has_exact_keys(
    p_prepared,
    array[
      'normalized_url',
      'url_hash',
      'source',
      'display_fallback',
      'normalized_fields',
      'alias_concepts',
      'cue_state',
      'cue_flags',
      'metadata_allowed',
      'snapshot_version'
    ]::text[]
  )
    or pg_catalog.jsonb_typeof(p_prepared -> 'normalized_url') <> 'string'
    or pg_catalog.jsonb_typeof(p_prepared -> 'url_hash') <> 'string'
    or pg_catalog.jsonb_typeof(p_prepared -> 'source') <> 'string'
    or pg_catalog.jsonb_typeof(p_prepared -> 'display_fallback') <> 'string'
    or pg_catalog.jsonb_typeof(p_prepared -> 'cue_state') <> 'string'
    or pg_catalog.jsonb_typeof(p_prepared -> 'metadata_allowed') <> 'boolean'
    or pg_catalog.jsonb_typeof(p_prepared -> 'snapshot_version') <> 'number'
    or not private.valid_normalized_fields(p_prepared -> 'normalized_fields')
    or not private.valid_alias_concepts(p_prepared -> 'alias_concepts')
    or not private.valid_cue_flags(p_prepared -> 'cue_flags') then
    raise exception using errcode = 'P0001', message = 'INVALID_PREPARED';
  end if;

  if p_prepared ->> 'snapshot_version' !~ '^[1-9][0-9]*$'
    or pg_catalog.char_length(p_prepared ->> 'snapshot_version') > 10
    or (p_prepared ->> 'snapshot_version')::numeric > 2147483647 then
    raise exception using errcode = 'P0001', message = 'INVALID_PREPARED';
  end if;
  snapshot_version_value := (p_prepared ->> 'snapshot_version')::integer;

  if expected_version_value <> current_item.version
    or snapshot_version_value <> current_item.version then
    insert into public.api_requests (
      owner_id,
      request_id,
      method_path,
      request_hash,
      response_code,
      response_body
    )
    values (
      p_owner_id,
      p_request_id,
      method_path_value,
      request_hash_value,
      409,
      pg_catalog.jsonb_build_object(
        'item_id', p_item_id,
        'error_code', 'VERSION_CONFLICT'
      )
    );

    return pg_catalog.jsonb_build_object(
      'http_status', 409,
      'error_code', 'VERSION_CONFLICT'
    );
  end if;

  new_title := case when p_body ? 'title' then raw_title else current_item.user_title end;
  new_note := case when p_body ? 'note' then raw_note else current_item.note end;
  title_changed := new_title is distinct from current_item.user_title;
  note_changed := new_note is distinct from current_item.note;
  text_changed := title_changed or note_changed;

  if p_prepared ->> 'normalized_url' <> current_item.normalized_url
    or p_prepared ->> 'url_hash' <> current_item.url_hash
    or p_prepared ->> 'source' <> current_item.source
    or p_prepared ->> 'display_fallback' <> current_item.display_fallback
    or (p_prepared #>> '{normalized_fields,url}')
      <> (current_search.normalized_fields ->> 'url')
    or (
      title_changed
      and p_prepared #>> '{normalized_fields,user_title}' <>
        pg_catalog.btrim(
          pg_catalog.regexp_replace(
            pg_catalog.lower(normalize(coalesce(new_title, ''), NFKC)),
            '[[:space:]]+',
            ' ',
            'g'
          )
        )
    )
    or (
      note_changed
      and p_prepared #>> '{normalized_fields,note}' <>
        pg_catalog.btrim(
          pg_catalog.regexp_replace(
            pg_catalog.lower(normalize(coalesce(new_note, ''), NFKC)),
            '[[:space:]]+',
            ' ',
            'g'
          )
        )
    )
    or p_prepared ->> 'cue_state' not in ('pending', 'missing', 'limited', 'available') then
    raise exception using errcode = 'P0001', message = 'INVALID_PREPARED';
  end if;

  new_text_revision := current_item.text_revision + case when text_changed then 1 else 0 end;
  new_normalized_fields := current_search.normalized_fields
    || pg_catalog.jsonb_build_object(
      'user_title', case
        when title_changed then p_prepared #>> '{normalized_fields,user_title}'
        else current_search.normalized_fields ->> 'user_title'
      end,
      'note', case
        when note_changed then p_prepared #>> '{normalized_fields,note}'
        else current_search.normalized_fields ->> 'note'
      end,
      'categories', normalized_category_names
    );
  new_alias_concepts := current_search.alias_concepts
    || pg_catalog.jsonb_build_object(
      'user_title', case
        when title_changed then p_prepared #> '{alias_concepts,user_title}'
        else current_search.alias_concepts -> 'user_title'
      end,
      'note', case
        when note_changed then p_prepared #> '{alias_concepts,note}'
        else current_search.alias_concepts -> 'note'
      end
    );

  has_classification_text := exists (
    select 1
    from pg_catalog.jsonb_each_text(new_normalized_fields) as field(key, value)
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
  metadata_was_active := current_item.metadata_state in ('queued', 'running');
  manual_override_value := case
    when categories_supplied then true
    else current_controls.manual_override
  end;

  if categories_supplied then
    delete from public.item_categories as selected
    where selected.owner_id = p_owner_id
      and selected.item_id = p_item_id;

    if selected_category_count > 0 then
      insert into public.item_categories (owner_id, item_id, category_id, origin)
      select p_owner_id, p_item_id, requested.category_id::uuid, 'manual'
      from pg_catalog.jsonb_array_elements_text(p_body -> 'category_ids')
        as requested(category_id);
    end if;

    update public.item_category_controls
    set manual_override = true
    where owner_id = p_owner_id
      and item_id = p_item_id;
  end if;

  if text_changed and not manual_override_value and not has_classification_text then
    new_normalized_fields := new_normalized_fields || pg_catalog.jsonb_build_object(
      'categories', private.clear_automatic_categories(p_owner_id, p_item_id)
    );
  end if;

  if text_changed then
    update public.processing_jobs
    set state = 'cancelled',
        lease_until = null,
        lease_token = null,
        updated_at = pg_catalog.now()
    where owner_id = p_owner_id
      and item_id = p_item_id
      and kind in ('metadata', 'classify')
      and state in ('queued', 'running', 'retry');
  elsif categories_supplied then
    update public.processing_jobs
    set state = 'cancelled',
        lease_until = null,
        lease_token = null,
        updated_at = pg_catalog.now()
    where owner_id = p_owner_id
      and item_id = p_item_id
      and kind = 'classify'
      and state in ('queued', 'running', 'retry');
  end if;

  if text_changed or categories_supplied then
    update public.item_classification
    set target_revision = new_text_revision,
        state = case
          when manual_override_value then 'manual'
          when has_classification_text then 'pending'
          else 'unclassified'
        end,
        reasons = '[]'::jsonb,
        updated_at = pg_catalog.now()
    where owner_id = p_owner_id
      and item_id = p_item_id;
  end if;

  update public.items
  set user_title = case when p_body ? 'title' then raw_title else user_title end,
      note = case when p_body ? 'note' then raw_note else note end,
      text_revision = new_text_revision,
      version = version + 1,
      metadata_state = case
        when text_changed and metadata_was_active then 'queued'
        else metadata_state
      end,
      updated_at = pg_catalog.now()
  where owner_id = p_owner_id
    and id = p_item_id;

  update public.item_search
  set text_revision = new_text_revision,
      normalized_fields = new_normalized_fields,
      alias_concepts = new_alias_concepts,
      cue_version = 'cues-v1.0.0',
      cue_state = p_prepared ->> 'cue_state',
      cue_flags = p_prepared -> 'cue_flags',
      updated_at = pg_catalog.now()
  where owner_id = p_owner_id
    and item_id = p_item_id;

  if text_changed and metadata_was_active then
    insert into public.processing_jobs (
      owner_id,
      item_id,
      kind,
      target_revision,
      state
    )
    values (p_owner_id, p_item_id, 'metadata', new_text_revision, 'queued')
    on conflict (owner_id, item_id, kind, target_revision)
      where state in ('queued', 'running', 'retry')
    do nothing;
  end if;

  if text_changed
    and not manual_override_value
    and has_classification_text then
    insert into public.processing_jobs (
      owner_id,
      item_id,
      kind,
      target_revision,
      state
    )
    values (p_owner_id, p_item_id, 'classify', new_text_revision, 'queued')
    on conflict (owner_id, item_id, kind, target_revision)
      where state in ('queued', 'running', 'retry')
    do nothing;
  end if;

  insert into public.api_requests (
    owner_id,
    request_id,
    method_path,
    request_hash,
    response_code,
    response_body
  )
  values (
    p_owner_id,
    p_request_id,
    method_path_value,
    request_hash_value,
    200,
    pg_catalog.jsonb_build_object(
      'item_id', p_item_id,
      'http_status', 200
    )
  );

  result_item := private.library_item_json(p_owner_id, p_item_id, true);
  if result_item is null then
    raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
  end if;

  return pg_catalog.jsonb_build_object(
    'http_status', 200,
    'item', result_item
  );
end;
$$;

create or replace function private.apply_asset_text_change(
  p_owner_id uuid,
  p_item_id uuid,
  p_ocr_text text,
  p_prepared_index jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = ''
as $$
declare
  current_item public.items%rowtype;
  current_search public.item_search%rowtype;
  current_classification public.item_classification%rowtype;
  current_controls public.item_category_controls%rowtype;
  normalized_ocr text;
  new_normalized_fields jsonb;
  new_revision integer;
  new_version integer;
  has_classification_text boolean;
  metadata_was_active boolean;
begin
  select item.*
  into current_item
  from public.items as item
  where item.owner_id = p_owner_id
    and item.id = p_item_id
  for update;

  if not found or current_item.deleted_at is not null then
    raise exception using errcode = 'P0001', message = 'ITEM_DELETED';
  end if;

  select search_record.*
  into current_search
  from public.item_search as search_record
  where search_record.owner_id = p_owner_id
    and search_record.item_id = p_item_id
  for update;

  select classification.*
  into current_classification
  from public.item_classification as classification
  where classification.owner_id = p_owner_id
    and classification.item_id = p_item_id
  for update;

  select controls.*
  into current_controls
  from public.item_category_controls as controls
  where controls.owner_id = p_owner_id
    and controls.item_id = p_item_id
  for update;

  if current_search.item_id is null
    or current_classification.item_id is null
    or current_controls.item_id is null then
    raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
  end if;

  normalized_ocr := pg_catalog.btrim(
    pg_catalog.regexp_replace(
      pg_catalog.lower(normalize(coalesce(p_ocr_text, ''), NFKC)),
      '[[:space:]]+',
      ' ',
      'g'
    )
  );

  if not private.valid_metadata_prepared(p_prepared_index, current_item.version)
    or p_prepared_index #>> '{normalized_fields,ocr}' <> normalized_ocr
    or (p_prepared_index -> 'normalized_fields') - 'ocr'
      <> current_search.normalized_fields - 'ocr'
    or (p_prepared_index -> 'alias_concepts') - 'ocr'
      <> current_search.alias_concepts - 'ocr' then
    raise exception using errcode = 'P0001', message = 'INVALID_PREPARED';
  end if;

  has_classification_text := exists (
    select 1
    from pg_catalog.jsonb_each_text(
      p_prepared_index -> 'normalized_fields'
    ) as field(key, value)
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

  select exists (
    select 1
    from public.processing_jobs as job
    where job.owner_id = p_owner_id
      and job.item_id = p_item_id
      and job.kind = 'metadata'
      and job.state in ('queued', 'running', 'retry')
  )
  into metadata_was_active;

  update public.processing_jobs
  set state = 'cancelled',
      lease_until = null,
      lease_token = null,
      updated_at = pg_catalog.now()
  where owner_id = p_owner_id
    and item_id = p_item_id
    and kind in ('metadata', 'classify')
    and state in ('queued', 'running', 'retry');

  new_normalized_fields := p_prepared_index -> 'normalized_fields';
  if not current_controls.manual_override and not has_classification_text then
    new_normalized_fields := new_normalized_fields || pg_catalog.jsonb_build_object(
      'categories', private.clear_automatic_categories(p_owner_id, p_item_id)
    );
  end if;

  new_revision := current_item.text_revision + 1;
  new_version := current_item.version + 1;

  update public.items
  set text_revision = new_revision,
      version = new_version,
      metadata_state = case
        when metadata_was_active then 'queued'
        else metadata_state
      end,
      updated_at = pg_catalog.now()
  where owner_id = p_owner_id
    and id = p_item_id;

  update public.item_search
  set text_revision = new_revision,
      normalized_fields = new_normalized_fields,
      alias_concepts = p_prepared_index -> 'alias_concepts',
      cue_version = 'cues-v1.0.0',
      cue_state = p_prepared_index ->> 'cue_state',
      cue_flags = p_prepared_index -> 'cue_flags',
      updated_at = pg_catalog.now()
  where owner_id = p_owner_id
    and item_id = p_item_id;

  update public.item_classification
  set target_revision = new_revision,
      state = case
        when current_controls.manual_override then 'manual'
        when has_classification_text then 'pending'
        else 'unclassified'
      end,
      reasons = '[]'::jsonb,
      updated_at = pg_catalog.now()
  where owner_id = p_owner_id
    and item_id = p_item_id;

  if metadata_was_active then
    insert into public.processing_jobs (
      owner_id,
      item_id,
      kind,
      target_revision,
      state
    )
    values (p_owner_id, p_item_id, 'metadata', new_revision, 'queued')
    on conflict (owner_id, item_id, kind, target_revision)
      where state in ('queued', 'running', 'retry')
    do nothing;
  end if;

  if not current_controls.manual_override and has_classification_text then
    insert into public.processing_jobs (
      owner_id,
      item_id,
      kind,
      target_revision,
      state
    )
    values (p_owner_id, p_item_id, 'classify', new_revision, 'queued')
    on conflict (owner_id, item_id, kind, target_revision)
      where state in ('queued', 'running', 'retry')
    do nothing;
  end if;

  return pg_catalog.jsonb_build_object(
    'version', new_version,
    'text_revision', new_revision
  );
exception
  when numeric_value_out_of_range then
    raise exception using errcode = 'P0001', message = 'INVALID_PREPARED';
end;
$$;

create or replace function public.library_cue_dismiss(
  p_owner_id uuid,
  p_item_id uuid,
  p_request_id uuid,
  p_body jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = ''
as $$
declare
  method_path_value text;
  request_hash_value text;
  previous_request public.api_requests%rowtype;
  current_item public.items%rowtype;
  expected_version_value integer;
  text_revision_value integer;
  result_item jsonb;
begin
  if p_item_id is null then
    raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
  end if;
  if p_request_id is null then
    raise exception using errcode = 'P0001', message = 'INVALID_REQUEST_ID';
  end if;

  perform private.lock_library_owner(p_owner_id);

  method_path_value := 'POST /items/' || p_item_id::text || '/cue-dismiss';
  request_hash_value := pg_catalog.encode(
    extensions.digest(
      pg_catalog.convert_to(
        method_path_value || pg_catalog.chr(10) || coalesce(p_body::text, 'null'),
        'UTF8'
      ),
      'sha256'
    ),
    'hex'
  );

  select request.*
  into previous_request
  from public.api_requests as request
  where request.owner_id = p_owner_id
    and request.request_id = p_request_id
  for update;

  if found then
    if previous_request.method_path <> method_path_value
      or previous_request.request_hash <> request_hash_value then
      raise exception using errcode = 'P0001', message = 'IDEMPOTENCY_MISMATCH';
    end if;

    if previous_request.response_code = 409 then
      return pg_catalog.jsonb_build_object(
        'http_status', 409,
        'error_code', 'VERSION_CONFLICT'
      );
    end if;

    if exists (
      select 1
      from public.items as item
      where item.owner_id = p_owner_id
        and item.id = p_item_id
        and item.deleted_at is not null
    ) then
      raise exception using errcode = 'P0001', message = 'ITEM_DELETED';
    end if;

    result_item := private.library_item_json(p_owner_id, p_item_id, true);
    if result_item is null then
      raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
    end if;

    return pg_catalog.jsonb_build_object(
      'http_status', 200,
      'item', result_item
    );
  end if;

  if not private.jsonb_has_exact_keys(
    p_body,
    array['expected_version', 'text_revision']::text[]
  )
    or pg_catalog.jsonb_typeof(p_body -> 'expected_version') <> 'number'
    or pg_catalog.jsonb_typeof(p_body -> 'text_revision') <> 'number'
    or p_body ->> 'expected_version' !~ '^[1-9][0-9]*$'
    or p_body ->> 'text_revision' !~ '^[1-9][0-9]*$'
    or pg_catalog.char_length(p_body ->> 'expected_version') > 10
    or pg_catalog.char_length(p_body ->> 'text_revision') > 10
    or (p_body ->> 'expected_version')::numeric > 2147483647
    or (p_body ->> 'text_revision')::numeric > 2147483647 then
    raise exception using errcode = 'P0001', message = 'INVALID_BODY';
  end if;

  expected_version_value := (p_body ->> 'expected_version')::integer;
  text_revision_value := (p_body ->> 'text_revision')::integer;

  select item.*
  into current_item
  from public.items as item
  where item.owner_id = p_owner_id
    and item.id = p_item_id
  for update;

  if not found then
    raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
  end if;
  if current_item.deleted_at is not null then
    raise exception using errcode = 'P0001', message = 'ITEM_DELETED';
  end if;

  perform 1
  from public.item_category_controls as controls
  where controls.owner_id = p_owner_id
    and controls.item_id = p_item_id
  for update;

  if not found then
    raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
  end if;

  if current_item.version <> expected_version_value
    or current_item.text_revision <> text_revision_value then
    insert into public.api_requests (
      owner_id,
      request_id,
      method_path,
      request_hash,
      response_code,
      response_body
    )
    values (
      p_owner_id,
      p_request_id,
      method_path_value,
      request_hash_value,
      409,
      pg_catalog.jsonb_build_object(
        'item_id', p_item_id,
        'error_code', 'VERSION_CONFLICT'
      )
    );

    return pg_catalog.jsonb_build_object(
      'http_status', 409,
      'error_code', 'VERSION_CONFLICT'
    );
  end if;

  update public.item_category_controls
  set cue_dismissed_revision = current_item.text_revision
  where owner_id = p_owner_id
    and item_id = p_item_id;

  update public.items
  set version = version + 1,
      updated_at = pg_catalog.now()
  where owner_id = p_owner_id
    and id = p_item_id;

  insert into public.api_requests (
    owner_id,
    request_id,
    method_path,
    request_hash,
    response_code,
    response_body
  )
  values (
    p_owner_id,
    p_request_id,
    method_path_value,
    request_hash_value,
    200,
    pg_catalog.jsonb_build_object(
      'item_id', p_item_id,
      'http_status', 200
    )
  );

  result_item := private.library_item_json(p_owner_id, p_item_id, true);
  if result_item is null then
    raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
  end if;

  return pg_catalog.jsonb_build_object(
    'http_status', 200,
    'item', result_item
  );
end;
$$;

create or replace function public.library_reclassify_item(
  p_owner_id uuid,
  p_item_id uuid,
  p_request_id uuid,
  p_body jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = ''
as $$
declare
  method_path_value text;
  request_hash_value text;
  previous_request public.api_requests%rowtype;
  current_item public.items%rowtype;
  expected_version_value integer;
  classifier_job_id uuid;
begin
  if p_item_id is null then
    raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
  end if;
  if p_request_id is null then
    raise exception using errcode = 'P0001', message = 'INVALID_REQUEST_ID';
  end if;

  perform private.lock_library_owner(p_owner_id);

  method_path_value := 'POST /items/' || p_item_id::text || '/reclassify';
  request_hash_value := pg_catalog.encode(
    extensions.digest(
      pg_catalog.convert_to(
        method_path_value || pg_catalog.chr(10) || coalesce(p_body::text, 'null'),
        'UTF8'
      ),
      'sha256'
    ),
    'hex'
  );

  select request.*
  into previous_request
  from public.api_requests as request
  where request.owner_id = p_owner_id
    and request.request_id = p_request_id
  for update;

  if found then
    if previous_request.method_path <> method_path_value
      or previous_request.request_hash <> request_hash_value then
      raise exception using errcode = 'P0001', message = 'IDEMPOTENCY_MISMATCH';
    end if;

    if previous_request.response_code = 409 then
      return pg_catalog.jsonb_build_object(
        'http_status', 409,
        'error_code', 'VERSION_CONFLICT'
      );
    end if;

    if exists (
      select 1
      from public.items as item
      where item.owner_id = p_owner_id
        and item.id = p_item_id
        and item.deleted_at is not null
    ) then
      raise exception using errcode = 'P0001', message = 'ITEM_DELETED';
    end if;

    perform 1
    from public.items as item
    where item.owner_id = p_owner_id
      and item.id = p_item_id;

    if not found then
      raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
    end if;

    return pg_catalog.jsonb_build_object(
      'http_status', 202,
      'job_id', previous_request.response_body ->> 'job_id',
      'item_id', p_item_id
    );
  end if;

  if not private.jsonb_has_exact_keys(
    p_body,
    array['expected_version']::text[]
  )
    or pg_catalog.jsonb_typeof(p_body -> 'expected_version') <> 'number'
    or p_body ->> 'expected_version' !~ '^[1-9][0-9]*$'
    or pg_catalog.char_length(p_body ->> 'expected_version') > 10
    or (p_body ->> 'expected_version')::numeric > 2147483647 then
    raise exception using errcode = 'P0001', message = 'INVALID_BODY';
  end if;

  expected_version_value := (p_body ->> 'expected_version')::integer;

  select item.*
  into current_item
  from public.items as item
  where item.owner_id = p_owner_id
    and item.id = p_item_id
  for update;

  if not found then
    raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
  end if;
  if current_item.deleted_at is not null then
    raise exception using errcode = 'P0001', message = 'ITEM_DELETED';
  end if;

  perform 1
  from public.item_search as search_record
  where search_record.owner_id = p_owner_id
    and search_record.item_id = p_item_id
  for update;
  if not found then
    raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
  end if;

  perform 1
  from public.item_classification as classification
  where classification.owner_id = p_owner_id
    and classification.item_id = p_item_id
  for update;
  if not found then
    raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
  end if;

  perform 1
  from public.item_category_controls as controls
  where controls.owner_id = p_owner_id
    and controls.item_id = p_item_id
  for update;
  if not found then
    raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
  end if;

  if current_item.version <> expected_version_value then
    insert into public.api_requests (
      owner_id,
      request_id,
      method_path,
      request_hash,
      response_code,
      response_body
    )
    values (
      p_owner_id,
      p_request_id,
      method_path_value,
      request_hash_value,
      409,
      pg_catalog.jsonb_build_object(
        'item_id', p_item_id,
        'error_code', 'VERSION_CONFLICT'
      )
    );

    return pg_catalog.jsonb_build_object(
      'http_status', 409,
      'error_code', 'VERSION_CONFLICT'
    );
  end if;

  update public.processing_jobs
  set state = 'cancelled',
      lease_until = null,
      lease_token = null,
      updated_at = pg_catalog.now()
  where owner_id = p_owner_id
    and item_id = p_item_id
    and kind = 'classify'
    and target_revision <> current_item.text_revision
    and state in ('queued', 'running', 'retry');

  select job.id
  into classifier_job_id
  from public.processing_jobs as job
  where job.owner_id = p_owner_id
    and job.item_id = p_item_id
    and job.kind = 'classify'
    and job.target_revision = current_item.text_revision
    and job.state in ('queued', 'running', 'retry')
  order by job.created_at, job.id
  limit 1
  for update;

  if not found then
    insert into public.processing_jobs (
      owner_id,
      item_id,
      kind,
      target_revision,
      state
    )
    values (
      p_owner_id,
      p_item_id,
      'classify',
      current_item.text_revision,
      'queued'
    )
    returning id into classifier_job_id;
  end if;

  delete from public.item_categories as selected
  using public.categories as category
  where selected.owner_id = p_owner_id
    and selected.item_id = p_item_id
    and category.owner_id = selected.owner_id
    and category.id = selected.category_id
    and category.kind = 'system';

  update public.item_category_controls
  set manual_override = false
  where owner_id = p_owner_id
    and item_id = p_item_id;

  update public.item_classification
  set rules_version = 'rules-v2.0.0',
      target_revision = current_item.text_revision,
      state = 'pending',
      reasons = '[]'::jsonb,
      updated_at = pg_catalog.now()
  where owner_id = p_owner_id
    and item_id = p_item_id;

  update public.items
  set version = version + 1,
      updated_at = pg_catalog.now()
  where owner_id = p_owner_id
    and id = p_item_id;

  perform private.refresh_category_search(
    p_owner_id,
    array[p_item_id]::uuid[]
  );

  insert into public.api_requests (
    owner_id,
    request_id,
    method_path,
    request_hash,
    response_code,
    response_body
  )
  values (
    p_owner_id,
    p_request_id,
    method_path_value,
    request_hash_value,
    202,
    pg_catalog.jsonb_build_object(
      'item_id', p_item_id,
      'job_id', classifier_job_id,
      'http_status', 202
    )
  );

  return pg_catalog.jsonb_build_object(
    'http_status', 202,
    'job_id', classifier_job_id,
    'item_id', p_item_id
  );
end;
$$;

create or replace function public.library_claim_classification_jobs(p_limit integer default 20)
returns jsonb
language plpgsql
security definer
set search_path = ''
as $$
declare
  effective_limit integer;
  claimed_jobs jsonb;
  exhausted_job record;
begin
  if p_limit is null or p_limit < 1 then
    raise exception using errcode = 'P0001', message = 'INVALID_LIMIT';
  end if;
  effective_limit := least(p_limit, 20);

  with obsolete as materialized (
    select job.id
    from public.processing_jobs as job
    left join public.items as item
      on item.owner_id = job.owner_id
      and item.id = job.item_id
    left join public.item_search as search_record
      on search_record.owner_id = job.owner_id
      and search_record.item_id = job.item_id
    left join public.item_classification as classification
      on classification.owner_id = job.owner_id
      and classification.item_id = job.item_id
    left join public.item_category_controls as controls
      on controls.owner_id = job.owner_id
      and controls.item_id = job.item_id
    left join public.profiles as profile
      on profile.id = job.owner_id
    left join public.beta_members as member
      on member.owner_id = job.owner_id
    where job.kind = 'classify'
      and (
        (job.state in ('queued', 'retry') and job.next_run_at <= pg_catalog.clock_timestamp())
        or (job.state = 'running' and job.lease_until <= pg_catalog.clock_timestamp())
      )
      and (
        item.id is null
        or item.deleted_at is not null
        or item.text_revision <> job.target_revision
        or search_record.item_id is null
        or search_record.text_revision <> job.target_revision
        or classification.item_id is null
        or classification.target_revision <> job.target_revision
        or classification.state <> 'pending'
        or controls.item_id is null
        or controls.manual_override
        or profile.state is distinct from 'active'
        or member.enabled is distinct from true
        or member.approved_at is null
      )
    for update of job skip locked
  )
  update public.processing_jobs as job
  set state = 'cancelled',
      lease_until = null,
      lease_token = null,
      last_error_code = null,
      updated_at = pg_catalog.clock_timestamp()
  from obsolete
  where job.id = obsolete.id;

  for exhausted_job in
    select job.id, job.owner_id, job.item_id, job.target_revision
    from public.processing_jobs as job
    join public.items as item
      on item.owner_id = job.owner_id
      and item.id = job.item_id
    where job.kind = 'classify'
      and job.attempts >= 3
      and (
        (job.state in ('queued', 'retry') and job.next_run_at <= pg_catalog.clock_timestamp())
        or (job.state = 'running' and job.lease_until <= pg_catalog.clock_timestamp())
      )
    for update of job, item skip locked
  loop
    update public.processing_jobs
    set state = 'failed',
        lease_until = null,
        lease_token = null,
        last_error_code = 'WORKER_TIMEOUT',
        updated_at = pg_catalog.clock_timestamp()
    where id = exhausted_job.id;

    perform private.settle_failed_classification(
      exhausted_job.owner_id,
      exhausted_job.item_id,
      exhausted_job.target_revision
    );
  end loop;

  with candidates as materialized (
    select job.id
    from public.processing_jobs as job
    join public.items as item
      on item.owner_id = job.owner_id
      and item.id = job.item_id
      and item.deleted_at is null
      and item.text_revision = job.target_revision
    join public.item_search as search_record
      on search_record.owner_id = job.owner_id
      and search_record.item_id = job.item_id
      and search_record.text_revision = job.target_revision
    join public.item_classification as classification
      on classification.owner_id = job.owner_id
      and classification.item_id = job.item_id
      and classification.target_revision = job.target_revision
      and classification.state = 'pending'
    join public.item_category_controls as controls
      on controls.owner_id = job.owner_id
      and controls.item_id = job.item_id
      and not controls.manual_override
    join public.profiles as profile
      on profile.id = job.owner_id
      and profile.state = 'active'
    join public.beta_members as member
      on member.owner_id = job.owner_id
      and member.enabled
      and member.approved_at is not null
    where job.kind = 'classify'
      and job.attempts < 3
      and (
        (job.state in ('queued', 'retry') and job.next_run_at <= pg_catalog.clock_timestamp())
        or (job.state = 'running' and job.lease_until <= pg_catalog.clock_timestamp())
      )
    order by job.next_run_at, job.created_at, job.id
    for update of job skip locked
    limit effective_limit
  ), leased as (
    update public.processing_jobs as job
    set state = 'running',
        attempts = job.attempts + 1,
        lease_until = pg_catalog.clock_timestamp() + interval '180 seconds',
        lease_token = extensions.gen_random_uuid(),
        last_error_code = null,
        updated_at = pg_catalog.clock_timestamp()
    from candidates
    where job.id = candidates.id
    returning
      job.id,
      job.lease_token,
      job.owner_id,
      job.item_id,
      job.target_revision,
      job.created_at
  )
  select coalesce(
    pg_catalog.jsonb_agg(
      pg_catalog.jsonb_build_object(
        'job_id', leased.id,
        'lease_token', leased.lease_token,
        'owner_id', leased.owner_id,
        'target_revision', leased.target_revision,
        'item', private.library_item_json(leased.owner_id, leased.item_id, true)
      )
      order by leased.created_at, leased.id
    ),
    '[]'::jsonb
  )
  into claimed_jobs
  from leased;

  return pg_catalog.jsonb_build_object('jobs', claimed_jobs);
end;
$$;

create or replace function public.library_fail_classification_job(
  p_job_id uuid,
  p_lease_token uuid,
  p_retryable boolean,
  p_error_code text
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
  retry_job boolean;
  next_state text;
  retry_at timestamptz;
begin
  if p_job_id is null or p_lease_token is null then
    return pg_catalog.jsonb_build_object('state', 'discarded');
  end if;

  if p_retryable is null
    or p_error_code is null
    or p_error_code not in (
      'WORKER_BUSY',
      'WORKER_TIMEOUT',
      'INVALID_RESULT',
      'INTERNAL_ERROR'
    ) then
    raise exception using errcode = 'P0001', message = 'INVALID_FAILURE';
  end if;

  select job.owner_id, job.item_id
  into initial_owner_id, initial_item_id
  from public.processing_jobs as job
  where job.id = p_job_id
    and job.kind = 'classify';

  if not found then
    return pg_catalog.jsonb_build_object('state', 'discarded');
  end if;

  -- Edits lock the item before its jobs.
  perform 1
  from public.items as item
  where item.owner_id = initial_owner_id
    and item.id = initial_item_id
  for update;

  select job.*
  into failed_job
  from public.processing_jobs as job
  where job.id = p_job_id
    and job.kind = 'classify'
  for update;

  if not found
    or failed_job.state <> 'running'
    or failed_job.lease_token <> p_lease_token
    or failed_job.lease_until <= pg_catalog.clock_timestamp() then
    return pg_catalog.jsonb_build_object('state', 'discarded');
  end if;

  retry_job := p_retryable
    and p_error_code in ('WORKER_BUSY', 'WORKER_TIMEOUT', 'INTERNAL_ERROR')
    and failed_job.attempts < 3;
  next_state := case when retry_job then 'retry' else 'failed' end;
  retry_at := case
    when not retry_job then failed_job.next_run_at
    when failed_job.attempts <= 1
      then pg_catalog.clock_timestamp() + interval '1 minute'
    else pg_catalog.clock_timestamp() + interval '5 minutes'
  end;

  update public.processing_jobs
  set state = next_state,
      next_run_at = retry_at,
      lease_until = null,
      lease_token = null,
      last_error_code = p_error_code,
      updated_at = pg_catalog.clock_timestamp()
  where id = failed_job.id
    and state = 'running'
    and lease_token = p_lease_token
    and lease_until > pg_catalog.clock_timestamp();

  if not found then
    return pg_catalog.jsonb_build_object('state', 'discarded');
  end if;

  if not retry_job then
    perform private.settle_failed_classification(
      failed_job.owner_id,
      failed_job.item_id,
      failed_job.target_revision
    );
  end if;

  return pg_catalog.jsonb_build_object('state', next_state);
end;
$$;

create or replace function public.library_claim_metadata_jobs(p_limit integer default 10)
returns jsonb
language plpgsql
security definer
set search_path = ''
as $$
declare
  effective_limit integer;
  current_job public.processing_jobs%rowtype;
  current_item public.items%rowtype;
  candidate record;
  budget_window timestamptz;
  budget_operation text;
  budget_count integer;
  lease_token_value uuid;
  expected_version_value integer;
  new_extraction_meta jsonb;
  state_changed boolean;
  claimed_jobs jsonb := '[]'::jsonb;
begin
  if p_limit is null or p_limit < 1 then
    raise exception using errcode = 'P0001', message = 'INVALID_LIMIT';
  end if;
  effective_limit := least(p_limit, 10);
  budget_window := pg_catalog.date_trunc(
    'day',
    pg_catalog.clock_timestamp() at time zone 'UTC'
  ) at time zone 'UTC';

  with obsolete as materialized (
    select job.id, job.owner_id, job.item_id
    from public.processing_jobs as job
    left join public.items as item
      on item.owner_id = job.owner_id
      and item.id = job.item_id
    left join public.item_search as search_record
      on search_record.owner_id = job.owner_id
      and search_record.item_id = job.item_id
    left join public.item_classification as classification
      on classification.owner_id = job.owner_id
      and classification.item_id = job.item_id
    left join public.item_category_controls as controls
      on controls.owner_id = job.owner_id
      and controls.item_id = job.item_id
    left join public.profiles as profile
      on profile.id = job.owner_id
    left join public.beta_members as member
      on member.owner_id = job.owner_id
    where job.kind = 'metadata'
      and (
        (job.state in ('queued', 'retry') and job.next_run_at <= pg_catalog.clock_timestamp())
        or (job.state = 'running' and job.lease_until <= pg_catalog.clock_timestamp())
      )
      and (
        item.id is null
        or item.deleted_at is not null
        or item.text_revision <> job.target_revision
        or search_record.item_id is null
        or search_record.text_revision <> job.target_revision
        or classification.item_id is null
        or classification.target_revision <> job.target_revision
        or controls.item_id is null
        or item.metadata_state not in ('queued', 'running')
        or profile.state is distinct from 'active'
        or member.enabled is distinct from true
        or member.approved_at is null
      )
    for update of job skip locked
  ), cancelled as (
    update public.processing_jobs as job
    set state = 'cancelled',
        lease_until = null,
        lease_token = null,
        last_error_code = null,
        updated_at = pg_catalog.clock_timestamp()
    from obsolete
    where job.id = obsolete.id
    returning obsolete.owner_id, obsolete.item_id
  )
  insert into public.processing_jobs (
    owner_id,
    item_id,
    kind,
    target_revision,
    state
  )
  select distinct
    item.owner_id,
    item.id,
    'metadata',
    item.text_revision,
    'queued'
  from cancelled
  join public.items as item
    on item.owner_id = cancelled.owner_id
    and item.id = cancelled.item_id
    and item.deleted_at is null
    and item.metadata_state in ('queued', 'running')
  join public.item_search as search_record
    on search_record.owner_id = item.owner_id
    and search_record.item_id = item.id
    and search_record.text_revision = item.text_revision
  join public.item_classification as classification
    on classification.owner_id = item.owner_id
    and classification.item_id = item.id
    and classification.target_revision = item.text_revision
  join public.item_category_controls as controls
    on controls.owner_id = item.owner_id
    and controls.item_id = item.id
  join public.profiles as profile
    on profile.id = item.owner_id
    and profile.state = 'active'
  join public.beta_members as member
    on member.owner_id = item.owner_id
    and member.enabled
    and member.approved_at is not null
  where private.metadata_url_allowed(item.original_url)
  on conflict (owner_id, item_id, kind, target_revision)
    where state in ('queued', 'running', 'retry')
  do nothing;

  for candidate in
    select job.id
    from public.processing_jobs as job
    join public.items as item
      on item.owner_id = job.owner_id
      and item.id = job.item_id
      and item.deleted_at is null
      and item.text_revision = job.target_revision
      and item.metadata_state in ('queued', 'running')
    join public.item_search as search_record
      on search_record.owner_id = job.owner_id
      and search_record.item_id = job.item_id
      and search_record.text_revision = job.target_revision
    join public.item_classification as classification
      on classification.owner_id = job.owner_id
      and classification.item_id = job.item_id
      and classification.target_revision = job.target_revision
    join public.item_category_controls as controls
      on controls.owner_id = job.owner_id
      and controls.item_id = job.item_id
    join public.profiles as profile
      on profile.id = job.owner_id
      and profile.state = 'active'
    join public.beta_members as member
      on member.owner_id = job.owner_id
      and member.enabled
      and member.approved_at is not null
    where job.kind = 'metadata'
      and (
        (job.state in ('queued', 'retry') and job.next_run_at <= pg_catalog.clock_timestamp())
        or (job.state = 'running' and job.lease_until <= pg_catalog.clock_timestamp())
      )
    order by job.next_run_at, job.created_at, job.id
    for update of job, item skip locked
    limit effective_limit
  loop
    select job.*
    into current_job
    from public.processing_jobs as job
    where job.id = candidate.id;

    select item.*
    into current_item
    from public.items as item
    where item.owner_id = current_job.owner_id
      and item.id = current_job.item_id;

    if not private.metadata_url_allowed(current_item.original_url) then
      new_extraction_meta := current_item.extraction_meta || pg_catalog.jsonb_build_object(
        'last_checked_at', pg_catalog.clock_timestamp(),
        'error_code', 'INVALID_CONTENT'
      );
      state_changed := current_item.metadata_state is distinct from 'unsupported'
        or current_item.extraction_meta is distinct from new_extraction_meta;
      state_changed := private.settle_failed_metadata_cues(
        current_job.owner_id,
        current_job.item_id,
        current_job.target_revision
      ) or state_changed;

      update public.processing_jobs
      set state = 'failed',
          lease_until = null,
          lease_token = null,
          last_error_code = 'INVALID_CONTENT',
          updated_at = pg_catalog.clock_timestamp()
      where id = current_job.id;

      update public.items
      set metadata_state = 'unsupported',
          extraction_meta = new_extraction_meta,
          version = version + case when state_changed then 1 else 0 end,
          updated_at = case when state_changed then pg_catalog.clock_timestamp() else updated_at end
      where owner_id = current_job.owner_id
        and id = current_job.item_id;
      continue;
    end if;

    if current_job.attempts >= 4 then
      new_extraction_meta := current_item.extraction_meta || pg_catalog.jsonb_build_object(
        'last_checked_at', pg_catalog.clock_timestamp(),
        'error_code', 'METADATA_TIMEOUT'
      );
      state_changed := current_item.metadata_state is distinct from
          case
            when current_item.fetched_title is not null
              or current_item.description is not null
              or current_item.body_text is not null then 'partial'
            else 'failed'
          end
        or current_item.extraction_meta is distinct from new_extraction_meta;
      state_changed := private.settle_failed_metadata_cues(
        current_job.owner_id,
        current_job.item_id,
        current_job.target_revision
      ) or state_changed;

      update public.processing_jobs
      set state = 'failed',
          lease_until = null,
          lease_token = null,
          last_error_code = 'METADATA_TIMEOUT',
          updated_at = pg_catalog.clock_timestamp()
      where id = current_job.id;

      update public.items
      set metadata_state = case
            when fetched_title is not null or description is not null or body_text is not null
              then 'partial'
            else 'failed'
          end,
          extraction_meta = new_extraction_meta,
          version = version + case when state_changed then 1 else 0 end,
          updated_at = case when state_changed then pg_catalog.clock_timestamp() else updated_at end
      where owner_id = current_job.owner_id
        and id = current_job.item_id;
      continue;
    end if;

    budget_operation := 'metadata_fetch:' || current_job.item_id::text;
    budget_count := null;
    insert into public.api_rate_buckets (
      owner_id,
      operation,
      window_start,
      request_count
    )
    values (current_job.owner_id, budget_operation, budget_window, 1)
    on conflict (owner_id, operation, window_start)
    do update
    set request_count = public.api_rate_buckets.request_count + 1
    where public.api_rate_buckets.request_count < 6
    returning request_count into budget_count;

    if budget_count is null then
      new_extraction_meta := current_item.extraction_meta || pg_catalog.jsonb_build_object(
        'last_checked_at', pg_catalog.clock_timestamp(),
        'error_code', 'METADATA_BUDGET_EXHAUSTED'
      );
      state_changed := current_item.metadata_state is distinct from
          case
            when current_item.fetched_title is not null
              or current_item.description is not null
              or current_item.body_text is not null then 'partial'
            else 'failed'
          end
        or current_item.extraction_meta is distinct from new_extraction_meta;
      state_changed := private.settle_failed_metadata_cues(
        current_job.owner_id,
        current_job.item_id,
        current_job.target_revision
      ) or state_changed;

      update public.processing_jobs
      set state = 'failed',
          lease_until = null,
          lease_token = null,
          last_error_code = 'METADATA_BUDGET_EXHAUSTED',
          updated_at = pg_catalog.clock_timestamp()
      where id = current_job.id;

      update public.items
      set metadata_state = case
            when fetched_title is not null or description is not null or body_text is not null
              then 'partial'
            else 'failed'
          end,
          extraction_meta = new_extraction_meta,
          version = version + case when state_changed then 1 else 0 end,
          updated_at = case when state_changed then pg_catalog.clock_timestamp() else updated_at end
      where owner_id = current_job.owner_id
        and id = current_job.item_id;
      continue;
    end if;

    lease_token_value := extensions.gen_random_uuid();
    update public.processing_jobs
    set state = 'running',
        attempts = attempts + 1,
        lease_until = pg_catalog.clock_timestamp() + interval '180 seconds',
        lease_token = lease_token_value,
        last_error_code = null,
        updated_at = pg_catalog.clock_timestamp()
    where id = current_job.id;

    update public.items
    set metadata_state = 'running',
        version = version + case when metadata_state is distinct from 'running' then 1 else 0 end,
        updated_at = case
          when metadata_state is distinct from 'running' then pg_catalog.clock_timestamp()
          else updated_at
        end
    where owner_id = current_job.owner_id
      and id = current_job.item_id
    returning version into expected_version_value;

    claimed_jobs := claimed_jobs || pg_catalog.jsonb_build_array(
      pg_catalog.jsonb_build_object(
        'job_id', current_job.id,
        'lease_token', lease_token_value,
        'owner_id', current_job.owner_id,
        'target_revision', current_job.target_revision,
        'expected_version', expected_version_value,
        'budget_reserved', true,
        'item', private.library_item_json(
          current_job.owner_id,
          current_job.item_id,
          true
        )
      )
    );
  end loop;

  return pg_catalog.jsonb_build_object('jobs', claimed_jobs);
end;
$$;

create or replace function public.library_retry_metadata(
  p_owner_id uuid,
  p_request_id uuid,
  p_item_id uuid,
  p_body jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = ''
as $$
declare
  method_path_value text;
  request_hash_value text;
  previous_request public.api_requests%rowtype;
  current_item public.items%rowtype;
  expected_version_value integer;
  current_job_id uuid;
  current_job_state text;
  manual_window timestamptz;
  manual_operation text;
  manual_count integer;
  new_extraction_meta jsonb;
  flags_changed boolean;
begin
  if p_item_id is null then
    raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
  end if;
  if p_request_id is null then
    raise exception using errcode = 'P0001', message = 'INVALID_REQUEST_ID';
  end if;

  -- Serializes duplicate deliveries and matches the lock order of account deletion.
  perform private.lock_library_owner(p_owner_id);

  method_path_value := 'POST /items/' || p_item_id::text || '/retry-metadata';
  request_hash_value := pg_catalog.encode(
    extensions.digest(
      pg_catalog.convert_to(
        method_path_value || pg_catalog.chr(10) || coalesce(p_body::text, 'null'),
        'UTF8'
      ),
      'sha256'
    ),
    'hex'
  );

  select request.*
  into previous_request
  from public.api_requests as request
  where request.owner_id = p_owner_id
    and request.request_id = p_request_id
  for update;

  if found then
    if previous_request.method_path <> method_path_value
      or previous_request.request_hash <> request_hash_value then
      raise exception using errcode = 'P0001', message = 'IDEMPOTENCY_MISMATCH';
    end if;

    select item.*
    into current_item
    from public.items as item
    where item.owner_id = p_owner_id
      and item.id = (previous_request.response_body ->> 'item_id')::uuid
    for update;

    if not found then
      raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
    end if;
    if current_item.deleted_at is not null then
      raise exception using errcode = 'P0001', message = 'ITEM_DELETED';
    end if;

    if previous_request.response_code = 409 then
      return pg_catalog.jsonb_build_object(
        'http_status', 409,
        'error_code', 'VERSION_CONFLICT'
      );
    end if;

    return pg_catalog.jsonb_build_object(
      'http_status', 202,
      'job_id', previous_request.response_body ->> 'job_id'
    );
  end if;

  if p_body is null
    or pg_catalog.jsonb_typeof(p_body) <> 'object'
    or not private.jsonb_has_exact_keys(p_body, array['expected_version']::text[])
    or pg_catalog.jsonb_typeof(p_body -> 'expected_version') <> 'number'
    or p_body ->> 'expected_version' !~ '^[1-9][0-9]*$'
    or pg_catalog.char_length(p_body ->> 'expected_version') > 10
    or (p_body ->> 'expected_version')::numeric > 2147483647 then
    raise exception using errcode = 'P0001', message = 'INVALID_BODY';
  end if;
  expected_version_value := (p_body ->> 'expected_version')::integer;

  select item.*
  into current_item
  from public.items as item
  where item.owner_id = p_owner_id
    and item.id = p_item_id
  for update;

  if not found then
    raise exception using errcode = 'P0001', message = 'ITEM_NOT_FOUND';
  end if;
  if current_item.deleted_at is not null then
    raise exception using errcode = 'P0001', message = 'ITEM_DELETED';
  end if;

  if expected_version_value <> current_item.version then
    insert into public.api_requests (
      owner_id,
      request_id,
      method_path,
      request_hash,
      response_code,
      response_body
    )
    values (
      p_owner_id,
      p_request_id,
      method_path_value,
      request_hash_value,
      409,
      pg_catalog.jsonb_build_object(
        'item_id', p_item_id,
        'error_code', 'VERSION_CONFLICT'
      )
    );

    return pg_catalog.jsonb_build_object(
      'http_status', 409,
      'error_code', 'VERSION_CONFLICT'
    );
  end if;

  if not private.metadata_url_allowed(current_item.original_url) then
    raise exception using errcode = 'P0001', message = 'METADATA_UNSUPPORTED';
  end if;

  manual_window := pg_catalog.date_trunc(
    'day',
    pg_catalog.clock_timestamp() at time zone 'UTC'
  ) at time zone 'UTC';
  manual_operation := 'metadata_manual:' || p_item_id::text;
  manual_count := null;
  insert into public.api_rate_buckets (
    owner_id,
    operation,
    window_start,
    request_count
  )
  values (p_owner_id, manual_operation, manual_window, 1)
  on conflict (owner_id, operation, window_start)
  do update
  set request_count = public.api_rate_buckets.request_count + 1
  where public.api_rate_buckets.request_count < 3
  returning request_count into manual_count;

  if manual_count is null then
    raise exception using errcode = 'P0001', message = 'RATE_LIMITED';
  end if;

  select job.id, job.state
  into current_job_id, current_job_state
  from public.processing_jobs as job
  where job.owner_id = p_owner_id
    and job.item_id = p_item_id
    and job.kind = 'metadata'
    and job.target_revision = current_item.text_revision
    and job.state in ('queued', 'running', 'retry')
  order by job.created_at, job.id
  limit 1;

  if current_job_id is null then
    insert into public.processing_jobs (
      owner_id,
      item_id,
      kind,
      target_revision,
      state
    )
    values (
      p_owner_id,
      p_item_id,
      'metadata',
      current_item.text_revision,
      'queued'
    )
    returning id, state into current_job_id, current_job_state;
  end if;

  new_extraction_meta := current_item.extraction_meta - 'error_code';
  flags_changed := current_item.metadata_state is distinct from
      case when current_job_state = 'running' then 'running' else 'queued' end
    or current_item.extraction_meta is distinct from new_extraction_meta;

  update public.items
  set metadata_state = case when current_job_state = 'running' then 'running' else 'queued' end,
      extraction_meta = new_extraction_meta,
      version = version + case when flags_changed then 1 else 0 end,
      updated_at = case when flags_changed then pg_catalog.clock_timestamp() else updated_at end
  where owner_id = p_owner_id
    and id = p_item_id;

  insert into public.api_requests (
    owner_id,
    request_id,
    method_path,
    request_hash,
    response_code,
    response_body
  )
  values (
    p_owner_id,
    p_request_id,
    method_path_value,
    request_hash_value,
    202,
    pg_catalog.jsonb_build_object(
      'item_id', p_item_id,
      'job_id', current_job_id,
      'http_status', 202
    )
  );

  return pg_catalog.jsonb_build_object(
    'http_status', 202,
    'job_id', current_job_id
  );
end;
$$;

revoke all on function private.clear_automatic_categories(uuid, uuid)
from public, anon, authenticated, service_role;
revoke all on function private.settle_failed_classification(uuid, uuid, integer)
from public, anon, authenticated, service_role;
revoke all on function private.settle_failed_metadata_cues(uuid, uuid, integer)
from public, anon, authenticated, service_role;
revoke all on function private.resume_item_jobs(uuid)
from public, anon, authenticated, service_role;
revoke all on function private.resume_member_jobs()
from public, anon, authenticated, service_role;

-- Items cleared of text before this fix kept their automatic categories.
delete from public.item_categories as selected
using public.categories as category,
  public.items as item,
  public.item_classification as classification,
  public.item_category_controls as controls
where category.owner_id = selected.owner_id
  and category.id = selected.category_id
  and category.kind = 'system'
  and item.owner_id = selected.owner_id
  and item.id = selected.item_id
  and item.deleted_at is null
  and classification.owner_id = selected.owner_id
  and classification.item_id = selected.item_id
  and classification.state = 'unclassified'
  and controls.owner_id = selected.owner_id
  and controls.item_id = selected.item_id
  and not controls.manual_override;

-- Category names were indexed in request order but read back in link order.
-- Owners awaiting category normalization are reindexed by that step.
with expected as (
  select
    search_record.owner_id,
    search_record.item_id,
    coalesce(
      (
        select pg_catalog.string_agg(
          category.normalized_name,
          ' '
          order by selected.created_at, selected.category_id
        )
        from public.item_categories as selected
        join public.categories as category
          on category.owner_id = selected.owner_id
          and category.id = selected.category_id
        where selected.owner_id = search_record.owner_id
          and selected.item_id = search_record.item_id
      ),
      ''
    ) as category_names
  from public.item_search as search_record
  join public.items as item
    on item.owner_id = search_record.owner_id
    and item.id = search_record.item_id
    and item.deleted_at is null
  where not exists (
    select 1
    from public.categories as category
    where category.owner_id = search_record.owner_id
      and category.normalization_version <> 1
  )
), repaired as (
  update public.item_search as search_record
  set normalized_fields = search_record.normalized_fields || pg_catalog.jsonb_build_object(
        'categories', expected.category_names
      ),
      updated_at = pg_catalog.clock_timestamp()
  from expected
  where search_record.owner_id = expected.owner_id
    and search_record.item_id = expected.item_id
    and search_record.normalized_fields ->> 'categories' is distinct from expected.category_names
  returning search_record.owner_id, search_record.item_id
)
update public.items as item
set version = item.version + 1,
    updated_at = pg_catalog.clock_timestamp()
from repaired
where item.owner_id = repaired.owner_id
  and item.id = repaired.item_id;

-- Items left processing without a job, by final failures or disabled members.
select private.resume_item_jobs(member.owner_id)
from public.beta_members as member
join public.profiles as profile
  on profile.id = member.owner_id
  and profile.state = 'active'
where member.enabled
  and member.approved_at is not null;
