package com.swagspring.smtp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

import com.swagspring.smtp.SmtpClient.Result;
import com.swagspring.smtp.SmtpClient.Status;

/**
 * Accepts messages from the SMTP listener, stores them in the spool directory and delivers them
 * straight to each recipient domain's MX. Temporary failures are retried with exponential backoff
 * until {@code delivery.max.age.hours}; hard bounces are suppressed; every outcome is recorded.
 */
public final class DeliveryQueue implements MessageHandler, AutoCloseable {

	private static final Logger LOG = Logger.getLogger(DeliveryQueue.class.getName());
	private static final String QUEUED_PREFIX = "#queued=";

	/** Notified for every final per-recipient outcome (delivered, bounced, or given up). */
	public interface Listener {
		void onFinalResult(Envelope envelope, String recipient, Result result);
	}

	private final Config config;
	private final DirectDeliverer deliverer;
	private final DkimSigner signer;
	private final BounceTracker tracker;
	private final DomainThrottle throttle;
	private final Path spool;
	private final ScheduledExecutorService scheduler;
	private volatile Listener listener = (e, r, res) -> { };

	public DeliveryQueue(Config config, DirectDeliverer deliverer, DkimSigner signer, BounceTracker tracker) {
		this.config = config;
		this.deliverer = deliverer;
		this.signer = signer;
		this.tracker = tracker;
		this.throttle = new DomainThrottle(config.deliveryMaxConnectionsPerDomain, config.deliveryMaxPerDomainPerHour);
		this.spool = Paths.get(config.spoolDir);
		this.scheduler = Executors.newScheduledThreadPool(config.deliveryThreads, r -> {
			Thread t = new Thread(r, "smtp-delivery");
			t.setDaemon(true);
			return t;
		});
	}

	public void setListener(Listener listener) {
		this.listener = listener;
	}

	/** Creates the spool directory and resumes delivery of anything left from a previous run. */
	public void start() throws IOException {
		Files.createDirectories(spool);
		int resumed = 0;
		try (DirectoryStream<Path> files = Files.newDirectoryStream(spool, "*.env")) {
			for (Path envFile : files) {
				String id = envFile.getFileName().toString().replaceFirst("\\.env$", "");
				Path eml = spool.resolve(id + ".eml");
				if (!Files.exists(eml)) {
					Files.deleteIfExists(envFile);
					continue;
				}
				List<String> lines = new ArrayList<>(Files.readAllLines(envFile, StandardCharsets.UTF_8));
				long queuedAt = Files.getLastModifiedTime(eml).toMillis();
				if (!lines.isEmpty() && lines.get(0).startsWith(QUEUED_PREFIX)) {
					queuedAt = Long.parseLong(lines.remove(0).substring(QUEUED_PREFIX.length()));
				}
				if (lines.size() < 2) {
					continue;
				}
				Envelope env = new Envelope(id, lines.get(0), lines.subList(1, lines.size()), Files.readAllBytes(eml),
						queuedAt);
				scheduleAll(env);
				resumed++;
			}
		}
		if (resumed > 0) {
			LOG.info("resumed " + resumed + " queued message(s) from " + spool.toAbsolutePath());
		}
	}

	@Override
	public String checkRecipient(String recipient) {
		if (tracker.isSuppressed(recipient)) {
			return "550 5.1.1 <" + recipient + "> previously hard-bounced and is suppressed (see "
					+ config.suppressionFile + ")";
		}
		return null;
	}

	@Override
	public String accept(Envelope incoming) throws Exception {
		Envelope env = incoming;
		if (signer != null) {
			env = new Envelope(incoming.id, incoming.from, incoming.pendingRecipients(), signer.sign(incoming.data));
		}
		Files.write(spool.resolve(env.id + ".eml"), env.data);
		writeEnvelope(env);
		LOG.info("queued " + env.id + " from <" + env.from + "> to " + env.pendingRecipients());
		scheduleAll(env);
		return env.id;
	}

