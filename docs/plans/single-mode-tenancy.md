# Plan: single-mode tenancy (hub ADR 0017)

Status: accepted 2026-12-08; the maintainer decided questions 1 to 5 as recommended and question 6 by waiting for `add_job` from step I4, so K-S0 follows I4. K-S1 does not depend on the hub pin and may land before K-S0. It brings the deployment modes of hub [ADR 0017](https://github.com/eolent/eolent/blob/main/docs/adr/0017-single-and-multi-tenant-deployments.md), section 2a of the hub's `spec/tenancy.md`, the `tenancy` of the access endpoint (`spec/permissions.md` section 4) and optional module dependencies (hub [ADR 0023](https://github.com/eolent/eolent/blob/main/docs/adr/0023-optional-module-dependencies.md)) to this repository. eolent-dotnet did the same in its `docs/plans/single-mode-tenancy.md` and in eolent/eolent-dotnet#230 (kernel), #235 (identity), #236 (template) and #238 (conformance); this plan follows its decisions where the specification leaves a choice, and says where this stack differs. Bound-tenant entities (ADR 0017 section 2) and imported entities (ADR 0018) are not part of it.

## Why

Most applications built on Eolent hold one company's data, and today each of them pays for multi-tenancy:

- every access token must carry `tenant_id`, so the identity provider needs a claim mapping whose id equals the tenant the application created (`eolent.tenants.seed`);
- there are two kinds of callers: host operators (their roles, permissions, `eolent.identity.bootstrap.host-operators`, their screens) and tenant users, and the tenants module is installed although there will never be a second tenant;
- the only one-tenant option, `eolent.tenancy.fixed-tenant-id` ([configuration](../configuration.md)), only spares host principals the tenant header; it removes nothing else.

A `single` deployment has one built-in tenant, no tenant resolution and no host principals. A token without `tenant_id` belongs to a user of the built-in tenant. The data layer does not change: tenant-scoped tables keep their tenant column, filled with the built-in tenant, so the same module code and the same migrations serve both modes, and the deployment can later become `multi`. The hub removes the fixed tenant once both stacks support `single`; this plan is the Kotlin half of that.

## What the code does today

- **Options.** `TenancyOptions` (`kernel/eolent-kernel`, `kernel/tenancy/Tenancy.kt`) has `baseDomain`, `reservedLabels` and `fixedTenantId`. `EolentProperties.Tenancy` (`kernel/eolent-kernel-web`) binds `eolent.tenancy.*`, and `EolentSecurityAutoConfiguration.eolentTenancyOptions` copies it.
- **Resolution.** `TenantResolver.resolve` (pure logic) reads `TenantSignals`: a tenant principal is an authenticated caller with a token tenant, a host principal one without. The fixed tenant is a fallback for callers that are not tenant principals. `EolentRequestFilter` / `RequestChecks` feed it and answer its errors.
- **Callers.** `EolentClaims.callerOf` (`web/security/Authentication.kt`) decides the kind: `tenant_id` makes a user (or an agent with `on_behalf_of`), its absence with no `principal_type` makes `PrincipalKind.HOST`. `Caller` requires a tenant for a user or an agent and none for a host principal. Before `callerOf`, a `TokenClaimsMapping` (the identity module's sign-in, or `UNCHANGED` for own tokens) turns the provider's claims into the kernel's.
- **Directory.** `TenantDirectory` comes from the tenants module; without it the kernel uses an empty one (`NO_TENANTS`), so nothing resolves.
- **Host-only operations.** The tenants module's operations and identity's host operations (`HostControllers`, `IdentityHostConfiguration`) are `x-eolent-tenancy: none` with a host permission. `EolentOpenApi` describes every operation of the manifests, served at `/openapi/v1.json` and written by `--eolent.openapi.export=<file>`.
- **The access endpoint.** `GET /api/v1/me/access` is the identity module's (`AccessController`, `identityMeAccessGet`) and returns `tenantId`, `tenantName`, `permissions` and `features`, not yet `tenancy`.
- **Identity and tenants.** The identity manifest lists `tenants` as a dependency, and every dependency is required. Identity creates a new tenant's administrator role and first administrator on `tenants.tenant.created`, and its sign-in looks the token's tenant up and takes a token without a tenant claim to a host operator.
- **The template.** `eolent new` writes one kind of application: the tenants module (`libs.eolent.tenants`), `eolent.tenants.seed` in the dev and local-idp profiles, and in `deploy/.env.example` the first tenant with its administrator and the first host operator.
- **The hub pin.** When this plan was written `hub-ref.txt` was `e60f598`. The single-mode conformance category (eolent/eolent#105), ADR 0023 with `optional` in `spec/module.schema.json` and in `spec/examples/identity.module.json`, and `new_application.tenancy` in `spec/tooling/tools.v1.json` (eolent/eolent#115, `3541f4d`) all came later. The **hub copies** job requires the copies of those files to match the pin, so the pin has to move before K-S2 and K-S3 can change them.

## Design

### 1. Mode and built-in tenant (kernel)

- `TenancyOptions` gains `mode` (`TenancyMode.SINGLE` or `TenancyMode.MULTI`), `builtInTenantId: UUID?` and `builtInTenantName: String?`; `EolentProperties.Tenancy` binds them as `eolent.tenancy.mode` (`single` or `multi`, the contract's names), `eolent.tenancy.built-in-tenant-id` and `eolent.tenancy.built-in-tenant-name`. A value that is not one of the two modes, or an id that is empty or not a UUID, fails start-up with a message that names the key; it never becomes a nil tenant.
- The kernel's default is `multi`, so a host that configures no mode keeps working unchanged. `eolent new` writes `single` for new applications (section 4). ADR 0017 makes `single` the default of a *new application*, which the generator decides; a silent change of mode in an upgraded host would turn its host operators into tenant users. eolent-dotnet decided the same.
- **Start-up checks**, each a clear error before any request is served:
  - `single` requires `built-in-tenant-id`, not the nil UUID, and refuses `fixed-tenant-id`, `base-domain`, `reserved-labels` and an installed tenants module (a manifest named `tenants` in the `ModuleSet`);
  - `multi` refuses `built-in-tenant-id` and `built-in-tenant-name`.
- **Directory.** In `single` the kernel provides `BuiltInTenantDirectory`, a `TenantDirectory` with exactly one tenant: the built-in id, `ACTIVE`, the configured name and the slug `default` (it never selects the tenant, because a single deployment reads no host names). There is no table and no tenants module, and the tenant cannot be suspended.
- **`TenancyMode` for code without a request.** The kernel exposes the mode and the built-in tenant as a bean (the `TenancyOptions` already is one), so jobs, event handlers, seeds and migrations that run outside a request can enter the built-in tenant with `TenantContext.run` without reading properties. Event handlers already take the tenant from the event, which carries the built-in one.

### 2. Resolution and callers (kernel)

The decision "no `tenant_id` means a host principal" is made in two places of this stack, and both read the mode:

- **`EolentClaims.callerOf`** takes the options. In `single`, a token with no `tenant_id` is a user of the built-in tenant (or an agent of it, which still needs `on_behalf_of`, exactly as in `multi`); a `tenant_id` that names another tenant, or is not a UUID, gives no caller, so the request is `401 Eolent.Unauthenticated`; `PrincipalKind.HOST` never comes out. Only a claim that is absent from the token means the built-in tenant: a `tenant_id` that is present with any other value than the built-in tenant's UUID (null, an empty string, a number, another UUID) gives no caller, as "present means present" already holds in `multi`. `principal_type` keeps its rule: `user`, `agent` or absent, and any other value (`host` included) gives no caller in both modes, so a host-typed token from a shared issuer is `401`; K-S1 tests both. In `single`, `principal_type` `user` with no `tenant_id` is a user of the built-in tenant, like a token with neither claim (in `multi` it stays refused, since there it would otherwise be read as nothing but a host principal); K-S1 tests it too. `JwtBearerAuthenticator` passes the options through; a `TokenClaimsMapping` sees the claims as before.
- **`TenantResolver`** gets a `single` branch that returns the built-in tenant for every `tenantScoped` operation and no tenant for a `none` operation, before anything else: `X-Eolent-Tenant` is ignored whatever its value (also one that is not a UUID), the host name is not read, `canSwitchTenants` is never asked. `Eolent.TenantRequired`, `TenantNotFound`, `TenantMismatch` and `TenantSuspended` cannot occur. `TenantSignals` carries the mode so `isHostPrincipal` is false in `single`.
- `RequestChecks` (the switch audit, the denial audit's named tenant) needs no change beyond these: with no host principal nothing switches.
- Not in a `TokenClaimsMapping`: adding a `tenant_id` there would make the rule depend on whether identity is installed. Reading the mode in the kernel holds for hosts with identity and without it (the conformance sample's own tokens, `UNCHANGED`).

### 3. Host-only operations (kernel)

An operation is host-only when its `x-eolent-tenancy` is `none` and the permission it requires has `scope` `host` (hub `spec/tenancy.md` section 3, `spec/permissions.md`). In `single` it is "not offered" in the hub's sense: no request succeeds and the OpenAPI description leaves it out, while its route stays mapped:

- `RequestChecks` answers such an operation `404 Eolent.NotFound` once the caller is known and before its permission check or anything of the operation runs. A tenant principal gets `404`, not `403`, so it learns nothing about operations that do not exist here; a request without a valid token still gets `401` from authentication first, as for every operation that needs a caller.
- `EolentOpenApi` leaves them out of the description, served and exported (`--eolent.openapi.export`), so the CI comparison of the two stays meaningful in both modes. The handlers stay mapped, so `eolentOperationCheck` still matches every manifest's `operations`, and no module needs to change for this, modules made by `eolent module add` included.

### 4. The access endpoint

`identityMeAccessGet` gains `tenancy`, `single` or `multi`, read from `TenancyOptions`. It lives in the identity module in this stack (`AccessController`), so this is a one-line identity change that ships with K-S1. The suite checks `tenancy` in every deployment from the new hub pin on, so the field must be there before K-S0 moves the pin: with K-S1 first (the expected order, since K-S0 waits for I4) nothing more is needed; if K-S0 lands first, it adds the field as a constant `multi` and K-S1 makes it read the mode. eolent-react's kit reads it to hide the tenant picker and the host screens; `tools/platform-openapi` compares the response shape with `platform.v1.json` at `react-ref.txt`, so the kit's description must have `tenancy` before the comparison passes (if it does not yet, the field waits in `pending.txt` with a note).

### 5. Identity without the tenants module (hub ADR 0023)

- **Optional dependencies (kernel).** `ManifestDependency` gains `optional` (default `false`), the schema copy gets it at the moved pin, and the module checks let an optional dependency be missing; when it is installed its `versionRange` is checked and the order follows it as for a required one, and a cycle through an optional edge is still a cycle.
- **Identity's manifest** marks `tenants` optional, as the hub's example manifest does. Its code resolves the tenants module's services only when present; its `tenants.tenant.created` subscriber stays registered (the event never comes in `single`).
- **Sign-in.** In `single` identity's `TokenClaimsMapping` treats a token with no tenant claim as a user of the built-in tenant: the bound subject, else the invitation of the verified address, else auto-provisioning when `eolent.identity.sign-in.auto-provision` is on; a disabled user is refused, as today. It never takes the host-operator path, and a token whose tenant claim names another tenant is refused.
- **No host side.** In `single`, `eolent.identity.bootstrap.host-operators` and `eolent.identity.host-seed` are refused at start-up; the host operations are not offered (section 3), and the deployment keeps no host administrator.
- **The built-in tenant's administrator role** is ensured at start-up with the same idempotent code the `tenants.tenant.created` subscriber uses in `multi`, because that event never comes.
- **The first administrators.** A new setting, `eolent.identity.bootstrap.tenant-administrators` (a list of e-mail addresses), invites them to the built-in tenant's administrator role at start-up, exempt from the grantor rule as hub ADR 0011 exempts the first administrator of a tenant a host operator creates. An address is invited once: an address that already has an invitation or a user is left alone, and nobody is granted the role again on a later start (an administrator who was demoted or disabled stays so). It is refused in `multi`, where the tenants seed's `administrator-email` and the host operators do this job. The invitations run after every start-up check of the kernel and of identity has passed (an application context that fails to start invites nobody), each in its own unit of work, so a refused configuration leaves no invitation behind.
- **The development seed** `eolent.identity.seed`: see question 2.

### 6. The template, the CLI and MCP

- **`eolent new --tenancy single|multi`, default `single`.** There is no template rename in this stack: `eolent new` has one template.
  - `single` adds no `eolent-tenants` dependency and writes `eolent.tenancy.mode=single`, a `built-in-tenant-id` generated when the application is created (a fresh UUID, never the nil UUID; the dev profile's tenant id today becomes it) and `built-in-tenant-name` (the application's name). No `eolent.tenants.seed`; `eolent.identity.bootstrap.tenant-administrators` from `deploy/.env` replaces the first tenant and the first host operator.
  - `multi` is today's application.
  - `eolent.json` records the mode, so later commands (`module add`, `web add`) know it.
- **Sign-in.** The dev profile's own tokens (the DEV TOKEN of the generated host) are issued without `tenant_id` in `single` (question 3). With an external identity provider, the reference provider needs no `tenant_id` claim mapping in `single`; `tools/cli/check-reference-idp.sh` runs per mode.
- **The deployment kit.** `deploy/.env.example`, `DEPLOYMENT.md`, the restore drill (no tenants table in `single`) and the backup follow the mode; `tools/cli/check-deployment-kit.sh` runs on a `single` application.
- **Documentation.** The generated `AGENTS.md`, `README.md`, `llms.txt`, `DEPLOYMENT.md` and this repository's `docs/getting-started.md` describe `single` first and `multi` as the option for a SaaS product, with a section "The deployment mode".
- **MCP.** `new_application` gets the `tenancy` input of hub `tools.v1.json` and passes `--tenancy` through; `ToolSpecs` and the copy in `src/test/resources/hub-spec` move with the pin.
- **The web project.** `eolent web add` and `--ui` write nothing tenant-specific in `single`; the kit hides the tenant picker from `tenancy`.

### 7. From single to multi

The start-up checks refuse the tenants module in `single`, so there is no state between the modes. The switch is one change of configuration and one restart:

1. Add the `tenant_id` claim mapping at the identity provider for the built-in tenant's users. After the switch a token without the claim is a host token again, so this comes first and the documentation says so prominently.
2. Stop the application; in one change add `eolent-tenants`, set `eolent.tenancy.mode=multi`, remove `built-in-tenant-id`, `built-in-tenant-name` and `eolent.identity.bootstrap.tenant-administrators`, and give `eolent.tenants.seed` the built-in tenant's id, a slug and its name, with no `administrator-email`.
3. Apply the tenants module's migrations and start. The seed inserts the built-in tenant as an ordinary tenant with the same id; identity's `tenants.tenant.created` subscriber only ensures the administrator role, which exists, and invites nobody. Users, roles and pending invitations stay as they are.
4. Register host operators (`eolent.identity.bootstrap.host-operators`).

Tenant-scoped data needs no migration: it already carries the built-in tenant's id. An integration test writes data in `single`, switches and reads it in `multi`, on PostgreSQL and MySQL. `multi` to `single` is not supported (ADR 0017).

### 8. The fixed tenant

`eolent.tenancy.fixed-tenant-id` and `TenancyOptions.fixedTenantId` are `@Deprecated` with a pointer to `eolent.tenancy.mode=single`, the kernel logs a warning at start-up when it is set, and `docs/configuration.md` and `docs/stability.md` say so. It keeps working in `multi` until the hub removes it from the contract.

## Conformance

- **The sample host** (`samples/conformance-host`) gets a profile `single`: `eolent.tenancy.mode=single`, the built-in tenant `6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10` (the hub's `example-single.json` tenant `a`), no tenants module, identity's seed for the built-in tenant only, and `EOLENT_SAMPLE_TOKENS_FILE` writing `EOLENT_TOKEN_TENANT_A`, `EOLENT_TOKEN_TENANT_A_LIMITED`, `EOLENT_TOKEN_NO_TENANT_CLAIM` and `EOLENT_TOKEN_OTHER_TENANT_CLAIM`. Its fixtures, `samples/conformance-host/conformance-fixtures-single.json`, have `deployment.tenancy: single` and `hostOnlyPaths`.
- **CI.** The **conformance (sample, <database>)** job runs the suite a second time with the `single` profile, and **conformance (generated application, <database>)** generates a `single` application (the default) next to the `multi` one (question 4). Every run has `EOLENT_REQUIRE_ALL_PRINCIPALS=1`, so a missing token fails instead of skipping.

## Pull requests

Each is a separate PR that cites this plan, in this order:

| # | Content | Done when |
|---|---|---|
| K-S0 | `hub-ref.txt` to a hub commit with the single-mode category, ADR 0023 and `new_application.tenancy` (`3541f4d` or later), with the copies that must match it: `module.schema.json` (`optional`), the example manifests (identity's optional `tenants`, a changed `jobs`, a new `settings`) and `tools.v1.json`. Two things come with the move. The single-mode category's first test runs in every deployment and needs `tenancy` from `identityMeAccessGet`, so the field must exist when the pin moves: K-S1 adds it, and if K-S0 lands before K-S1, K-S0 adds it as a constant `"multi"` (section 4). `tools.v1.json` at that commit also has `add_job` (hub #111), which this stack has no command for, and `McpServerTest` requires the served tools to equal the hub's, so K-S0 waits for step I4, which builds `add_job` (question 6). `new_application` declares the `tenancy` input from K-S0 on, as its schema requires; until K-S3 it makes a `multi` application when the input is absent or `multi` and refuses `single` with a message that says the mode is not built yet, as eolent-dotnet did between its S3 and S4. The other new categories (jobs, secret settings, webhooks, incoming webhooks, bound tenant) skip unless claimed, and the sample claims none of them | CI green at the new pin, multi only |
| K-S1 | Kernel: options and binding, start-up checks, `BuiltInTenantDirectory`, the `single` branch of `TenantResolver`, `TenantSignals` and `EolentClaims.callerOf`, host-only operations neither served nor described, `tenancy` in `identityMeAccessGet`, the fixed tenant deprecated | unit tests for every rule of hub `spec/tenancy.md` section 2a and a web test of a `single` host without the tenants module; existing tests unchanged in `multi` |
| K-S2 | Optional dependencies in the kernel; identity in `single`: the optional `tenants` dependency, sign-in without the operator path, the host settings refused, the built-in administrator role, `eolent.identity.bootstrap.tenant-administrators` | API tests of a `single` host with identity and without tenants, on PostgreSQL and MySQL; identity starts and serves its operations without the tenants module in `multi` too (ADR 0023's consequence) |
| K-S3 | `eolent new --tenancy` (default `single`), the deployment kit, the reference provider check and the documentation per mode, MCP `new_application.tenancy`. This changes what an MCP call without `tenancy` makes, from `multi` (K-S0 to K-S3) to `single`, as `eolent new` without `--tenancy` does; the change is in the changelog and the tool passes the mode to `eolent new` explicitly in both cases | generated applications build, test and pass the deployment kit and reference provider checks in both modes |
| K-S4 | The sample's `single` profile and fixtures; the conformance jobs in both modes | CI green with every run on `EOLENT_REQUIRE_ALL_PRINCIPALS=1` |
| K-S5 | From single to multi: the procedure in the generated `DEPLOYMENT.md` and the integration test | the test reads in `multi` the data written in `single`, on both databases |

K-S0 is done: the wait for `add_job` ended with [eolent-kotlin#89](https://github.com/eolent/eolent-kotlin/pull/89), and K-S0 itself landed with [eolent-kotlin#90](https://github.com/eolent/eolent-kotlin/pull/90), which moved `hub-ref.txt` to `fcc5e35`, a hub commit after `3541f4d`. The copies came with it, `identityMeAccessGet` returns `tenancy` as the constant `multi`, and `new_application` declares `tenancy` and refuses `single` with a message that says it is not supported yet. K-S1 landed with [eolent-kotlin#105](https://github.com/eolent/eolent-kotlin/pull/105). K-S2 is identity in `single` mode (the optional dependencies were already in the kernel from K-S0); besides the two settings of section 5 it also refuses `eolent.identity.sign-in.group-roles.host-roles`, a host setting too. K-S3 is next.

Follow-ups outside this repository: the hub removes the fixed tenant once K-S1 to K-S4 have landed; eolent-react reads `tenancy` (shared with eolent-dotnet).

## Questions

Decided by the maintainer on 2026-12-08: questions 1 to 5 as recommended, question 6 otherwise (see there). Where eolent-dotnet already decided the same question, the recommendation followed its decision.

1. (Decided as recommended.) **Host-level tenant permissions in `single`.** `eolent.access.host-principals-may-hold-tenant-permissions=true` has no meaning without host principals. Refuse it at start-up in `single`, or ignore it? Recommendation: refuse, like the other settings that do not fit the mode.
2. (Decided as recommended.) **The identity seed in `single`.** `eolent.identity.seed` (development only) requires `tenant-id` on every entry today. In `single`, let `tenant-id` be left out (meaning the built-in tenant) and refuse an entry whose `tenant-id` is another tenant? Recommendation: yes; an entry with another tenant is a mistake that would otherwise create users nobody can sign in as.
3. (Decided as recommended.) **Own tokens in `single`.** The dev profile's DEV TOKEN and the sample's own tokens: issued without `tenant_id`? Recommendation: yes, as eolent-dotnet decided for `--auth own`. The claim carries nothing in `single`, and leaving it out makes a later switch to an external provider simple. The sample still issues `otherTenantClaim` for the suite.
4. (Decided as recommended.) **The CI matrix.** Generating and testing an application costs most of a CI job. Run the generated-application conformance in `single` on both databases and in `multi` on one, or both modes on both? Recommendation: `single` on PostgreSQL and MySQL (it is the default of `eolent new`), `multi` on PostgreSQL only; the sample keeps both modes on both databases.
5. (Decided as recommended.) **K-S5 in this plan.** eolent-dotnet keeps the switch to `multi` in the same plan. Keep it here as K-S5, or leave it for a later plan? Recommendation: keep it, so the documented promise of ADR 0017 ("can later become `multi`") is tested before the next release.
6. (Decided: wait for `add_job`. It is built in step I4 soon, and K-S0 moves the pin after it, with no pending list.) **`add_job` at the new pin.** Every hub commit with the single-mode category and ADR 0023 also has the MCP tool `add_job` (hub #111), and this stack has no jobs and no `eolent job add`. Either `McpServerTest` compares the hub's contract less the tools listed in a `pending` file next to the copy (`add_job` for now, as `tools/platform-openapi/pending.txt` does for operations; the copy itself stays the hub's file), or `add_job` is built first (a jobs plan of its own, which would hold this one up). Recommendation: the `pending` file, with the tool listed until the jobs plan lands; `new_application.tenancy` is not pending: K-S0 declares it and K-S3 builds it.
