-- Runs of every job (hub spec/jobs.md section 4). One row per run; host runs have tenant_key = the nil UUID, never NULL,
-- because two NULLs are distinct in a unique key. The unique key (job, tenant_key, scheduled_at) is the claim of an
-- occurrence: of all instances, only the one whose insert succeeds runs it.
create table eolent_job_run (
    id uuid not null primary key,
    job varchar(200) not null,
    tenant_key uuid not null,
    tenant_id uuid null,
    scheduled_at timestamptz not null,
    trigger_kind varchar(16) not null,
    started_by_type varchar(16) null,
    started_by_id uuid null,
    status varchar(16) not null,
    attempt integer not null,
    max_attempts integer not null,
    started_at timestamptz null,
    finished_at timestamptz null,
    next_attempt_at timestamptz null,
    heartbeat_at timestamptz null,
    owner_name varchar(200) null,
    error varchar(1000) null,
    traceparent varchar(512) null,
    constraint uq_eolent_job_run_occurrence unique (job, tenant_key, scheduled_at)
);
create index ix_eolent_job_run_list on eolent_job_run (tenant_key, scheduled_at, id);
create index ix_eolent_job_run_status on eolent_job_run (status, next_attempt_at);

-- The overlap lock: a row while a run of the job for that target is queued, running or waiting for a retry.
create table eolent_job_active (
    job varchar(200) not null,
    tenant_key uuid not null,
    run_id uuid not null,
    constraint pk_eolent_job_active primary key (job, tenant_key)
);

-- A job's state per target: the last occurrence decided on, when the job became known, and the paused flag.
create table eolent_job_schedule (
    job varchar(200) not null,
    tenant_key uuid not null,
    cursor_at timestamptz null,
    known_since timestamptz not null,
    paused boolean not null,
    constraint pk_eolent_job_schedule primary key (job, tenant_key)
);

-- The tenants' holiday overrides (entity Holiday, tenant-scoped).
create table eolent_job_holiday (
    id uuid not null primary key,
    tenant_id uuid not null,
    holiday_date date not null,
    calendar varchar(100) not null,
    kind varchar(8) not null,
    created_at timestamptz not null,
    constraint uq_eolent_job_holiday unique (tenant_id, calendar, holiday_date)
);
