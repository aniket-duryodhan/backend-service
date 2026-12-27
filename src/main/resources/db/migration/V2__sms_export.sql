-- What the vendor sees instead of our member ID. Stable, so replies to any past file still match.
create table sms_export_ref (
  tenant_id text not null, member_id text not null, ref uuid not null, first_exported_at timestamptz not null default now(),
  primary key (tenant_id, member_id), unique (tenant_id, ref)
);

-- One line per run: who, when, how many, and why the rest were left out. Counts only.
create table sms_export_run (
  id uuid primary key, tenant_id text not null, requested_by text not null, caller_role text not null, dry_run boolean not null,
  row_count int not null, withdrawn_count int not null, excluded jsonb not null, request_id text, at timestamptz not null default now()
);
create index sms_export_run_recent on sms_export_run (tenant_id, at desc);
create index golden_phone on golden_member (tenant_id, phone);
