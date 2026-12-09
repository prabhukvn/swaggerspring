# Run the SMTP server on AWS Lightsail (Mumbai) with a static IP

Cost: about **$7/month (~₹700 with GST)** on the 1 GB plan, static IP included, or ~$5 on the 512 MB plan.
Check current prices on the Lightsail pricing page.

You run everything from your own computer with `lightsail.sh`. It creates the server, attaches a static IP,
sets the firewall, installs the mail server as a service and prints the DNS records you need.

## 0. What you need on your computer

- **AWS CLI v2**, logged in to your account: `aws configure` (or `aws sso login`). The user needs Lightsail
  permissions (for example an administrator, or a policy allowing `lightsail:*`).
- **ssh** and **scp** (built into macOS, Linux and Windows 10+).
- **JDK 11 or newer** to build the jar (`java -version`).
- A **domain** you control, e.g. `yourdomain.com`, and access to its DNS settings.

## 1. Configure

```bash
cd smtp-server/deploy/lightsail
cp lightsail.env.example lightsail.env
```

Edit `lightsail.env` and set at least:

```bash
DOMAIN=yourdomain.com
MAIL_HOST=mail.yourdomain.com
```

Where do your apps run?
- **On this same Lightsail server:** leave `APP_CIDRS` empty. They send to `localhost:2525`, and nothing is exposed.
- **Elsewhere (EC2, office, another VPS):** set `APP_CIDRS` to their public IPs and set a long random
  `SMTP_AUTH_PASSWORD`. Port 2525 is then opened only to those IPs, with login required.

## 2. Create the server and static IP

```bash
./lightsail.sh create
```

This creates a 1 GB Amazon Linux 2023 instance in Mumbai and a static IP, attaches the IP, and closes every
port except SSH (and 2525 for your apps, if configured). It prints the static IP. Running it again is safe.

## 3. Two things to do right away (they take 1–2 days)

1. **DNS A record:** `mail.yourdomain.com → <static IP>` at your DNS provider.
2. **AWS request** to unblock port 25 and set reverse DNS:
   <https://aws-portal.amazon.com/gp/aws/html-forms-controller/contactus/ec2-email-limit-rdns-request>
   - IP address: your static IP
   - Reverse DNS record: `mail.yourdomain.com` (the A record from step 1 must already exist)
   - Use case: describe the mail honestly, e.g. *"Transactional email (order confirmations, password resets) to our
     own customers from yourdomain.com. SPF, DKIM and DMARC are configured; hard bounces are suppressed
     automatically; volume about N per day."*

   Until AWS approves, mail stays **queued** and is retried for 72 hours, so nothing is lost.

## 4. Install the mail server

```bash
./lightsail.sh deploy
```

This builds the jar on your computer, copies it over and runs the server-side setup:
- **Software:** Java 21, a 1 GB swap file, and a dedicated `smtp` system user.
- **Mail setup:** a DKIM key and `/etc/smtp/smtp.properties`.
- **Service:** a systemd service, `local-smtp`, that starts on boot and restarts if it crashes.

At the end it prints **all the DNS records** to publish.

Run `deploy` again whenever you update the code. It keeps the DKIM key, queue and config. To regenerate the
config from `lightsail.env`, run `RESET_CONFIG=1 ./lightsail.sh deploy`.

## 5. Publish DNS records

`./lightsail.sh dns` prints them again:

| Name | Type | Value |
|---|---|---|
| `mail.yourdomain.com` | A | static IP |
| `yourdomain.com` | TXT | `v=spf1 ip4:<static IP> -all` (merge into an existing SPF record if you have one) |
| `mail._domainkey.yourdomain.com` | TXT | `v=DKIM1; k=rsa; p=...` (printed by deploy) |
| `_dmarc.yourdomain.com` | TXT | `v=DMARC1; p=none; rua=mailto:dmarc@yourdomain.com` |

## 6. Check

```bash
./lightsail.sh doctor
```

Wait until every line says `[ OK ]`: reverse DNS and port 25 turn green once AWS has processed your request.
Then send yourself a test and, in Gmail, open **⋮ → Show original**. SPF, DKIM and DMARC should all say **PASS**.

## 7. Point your apps at it

Apps on the same server use `localhost:2525`, no login. Apps elsewhere use `<static IP>:2525` with the
username and password from `lightsail.env`. For Spring Boot:

```properties
spring.mail.host=localhost            # or the static IP / mail.yourdomain.com
spring.mail.port=2525
# only when APP_CIDRS is used:
spring.mail.username=app
spring.mail.password=${SMTP_AUTH_PASSWORD}
spring.mail.properties.mail.smtp.auth=true
```

> The submission port doesn't offer TLS yet, so the password crosses the network unencrypted. Use it only from
> fixed app IPs (as the firewall enforces) or over a VPN/SSH tunnel, or ask for STARTTLS support to be added.

## Day-to-day

| Command | What it does |
|---|---|
| `./lightsail.sh status` | Service state, queued messages, suppressed addresses, last deliveries |
| `./lightsail.sh logs` | Live server log (Ctrl+C to stop) |
| `./lightsail.sh doctor` | Re-run the deliverability checks |
| `./lightsail.sh ssh` | Open a shell on the server |
| `./lightsail.sh destroy` | Delete the instance (asks for confirmation; keeps the static IP unless you say so) |

On the server:
- **Config:** `/etc/smtp/smtp.properties`. Apply changes with `sudo systemctl restart local-smtp`.
- **Delivery log:** `/var/lib/smtp/deliveries.jsonl`.
- **Suppression list:** `/var/lib/smtp/suppressed.txt`. Delete a line to allow that address again.

**Warm-up:** the config starts at `delivery.max.per.domain.per.hour=50`. Raise it week by week
(50 → 200 → 1000 → `0` = unlimited) while watching for `421`/`451` deferrals in `./lightsail.sh logs`.

**Backups:** in the Lightsail console, enable **automatic snapshots** (about $1/month for this size). They keep
the DKIM key and queue. The static IP is separate and stays the same if you rebuild from a snapshot: detach it
from the old instance and attach it to the new one.
