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
- **A failure has one of four kinds** (below). Uncaught, every kind is `503 Eolent.Unavailable`, which an operation answers with `Retry-After`. A `4xx` is the caller's to map to the module's own error: the outside service's body is never passed to the caller as it is (ADR 0022 decision 7).
- **No redirects** are followed.
- **No HTTP proxy** is used, by any client: the application needs a direct route to the services it calls, webhook receivers included. When a proxy is configured for a target of a client that checks addresses (`http.proxyHost`, `https.proxyHost`, `HTTP_PROXY`, `HTTPS_PROXY`, unless the no-proxy list excludes the target), one warning names the client.

### How a call fails: four kinds

A call that fails throws `OutgoingCallFailure` with a `kind` (`OutgoingCallFailureKind`), whatever went wrong inside: the application switches on the kind and never names the exceptions of Apache HttpClient, Resilience4j or Spring's `RestClient` (the library's exception is its `cause`, for the log). Both types are in the core kernel (`com.eolentislabs.eolent.kernel.outgoing`, `eolent-kernel`), not in `eolent-kernel-http`: the application layer, which depends only on the core kernel, can catch the failure, while the client that throws it stays in the infrastructure layer. The application layer never depends on `eolent-kernel-http`: in a generated application, `./gradlew check` (the task `eolentLayers`) fails when an `-application` project declares it; move such a call behind a client interface that the infrastructure layer implements.

| `kind` | What happened | What the other side did | What the caller usually does |
| --- | --- | --- | --- |
| `NotConfigured` | No base address (or a base-address setting without an absolute address), a credential or a required header setting without a value, a credential over `http` where `https` is required, or a target the client may not reach. | Nothing: the call was not sent. | Fail the operation (`503`) or tell the operator: a setting is missing or wrong. |
| `CircuitOpen` | The circuit breaker rejected the call before it was sent, after repeated failures. Only a refused first attempt is `CircuitOpen`: when the breaker opens between the retries of a call, the call ends with the outcome of the attempt before (its `5xx` answer, which `retrieve()` makes `Refused`, or `NoAnswer`). | Nothing. | Try again after the break; a job fails its attempt and the scheduler retries it. |
| `NoAnswer` | A timeout, or a connection that could not be made or was lost, also while the body was being read. | Maybe the work: the request may have arrived. | Read the other side's state before repeating, or repeat only a call that carries its idempotency key. |
| `Refused` | The answer's status is not a success (`status`, and `responseBody`: the start of the body, at most 16 K characters, never in the message). | Answered with that status. A `4xx` turned the request down; **a `5xx` proves nothing about the work**, which may have been done before the answer (a gateway, a crash after the save). | Map it to a problem of the module (a `404`, a `409` of your own); never pass the body to a browser. |

- **`retrieve()` throws `Refused`** for an answer that is not a `2xx` (a `4xx`, a `5xx` after the retries of a safe call, a redirect, which is never followed). A handler of the request's own wins: `.onStatus({ it.value() == 404 }) { _, _ -> }` lets that answer through, as before. `exchange { request, response -> }` gets every answer as it is; `OutgoingResponses.ensureSuccessOrThrow(response, request)` makes it `Refused`.
- **The caller's own cancellation stays a cancellation.** A call on a thread that is interrupted (a request whose client went away, a job that is stopping) ends with what the interruption raised and the thread's interrupt status set, never with a kind, so it is not reported as a failure of the other side and does not count against the circuit.
- `OutgoingCallFailure` is an `EolentException` with the type `503 Eolent.Unavailable`, so an uncaught one is answered as every outgoing failure was before the kinds; `client` names the client.

The client in the infrastructure layer lets the kernel's failure through; the use case in the application layer catches it and decides, because only it knows what the call meant (retry later, mark the booking "unknown, check with the supplier", or report the refusal):

```kotlin
// infrastructure: HttpSupplierClient, which implements the application's SupplierClient
override fun confirm(reference: String): Booking =
    client.post().uri("/bookings/{ref}/confirm", reference).retrieve().body(Booking::class.java)!! // may throw OutgoingCallFailure

// application: the use case, with imports from com.eolentislabs.eolent.kernel.outgoing only
fun confirm(reference: String): Booking =
    try {
        supplier.confirm(reference)
    } catch (failure: OutgoingCallFailure) {
        throw when (failure.kind) {
            // the other side answered: a 4xx did not do the work, a 5xx may have (see "A call between two commits")
            OutgoingCallFailureKind.Refused ->
                if (failure.status == 409) {
                    ModuleException(BookingErrors.UNAVAILABLE, "The supplier refused the booking.", mapOf("reference" to reference))
                } else {
                    failure
                }
            // the other side may have done the work: mark the booking unknown, the next refresh checks it
            OutgoingCallFailureKind.NoAnswer ->
                PlatformException(PlatformErrors.UNAVAILABLE, "The supplier did not answer; the next refresh checks the booking.", failure)
            // nothing was sent
            OutgoingCallFailureKind.NotConfigured, OutgoingCallFailureKind.CircuitOpen -> failure // 503 Eolent.Unavailable
        }
    }
```

