create table contract_doc (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    code varchar(50) not null,
    title varchar(100) not null,
    version bigint not null,
    is_deleted bit(1) not null default b'0',
    deleted_at datetime(6) null,
    deleted_by binary(16) null,
    constraint uq_contract_doc_tenant_code unique (tenant_id, code),
    index ix_contract_doc_deleted (tenant_id, is_deleted, deleted_at)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create table contract_parcel (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    owner_user_id binary(16) null,
    title varchar(100) not null,
    is_deleted bit(1) not null default b'0',
    deleted_at datetime(6) null,
    deleted_by binary(16) null
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
