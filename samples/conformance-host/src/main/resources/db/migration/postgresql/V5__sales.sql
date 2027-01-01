-- The records with lines of the sample (hub spec/lines.md). The key of a line to its record has no cascade: the data
-- layer removes the lines of a record that goes for good, and a soft delete leaves them.
create table sales_order (
    id uuid primary key,
    tenant_id uuid not null,
    title varchar(200) not null,
    note varchar(2000),
    total numeric(24, 4) not null,
    etag varchar(64) not null,
    created_at timestamp(6) with time zone not null,
    updated_at timestamp(6) with time zone not null,
    lock_version bigint not null,
    serial_no bigint,
    is_deleted boolean not null default false,
    deleted_at timestamp(6) with time zone,
    deleted_by uuid
);
create index ix_sales_order_tenant on sales_order (tenant_id, created_at);
create unique index ux_sales_order_serial on sales_order (tenant_id, serial_no);
create table sales_order_line (
    id uuid primary key,
    tenant_id uuid not null,
    record_id uuid not null references sales_order (id),
    position integer not null,
    description varchar(200) not null,
    code varchar(40),
    quantity numeric(19, 4) not null,
    unit_price numeric(19, 4) not null,
    amount numeric(19, 4) not null
);
create index ix_sales_order_line_record on sales_order_line (record_id, position);
create table sales_quote (
    id uuid primary key,
    tenant_id uuid not null,
    title varchar(200) not null,
    note varchar(2000),
    total numeric(24, 4) not null,
    etag varchar(64) not null,
    created_at timestamp(6) with time zone not null,
    updated_at timestamp(6) with time zone not null,
    lock_version bigint not null
);
create index ix_sales_quote_tenant on sales_quote (tenant_id, created_at);
create table sales_quote_line (
    id uuid primary key,
    tenant_id uuid not null,
    record_id uuid not null references sales_quote (id),
    position integer not null,
    description varchar(200) not null,
    code varchar(40),
    quantity numeric(19, 4) not null,
    unit_price numeric(19, 4) not null,
    amount numeric(19, 4) not null
);
create index ix_sales_quote_line_record on sales_quote_line (record_id, position);
create table sales_visit (
    id uuid primary key,
    tenant_id uuid not null,
    title varchar(200) not null,
    note varchar(2000),
    total numeric(24, 4) not null,
    etag varchar(64) not null,
    created_at timestamp(6) with time zone not null,
    updated_at timestamp(6) with time zone not null,
    lock_version bigint not null,
    owner_user_id uuid
);
create index ix_sales_visit_tenant on sales_visit (tenant_id, created_at);
create table sales_visit_line (
    id uuid primary key,
    tenant_id uuid not null,
    record_id uuid not null references sales_visit (id),
    position integer not null,
    description varchar(200) not null,
    code varchar(40),
    quantity numeric(19, 4) not null,
    unit_price numeric(19, 4) not null,
    amount numeric(19, 4) not null
);
create index ix_sales_visit_line_record on sales_visit_line (record_id, position);
