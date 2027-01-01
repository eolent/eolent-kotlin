-- The records with lines of the sample (hub spec/lines.md). The key of a line to its record has no cascade: the data
-- layer removes the lines of a record that goes for good, and a soft delete leaves them.
create table sales_order (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    title varchar(200) not null,
    note varchar(2000),
    total decimal(24, 4) not null,
    etag varchar(64) not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    lock_version bigint not null,
    serial_no bigint,
    is_deleted bit(1) not null default b'0',
    deleted_at datetime(6),
    deleted_by binary(16),
    index ix_sales_order_tenant (tenant_id, created_at),
    unique index ux_sales_order_serial (tenant_id, serial_no)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create table sales_order_line (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    record_id binary(16) not null,
    position int not null,
    description varchar(200) not null,
    code varchar(40),
    quantity decimal(19, 4) not null,
    unit_price decimal(19, 4) not null,
    amount decimal(19, 4) not null,
    index ix_sales_order_line_record (record_id, position),
    constraint fk_sales_order_line_record foreign key (record_id) references sales_order (id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create table sales_quote (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    title varchar(200) not null,
    note varchar(2000),
    total decimal(24, 4) not null,
    etag varchar(64) not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    lock_version bigint not null,
    index ix_sales_quote_tenant (tenant_id, created_at)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create table sales_quote_line (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    record_id binary(16) not null,
    position int not null,
    description varchar(200) not null,
    code varchar(40),
    quantity decimal(19, 4) not null,
    unit_price decimal(19, 4) not null,
    amount decimal(19, 4) not null,
    index ix_sales_quote_line_record (record_id, position),
    constraint fk_sales_quote_line_record foreign key (record_id) references sales_quote (id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create table sales_visit (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    title varchar(200) not null,
    note varchar(2000),
    total decimal(24, 4) not null,
    etag varchar(64) not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    lock_version bigint not null,
    owner_user_id binary(16),
    index ix_sales_visit_tenant (tenant_id, created_at)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create table sales_visit_line (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    record_id binary(16) not null,
    position int not null,
    description varchar(200) not null,
    code varchar(40),
    quantity decimal(19, 4) not null,
    unit_price decimal(19, 4) not null,
    amount decimal(19, 4) not null,
    index ix_sales_visit_line_record (record_id, position),
    constraint fk_sales_visit_line_record foreign key (record_id) references sales_visit (id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
