# E-mail

How a module of this stack sends e-mail. The contract is the hub's: [ADR 0027](https://github.com/eolent/eolent/blob/main/docs/adr/0027-outgoing-email.md) and `spec/mail.md`, sections 1 to 6. It is the same contract as eolent-dotnet's `Eolent.Mail`; the SMTP library is Angus Mail (Jakarta Mail), behind the module's own transport interface, so no Angus type is public.

## Installing it

Add the artifact `com.eolentislabs.eolent:eolent-mail` and its settings are declared by its manifest (`Mail.Smtp.Host`, `Port`, `Security`, `User`, `Password` (secret), `Mail.Sender.Address`, `Name`, `TenantDomains`). The password is a secret setting, so the application needs the key ring (`docs/secrets.md`). Without the module, `MailSender` is the kernel's `UnavailableMailSender`: it validates a message and answers `NOT_AVAILABLE`, so a module that sends mail still runs.

## Sending from a module

```kotlin
class OrderService(private val unitOfWork: UnitOfWork, private val mail: MailSender) {
    fun ship(order: Order) =
        unitOfWork.run { outbox ->
            // ... the change, and its events ...
            mail.queue(MailMessage(key = "order-shipped-${order.id}", to = listOf(order.email), subject = "...", text = "..."))
        }
}
```

- The message is written **in the unit of work's transaction**: a rolled-back unit of work sends nothing. `queue` outside a unit of work is an error.
- The **key** is chosen by you, belongs to the tenant (or the host when there is none) and is kept at least 7 days: a second message with the same key queues nothing (`ALREADY_QUEUED`) and the first one stays. A key never holds personal data.
- A message that breaks the rules of `spec/mail.md` section 1 (an address that is not a plain `local@domain`, a subject with a line break, more than 50 recipients, an empty body) is `400 Eolent.Validation` and nothing is queued.
- **Copies and attachments** (hub ADR 0032): `cc` and `bcc` lists next to `to` (the three together at most 50 addresses; an address in two lists is sent once) and up to 5 `attachments`, together at most 10 MiB, each a `MailAttachment(name, contentType, content)` with bytes. `Cc` is a header; **a blind copy is in no header** and is a recipient of the SMTP envelope only. A file in the files module is read by the caller and passed as bytes. An attachment's name, type, size and content, and a copy's address, are never logged or put in an event; they are erased with the recipients and the body when the message ends. A broken attachment (a name with a path separator, a quote or a control character, a sixth file, over 10 MiB) refuses the whole message with `400`.
- The `From` address and name are the settings'; a caller cannot name them. A tenant's own `Mail.Sender.Address` applies only in a domain of the operator's `Mail.Sender.TenantDomains`.

## Delivery

A dispatcher on every instance sends after the commit, at least once, with a `Message-Id` derived from the tenant and the key by a hash. A temporary failure (no connection, a `4xx`, a refused login) is retried with doubling waits; a permanent one (a `5xx`, no relay or sender, no STARTTLS) ends the message as `failed` with a reason from a closed list (`relay-unavailable`, `rejected`, `not-configured`, `refused-address`, `tls-required`). An ended message keeps its key, status and reason; its recipients, subject and bodies are erased. `mail.message.sent` and `mail.message.failed` (`mail.host-message.*` for a message with no tenant) carry the id, the key, the number of recipients and the reason, never an address. No address, subject or body is written to a log or an exception message.

The connection uses STARTTLS and refuses a relay that does not offer it, with the certificate checked against `Mail.Smtp.Host`. The relay's host goes through the outgoing-address check of the client `mail` (`docs/integrations.md`): a private address needs `eolent.outgoing-addresses.clients.mail.allowed-networks`. A relay on a private network with a certificate from an authority of your own: `eolent.mail.trusted-authorities` (a PEM file) and, when that authority publishes no revocation information, nothing more (the revocation check gives way only when none can be had; `eolent.mail.check-certificate-revocation=false` switches it off). `Mail.Smtp.Security` `none` is for development only: it is refused under a `production` or `prod` profile.

## Development

