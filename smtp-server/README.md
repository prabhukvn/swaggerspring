# Local SMTP server (direct delivery, no third-party senders)

A self-contained mail server (JDK 11+, no dependencies). Your apps hand mail to it on `localhost:2525`.
It delivers each message **directly** to the recipient's mail server (the MX of gmail.com,
outlook.com, the customer's company domain, ...). No email provider or relay is involved.

- SMTP listener: EHLO/HELO, MAIL, RCPT, DATA, SIZE, 8BITMIME, PIPELINING, optional AUTH PLAIN/LOGIN
- MX lookup with preference order, implicit MX and null-MX handling; IPv4 preferred, fixed source IP
- Opportunistic STARTTLS (or required TLS with certificate checks)
- **DKIM signing** (rsa-sha256, relaxed/relaxed) and a `genkey` command
- On-disk queue; temporary failures retried with backoff for up to **72 hours**
- **Bounce handling:** addresses that don't exist go on a suppression list and are refused from then on
- **Delivery log** (`deliveries.jsonl`) and an optional **webhook** that POSTs every outcome to your app
- **Per-domain throttling** (connections and messages/hour) for warming up a new IP
- **`doctor` command** that checks everything receivers look at: PTR, SPF, DKIM, DMARC, blocklists, port 25

> **Deploying on AWS Lightsail?** Follow [deploy/lightsail/README.md](deploy/lightsail/README.md): one
> script creates the server and static IP, installs this as a service and prints your DNS records.

## What the machine needs

Big mailbox providers decide whether to accept your mail mostly from the sending machine's IP and
DNS. The software can't fix these, so check them first:

| Requirement | Why |
|---|---|
| **Outbound port 25 open** | Delivery to MX servers only happens on port 25. Most home ISPs and AWS/GCP/Azure block it by default; many VPS hosts open it on request. |
| **Static public IPv4** | Reputation is tied to the IP. Behind home NAT with a dynamic IP, direct delivery won't work reliably. |
| **Reverse DNS (PTR)** | The IP's PTR must be your mail hostname, e.g. `mail.yourdomain.com`, and that name must point back to the IP. It is set by whoever owns the IP (your VPS/hosting provider). Gmail rejects mail without it. |
| **IP not on blocklists** | Check Spamhaus etc. before you start; `doctor` does this. |

A small VPS from a host that allows port 25 and lets you set PTR records is the usual setup. Run this
server there, and point your apps at it (over localhost, or over the network with AUTH).

## Setup, step by step

```bash
cd smtp-server && mvn package
cp smtp.properties.example smtp.properties

# 1. DKIM key; publish the TXT record it prints
java -jar target/local-smtp-server.jar genkey --domain yourdomain.com --selector mail --out /etc/smtp/dkim.pem
```

2. In `smtp.properties`, set `hostname=mail.yourdomain.com`, `delivery.bind.address=<public IP>` and the `dkim.*` lines.
3. DNS records for `yourdomain.com`:
   - `mail.yourdomain.com  A    <public IP>`
   - PTR for `<public IP>` → `mail.yourdomain.com`, set at your hosting provider
   - `yourdomain.com  TXT  "v=spf1 ip4:<public IP> -all"` (merge with any existing SPF record)
   - `mail._domainkey.yourdomain.com  TXT  "v=DKIM1; k=rsa; p=..."` (printed by `genkey`)
   - `_dmarc.yourdomain.com  TXT  "v=DMARC1; p=none; rua=mailto:dmarc@yourdomain.com"`
4. Check everything:

