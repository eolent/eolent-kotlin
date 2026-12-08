# Integrations: jobs, outside services and webhooks

How a module of this stack talks to the world outside the application. The contracts are the hub's: background jobs ([ADR 0019](https://github.com/eolent/eolent/blob/main/docs/adr/0019-background-jobs-and-the-scheduler.md), `spec/jobs.md`), secret settings ([ADR 0020](https://github.com/eolent/eolent/blob/main/docs/adr/0020-secret-settings.md), `spec/settings.md`), webhooks in and out ([ADR 0021](https://github.com/eolent/eolent/blob/main/docs/adr/0021-webhooks-in-and-out.md), `spec/events.md` sections 9 and 10) and calls to outside services ([ADR 0022](https://github.com/eolent/eolent/blob/main/docs/adr/0022-calls-to-outside-services.md), `spec/api-conventions.md` section 6a). This page is the Kotlin convention for them.

## Calling an outside service

`eolent client add <Service> --module <Module> [--base-address https://...] [--auth key]` writes such a client, its settings and a test.

One client per outside service, made by `EolentHttpClients` (artifact `eolent-kernel-http`, a bean when the artifact is on the classpath):

```kotlin
class CnbRates(clients: EolentHttpClients, private val settings: Settings) {
    private val client = clients.client("cnb") { baseAddressSetting = "Rates.Cnb.BaseAddress" }

    fun daily(date: LocalDate): String =
        client.get().uri("/daily.txt?date={date}", date).retrieve().body(String::class.java).orEmpty()
}
```

What every client does, without code of its own:

- **Timeouts, always.** 5 seconds to connect; 10 seconds at most of waiting within an attempt, for the answer and between two reads of it (an inactivity limit: a service that keeps sending slowly keeps its attempt open); and no retry starts that could end after 30 seconds from the first attempt (`connectTimeout`, `attemptTimeout`, `totalTimeout`).
- **Retries only when they are safe.** `GET`, `HEAD` and `OPTIONS` are tried up to three times (`maxAttempts`) after a timeout, a connection failure or a `5xx`, with a jittered backoff from 200 ms that doubles. Any other method is sent once, unless the request carries the outside service's idempotency key and says so: `client.post().attribute(OutgoingCalls.RETRYABLE, true)`. A plain `POST` that could create something twice is never repeated.
- **A circuit breaker per client.** When half of the recent calls (at least 10) failed, the circuit opens for 30 seconds and calls fail at once, so a service that is down does not hold every job run for its whole timeout.
- **Telemetry.** Each call is a span under the current trace (a job run's trace when a job calls) and one log line per attempt: `outgoing client=cnb method=GET path=/daily.txt outcome=200 durationMs=84 attempt=1`. Never the query, a header or a body. Calls are not stored in the database: the run of a job links to its trace.
- **Failures are 503.** A call that cannot be answered (a timeout, a connection failure, a `5xx` after the retries, an open circuit) throws `503 Eolent.Unavailable`, which an operation answers with `Retry-After`. A `4xx` is the caller's to map to the module's own error: the outside service's body is never passed to the caller as it is (ADR 0022 decision 7).
- **No redirects** are followed.

### Addresses and credentials

- **Addresses come from settings** (`baseAddressSetting`), read at every call, so a test or a staging deployment points the client elsewhere without a code change. An address a tenant or an operator can set is checked: `checkAddresses = true` resolves the host once, refuses private, loopback, link-local, unspecified and other internal addresses (IPv4, IPv6, IPv4-mapped and NAT64 IPv6), connects to the addresses that passed (a second, different DNS answer cannot redirect it) and keeps the host name for TLS. `https` is required. A test deployment may exempt `host:port` pairs with `eolent.outgoing-addresses.exempt`; a production profile refuses to start with one.
- **Credentials are secret settings**, read with `settings.secret("Rates.Cnb.ApiKey")` in the tenant of the call, never in code or a configuration file of the repository (ADR 0020). A credential set at `global` scope, or in the deployment's configuration, is sent only to an address that tenants cannot change; a tenant that sets an address uses only its own `tenant` credential with it (ADR 0022 decision 5). No code enforces this: it is how a client is written. The clients that `eolent client add` writes (the command comes with the command line's step of the I4 plan) follow it: their base address is a `global` setting, checked like a tenant's. A client that lets tenants set the address must read the credential at `tenant` scope.
- **One operation per use.** An operation names what to look up, never where to call; it never forwards its caller's body or headers to an outside service (ADR 0022 decision 6).

### Testing a client

Serve recorded answers from the JDK's `com.sun.net.httpserver.HttpServer` on loopback, point the base-address setting at it, and write one test per failure the caller must survive: a timeout, a `5xx`, a malformed body, an empty answer. `EolentHttpClientsTest` of this repository shows the pattern. For a checked client, exempt the test server's `127.0.0.1:<port>`.

## Background jobs

`eolent job add <Name> --module <Module> [--cron "<5 fields>"] [--time-zone <IANA>] [--calendar <calendar>]` writes a job, its registration, its manifest entry and a test. A job is declared in the module's manifest (`jobs`, `spec/jobs.md` section 2) and registered in code:

```kotlin
@Bean
fun ratesLoad(rates: RatesService) = JobRegistration("Rates.Cnb.Load", EolentJob { context -> rates.loadFor(context.scheduledAt) })
```

- The scheduler gives each attempt its tenant (`perTenant`: every active tenant; `boundTenant`: the module's bound tenant; `host`: none) and the `system` actor naming the job and the run; a `perTenant` job never loops over tenants itself.
- **A job must be safe to run again for the same occurrence**: upsert by a natural key, or pass the outside service's idempotency key. An attempt that was interrupted (its instance stopped) is taken over and run again after the job's `timeout`.
- A long job calls `context.checkNotCancelled()` between steps; the attempt is cancelled at its timeout or when another instance took it over.
- Calendars: `workingDays`, `workingDays:CZ`, `workingDays:US`, an application's own (`CalendarRegistration`), and the tenants' holiday overrides.

## Webhooks in

An outside service that calls the application (a payment gateway, a bank) gets an endpoint of its own in the module that owns the effect, made with the incoming-webhook helper of `eolent-kernel-web`. Before the handler runs, the helper limits the body, takes the tenant from the endpoint's configuration (never from the body alone), verifies the signature on the raw bytes with the secret from a secret setting, and claims the sender's event id, so a repeated notification has one effect. ```kotlin
@Bean
fun paymentsHook(payments: PaymentService) =
    IncomingWebhookEndpoint(
        name = "payments-gateway",
        path = "/hooks/payments/{registration}",
        tenant = IncomingTenant.ByRegistration("registration") { segment -> payments.tenantOfRegistration(segment) },
        verification = IncomingVerification.StandardWebhooks, // or IncomingVerification.Hmac(header = "X-Signature", prefix = "sha256=")
        secretSetting = "Payments.Gateway.WebhookSecret",
    ) { notification, outbox -> payments.record(notification, outbox); IncomingWebhookResponse(202) }
```

The handler runs inside a unit of work, which commits its changes and the claim of the event id together: a failed handler releases the claim, so the sender's retry runs again, and a repeated event id (kept 7 days) gets the first answer without a second effect, also while the first still runs (`409`). A request over the body limit (256 KiB) is `413`; a wrong or old signature, no signature and an unknown registration are the same `401`. **The handler answers quickly**: it verifies, stores and answers `2xx`, and leaves longer work to a job or an event handler, so the sender's timeout never decides the outcome.
