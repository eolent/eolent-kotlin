create table contract_memo (
    id binary(16) primary key,
    tenant_id binary(16) not null,
    owner_user_id binary(16) null,
    title varchar(100) not null
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create table contract_folder (
    id binary(16) primary key,
    tenant_id binary(16) not null,
    department_id binary(16) null,
    title varchar(100) not null
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
