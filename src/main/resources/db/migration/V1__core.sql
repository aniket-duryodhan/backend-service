-- Every key starts with tenant_id, so one tenant's rows can never match another's.
create table ingest_run (
  id uuid primary key, tenant_id text not null, source text not null, status text not null,
  received int not null default 0, accepted int not null default 0, duplicates int not null default 0,
  rejected int not null default 0, members_changed int not null default 0,
  error_code text, request_id text, started_at timestamptz not null, finished_at timestamptz not null
);
create index ingest_run_recent on ingest_run (tenant_id, finished_at desc);

-- Append-only source of truth. The content hash makes a resend a no-op.
create table member_event (
  seq bigserial unique, tenant_id text not null, member_id text not null, content_hash text not null,
  event_at timestamptz, snapshot_date date, payload jsonb not null, run_id uuid not null,
  first_seen_at timestamptz not null default now(),
  primary key (tenant_id, member_id, content_hash)
);
create table claim_event (
  tenant_id text not null, member_id text not null, content_hash text not null,
  code text not null, service_date date not null, received_date date, closes_gap boolean not null,
  run_id uuid not null, first_seen_at timestamptz not null default now(),
  primary key (tenant_id, member_id, content_hash)
);
create table data_issue (
  tenant_id text not null, member_id text not null, content_hash text not null, issue_code text not null,
  primary key (tenant_id, member_id, content_hash, issue_code)
);

-- Derived from the events above; can be rebuilt at any time.
create table golden_member (
  tenant_id text not null, member_id text not null,
  first_name text, last_name text, sex text, birth_year int, preferred_language text,
  phone text, phone_status text not null, feed_care_manager text, care_manager text,
  risk_level text, risk_rank int not null, open_gaps text[] not null, gap_count int not null,
  gaps_closed_by_claim text[] not null, last_contact_at timestamptz, last_contact_outcome text,
  phone_ok boolean, sms_ok boolean, enrollment_status text, block_reasons text[] not null,
  callable boolean not null, snapshot_date date, version int not null, updated_at timestamptz not null,
  primary key (tenant_id, member_id)
);
create index golden_worklist on golden_member
  (tenant_id, care_manager, gap_count desc, risk_rank desc, last_contact_at asc nulls first, member_id)
  where callable and gap_count > 0;
create index golden_name on golden_member (tenant_id, lower(last_name) text_pattern_ops, member_id);
create index golden_panel on golden_member (tenant_id, care_manager, member_id);
create index golden_feed_panel on golden_member (tenant_id, feed_care_manager);

create table merge_audit (
  id bigserial primary key, tenant_id text not null, member_id text not null, version int not null,
  changed_fields text[] not null, cause text not null, request_id text, at timestamptz not null default now()
);
create index merge_audit_member on merge_audit (tenant_id, member_id, version);

-- Rejected rows. A resent bad row is the same dead letter, not a second one.
create table dead_letter (
  id uuid primary key, tenant_id text not null, source text not null, content_hash text not null,
  row_index int not null, reason_code text not null, payload jsonb, snapshot_date date,
  status text not null default 'OPEN', attempts int not null default 1,
  created_at timestamptz not null default now(), updated_at timestamptz not null default now(),
  unique (tenant_id, source, content_hash)
);

-- A sticky flag is lifted only for events a reviewer has seen (seq <= covers_seq).
create table compliance_review (
  id bigserial primary key, tenant_id text not null, member_id text not null, flag text not null,
  reviewer text not null, reason text not null, covers_seq bigint not null, reviewed_at timestamptz not null default now()
);
create index compliance_review_member on compliance_review (tenant_id, member_id);

-- Leave cover: the panel is split between the people in cover_by.
create table panel_cover (
  tenant_id text not null, care_manager text not null, cover_by text[] not null,
  updated_at timestamptz not null default now(), primary key (tenant_id, care_manager)
);
