-- The keys of Idempotency-Key requests and their stored responses (hub spec/api-conventions.md section 7). The subject
-- is the caller in its tenant; the unique index is what lets only one of two concurrent requests with a key commit.
-- utf8mb4_0900_bin: keys compare exactly, as the specification needs.
create table eolent_idempotency (
    id binary(16) not null primary key,
    subject varchar(200) not null,
    idem_key varchar(255) not null,
    request_hash varchar(64) not null,
    completed boolean not null default false,
    status int null,
    content_type varchar(2048) null,
    location varchar(2048) null,
    etag varchar(2048) null,
    body longblob null,
    created_at datetime(6) not null,
    expires_at datetime(6) not null,
    constraint uq_eolent_idempotency_key unique (subject, idem_key),
    index ix_eolent_idempotency_expires (expires_at)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

-- The gap-free sequences of the tenants: next_value is the counter the next save takes.
create table eolent_sequence (
    tenant_id binary(16) not null,
    seq_key varchar(200) not null,
    start_value bigint not null,
    next_value bigint not null,
    primary key (tenant_id, seq_key)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
