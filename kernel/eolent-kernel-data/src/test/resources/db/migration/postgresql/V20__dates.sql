create table contract_date (
    id uuid primary key,
    tenant_id uuid not null,
    day date null,
    moment timestamp(6) with time zone null
);
