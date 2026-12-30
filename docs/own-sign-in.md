# The application's own sign-in, with the identity module

An application that keeps its accounts and passwords itself, and has no identity provider, can still use the identity module's users, invitations and roles. Its own login is then the **issuer** of its tokens, and its people are persons of that issuer, like those of any provider (hub `spec/tokens.md`): an administrator invites a person by e-mail, and the person's first token with that address, verified, binds the invitation. Nothing is configured for tests or development, so this works in a production profile.

## Settings

```properties
# At least 32 random bytes (openssl rand -hex 32), from the environment, the same on every instance.
eolent.jwt.secret=${EOLENT_JWT_SECRET}
# Every token names it as aud, and the host refuses one that does not.
eolent.jwt.audience=${EOLENT_JWT_AUDIENCE}
# single tenancy: who administers from the first start.
eolent.identity.bootstrap.tenant-administrators[0]=owner@example.com
```

Leave `eolent.jwt.issuer-uri` and `jwk-set-uri` out (in a deployment's `.env` too): the host verifies with one key source, so the own login takes the place of an identity provider and does not stand next to one. Do not set `eolent.identity.sign-in.principal-id-issuers`: a production host does not start with it, and with it `sub` would name a user directly.

## The login

Check the password your way, then sign a token with the `OwnTokenIssuer` bean:

```kotlin
val caller = Caller(PrincipalKind.USER, account.id, tenantId)
val token = tokens.issue(caller, false, account.email, account.emailVerified)
```

- The first argument's id becomes `sub`: the **account's** id, not the id of an Eolent user. The identity module binds the issuer and this id to the user. Never give an id to another account.
- The second says whether the token carries `tenant_id`. In a `single` deployment it does not. In a `multi` deployment pass true and the tenant the person signs in to; a token without it is a host operator's.
- `emailVerified` is true **only** when the application has verified that the person holds the address, for example by a link sent to it. With an unverified address no invitation is bound. If anybody can register an account and you pass true without checking, anybody can take an invitation by registering its address.

The claims keep their default names (`email`, `email_verified`): do not rename them with `eolent.identity.sign-in.claims`.

## What the module does, and what stays yours

| | |
|---|---|
| Invited, address verified | bound at the first request; `GET /api/v1/me/access` answers with the roles given |
| Not invited, or the address not verified | `401`; an invitation stays open |
| Disabled user | `401`, within `principal-cache-duration` (at most 60 seconds) on other instances |
| Another account with a bound user's address | `401` |

Passwords (hashing, rules, reset), verifying addresses, limiting attempts, a second factor, signing out and the lifetime of a session are the application's. A token is valid until it expires (one hour from `OwnTokenIssuer`), and whoever holds `eolent.jwt.secret` can sign a token for anybody: keep it like the database password. An application with several services, one that needs key rotation, or one where the company's accounts sign in, uses an [identity provider](getting-started.md#4-sign-in-with-an-identity-provider).