A generated application (`eolent new`) installs `eolent-mail`: it has the dependency, the tables and a dispatcher that idles until the relay settings are set. It also has `deploy/compose.mail.yaml`, an override that adds [Mailpit](https://github.com/axllent/mailpit) (MIT), a catcher that receives every message and shows it at `http://127.0.0.1:8025`; see the comments of the file. The hub's `mail` conformance category runs against the sample host in CI.

## Receiving mail

Mail that arrives comes in as an incoming webhook (hub ADR 0035, `spec/mail.md` section 7): an outside service (the inbound-parse feature of a mail provider, or a relay you run) posts to an endpoint of your module, which uses the helper of `docs/integrations.md`: body limit, tenant from the endpoint, verification of the sender on the raw bytes, the message id claimed as the event id, the handler as the `system` actor in one unit of work. Nothing of a message (sender, recipients, subject, bodies, headers, attachments) and no Basic credential is ever logged.

```kotlin
@Bean
fun inboundMail(handlers: List<InboundMailHandler>): IncomingWebhookEndpoint =
    InboundMail.endpoint(
        name = "inbound-mail",
        path = "/hooks/mail/{registration}",
        tenant = IncomingTenant.ByRegistration("registration") { registrations[it] },
        verification = IncomingVerification.Basic("postmark"), // or StandardWebhooks, or an Hmac scheme
        secretSetting = "Crm.Mail.InboundPassword",           // the Basic password: a secret setting of the tenant
        adapter = PostmarkInboundMailAdapter(),               // or NeutralInboundMailAdapter()
        handlers = handlers,
    )

@Bean
fun logReplies(): InboundMailHandler = InboundMailHandler { message, outbox -> /* stage your changes; never commit */ }
```

- A handler receives the **neutral message** (`InboundMailMessage`) and never a provider's format. A **provider adapter** maps one payload to it: `PostmarkInboundMailAdapter` (Postmark's inbound webhook) and `NeutralInboundMailAdapter` (the neutral message as the `data` of `{"type": "mail.received", "data": ...}`, for a relay of your own). A message that is not valid (no id, no sender address, no recipient, an unreadable date, an attachment without name, type or size) is `400 Eolent.Validation` and has no effect.
- The **message id is the event id** in every verification mode, so a provider that delivers a message twice has one effect.
- **Basic credentials** (`IncomingVerification.Basic(user)`) are for a provider that cannot sign: the password is the endpoint's secret setting, user and password are compared in constant time, and the credential is read only from the `Authorization` header, never the path or the query string. This mode has no timestamp, so replay protection is the claimed message id only, and **the endpoint must be served over TLS only** (your proxy or redirect: the helper cannot see it).
- The body limit is 40 MiB (`InboundMail.DEFAULT_MAX_BODY`); over it is `413`. Within it, an attachment that does not fit the limits of ADR 0032 (5 files, 10 MiB together) is kept as its name, type and size without its content (`InboundMailAttachment.content` is `null`).
- You bring the provider account, a domain you control and its MX records. The first adapter supports Postmark.

## Finding people and linking to a record

Two small contracts help a module that mails people. Neither is part of the mail module: they belong to the identity module and the kernel.

**The people to write to.** `PrincipalDirectory` (`eolent-identity-contracts`) answers for the current tenant and only about active users (an invited or disabled user, and an agent, hold nothing here): `roleHolderIds("Approvers")` returns the ids of the active holders of a role (the name compared without regard to case, at most 1000, ordered by id) and `contacts(ids)` the `PrincipalContact` of each id (at most 200 at a time). A contact's address is lower case, and `null` when the person has none that is real: the address that sign-in made up for a person without a verified one (it ends in `.invalid`) is never given out. The address is personal data: hand it to `MailSender` and never log it.

**A link that opens one record.** `RecordLinkSigner` (`eolent-kernel`, package `links`) signs a token that opens **one record of one tenant** for a limited time without a password or an account (the portal link of a helpdesk ticket, a one-time confirmation): `sign("helpdesk.ticket", tenantId, recordId, Duration.ofDays(7))` returns URL-safe text, and `verify("helpdesk.ticket", token)` returns a `RecordLink` whose status is `VALID`, `EXPIRED` (genuine, but past its expiry: offer a fresh link to the address the record already holds) or `INVALID` (damaged, made for another purpose or with a key that is gone: nothing in it can be trusted, no ids are returned). A token names the tenant, the record and the expiry and nothing else, is encrypted and authenticated with the deployment's key ring (`eolent.secrets.*`, the same ring as the secret settings, under its own purposes) and works for its purpose only. The longest lifetime is 366 days. It is not an authorisation by itself: the caller decides what the holder may do with the record. Without a key ring `sign` fails and no token is valid; a link made before a restart opens after it only while the key ring is kept.