### A call between two commits

A use case that changes a row because of the call (book something at a supplier, then store the answer) never holds a transaction open across the call. It commits that the call is **in flight**, with a reference of its own, makes the call, then loads the row again and commits the result. The example below is compiled and tested on PostgreSQL and MySQL (`samples/outside-call`): a booking that is confirmed at a supplier, the job that settles what was left unanswered, and a test for each case named here. The code on this page is that code; a test fails when they differ. A real module puts the parts in its layers: the entity in Domain, the two interfaces, the use case and the job in Application, the client and the store in Infrastructure (a module of the generator's layout keeps a plain class in Domain and the row in Infrastructure).

**The row says where it stands.** `OPEN`, `IN_FLIGHT`, `CONFIRMED` or `REFUSED`, with our reference, which is set once and kept. The entity has a `@Version`, so a commit that would overwrite another writer's change fails.

<!-- excerpt: samples/outside-call/src/main/kotlin/com/eolentislabs/eolent/samples/bookings/Booking.kt transitions -->
```kotlin
fun send(now: Instant) {
    state = BookingState.IN_FLIGHT
    reference = reference ?: "BK-$id"
    sentAt = now
    askedAt = now
    sending += 1
    reportedAt = null
}

fun confirm(number: String) {
    state = BookingState.CONFIRMED
    supplierNumber = number
}

fun refuse() {
    state = BookingState.REFUSED
}

/** The supplier certainly does not have it, so it can be sent again, with the same reference. */
fun reopen() {
    state = BookingState.OPEN
}
```

Every change is recorded in the audit log, in the same unit of work as the change:

<!-- excerpt: samples/outside-call/src/main/kotlin/com/eolentislabs/eolent/samples/bookings/BookingChanges.kt audit -->
```kotlin
fun apply(
    booking: Booking,
    outbox: Outbox,
    change: Booking.() -> Unit,
) {
    val before = shown(booking)
    booking.change()
    audit.recordChange(
        outbox,
        "bookings",
        "Booking",
        AuditKind.UPDATE,
        booking.id.toString(),
        AuditChanges.between(before, shown(booking)),
    )
}
```

**The first commit** records that the call is in flight. It runs through `UnitOfWork.runRetryingConflicts`, the port the application layer already has (`eolent-kernel`; `eolent-kernel-data` implements it), which runs the work again from a fresh read when it loses a version race. The attempts and waits are `UnitOfWorkOptions` (a bean of the application replaces the default: 8 attempts, 20 ms doubling to 500 ms); when they are used up the call is `503 Eolent.Unavailable`. Only an `OPEN` booking is sent, so **the same request sent twice, one after the other or at once, makes one booking**: the loser of two commits reads the booking again, finds it in flight and makes no call.

<!-- excerpt: samples/outside-call/src/main/kotlin/com/eolentislabs/eolent/samples/bookings/ConfirmBooking.kt first-commit -->
```kotlin
val (booking, send) =
    unitOfWork.runRetryingConflicts { outbox ->
        val booking = store.find(id) ?: throw NotFoundException()
        if (booking.state != BookingState.OPEN) {
            booking to false // the same request again, or a second user: no second call
        } else {
            // Of two requests at once one commits; the other loses the version race, runs again and finds the
            // booking in flight.
            changes.apply(booking, outbox) { send(clock.instant().truncatedTo(ChronoUnit.MICROS)) }
            booking to true
        }
    }
if (!send) return booking
```

**The call** is made with no transaction open, and never inside the work of a commit, which may run again.

<!-- excerpt: samples/outside-call/src/main/kotlin/com/eolentislabs/eolent/samples/bookings/ConfirmBooking.kt call -->
```kotlin
var failed: OutgoingCallFailure? = null
val answer =
    try {
        SupplierAnswer.Booked(supplier.book(checkNotNull(booking.reference), booking.item))
    } catch (failure: OutgoingCallFailure) {
        failed = failure
        answerOf(failure)
    } catch (_: UnreadableAnswerException) {
        // It answered "yes" in a way nobody can read: it probably has the booking, and the job asks for the number.
        SupplierAnswer.Unknown
    }
val settled = answers.record(id, booking.sending, answer)
// Nothing was booked and the booking is open again: the caller gets the failure, a 503.
if (answer == SupplierAnswer.NotBooked) throw checkNotNull(failed)
return settled
```

**Say "nothing was booked" only when the failure proves it.** `Refused` is the kind of every answer that is not a success, a `502` from a gateway and a `500` after the work included, so its status decides.

<!-- excerpt: samples/outside-call/src/main/kotlin/com/eolentislabs/eolent/samples/bookings/Answers.kt failures -->
```kotlin
/** What a failed call to book says. Only a failure that proves that nothing was booked may say so. */
fun answerOf(failure: OutgoingCallFailure): SupplierAnswer =
    when (failure.kind) {
        // Nothing was sent.
        OutgoingCallFailureKind.NotConfigured, OutgoingCallFailureKind.CircuitOpen -> {
            SupplierAnswer.NotBooked
        }

        OutgoingCallFailureKind.NoAnswer -> {
            SupplierAnswer.Unknown
        }

        OutgoingCallFailureKind.Refused -> {
            when (failure.status) {
                // The status the supplier documents for "no".
                CONFLICT -> SupplierAnswer.Refused

                // 408 and 429 prove nothing for certain.
                REQUEST_TIMEOUT, TOO_MANY_REQUESTS -> SupplierAnswer.Unknown

                // The request itself was turned away (a bad credential, a bad request).
                in CLIENT_ERRORS -> SupplierAnswer.NotBooked

                // A 5xx: a gateway or a crash after the work answers like this too.
                else -> SupplierAnswer.Unknown
            }
        }
    }
```

**The second commit** loads the row again. Another writer may have changed it since the first one: a change that is committed before the row is loaded is simply there, and one that lands while the answer is being stored makes this commit fail and run again. **The commit is repeated, the call is not.** When someone else has settled the booking in the meantime, the answer is dropped, so it is stored, and published, once; an answer that arrives after the booking was sent again is dropped too, which is what `sending` is for.

<!-- excerpt: samples/outside-call/src/main/kotlin/com/eolentislabs/eolent/samples/bookings/Answers.kt second-commit -->
```kotlin
fun record(
    id: UUID,
    sending: Int,
    answer: SupplierAnswer,
): Booking =
    unitOfWork.runRetryingConflicts { outbox ->
        // Loaded again: the row of the first commit is stale, another writer may have changed it since.
        val booking = store.find(id) ?: throw NotFoundException()
        // Settled by someone else, or sent again since: this answer is not stored.
        if (booking.state == BookingState.IN_FLIGHT && booking.sending == sending) {
            when (answer) {
                is SupplierAnswer.Booked -> {
                    changes.apply(booking, outbox) { confirm(answer.number) }
                    outbox.publish(
                        "bookings.booking.confirmed",
                        mapOf("bookingId" to booking.id, "supplierNumber" to answer.number),
                        booking.id.toString(),
                    )
                }

                SupplierAnswer.Refused -> {
                    changes.apply(booking, outbox) { refuse() }
                    outbox.publish("bookings.booking.refused", mapOf("bookingId" to booking.id), booking.id.toString())
                }

                SupplierAnswer.NotBooked -> {
                    changes.apply(booking, outbox) { reopen() }
                }

                // It stays in flight.
                SupplierAnswer.Unknown -> {}
            }
        }
        booking
    }
```

The client is a plain client of `EolentHttpClients`. The `POST` is never repeated by the kernel; the `GET` is.

<!-- excerpt: samples/outside-call/src/main/kotlin/com/eolentislabs/eolent/samples/bookings/SupplierClient.kt client -->
```kotlin
override fun book(
    reference: String,
    item: String,
): String =
    number {
        client
            .post()
            .uri("/bookings")
            .contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("reference" to reference, "item" to item))
            .retrieve()
            .body<Map<String, Any?>>()
    }

override fun find(reference: String): String? =
    try {
        number {
            client
                .get()
                .uri("/bookings/{reference}", reference)
                .retrieve()
                .body<Map<String, Any?>>()
        }
    } catch (failure: OutgoingCallFailure) {
        if (failure.status != NOT_FOUND || !saysNoBooking(failure.responseBody, reference)) throw failure
        null
    }

// The supplier's own "no such booking". Any other 404 (a wrong address, a proxy) says nothing about the booking.
private fun saysNoBooking(
    body: String?,
    reference: String,
): Boolean {
    val answer = runCatching { json.readTree(body.orEmpty()) }.getOrNull() ?: return false
    return answer.path("code").asString("") == "booking_not_found" &&
        answer.path("reference").asString("") == reference
}

private fun number(answer: () -> Map<String, Any?>?): String {
    val number =
        try {
            answer()?.get("number") as? String
        } catch (_: RestClientException) {
            null
        } catch (_: IllegalArgumentException) {
            null // a content type that names no known character set
        }
    if (number.isNullOrEmpty()) throw UnreadableAnswerException()
    return number
}
```

Two answers need care. **A `404` does not by itself say that there is no booking:** a wrong base address, a proxy or a gateway without the route answers `404` to every question, and a job that believed it would open every booking in flight. So the client takes only the supplier's own answer, a `404` whose body names the missing booking (here `{"code":"booking_not_found","reference":"BK-…"}`); any other `404` stays a failed call. **A success answer that cannot be read** says nothing either: the client throws `UnreadableAnswerException`, without the body. In the use case it ends the request like any failure and the booking stays in flight.

#### What is left in flight: a job

A booking stays `IN_FLIGHT` when no answer came, and when the process stopped between the call and the second commit: nothing claims success, and a second request does not call again. A job asks the supplier with the reference and settles what it learns. It leaves alone a booking sent less than five minutes ago, which may still be on its way.

**Every booking gets its turn.** The job reads pages of 100 and goes through them until none is left, at most 1,000 bookings in one run. It takes them by the time of the last question (at first the time sent) and the id, and notes that time before each question. So bookings that the supplier never answers for do not hide the later ones, within a run or between runs. Noting the question sets one column: it is not a change of the booking, so it makes no new version and no audit entry.

<!-- excerpt: samples/outside-call/src/main/kotlin/com/eolentislabs/eolent/samples/bookings/JpaBookingStore.kt paging -->
```kotlin
override fun inFlight(
    sentBefore: Instant,
    askedBefore: Instant,
    after: Booking?,
    limit: Int,
): List<Booking> {
    val next = if (after == null) "" else " and (b.askedAt > :asked or (b.askedAt = :asked and b.id > :id))"
    val query =
        em
            .createQuery(
                "select b from Booking b where b.state = :state and b.sentAt < :sent and b.askedAt < :before" +
                    "$next order by b.askedAt, b.id",
                Booking::class.java,
            ).setParameter("state", BookingState.IN_FLIGHT)
            .setParameter("sent", sentBefore)
            .setParameter("before", askedBefore)
    if (after != null) query.setParameter("asked", after.askedAt).setParameter("id", after.id)
    return query.setMaxResults(limit).resultList
}

// One column, set in the database: no new version, so nobody's edit is refused for it.
override fun markAsked(
    id: UUID,
    at: Instant,
) {
    em
        .createQuery("update Booking b set b.askedAt = :at where b.id = :id")
        .setParameter("at", at)
        .setParameter("id", id)
        .executeUpdate()
}
```

The job itself:

<!-- excerpt: samples/outside-call/src/main/kotlin/com/eolentislabs/eolent/samples/bookings/SettleBookings.kt job -->
```kotlin
private val logger = System.getLogger(SettleBookings::class.java.name)

override fun run(context: JobContext) {
    var unanswered = 0
    for (booking in toAsk(clock.instant().truncatedTo(ChronoUnit.MICROS))) {
        context.checkNotCancelled()
        try {
            settle(booking)
        } catch (failure: OutgoingCallFailure) {
            // Nothing is known about this booking, so nothing changes. The others are still asked about.
            unanswered++
            leftInFlight(booking, "${failure.kind}, status ${failure.status}")
            // The next call would fare no better.
            if (failure.kind in NOTHING_WAS_SENT) break
        } catch (_: UnreadableAnswerException) {
            unanswered++
            leftInFlight(booking, "an answer that cannot be read")
        }
    }
    if (unanswered > 0) {
        // The run fails, so the scheduler retries it and it shows among the failed runs.
        throw PlatformException(PlatformErrors.UNAVAILABLE, "The supplier could not be asked about every booking.")
    }
}

// Page after page, the longest unasked first. Each is marked before its question, so whatever comes of it, another
// is first next time.
private fun toAsk(started: Instant): Sequence<Booking> =
    sequence {
        var page = page(started, null)
        while (page.isNotEmpty()) {
            for (booking in page) {
                unitOfWork.run { store.markAsked(booking.id, started) }
                yield(booking)
            }
            page = if (page.size < PAGE_SIZE) emptyList() else page(started, page.last())
        }
    }.take(MOST_PER_RUN)

private fun page(
    started: Instant,
    after: Booking?,
): List<Booking> = unitOfWork.run { store.inFlight(started - SETTLE_AFTER, started, after, PAGE_SIZE) }

private fun settle(booking: Booking) {
    val number = supplier.find(checkNotNull(booking.reference))
    // "No booking with this reference", asked long after the call, means that it never arrived.
    val answer = number?.let(SupplierAnswer::Booked) ?: SupplierAnswer.NotBooked
    answers.record(booking.id, booking.sending, answer)
}

// Never the answer's body or the exception's text: they may hold personal data.
private fun leftInFlight(
    booking: Booking,
    reason: String,
) {
    logger.log(System.Logger.Level.WARNING, "Booking ${booking.id} is still in flight: $reason")
    report(booking)
}
```

- **"No booking with this reference" opens the booking again.** This is safe only because the supplier books one reference once: should the first call still arrive, or a person send the booking again, there is one booking. With a supplier that does not promise that, do not reopen it: leave it in flight and give a person an action that settles it.
- **When a question settles nothing** (no answer, a refusal that is not "no such booking", an unreadable body), that booking stays as it is, the job logs its id with the kind of failure, never the body, and goes on with the others. Only a client that is not configured or has an open circuit stops the run. The run fails, so the scheduler retries it and it shows among the failed runs; a day after it was sent the booking publishes `bookings.booking.unsettled`, once, for a person to look at. With a supplier that offers no way to ask, there is no job to write: publish that event when the answer is missing and let a person settle it.

The module's manifest declares the events and the job `Bookings.Jobs.Settle` (`perTenant`, every five minutes), and a bean registers its code:

<!-- excerpt: samples/outside-call/src/main/kotlin/com/eolentislabs/eolent/samples/bookings/BookingsConfiguration.kt registration -->
```kotlin
@Bean
open fun settleBookings(
    unitOfWork: UnitOfWork,
    store: BookingStore,
    answers: BookingAnswers,
    supplier: Supplier,
    clock: Clock,
) = JobRegistration("Bookings.Jobs.Settle", SettleBookings(unitOfWork, store, answers, supplier, clock))
```

#### What it leaves behind

A confirmed booking leaves an audit entry for the change to `IN_FLIGHT` and one for the change to `CONFIRMED`, each with the properties that changed (and one for its creation, from the use case that creates it), and one event, `bookings.booking.confirmed`, committed in the same transaction as the change (`refused` and `unsettled` likewise). Reopening a booking is an audited change with no event.

#### On an endpoint

The use case returns the booking: answer `200` when it is `CONFIRMED` or `REFUSED` and `202` when it is `IN_FLIGHT`; a supplier that could not be reached at all is `503 Eolent.Unavailable`, and the booking is `OPEN`. Declare the operation idempotent too (`@EolentOperation("...", idempotent = true)`), so a client that repeats its request with the same `Idempotency-Key` gets the first answer back; the state of the row is what protects the supplier.

### Addresses and credentials

- **Addresses come from settings** (`baseAddressSetting`), read at every call, so a test or a staging deployment points the client elsewhere without a code change. An address a tenant or an operator can set is checked: `checkAddresses = true` resolves the host once, refuses private, loopback, link-local, unspecified and other internal addresses (IPv4, IPv6, IPv4-mapped and NAT64 IPv6), unless the operator listed its private network for that client (below), connects to the addresses that passed (a second, different DNS answer cannot redirect it) and keeps the host name for TLS. `https` is required. A test deployment may exempt `host:port` pairs with `eolent.outgoing-addresses.exempt`; a production profile refuses to start with one.
- **Credentials are secret settings** (one per record: see [secrets](secrets.md)), read with `settings.secret("Rates.Cnb.ApiKey")` in the tenant of the call, never in code or a configuration file of the repository (ADR 0020). A credential set at `global` scope, or in the deployment's configuration, is sent only to an address that tenants cannot change; a tenant that sets an address uses only its own `tenant` credential with it (ADR 0022 decision 5). No code enforces this: it is how a client is written. The clients that `eolent client add` writes follow it: their base address is a `global` setting, checked like a tenant's. A client that lets tenants set the address must read the credential at `tenant` scope.
- **The kernel sends the credential, not the client's code** (hub plan `docs/plans/outgoing-client-auth.md`). The client's options name how the service authenticates, and `eolent-kernel-http` reads the settings for every request, in the tenant context of the call:

  ```kotlin
  clients.client("booking-octo") {
      baseAddressSetting = "Booking.Octo.BaseAddress"
      authentication = OutgoingAuthentication.Bearer("Booking.Octo.ApiKey") // or ApiKeyHeader(setting, "X-Api-Key"), Basic(userSetting, passwordSetting)
      headers["Octo-Env"] = "test" // a fixed header every call gets (never a secret)
      headerSettings["Octo-Capabilities"] = "Booking.Octo.Capabilities" // a header whose value is a setting, read per call
      optionalHeaderSettings["Octo-Reseller"] = "Booking.Octo.Reseller" // the same, sent empty when the setting has no value
      conditionalHeaders += ConditionalHeader("Octo-Test", "true", "Booking.Octo.TestMode") // a fixed header while a boolean setting is true
  }
  ```

  The setting of a conditional header must be a declared `boolean` setting. The name is checked on each call, not when the client is created: a name that no module declares, or a setting of another type, makes the call fail with the kind `NotConfigured` naming the setting, and nothing is sent.

  Header settings are credentials whatever their declared type (a token may be declared as a plain string); a value every call needs that is not a credential belongs in `headers`. The credential and every header setting go only to the origin (scheme, host and port) of the base address, and with `require-https` only over `https`; a request to another address gets no credential, and a warning says so once. A tenant that sets the base address gets only its own credential there (ADR 0022 decision 5): when the tenant (or a user) set the base address setting, every setting of `authentication` (a plain one too, such as Basic's user) and every header setting must be set by that tenant too, or the call stops. A setting without a value stops the call before it is sent with `OutgoingCallFailure` of the kind `NotConfigured` (`503 Eolent.Unavailable` when not caught), which names the setting, never a value. An **optional header setting** (`optionalHeaderSettings`) is for a header the service accepts empty: a setting without a value sends the header empty instead of stopping the call; otherwise it is a header setting (only to the base address's origin, and on an address the tenant set only the tenant's own value, else empty). A **conditional header** (`conditionalHeaders`) is a fixed header, like `headers`, sent only while the `boolean` setting it names reads true for the call, for example a test-mode header while the tenant's test mode is on. Both are read for every request in the tenant context of the call. A header name may appear only once across `headers`, `headerSettings`, `optionalHeaderSettings` and `conditionalHeaders`: the client is refused when it is created. A header the request already carries wins: the kernel adds nothing under that name and does not read its setting, so a client written before this option, which adds its own header, keeps working; to move it, set the option and delete the line that adds the header. `eolent client add <Service> --module <Module> --auth key|bearer|basic` (tool `add_client`) declares the settings and writes the option.
- **One operation per use.** An operation names what to look up, never where to call; it never forwards its caller's body or headers to an outside service (ADR 0022 decision 6).

### A system on a private network

An outside system that the company runs itself (a source-code server, an ERP) often has a private address, which the check refuses. Do not turn the check off for it: that also drops the pinning, the `https` requirement and the refusal of the cloud metadata address. Instead the operator lists the networks that one client may reach (hub ADR 0025), by the name the client is created with (`clients.client("git-server")`):

```properties
eolent.outgoing-addresses.clients.git-server.allowed-networks=10.20.0.0/16,fd00:1234::/48
```

An environment variable cannot hold a dash, so there the name is written without its dashes: `EOLENT_OUTGOINGADDRESSES_CLIENTS_GITSERVER_ALLOWEDNETWORKS_0`, `_1` and so on. A name with a dot or another character is written in brackets in a properties file (`clients[git.server]`). The client needs `checkAddresses = true`.

- A private address is allowed only when the **resolved** address is inside one of the client's networks. A name with several addresses is allowed only when every one of them is public or allowed, and a call that needs the list is made to the first address of the answer only: if that address cannot be reached, the call fails and no other one is tried (for example a private name that also has an IPv6 address on a network without IPv6, when the resolver gives that one first). Pinning and `https` outside development stay.
- Loopback, link-local, unspecified and multicast addresses and the cloud metadata addresses (`169.254.169.254`, `fd00:ec2::254`, `100.100.100.200`, `192.0.0.192`) are refused whatever the list says; an IPv4-mapped IPv6 address is judged as its IPv4 address.
- The host does not start, and the message names the entry or the client, when an entry is not a CIDR range, overlaps loopback, link-local, unspecified or multicast addresses, or is not wholly inside `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `100.64.0.0/10` or `fc00::/7`. A range that holds a metadata address, such as `100.64.0.0/10`, is accepted, and the metadata address stays refused at every request. It also does not start when no client of a listed name is created, when that client does not check addresses, when one list fits two clients, or when the name is `webhooks`: subscriber addresses are tenant data and keep the strict check.
- So create a client when its bean is constructed, as above and as `eolent client add` writes it. A client created later (lazily, or with `spring.main.lazy-initialization`) is not there when the host checks the names.
- Each client with a list is logged once, when it is created, as a warning.
- The list comes from the deployment's configuration. `OutgoingCallOptions.allowedNetworks` sets one in code, for fixed values only; never fill either from a setting, an entity, a request or a subscription.
- **Never list a client whose targets a tenant sets.** The host refuses a list for `webhooks` by its name, but it cannot tell that about a client of your own.
- **A broad range is broad.** `10.0.0.0/8` lets the client reach the whole company network, services that trust the network included. List the networks of the system and no more.

A module that stores an operator's target for such a client checks it with `addresses.forClient("git-server").check(uri)` (or `checkInput`), with the `OutgoingAddressPolicy` bean; the policy without `forClient` allows no private address.

### Testing a client

Serve recorded answers from the JDK's `com.sun.net.httpserver.HttpServer` on loopback, point the base-address setting at it, and write one test per failure the caller must survive: a timeout, a `5xx`, a malformed body, an empty answer. Assert on the kind (`OutgoingCallFailure` and its `kind`), not on the library's exception. `EolentHttpClientsTest` of this repository shows the pattern, and `OutgoingFailureTest` each kind against a stub server on loopback. For a checked client, exempt the test server's `127.0.0.1:<port>`.

### A mirror of the other side, and actions on a row

What an outside service owns (its suppliers, their items, a booking's state) is kept as a **mirror**: an entity with a
natural key and without the native create and update, which a sync (a job or an action) writes through its store.

```bash
java eolent/Eolent.java module add Supply --entity Supplier --field name:string:required --field code:string:required:40 \
  --field 'status:string:server:values=Pending|Confirmed:default=Pending' --key code --no-create --no-update
java eolent/Eolent.java entity add SupplierItem --module Supply --field name:string:required \
  --field supplierId:guid:required:ref=Supplier --field sku:string:required:60 --key sku --key-within supplierId --no-create --no-update
java eolent/Eolent.java action add Supply Supplier refresh-availability --response RefreshResult
```

- `--key` gives the table a unique index on (tenant, key), or with `--key-within` on (tenant, parent, key), and the store
  `findByKey` and `remove`: a sync looks a row up by the other side's key, then adds, updates or removes it, in one unit of
  work with its audit entry.
- A field with the option `server` (or `--server <field>`) is written by the module only: a status the module sets, the
  other side's reference, the last error. It is in the answer and never in a request.
- `eolent action add <Module> <Entity> <verb>` (tool `add_action`) writes `POST /api/v1/<plural>/{id}/actions/<verb>`
  for what a person starts on one row (confirm a booking, refresh a supplier): its request (`--request`), its answer (the
  entity, or `--response <Record>`), the permission `<Module>.<Plural>.<Verb>`, the use case to fill in and a test. The
  action calls the client of the service through its interface; a credential is a setting, never a field of the request.
  With `--collection` it is an action on the whole collection instead (`POST /api/v1/<plural>/actions/<verb>`, for
  example a sync of the catalogue): `--response <Record>` is required (there is no one row to answer with, so
  `--response entity` is refused), the use case takes the request only and returns the record, and the action answers
  `200` (a `202` is written by hand). A verb is a row action or a collection action of an entity, never both.
  The generated operation is not marked idempotent, like a row action: a retry runs it again, so write the use case to
  be safe to repeat (the same sync over the same data changes nothing the second time).
- Tests of the sync's rules run over `Memory<Entity>Store` (in the application's test sources) and a fake of the
  client's interface; the generated API tests run on the real database.

## Background jobs

`eolent job add <Name> --module <Module> [--cron "<5 fields>"] [--time-zone <IANA>] [--calendar <calendar>]` writes a job, its registration, its manifest entry and a test. The job is a loop over items: it checks for a cancel before each, goes on past a failed item and fails the run at the end, so one bad item does not stop the others. Start it by hand with `POST /api/v1/jobs/<name>/actions/run` and an `Idempotency-Key` header, and read the run at `GET /api/v1/job-runs/{jobRunId}` (a host job: `host-jobs` and `host-job-runs`). In development the `DEV TOKEN` the host prints holds the permissions (and in a `multi` application `DEV HOST TOKEN` the host ones); set the client's settings with it first (`PUT /api/v1/settings/<Module>.<Service>.BaseAddress`). A job is declared in the module's manifest (`jobs`, `spec/jobs.md` section 2) and registered in code:

With `--queue` the command writes a queued job (`spec/jobs.md` section 9), for work that follows a change: the manifest entry has `"queue": true` and a run permission, the class does one entry, identified by `context.key`, and the application layer of the module gets `eolent-jobs-contracts`. A use case adds an entry with `JobEntries.add(job, key)` inside its unit of work, so the entry is saved with the change or not at all; a person holding the run permission runs a failed entry again. It takes no schedule and no `host` tenancy.

```kotlin
@Bean
fun ratesLoad(rates: RatesService) = JobRegistration("Rates.Cnb.Load", EolentJob { context -> rates.loadFor(context.scheduledAt) })
```

- The scheduler gives each attempt its tenant (`perTenant`: every active tenant; `boundTenant`: the module's bound tenant; `host`: none) and the `system` actor naming the job and the run; a `perTenant` job never loops over tenants itself.
- **A job must be safe to run again for the same occurrence**: upsert by a natural key, or pass the outside service's idempotency key. An attempt that was interrupted (its instance stopped) is taken over and run again after the job's `timeout`.
- A long job calls `context.checkNotCancelled()` between steps; the attempt is cancelled at its timeout or when another instance took it over.
- Calendars: `workingDays`, `workingDays:CZ`, `workingDays:US`, an application's own (`CalendarRegistration`), and the tenants' holiday overrides.

## Kafka

Where the other system already works with Apache Kafka, and you (the operator) trust it: the optional module `eolent-kafka` (hub `spec/kafka.md`), added with `eolent add kafka`. Modules publish and subscribe as before. The command adds the dependency, a development broker in `compose.yaml` and `eolent.kafka.*` to `application-dev.properties`; reading a topic is configured by hand.

```properties
eolent.kafka.brokers=broker.example.com:9093
# Out: the events of these types (exact names, or a prefix ending .*; there is no "everything").
eolent.kafka.topic-out=shop.events
eolent.kafka.event-types=rates.*
# In: a topic is trusted (the message names its tenant) or speaks for one tenant.
eolent.kafka.consumer-group=shop
eolent.kafka.topics-in[0].name=billing.events
eolent.kafka.topics-in[0].tenant=6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10
# SASL, when the broker asks for it; the password is the global secret setting Kafka.Sasl.Password.
eolent.kafka.security-protocol=SASL_SSL
eolent.kafka.sasl-username=shop
```

- **Out:** an event goes to the topic out at least once, with the key `<tenantid>/<subject>`.
- **In:** a message is read into an event for the subscribers that name its type; each `source` and `id` has one effect within 7 days (`eolent.kafka.deduplication-window`). A message is refused when, among other things, its `source` is the application's own (`urn:eolent:`, however written) or it carries `data_base64`. A refused message is logged by topic, partition and offset, never with its content, and counted (`eolent.kafka.refused`); it is not kept.
- **Trust and erasure:** whoever reads the topic out reads the events of all tenants, so it is never a tenant's own system (that gets webhooks). What was written cannot be taken back: set a retention on each topic and do not compact the topic out.
- **Failures:** sending and handling are the queued jobs `Kafka.Messages.Send` and `Kafka.Messages.Handle`; a failed one is run again with `Kafka.Messages.Retry`.
- **Deployment:** TLS is required in a production profile. The licences of the client and of what its jars hold: `META-INF/THIRD-PARTY-NOTICES.md` in the `eolent-kafka` jar.

## Webhooks in

An outside service that calls the application (a payment gateway, a bank) gets an endpoint of its own in the module that owns the effect, made with the incoming-webhook helper of `eolent-kernel-web`. Before the handler runs, the helper limits the body, takes the tenant from the endpoint's configuration (never from the body alone), verifies the signature on the raw bytes with the secret from a secret setting, and claims the sender's event id, so a repeated notification has one effect.

```kotlin
@Bean
fun paymentsHook(payments: PaymentService) =
    IncomingWebhookEndpoint(
        name = "payments-gateway",
        path = "/hooks/payments/{registration}",
        tenant = IncomingTenant.ByRegistration("registration") { segment -> payments.tenantOfRegistration(segment) },
        verification = IncomingVerification.StandardWebhooks, // or Hmac(header = "X-Signature", prefix = "sha256=") with eventId = IncomingEventId.JsonField("/id")
        secretSetting = "Payments.Gateway.WebhookSecret",
    ) { notification, outbox -> payments.record(notification, outbox); IncomingWebhookResponse(202) }
```

The handler runs inside a unit of work, which commits its changes and the claim of the event id together: a failed handler releases the claim, so the sender's retry runs again, and a repeated event id (kept 7 days) gets the first answer without a second effect, also while the first still runs (`409`). A request over the body limit (256 KiB) is `413`; a wrong or old signature, no signature and an unknown registration are the same `401`. **The handler answers quickly**: it verifies, stores and answers `2xx`, and leaves longer work to a job or an event handler, so the sender's timeout never decides the outcome.

## A screen that needs an outside service (route B)

When a screen needs an address lookup, a register entry or a status from an outside service, the default is that the screen calls **an operation of your module** and the module calls the service from the server with a client as above: the module keeps the credential, checks the permission, validates the answer and audits what it stores. A screen calls the service from the browser itself only in the cases of hub ADR 0022 (no secret, an answer the server does not trust, nothing to audit, a service that accepts the application's origin), with `createServiceClient` of `@eolent/api-client`. The Eolent access token goes to the application's own API only; the module never forwards it to the service.

- **One operation per use, with its own permission.** `GET /api/v1/vat-checks/{number}`, not "call this address". The request names what to look up and never where to call or what to forward; an operation that passes on a URL, a header or a body of its caller is an open relay with the application's credentials, and the platform has none (ADR 0022 decision 6).
- **A screen waits only for a short call.** Give the client a total time of about 5 seconds, with an attempt time under it (`clients.client("vat") { attemptTimeout = Duration.ofSeconds(2); totalTimeout = Duration.ofSeconds(5) }`), so the form answers instead of hanging for the default 30 seconds. Work that takes longer is a background job: the operation starts it and answers `202`, and the screen reads the run, see the jobs of `spec/jobs.md`.
- **Errors are the module's own.** A call that fails throws `OutgoingCallFailure`, which is `503 Eolent.Unavailable` when it passes (kinds `NoAnswer`, `CircuitOpen`, `NotConfigured`, or `Refused` for a `5xx` after the retries); let it pass, and the operation answers with `Retry-After`. A `4xx` of the service (`Refused` with its `status`) is mapped to a problem of the module (not found, invalid input). The service's own error body is never passed to the browser (ADR 0022 decision 7), and the log line of the client has no body either.
- **Whose credential.** *B1*, the application's own: a secret setting (`settings.secret(...)`, see above). A `global` credential goes only to an address that tenants cannot change; an address that a tenant sets is used only with that tenant's own `tenant` credential (ADR 0022 decision 5). If the service decides by person, B1 is wrong: do not send the key and a user id you choose. *B3*, a connection the user made once at a service that does not trust your identity provider: a row of the module per user and service, with the refresh token in an encrypted column (protected with the key ring, as the webhooks module does for its signing secrets), the scopes and the time of the last use, which the user can see and delete; the connect flow runs through the server, so the refresh token never reaches the browser; deleting the row also calls the provider's revocation endpoint when it has one. A secret setting is never user-scoped. *B2*, a token for the service issued on behalf of the user (RFC 8693 token exchange), is not built yet; until it is, use B1 or B3.
- **Audit and idempotency as for any operation.** A stored result is an audited change; an operation with a side effect at the service takes an `Idempotency-Key` and passes one to the service when it accepts it (`OutgoingCalls.RETRYABLE` only then). An answer that does not depend on the person (a register entry for a VAT number) may be cached per tenant for a configured time, so a busy form does not reach the service's limit.
- **Test it like any client** (see above), and add the test of the failure the screen sees: the operation answers `503` when the test server times out.
