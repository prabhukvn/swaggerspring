# Local SMTP server (direct delivery)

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

## Will the mail actually arrive?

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
