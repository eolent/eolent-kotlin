-- The record an erasure left behind, so that an issued document of an erased party can still be loaded (hub spec/load.md section 9.3).
alter table eolent_load_tombstone add column record_id binary(16) null;
