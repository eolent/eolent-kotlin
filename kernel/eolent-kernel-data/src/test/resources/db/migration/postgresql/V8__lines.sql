create table contract_order (
    id uuid primary key,
    tenant_id uuid not null,
    owner_user_id uuid null,
    title varchar(100) not null,
    etag varchar(64) not null,
    lock_version bigint not null,
    is_deleted boolean not null default false,
    deleted_at timestamp(6) with time zone null,
    deleted_by uuid null
);
create table contract_order_line (
    id uuid primary key,
    tenant_id uuid not null,
    order_id uuid not null references contract_order (id),
    position integer not null,
    title varchar(100) not null
);
create index ix_contract_order_line on contract_order_line (order_id, position);
