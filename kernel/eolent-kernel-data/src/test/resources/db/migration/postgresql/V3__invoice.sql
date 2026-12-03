create table contract_invoice (
    id uuid primary key,
    tenant_id uuid not null,
    series varchar(100) not null,
    number varchar(50) null
);
