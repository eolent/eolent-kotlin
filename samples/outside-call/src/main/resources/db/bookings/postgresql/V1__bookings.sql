create table bookings_booking (
    id uuid primary key,
    tenant_id uuid not null,
    item varchar(200) not null,
    note varchar(200),
    version bigint not null,
    state varchar(16) not null,
    reference varchar(64),
    supplier_number varchar(64),
    sent_at timestamp(6) with time zone,
    asked_at timestamp(6) with time zone,
    sending integer not null,
    reported_at timestamp(6) with time zone
);
create index ix_bookings_booking_in_flight on bookings_booking (tenant_id, state, asked_at, id);
