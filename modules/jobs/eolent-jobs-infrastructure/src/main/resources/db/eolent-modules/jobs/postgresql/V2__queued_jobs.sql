-- Queued jobs (hub spec/jobs.md section 9): an entry is a run with a key. Two entries of a job may be added at one instant,
-- so the unique key of occurrences also holds entry_id: the run's own id for an entry, the nil UUID for every other run.
alter table eolent_job_run add column entry_id uuid not null default '00000000-0000-0000-0000-000000000000';
alter table eolent_job_run add column entry_key varchar(200) null;
alter table eolent_job_run drop constraint uq_eolent_job_run_occurrence;
alter table eolent_job_run add constraint uq_eolent_job_run_occurrence unique (job, tenant_key, scheduled_at, entry_id);
create index ix_eolent_job_run_entries on eolent_job_run (tenant_key, status, next_attempt_at);
