package com.swagspring.smtp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.swagspring.smtp.SmtpClient.Result;
import com.swagspring.smtp.SmtpClient.Status;

/**
 * Runs the real submission server and delivery queue against a fake "remote MX" (another SmtpServer
 * on localhost), with DNS replaced by a stub.
 */
class SmtpEndToEndTest {

	@TempDir
	Path spool;

	private SmtpServer remoteMx;
	private final BlockingQueue<Envelope> received = new LinkedBlockingQueue<>();
	private final AtomicInteger remoteFailuresLeft = new AtomicInteger();

	private SmtpServer submission;
	private DeliveryQueue queue;
	private final Map<String, Result> finalResults = new ConcurrentHashMap<>();

	@BeforeEach
	void startRemoteMx() throws Exception {
		Config mxConfig = new Config();
		mxConfig.listenPort = 0;
		mxConfig.hostname = "mx.example.test";
		remoteMx = new SmtpServer(mxConfig, env -> {
			if (remoteFailuresLeft.getAndDecrement() > 0) {
				throw new IllegalStateException("simulated temporary failure"); // answered with 451
			}
			received.add(env);
			return "remote-1";
		});
		remoteMx.start();
	}

	private void startLocal(String user, String pass) throws Exception {
		Config c = new Config();
		c.listenPort = 0;
		c.hostname = "relay.local.test";
		c.spoolDir = spool.toString();
		c.deliveryPort = remoteMx.getPort();
		c.deliveryRetryInitialSeconds = 1;
		c.deliveryMaxAttempts = 3;
		c.authUsername = user;
		c.authPassword = pass;
		MxResolver stubDns = new MxResolver(null) {
			@Override
			public List<String> resolve(String domain) throws PermanentDnsException {
				if (domain.endsWith(".invalid")) {
					throw new PermanentDnsException("Domain " + domain + " does not exist");
				}
				return Collections.singletonList("127.0.0.1");
			}
		};
		queue = new DeliveryQueue(c, new DirectDeliverer(stubDns, new SmtpClient(c)), null);
		queue.setListener((env, rcpt, result) -> finalResults.put(rcpt, result));
		queue.start();
		submission = new SmtpServer(c, queue);
		submission.start();
	}

	@AfterEach
	void stop() throws Exception {
		if (submission != null) {
			submission.close();
		}
		if (queue != null) {
			queue.close();
		}
		remoteMx.close();
	}

	@Test
	void acceptsMessageAndDeliversItToTheRecipientsMx() throws Exception {
		startLocal(null, null);
		try (Client c = new Client(submission.getPort())) {
			c.expect("220");
			c.send("EHLO laptop");
			c.expectLast("250");
			c.send("MAIL FROM:<me@sender.test>");
			c.expect("250");
			c.send("RCPT TO:<friend@example.test>");
			c.expect("250");
			c.send("RCPT TO:<other@example.test>");
			c.expect("250");
			c.send("DATA");
			c.expect("354");
			c.send("From: me@sender.test\r\nTo: friend@example.test\r\nSubject: hi\r\n\r\nline one\r\n..starts with a dot\r\n.");
			c.expect("250");
			c.send("QUIT");
			c.expect("221");
		}
		Envelope got = received.poll(10, TimeUnit.SECONDS);
		assertTrue(got != null, "remote MX never received the message");
		assertEquals("me@sender.test", got.from);
		assertEquals(Arrays.asList("friend@example.test", "other@example.test"), got.pendingRecipients());
		String msg = new String(got.data, StandardCharsets.UTF_8);
		assertTrue(msg.contains("\r\n.starts with a dot\r\n"), msg);
		assertTrue(msg.contains("Received: from laptop (127.0.0.1)"), msg);
		assertTrue(msg.contains("Message-ID: <"), msg);
		assertTrue(msg.contains("Date: "), msg);
		waitFor(() -> finalResults.size() == 2);
		assertEquals(Status.DELIVERED, finalResults.get("friend@example.test").status);
		waitFor(() -> listSpool().length == 0);
	}

	@Test
	void retriesTemporaryFailuresThenDelivers() throws Exception {
		remoteFailuresLeft.set(1);
		startLocal(null, null);
		submit("me@sender.test", "friend@example.test");
		Envelope got = received.poll(15, TimeUnit.SECONDS);
		assertTrue(got != null, "message was not retried");
		waitFor(() -> finalResults.containsKey("friend@example.test"));
		assertEquals(Status.DELIVERED, finalResults.get("friend@example.test").status);
	}

