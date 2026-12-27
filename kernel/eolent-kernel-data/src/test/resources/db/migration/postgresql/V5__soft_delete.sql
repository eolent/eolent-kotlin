create table contract_doc (
    id uuid primary key,
    tenant_id uuid not null,
    code varchar(50) not null,
    title varchar(100) not null,
    version bigint not null,
    is_deleted boolean not null default false,
    deleted_at timestamp(6) with time zone null,
    deleted_by uuid null,
    constraint uq_contract_doc_tenant_code unique (tenant_id, code)
);
create index ix_contract_doc_deleted on contract_doc (tenant_id, is_deleted, deleted_at);
create table contract_parcel (
    id uuid primary key,
    tenant_id uuid not null,
    owner_user_id uuid null,
    title varchar(100) not null,
    is_deleted boolean not null default false,
    deleted_at timestamp(6) with time zone null,
    deleted_by uuid null
);
