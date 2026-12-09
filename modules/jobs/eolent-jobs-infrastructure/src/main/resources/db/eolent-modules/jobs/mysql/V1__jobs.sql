-- MySQL: UUIDs as BINARY(16), instants as DATETIME(6) in UTC, text compared byte by byte (utf8mb4_0900_bin).
-- Runs of every job (hub spec/jobs.md section 4). One row per run; host runs have tenant_key = the nil UUID, never NULL,
-- because two NULLs are distinct in a unique key. The unique key (job, tenant_key, scheduled_at) is the claim of an
-- occurrence: of all instances, only the one whose insert succeeds runs it.
create table eolent_job_run (
    id binary(16) not null primary key,
    job varchar(200) not null,
    tenant_key binary(16) not null,
    tenant_id binary(16) null,
    scheduled_at datetime(6) not null,
    trigger_kind varchar(16) not null,
    started_by_type varchar(16) null,
    started_by_id binary(16) null,
    status varchar(16) not null,
    attempt integer not null,
    max_attempts integer not null,
    started_at datetime(6) null,
    finished_at datetime(6) null,
    next_attempt_at datetime(6) null,
    heartbeat_at datetime(6) null,
    owner_name varchar(200) null,
    error varchar(1000) null,
    traceparent varchar(512) null,
    constraint uq_eolent_job_run_occurrence unique (job, tenant_key, scheduled_at)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_eolent_job_run_list on eolent_job_run (tenant_key, scheduled_at, id);
create index ix_eolent_job_run_status on eolent_job_run (status, next_attempt_at);

-- The overlap lock: a row while a run of the job for that target is queued, running or waiting for a retry.
create table eolent_job_active (
    job varchar(200) not null,
    tenant_key binary(16) not null,
    run_id binary(16) not null,
    constraint pk_eolent_job_active primary key (job, tenant_key)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

-- A job's state per target: the last occurrence decided on, when the job became known, and the paused flag.
create table eolent_job_schedule (
    job varchar(200) not null,
    tenant_key binary(16) not null,
    cursor_at datetime(6) null,
    known_since datetime(6) not null,
    paused boolean not null,
    constraint pk_eolent_job_schedule primary key (job, tenant_key)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

-- The tenants' holiday overrides (entity Holiday, tenant-scoped).
create table eolent_job_holiday (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    holiday_date date not null,
    calendar varchar(100) not null,
    kind varchar(8) not null,
    created_at datetime(6) not null,
    constraint uq_eolent_job_holiday unique (tenant_id, calendar, holiday_date)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
