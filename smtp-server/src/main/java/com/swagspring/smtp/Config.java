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
	public int deliveryMaxAttempts = 6;
	public int deliveryRetryInitialSeconds = 60;
	public int deliveryThreads = 4;
	public int connectTimeoutSeconds = 30;
	public int readTimeoutSeconds = 300;

	/**
	 * Relay ("smarthost"): when relay.host is set, every message goes to this server (for example a
	 * transactional email provider such as Amazon SES, Postmark, SendGrid or Mailgun) instead of
	 * straight to the recipients' MX servers.
	 */
	public String relayHost;
	public int relayPort = 587;
	/** none | starttls | ssl (implicit TLS, usually port 465). */
	public String relayTls = "starttls";
	public boolean relayVerifyTls = true;
	public String relayUsername;
	public String relayPassword;

	public boolean relayEnabled() {
		return notBlank(relayHost);
	}

	public SmtpClient.Route relayRoute() {
		SmtpClient.TlsMode mode;
		switch (relayTls.trim().toLowerCase(java.util.Locale.ROOT)) {
		case "none":
			mode = SmtpClient.TlsMode.NONE;
			break;
		case "ssl":
		case "tls":
		case "implicit":
			mode = SmtpClient.TlsMode.IMPLICIT;
			break;
		case "starttls":
			mode = SmtpClient.TlsMode.STARTTLS;
			break;
		default:
			throw new IllegalArgumentException("relay.tls must be none, starttls or ssl, not " + relayTls);
		}
		String user = notBlank(relayUsername) ? relayUsername.trim() : null;
		return new SmtpClient.Route(relayHost.trim(), relayPort, mode, relayVerifyTls, user,
				user == null ? null : (relayPassword == null ? "" : relayPassword));
	}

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
		c.deliveryMaxAttempts = intProp(p, "delivery.max.attempts", c.deliveryMaxAttempts);
		c.deliveryRetryInitialSeconds = intProp(p, "delivery.retry.initial.seconds", c.deliveryRetryInitialSeconds);
		c.deliveryThreads = intProp(p, "delivery.threads", c.deliveryThreads);
		c.connectTimeoutSeconds = intProp(p, "connect.timeout.seconds", c.connectTimeoutSeconds);
		c.readTimeoutSeconds = intProp(p, "read.timeout.seconds", c.readTimeoutSeconds);
		c.relayHost = p.getProperty("relay.host");
		c.relayPort = intProp(p, "relay.port", c.relayPort);
		c.relayTls = p.getProperty("relay.tls", c.relayTls);
		c.relayVerifyTls = Boolean.parseBoolean(p.getProperty("relay.verify.tls", "true"));
		c.relayUsername = p.getProperty("relay.username");
		c.relayPassword = env(p.getProperty("relay.password"));
		c.authPassword = env(c.authPassword);
		c.dnsServer = p.getProperty("dns.server");
		c.spoolDir = p.getProperty("spool.dir", c.spoolDir);
		c.dkimDomain = p.getProperty("dkim.domain");
		c.dkimSelector = p.getProperty("dkim.selector");
		c.dkimPrivateKey = p.getProperty("dkim.private.key");
		return c;
	}

	/** Lets secrets be written as ${ENV_VAR} so they don't have to sit in the properties file. */
	static String env(String value) {
		if (value != null && value.startsWith("${") && value.endsWith("}")) {
			String v = System.getenv(value.substring(2, value.length() - 1));
			if (v == null) {
				throw new IllegalArgumentException("environment variable " + value + " is not set");
			}
			return v;
		}
		return value;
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
