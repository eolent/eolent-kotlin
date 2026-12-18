create table contract_memo (
    id uuid primary key,
    tenant_id uuid not null,
    owner_user_id uuid null,
    title varchar(100) not null
);
create table contract_folder (
    id uuid primary key,
    tenant_id uuid not null,
    department_id uuid null,
    title varchar(100) not null
);
