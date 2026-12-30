create table bookings_booking (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    item varchar(200) not null,
    note varchar(200),
    version bigint not null,
    state varchar(16) not null,
    reference varchar(64),
    supplier_number varchar(64),
    sent_at datetime(6),
    asked_at datetime(6),
    sending integer not null,
    reported_at datetime(6),
    index ix_bookings_booking_in_flight (tenant_id, state, asked_at, id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
