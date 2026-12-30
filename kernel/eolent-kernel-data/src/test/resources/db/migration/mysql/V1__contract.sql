create table contract_note (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    title varchar(200) not null,
    code varchar(50) not null,
    created_at datetime(6) not null,
    version bigint not null,
    constraint uq_contract_note_tenant_code unique (tenant_id, code),
    index ix_contract_note_tenant (tenant_id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

create table contract_label (
    id binary(16) not null primary key,
    name varchar(100) not null
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

create table contract_card (
    id binary(16) not null primary key,
    tenant_id binary(16) not null
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create table contract_card_more (
    card_id binary(16) not null primary key,
    number varchar(50) not null
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create table contract_card_tag (
    card_id binary(16) not null,
    tag varchar(50) not null
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
