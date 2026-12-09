package com.swagspring.smtp;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Server configuration. Values come from an optional properties file and can be
 * overridden with JVM system properties prefixed with {@code smtp.}
 * (for example {@code -Dsmtp.listen.port=2526}).
 */
public final class Config {

	/** Address the SMTP listener binds to. Keep it on loopback unless you set up AUTH. */
	public String listenHost = "127.0.0.1";
	public int listenPort = 2525;
	/** Name used in the greeting, in EHLO to remote servers and in Message-IDs. Should match your PTR record. */
	public String hostname = defaultHostname();
	public int maxMessageSize = 25 * 1024 * 1024;
	public int maxRecipients = 100;

	/** If both are set, clients must authenticate (AUTH PLAIN / LOGIN) before sending. */
	public String authUsername;
	public String authPassword;

	/** Port of the remote MX servers. Always 25 on the internet; changeable for tests. */
	public int deliveryPort = 25;
	/** Refuse to deliver over a connection that could not be upgraded with STARTTLS. */
	public boolean deliveryRequireTls = false;
	/** Verify the remote server's certificate. Most MTAs don't, because MX certificates rarely match. */
	public boolean deliveryVerifyTls = false;
	/** Keep retrying temporary failures this long before giving up (mail servers use 3-5 days). */
	public int deliveryMaxAgeHours = 72;
	public int deliveryRetryInitialSeconds = 60;
	/** Upper bound for the exponential backoff between attempts. */
	public int deliveryRetryMaxSeconds = 3600;
	/**
	 * Local IP to send from. Set it to the public IP whose reverse DNS (PTR) matches {@link #hostname},
	 * or the receiving servers may see mail coming from another address of this machine.
	 */
	public String deliveryBindAddress;
	/**
	 * The public IP receivers see, for the doctor command. Needed on AWS, Lightsail and most clouds, where
	 * the static public IP is mapped onto a private address and the machine can't see it.
	 */
	public String publicIp;
	/** Connect to MX servers over IPv4 when possible. IPv6 sending needs its own PTR and SPF entries. */
	public boolean deliveryPreferIpv4 = true;
	/** Simultaneous connections to one recipient domain; big providers throttle more than a few. */
	public int deliveryMaxConnectionsPerDomain = 3;
	/** Messages per hour to one recipient domain (0 = no limit). Keep it low while a new IP warms up. */
	public int deliveryMaxPerDomainPerHour = 0;

	/** Addresses that hard-bounced; mail to them is refused at RCPT TO. One address per line. */
	public String suppressionFile = "suppressed.txt";
	/** Every final outcome (delivered / bounced) is appended here as one JSON object per line. */
	public String deliveryLogFile = "deliveries.jsonl";
	/** Optional URL that receives each delivery event as a JSON POST, e.g. an endpoint in your app. */
	public String eventsWebhookUrl;
	public int deliveryThreads = 4;
	public int connectTimeoutSeconds = 30;
	public int readTimeoutSeconds = 300;

	/** Optional DNS server for MX lookups (e.g. 8.8.8.8); defaults to the system resolver. */
	public String dnsServer;

	/** Directory where queued messages are kept so they survive a restart. */
	public String spoolDir = "spool";

	/** DKIM signing; enabled when domain, selector and key file are all set. */
	public String dkimDomain;
	public String dkimSelector;
	public String dkimPrivateKey;

	public boolean dkimEnabled() {
		return notBlank(dkimDomain) && notBlank(dkimSelector) && notBlank(dkimPrivateKey);
	}

	public boolean authRequired() {
		return notBlank(authUsername) && authPassword != null;
	}

	public static Config load(Path file) throws IOException {
		Properties p = new Properties();
		if (file != null) {
			try (InputStream in = Files.newInputStream(file)) {
				p.load(in);
			}
		}
		for (String name : System.getProperties().stringPropertyNames()) {
			if (name.startsWith("smtp.")) {
				p.setProperty(name.substring(5), System.getProperty(name));
			}
		}
		Config c = new Config();
		c.listenHost = p.getProperty("listen.host", c.listenHost);
		c.listenPort = intProp(p, "listen.port", c.listenPort);
		c.hostname = p.getProperty("hostname", c.hostname);
		c.maxMessageSize = intProp(p, "max.message.size", c.maxMessageSize);
		c.maxRecipients = intProp(p, "max.recipients", c.maxRecipients);
		c.authUsername = p.getProperty("auth.username");
		c.authPassword = p.getProperty("auth.password");
		c.deliveryPort = intProp(p, "delivery.port", c.deliveryPort);
		c.deliveryRequireTls = Boolean.parseBoolean(p.getProperty("delivery.require.tls", "false"));
		c.deliveryVerifyTls = Boolean.parseBoolean(p.getProperty("delivery.verify.tls", "false"));
		c.deliveryMaxAgeHours = intProp(p, "delivery.max.age.hours", c.deliveryMaxAgeHours);
		c.deliveryRetryInitialSeconds = intProp(p, "delivery.retry.initial.seconds", c.deliveryRetryInitialSeconds);
		c.deliveryRetryMaxSeconds = intProp(p, "delivery.retry.max.seconds", c.deliveryRetryMaxSeconds);
		c.deliveryBindAddress = p.getProperty("delivery.bind.address");
		c.publicIp = p.getProperty("public.ip");
		c.deliveryPreferIpv4 = Boolean.parseBoolean(p.getProperty("delivery.prefer.ipv4", "true"));
		c.deliveryMaxConnectionsPerDomain = intProp(p, "delivery.max.connections.per.domain",
				c.deliveryMaxConnectionsPerDomain);
		c.deliveryMaxPerDomainPerHour = intProp(p, "delivery.max.per.domain.per.hour", c.deliveryMaxPerDomainPerHour);
		c.suppressionFile = p.getProperty("suppression.file", c.suppressionFile);
		c.deliveryLogFile = p.getProperty("delivery.log.file", c.deliveryLogFile);
		c.eventsWebhookUrl = p.getProperty("events.webhook.url");
		c.deliveryThreads = intProp(p, "delivery.threads", c.deliveryThreads);
		c.connectTimeoutSeconds = intProp(p, "connect.timeout.seconds", c.connectTimeoutSeconds);
		c.readTimeoutSeconds = intProp(p, "read.timeout.seconds", c.readTimeoutSeconds);
		c.dnsServer = p.getProperty("dns.server");
		c.spoolDir = p.getProperty("spool.dir", c.spoolDir);
		c.dkimDomain = p.getProperty("dkim.domain");
		c.dkimSelector = p.getProperty("dkim.selector");
		c.dkimPrivateKey = p.getProperty("dkim.private.key");
		return c;
	}

	private static int intProp(Properties p, String key, int def) {
		String v = p.getProperty(key);
		return v == null || v.trim().isEmpty() ? def : Integer.parseInt(v.trim());
	}

	static boolean notBlank(String s) {
		return s != null && !s.trim().isEmpty();
	}

	private static String defaultHostname() {
		try {
			return InetAddress.getLocalHost().getCanonicalHostName();
		} catch (IOException e) {
			return "localhost";
		}
	}
}