	private void scheduleAll(Envelope env) {
		Map<String, List<String>> byDomain = new LinkedHashMap<>();
		for (String r : env.pendingRecipients()) {
			byDomain.computeIfAbsent(Envelope.domainOf(r), d -> new ArrayList<>()).add(r);
		}
		byDomain.forEach((domain, rcpts) -> schedule(env, domain, rcpts, 1, 0));
	}

	private void schedule(Envelope env, String domain, List<String> rcpts, int attempt, long delaySeconds) {
		scheduler.schedule(() -> attempt(env, domain, rcpts, attempt), delaySeconds, TimeUnit.SECONDS);
	}

	private void attempt(Envelope env, String domain, List<String> rcpts, int attempt) {
		long wait = throttle.tryAcquire(domain, System.currentTimeMillis());
		if (wait > 0) {
			schedule(env, domain, rcpts, attempt, wait); // throttled: not counted as an attempt
			return;
		}
		try {
			Map<String, Result> results = deliverer.deliverToDomain(domain, env.from, rcpts, env.data);
			boolean expired = System.currentTimeMillis() - env.queuedAt >= config.deliveryMaxAgeHours * 3_600_000L;
			List<String> retry = new ArrayList<>();
			for (Map.Entry<String, Result> e : results.entrySet()) {
				Result r = e.getValue();
				if (r.status == Status.DELIVERED) {
					LOG.info(env.id + " delivered to <" + e.getKey() + ">: " + r.detail);
					done(env, e.getKey(), r);
				} else if (r.status == Status.PERMANENT_FAILURE) {
					LOG.warning(env.id + " rejected for <" + e.getKey() + ">: " + r.detail);
					done(env, e.getKey(), r);
				} else if (expired) {
					LOG.warning(env.id + " giving up on <" + e.getKey() + "> after " + config.deliveryMaxAgeHours
							+ "h (" + attempt + " attempts): " + r.detail);
					done(env, e.getKey(), new Result(Status.PERMANENT_FAILURE, "gave up: " + r.detail));
				} else {
					LOG.info(env.id + " deferred for <" + e.getKey() + "> (attempt " + attempt + "): " + r.detail);
					retry.add(e.getKey());
				}
			}
			if (!retry.isEmpty()) {
				long delay = Math.min((long) config.deliveryRetryInitialSeconds << Math.min(attempt - 1, 20),
						config.deliveryRetryMaxSeconds);
				schedule(env, domain, retry, attempt + 1, delay);
			}
		} catch (RuntimeException e) {
			LOG.log(Level.SEVERE, "unexpected delivery error for " + env.id, e);
			schedule(env, domain, rcpts, attempt + 1, config.deliveryRetryInitialSeconds);
		} finally {
			throttle.release(domain);
		}
	}

	private void done(Envelope env, String rcpt, Result r) {
		synchronized (env) { // keep spool updates for one message in order across domain threads
			updateSpool(env, rcpt);
		}
		tracker.record(env, rcpt, r);
		listener.onFinalResult(env, rcpt, r);
	}

	private void updateSpool(Envelope env, String rcpt) {
		try {
			if (env.complete(rcpt)) {
				Files.deleteIfExists(spool.resolve(env.id + ".env"));
				Files.deleteIfExists(spool.resolve(env.id + ".eml"));
			} else {
				writeEnvelope(env);
			}
		} catch (IOException e) {
			LOG.log(Level.WARNING, "could not update spool for " + env.id, e);
		}
	}

	private synchronized void writeEnvelope(Envelope env) throws IOException {
		List<String> lines = new ArrayList<>();
		lines.add(QUEUED_PREFIX + env.queuedAt);
		lines.add(env.from);
		lines.addAll(env.pendingRecipients());
		Path tmp = spool.resolve(env.id + ".env.tmp");
		Files.write(tmp, lines, StandardCharsets.UTF_8);
		Files.move(tmp, spool.resolve(env.id + ".env"), StandardCopyOption.REPLACE_EXISTING,
				StandardCopyOption.ATOMIC_MOVE);
	}

	@Override
	public void close() {
		scheduler.shutdownNow();
	}
}
