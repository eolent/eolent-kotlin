create table deal (
    id uuid primary key,
    tenant_id uuid not null,
    name varchar(200) not null,
    amount numeric(18, 2) not null,
    discount numeric(5, 2) not null,
    state varchar(10) not null,
    etag varchar(64) not null,
    created_at timestamp(6) with time zone not null,
    updated_at timestamp(6) with time zone not null
);
create index ix_deal_name on deal (tenant_id, name);
