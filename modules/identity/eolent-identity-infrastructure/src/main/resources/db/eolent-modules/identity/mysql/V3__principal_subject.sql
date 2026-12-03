-- The person behind a token: one principal per issuer and subject in a tenant. Invited users have neither yet.
alter table eolent_identity_principal add constraint uq_eolent_identity_principal_subject unique (tenant_id, issuer, subject);
