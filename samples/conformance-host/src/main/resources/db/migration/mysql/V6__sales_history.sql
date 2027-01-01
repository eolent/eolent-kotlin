-- The properties the history category reads (hub spec/history.md): a sensitive one and a linked widget.
alter table sales_order add column account_number varchar(40);
alter table sales_order add column widget_id binary(16);
alter table sales_quote add column account_number varchar(40);
alter table sales_quote add column widget_id binary(16);
alter table sales_visit add column account_number varchar(40);
alter table sales_visit add column widget_id binary(16);