```bash
java -jar target/local-smtp-server.jar doctor --config smtp.properties --domain yourdomain.com
```
```
[ OK ] Hostname: mail.yourdomain.com -> [203.0.113.10]
[ OK ] Reverse DNS: 203.0.113.10 -> mail.yourdomain.com -> 203.0.113.10
[ OK ] SPF: 203.0.113.10 is allowed by v=spf1 ip4:203.0.113.10 -all
[ OK ] DKIM: mail._domainkey.yourdomain.com matches /etc/smtp/dkim.pem
[ OK ] DMARC: v=DMARC1; p=none; rua=mailto:dmarc@yourdomain.com
[ OK ] Blocklist: not listed on zen.spamhaus.org
[ OK ] Port 25: outbound connections work (gmail-smtp-in.l.google.com answered)
```

5. Start it, and send a test to a Gmail address you own. In Gmail, use *Show original*: SPF, DKIM and DMARC
   should all say **PASS**.

```bash
java -jar target/local-smtp-server.jar serve --config smtp.properties
```

## Sending from your app

Any SMTP client works. For Spring Boot (`spring-boot-starter-mail`):

```properties
spring.mail.host=localhost
spring.mail.port=2525
```

Always send from an address on your own domain (`orders@yourdomain.com`), the same domain you set up DKIM for.

If a recipient is on the suppression list, the server refuses it immediately at `RCPT TO` with
`550 5.1.1 ... suppressed`, so your app finds out at send time.

### Delivery results

Each final outcome is appended to `deliveries.jsonl`, and POSTed to `events.webhook.url` if one is set:

```json
{"time":"2026-12-08T10:54:00Z","event":"bounced","id":"49f82732f1824f32","from":"orders@yourdomain.com",
 "to":"bad@example.net","suppressed":true,"detail":"550 5.1.1 No such user"}
```

| `event` | Meaning |
|---|---|
| `delivered` | The recipient's server accepted the message (it may still file it as spam). |
| `bounced` | The address doesn't exist. It is added to `suppressed.txt`; delete the line to allow it again. |
| `failed` | Permanent rejection for another reason (often spam/policy, e.g. `5.7.x`: check your setup), or still undeliverable after 72 h. The address is **not** suppressed. |

Messages that are accepted and *later* bounced (asynchronous bounces) are sent to the envelope sender's
mailbox. Watch that mailbox, or ask for inbound bounce processing as a follow-up.

## Warming up a new IP

A brand-new IP that suddenly sends thousands of mails gets throttled (`421`/`451`) or blocked. Start low
and increase over 2–4 weeks:

```properties
delivery.max.per.domain.per.hour=50     # e.g. week 1: 50, week 2: 200, week 3: 1000, then 0 = no limit
delivery.max.connections.per.domain=3
```

Throttled mail waits in the queue; nothing is lost. Start with your most engaged customers
(transactional mail: receipts, password resets) before any newsletters.

## Rules for customer email

- **Marketing mail** needs consent (GDPR/CAN-SPAM/CASL), a visible unsubscribe link and a one-click
  `List-Unsubscribe` + `List-Unsubscribe-Post` header, which Gmail and Yahoo require for bulk senders. Add
  them in your app when building the message.
- Keep spam complaints below **0.1%** (Gmail blocks at 0.3%). Register the domain with
  [Google Postmaster Tools](https://postmaster.google.com) and Microsoft SNDS to watch your reputation.
- Never buy lists or mail old, unverified addresses; the bounce rate will burn the IP.

## Security

- The listener binds to `127.0.0.1` by default. If you open it to the network (`listen.host=0.0.0.0`),
  set `auth.username`/`auth.password` and firewall it to your app servers. **An open relay will be found
  by spammers within hours and the IP blocklisted.**
- Keep the DKIM private key readable only by the server's user.

## All commands

```
serve   [--config FILE]                  run the server (default)
send    --from A --to B[,C] --subject S (--body T | --body-file F | --eml F) [--config FILE]
mx      DOMAIN                           show a domain's mail servers
doctor  [--domain D] [--ip IP] [--config FILE]
genkey  --domain D [--selector S] [--out FILE]
```

Any setting can be overridden with `-Dsmtp.<name>=<value>`.
