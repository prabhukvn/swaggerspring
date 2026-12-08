# Local SMTP server (direct delivery)

> **Sending to customers?** Use relay mode (below). Mail delivered straight from your own IP is
> usually junked or rejected by Gmail and Outlook until that IP builds a reputation, and one blocklisting
> stops all of your mail. A transactional email provider solves that. Your apps still only talk to
> `localhost:2525`.

A small SMTP server with no dependencies (JDK 11+ only) that you run on your own machine. Your apps,
scripts or mail client hand mail to it on `localhost:2525`. It then looks up each recipient domain's MX
records and delivers the mail **directly** to that domain's mail server on port 25. You don't need
Gmail, SendGrid or any other relay.

Features:

- SMTP listener (EHLO/HELO, MAIL, RCPT, DATA, RSET, NOOP, VRFY, QUIT, SIZE, 8BITMIME, PIPELINING)
- Optional `AUTH PLAIN` / `AUTH LOGIN`, so the listener can be exposed beyond localhost safely
- MX lookup with preference ordering, implicit-MX fallback and null-MX (RFC 7505) handling
- Outbound delivery with opportunistic **STARTTLS** (or required TLS, optionally with certificate checks)
- Per-recipient results: `2xx` delivered, `5xx` bounced, `4xx`/network errors retried with exponential backoff
- On-disk spool, so queued mail survives a restart
- **DKIM signing** (rsa-sha256, relaxed/relaxed) and a `genkey` command that prints the DNS record

## Build

```bash
cd smtp-server
mvn package            # runs the tests and builds target/local-smtp-server.jar
```

## Run

```bash
java -jar target/local-smtp-server.jar serve                          # defaults: 127.0.0.1:2525
java -jar target/local-smtp-server.jar serve --config smtp.properties  # see smtp.properties.example
```

Then send through it from anything that speaks SMTP, for example:

```python
import smtplib
with smtplib.SMTP("localhost", 2525) as s:
    s.sendmail("me@yourdomain.com", ["friend@gmail.com"], "Subject: Hi\r\n\r\nHello!\r\n")
```

For Spring Boot (`spring-boot-starter-mail`):

```properties
spring.mail.host=localhost
spring.mail.port=2525
```

### Other commands

```bash
# Send one message right now, without the server (prints the result for each recipient)
java -jar target/local-smtp-server.jar send --from me@yourdomain.com --to friend@gmail.com \
     --subject "Hello" --body "Sent straight from my machine"

# Show where mail for a domain would go
java -jar target/local-smtp-server.jar mx gmail.com

# Create a DKIM key and print the TXT record to publish
java -jar target/local-smtp-server.jar genkey --domain yourdomain.com --selector mail --out dkim.pem
```

Any setting can be overridden on the command line with `-Dsmtp.<name>=<value>`, e.g.
`java -Dsmtp.listen.port=2600 -jar target/local-smtp-server.jar`.

## Relay mode (recommended for customer email)

Set `relay.host` and the server stops doing MX lookups. It sends every message to your email provider,
over TLS (verified by default) and logged in with your provider's SMTP credentials:

```properties
relay.host=email-smtp.us-east-1.amazonaws.com   # or smtp.postmarkapp.com, smtp.sendgrid.net, smtp.mailgun.org...
relay.port=587
relay.tls=starttls                              # or ssl for port 465
relay.username=YOUR_SMTP_USERNAME
relay.password=${SMTP_RELAY_PASSWORD}           # read from an environment variable
```

- If the relay is down, or the login fails, mail **stays queued and is retried** rather than bounced.
  A wrong password is logged as `login to ... failed` on every attempt.
- The password is never sent over an unencrypted connection, except to a server on this machine.
- The provider handles IP reputation, bounces, spam complaints and suppression lists. Set up its
  bounce/complaint webhooks or notifications, and stop mailing addresses that bounce or complain.

### Checklist before mailing customers

1. **Verify your sending domain with the provider.** It will give you the SPF and DKIM DNS records to
   add. Also publish DMARC: `_dmarc.yourdomain.com TXT "v=DMARC1; p=none; rua=mailto:dmarc@yourdomain.com"`.
2. **Send from your own domain**, e.g. `orders@yourdomain.com`, never a gmail.com address.
3. **Marketing / bulk mail** must include an unsubscribe link and a `List-Unsubscribe` header
   (Gmail and Yahoo require one-click unsubscribe for bulk senders). It must only go to people who
   opted in (CAN-SPAM, GDPR, CASL). Keep transactional mail (receipts, password resets) separate from
   marketing, ideally on its own subdomain.
4. **Keep spam complaints under 0.1%** (Gmail's hard limit is 0.3%).
5. **Ramp up volume gradually** on a new account or domain.
6. Run this server on an always-on machine, not a laptop that sleeps. Queued mail waits in
   `spool/` and resumes on restart, but nothing is sent while the machine is off.

## Direct delivery: will the mail actually arrive?

Direct delivery is used when `relay.host` is not set. It suits notifications to yourself or internal
mail, not customers.

The software side is done. Whether Gmail, Outlook and other providers *accept* mail from your
machine depends on your network and DNS:

1. **Outbound port 25 must be open.** Most home ISPs and cloud providers (AWS, GCP, Azure) block it.
   Check with `nc -vz gmail-smtp-in.l.google.com 25` (or `telnet ... 25`). If it hangs, ask your
   provider to unblock it or run this on a host that allows it.
2. **Use a domain you control.** Put it in the `From` address.
3. **Reverse DNS (PTR).** Your public IP's PTR record should resolve to a name, and that name should
   resolve back to the IP. Set `hostname=` to that name. Gmail rejects mail from IPs without PTR.
4. **SPF.** Publish a TXT record on your domain, e.g. `v=spf1 ip4:<your-public-ip> -all`.
5. **DKIM.** Run `genkey`, publish the printed TXT record and set the `dkim.*` settings.
6. **DMARC.** For example, `_dmarc.yourdomain.com TXT "v=DMARC1; p=none; rua=mailto:you@yourdomain.com"`.
7. **Residential IPs** are often listed in Spamhaus PBL, and many providers refuse them whatever you
   do. A small VPS with port 25 open and a PTR record you can set is the dependable setup.

## Security

- By default the listener binds to `127.0.0.1`, so only programs on this machine can use it. If you
  set `listen.host=0.0.0.0`, also set `auth.username` and `auth.password`. Otherwise you are running
  an **open relay**, and spammers will find it within hours.
- The submission listener has no TLS, so send AUTH credentials only over localhost or a trusted network.
- Outbound TLS is opportunistic by default and doesn't verify certificates. Postfix and most MTAs
  behave the same way, because MX certificates rarely match. Set `delivery.require.tls=true` and
  `delivery.verify.tls=true` for strict delivery.

## Behavior notes

- If a message permanently fails (unknown domain, `5xx` reply, or the server gave up after
  `delivery.max.attempts`), it is logged. No bounce email is generated, because the sender is local.
- The default retry schedule is 1, 2, 4, 8, 16, 32 and 64 minutes, which is about 2 hours in total.
  This also gets through greylisting.
