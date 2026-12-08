package com.swagspring.smtp;

import java.io.IOException;
import java.io.Writer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import com.swagspring.smtp.SmtpClient.Result;
import com.swagspring.smtp.SmtpClient.Status;

/**
 * Records the outcome of every delivery, keeps the suppression list of addresses that hard-bounced,
 * and optionally reports each outcome to a webhook in your application.
 *
 * <p>Repeatedly mailing addresses that don't exist is one of the fastest ways for a sending IP to lose
 * its reputation, so hard bounces are suppressed automatically.
 */
public final class BounceTracker {

	private static final Logger LOG = Logger.getLogger(BounceTracker.class.getName());

	/**
	 * Permanent failures that mean the address itself is bad (RFC 3463 X.1.x addressing status,
	 * 5.2.1 mailbox disabled, or a domain that cannot receive mail). Rejections for policy or spam
	 * reasons (5.7.x) are about the sender, not the address, so they don't suppress it.
	 */
	private static final Pattern BAD_ADDRESS = Pattern.compile(
			"\\b5\\.1\\.\\d+\\b|\\b5\\.2\\.1\\b|does not exist|does not accept mail|no such user|user unknown"
					+ "|unknown user|mailbox unavailable|recipient rejected|invalid recipient",
			Pattern.CASE_INSENSITIVE);
	private static final Pattern SENDER_PROBLEM = Pattern.compile("\\b5\\.7\\.\\d+\\b|spam|blocked|block list"
			+ "|blacklist|reputation|policy|authenticat|spf|dkim|dmarc|ptr|reverse", Pattern.CASE_INSENSITIVE);

	private final Path suppressionFile;
	private final Path logFile;
	private final String webhookUrl;
	private final HttpClient http;
	private final Set<String> suppressed = new HashSet<>();

	public BounceTracker(Config config) throws IOException {
		this.suppressionFile = Paths.get(config.suppressionFile);
		this.logFile = Paths.get(config.deliveryLogFile);
		this.webhookUrl = Config.notBlank(config.eventsWebhookUrl) ? config.eventsWebhookUrl.trim() : null;
		this.http = webhookUrl == null ? null
				: HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
		if (Files.exists(suppressionFile)) {
			for (String line : Files.readAllLines(suppressionFile, StandardCharsets.UTF_8)) {
				String a = line.trim();
				if (!a.isEmpty() && !a.startsWith("#")) {
					suppressed.add(a.toLowerCase(Locale.ROOT));
				}
			}
		}
	}

	public synchronized boolean isSuppressed(String address) {
		return suppressed.contains(address.toLowerCase(Locale.ROOT));
	}

	/** True when a permanent failure says the address is bad (as opposed to our mail being refused). */
	static boolean isBadAddress(Result r) {
		if (r.status != Status.PERMANENT_FAILURE || r.detail == null) {
			return false;
		}
		return BAD_ADDRESS.matcher(r.detail).find() && !SENDER_PROBLEM.matcher(r.detail).find();
	}

	/** Records a final outcome; suppresses the address if it hard-bounced. */
	public void record(Envelope env, String recipient, Result r) {
		String event;
		if (r.status == Status.DELIVERED) {
			event = "delivered";
		} else if (isBadAddress(r)) {
			event = "bounced";
			suppress(recipient);
		} else {
			event = "failed";
		}
		String json = "{\"time\":\"" + Instant.now() + "\",\"event\":\"" + event + "\",\"id\":\"" + env.id
				+ "\",\"from\":" + quote(env.from) + ",\"to\":" + quote(recipient) + ",\"suppressed\":"
				+ "bounced".equals(event) + ",\"detail\":" + quote(r.detail) + "}";
		synchronized (this) {
			try (Writer w = Files.newBufferedWriter(logFile, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
					StandardOpenOption.APPEND)) {
				w.write(json + "\n");
			} catch (IOException e) {
				LOG.log(Level.WARNING, "could not write " + logFile, e);
			}
		}
		if (http != null) {
			HttpRequest req = HttpRequest.newBuilder(URI.create(webhookUrl)).timeout(Duration.ofSeconds(15))
					.header("Content-Type", "application/json")
					.POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8)).build();
			http.sendAsync(req, HttpResponse.BodyHandlers.discarding()).whenComplete((resp, err) -> {
				if (err != null || resp.statusCode() >= 300) {
					LOG.warning("webhook " + webhookUrl + " failed: " + (err != null ? err : resp.statusCode()));
				}
			});
		}
	}

	private synchronized void suppress(String address) {
		String a = address.toLowerCase(Locale.ROOT);
		if (suppressed.add(a)) {
			try {
				Files.write(suppressionFile, (a + "\n").getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE,
						StandardOpenOption.APPEND);
			} catch (IOException e) {
				LOG.log(Level.WARNING, "could not write " + suppressionFile, e);
			}
			LOG.info("suppressed " + a + " after a hard bounce");
		}
	}

	static String quote(String s) {
		if (s == null) {
			return "null";
		}
		StringBuilder sb = new StringBuilder("\"");
		for (char c : s.toCharArray()) {
			switch (c) {
			case '"':
				sb.append("\\\"");
				break;
			case '\\':
				sb.append("\\\\");
				break;
			case '\n':
				sb.append("\\n");
				break;
			case '\r':
				sb.append("\\r");
				break;
			case '\t':
				sb.append("\\t");
				break;
			default:
				if (c < 0x20) {
					sb.append(String.format("\\u%04x", (int) c));
				} else {
					sb.append(c);
				}
			}
		}
		return sb.append('"').toString();
	}
}
