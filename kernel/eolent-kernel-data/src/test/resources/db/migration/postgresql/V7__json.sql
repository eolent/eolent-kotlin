create table contract_shape (
    id uuid primary key,
    tenant_id uuid not null,
    attributes jsonb,
    version bigint not null
);