	@Test
	void unknownDomainFailsPermanentlyWithoutBlockingOthers() throws Exception {
		startLocal(null, null);
		submit("me@sender.test", "nobody@nowhere.invalid", "friend@example.test");
		waitFor(() -> finalResults.size() == 2);
		assertEquals(Status.PERMANENT_FAILURE, finalResults.get("nobody@nowhere.invalid").status);
		assertEquals(Status.DELIVERED, finalResults.get("friend@example.test").status);
		assertEquals(Collections.singletonList("friend@example.test"), received.take().pendingRecipients());
	}

	@Test
	void resumesMessagesLeftInTheSpool() throws Exception {
		Files.write(spool.resolve("abc123.eml"), "Subject: left over\r\n\r\nbody\r\n".getBytes(StandardCharsets.US_ASCII));
		Files.write(spool.resolve("abc123.env"), Arrays.asList("me@sender.test", "friend@example.test"));
		startLocal(null, null);
		Envelope got = received.poll(10, TimeUnit.SECONDS);
		assertTrue(got != null, "spooled message was not delivered");
		assertTrue(new String(got.data, StandardCharsets.US_ASCII).contains("left over"));
		waitFor(() -> listSpool().length == 0);
	}

	@Test
	void requiresAuthenticationWhenConfigured() throws Exception {
		startLocal("app", "s3cret");
		try (Client c = new Client(submission.getPort())) {
			c.expect("220");
			c.send("EHLO laptop");
			List<String> ehlo = c.expectLast("250");
			assertTrue(ehlo.stream().anyMatch(l -> l.contains("AUTH PLAIN LOGIN")), ehlo.toString());
			c.send("MAIL FROM:<me@sender.test>");
			c.expect("530");
			c.send("AUTH PLAIN " + b64("\0app\0wrong"));
			c.expect("535");
			c.send("AUTH LOGIN");
			c.expect("334");
			c.send(b64("app"));
			c.expect("334");
			c.send(b64("s3cret"));
			c.expect("235");
			c.send("MAIL FROM:<me@sender.test>");
			c.expect("250");
		}
	}

	@Test
	void parsesPaths() {
		assertEquals("a@b.c", SmtpSession.parsePath("<a@b.c> SIZE=10"));
		assertEquals("", SmtpSession.parsePath("<>"));
		assertEquals("a@b.c", SmtpSession.parsePath("<@relay:a@b.c>"));
		assertEquals(null, SmtpSession.parsePath("<a b@c>"));
	}

	private void submit(String from, String... to) throws Exception {
		try (Client c = new Client(submission.getPort())) {
			c.expect("220");
			c.send("HELO laptop");
			c.expect("250");
			c.send("MAIL FROM:<" + from + ">");
			c.expect("250");
			for (String t : to) {
				c.send("RCPT TO:<" + t + ">");
				c.expect("250");
			}
			c.send("DATA");
			c.expect("354");
			c.send("Subject: test\r\n\r\nhello\r\n.");
			c.expect("250");
			c.send("QUIT");
		}
	}

	private String[] listSpool() {
		String[] names = spool.toFile().list();
		return names == null ? new String[0] : names;
	}

	private static String b64(String s) {
		return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
	}

	private static void waitFor(java.util.function.BooleanSupplier cond) throws InterruptedException {
		long deadline = System.currentTimeMillis() + 15000;
		while (!cond.getAsBoolean()) {
			assertFalse(System.currentTimeMillis() > deadline, "timed out waiting for condition");
			Thread.sleep(50);
		}
	}

	/** Minimal line-based SMTP test client. */
	static final class Client implements AutoCloseable {
		final Socket socket;
		final BufferedReader in;
		final OutputStream out;

		Client(int port) throws Exception {
			socket = new Socket("127.0.0.1", port);
			socket.setSoTimeout(10000);
			in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
			out = socket.getOutputStream();
		}

		void send(String line) throws Exception {
			out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
			out.flush();
		}

		String expect(String code) throws Exception {
			String line = in.readLine();
			assertTrue(line != null && line.startsWith(code), "expected " + code + " but got " + line);
			return line;
		}

		List<String> expectLast(String code) throws Exception {
			List<String> lines = new java.util.ArrayList<>();
			String line;
			do {
				line = expect(code);
				lines.add(line);
			} while (line.charAt(3) == '-');
			return lines;
		}

		@Override
		public void close() throws Exception {
			socket.close();
		}
	}
}
