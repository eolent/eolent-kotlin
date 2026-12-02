-- Every id of both logs, with the tenant whose log has it (null: the host log). Its primary key decides which log an id
-- belongs to, also when two deliveries race: the two logs are two tables, and the key of one does not see the other.
create table eolent_audit_entry_id (
    id uuid not null primary key,
    tenant_id uuid null
);
insert into eolent_audit_entry_id (id, tenant_id) select id, tenant_id from eolent_audit_entry;
insert into eolent_audit_entry_id (id, tenant_id) select id, null from eolent_audit_host_entry;
