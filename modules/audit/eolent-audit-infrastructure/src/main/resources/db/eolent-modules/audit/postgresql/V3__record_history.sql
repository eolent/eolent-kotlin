-- The record a line belongs to (hub spec/lines.md section 8), and the indexes a record's history is read by (hub
-- spec/history.md): its own entries and those of its lines. The host log takes the same columns, as it takes the same entries.
alter table eolent_audit_entry add column parent_type varchar(200) null;
alter table eolent_audit_entry add column parent_id varchar(200) null;
alter table eolent_audit_host_entry add column parent_type varchar(200) null;
alter table eolent_audit_host_entry add column parent_id varchar(200) null;
create index ix_eolent_audit_entry_resource on eolent_audit_entry (tenant_id, resource_type, resource_id, occurred_at);
create index ix_eolent_audit_entry_parent on eolent_audit_entry (tenant_id, parent_type, parent_id, occurred_at);
