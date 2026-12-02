create table contract_counter (
    id uuid primary key,
    tenant_id uuid not null,
    hits integer not null
);
