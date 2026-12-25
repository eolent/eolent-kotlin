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

The generated application has `deploy/compose.mail.yaml`, an override that adds [Mailpit](https://github.com/axllent/mailpit) (MIT), a catcher that receives every message and shows it at `http://127.0.0.1:8025`; see the comments of the file. The hub's `mail` conformance category runs against the sample host in CI.
