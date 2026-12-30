create table contract_order (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    owner_user_id binary(16) null,
    title varchar(100) not null,
    etag varchar(64) not null,
    lock_version bigint not null,
    is_deleted bit(1) not null default b'0',
    deleted_at datetime(6) null,
    deleted_by binary(16) null
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create table contract_order_line (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    order_id binary(16) not null,
    position int not null,
    title varchar(100) not null,
    index ix_contract_order_line (order_id, position),
    constraint fk_contract_order_line foreign key (order_id) references contract_order (id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
