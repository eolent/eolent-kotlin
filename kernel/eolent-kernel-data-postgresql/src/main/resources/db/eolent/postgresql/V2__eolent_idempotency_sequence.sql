-- The keys of Idempotency-Key requests and their stored responses (hub spec/api-conventions.md section 7). The subject
-- is the caller in its tenant; the unique index is what lets only one of two concurrent requests with a key commit.
create table eolent_idempotency (
    id uuid primary key,
    subject varchar(200) not null,
    idem_key varchar(255) not null,
    request_hash varchar(64) not null,
    completed boolean not null default false,
    status integer null,
    content_type varchar(2048) null,
    location varchar(2048) null,
    etag varchar(2048) null,
    body bytea null,
    created_at timestamp(6) with time zone not null,
    expires_at timestamp(6) with time zone not null,
    constraint uq_eolent_idempotency_key unique (subject, idem_key)
);
create index ix_eolent_idempotency_expires on eolent_idempotency (expires_at);

-- The gap-free sequences of the tenants: next_value is the counter the next save takes.
create table eolent_sequence (
    tenant_id uuid not null,
    seq_key varchar(200) not null,
    start_value bigint not null,
    next_value bigint not null,
    constraint pk_eolent_sequence primary key (tenant_id, seq_key)
);
