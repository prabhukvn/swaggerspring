package com.swagspring.smtp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.swagspring.smtp.SmtpClient.Result;
import com.swagspring.smtp.SmtpClient.Status;

/** Relay ("smarthost") mode: everything goes to one provider server with a login, no MX lookups. */
class RelayTest {

	private SmtpServer provider;
	private final BlockingQueue<Envelope> received = new LinkedBlockingQueue<>();

	@BeforeEach
	void startProvider() throws Exception {
		Config c = new Config();
		c.listenPort = 0;
		c.authUsername = "apikey";
		c.authPassword = "secret-token";
		provider = new SmtpServer(c, env -> {
			received.add(env);
			return "provider-1";
		});
		provider.start();
	}

	@AfterEach
	void stop() throws Exception {
		provider.close();
	}

	private DirectDeliverer deliverer(String password) {
		Config c = new Config();
		c.relayHost = "127.0.0.1";
		c.relayPort = provider.getPort();
		c.relayTls = "none"; // the test provider has no TLS; plain-text login is only allowed to loopback
		c.relayUsername = "apikey";
		c.relayPassword = password;
		MxResolver noDns = new MxResolver(null) {
			@Override
			public List<String> resolve(String domain) {
				throw new AssertionError("relay mode must not look up MX records");
			}
		};
		return new DirectDeliverer(noDns, new SmtpClient(c), c.relayRoute());
	}

	@Test
	void sendsThroughTheRelayWithLogin() throws Exception {
		byte[] msg = MessageUtil.buildTextMessage("shop@example.com", Arrays.asList("customer@gmail.com"),
				"Your order", "Thanks!", "host.example.com");
		Map<String, Result> r = deliverer("secret-token").deliverToDomain("gmail.com", "shop@example.com",
				Arrays.asList("customer@gmail.com"), msg);
		assertEquals(Status.DELIVERED, r.get("customer@gmail.com").status, r.toString());
		Envelope got = received.take();
		assertEquals(Arrays.asList("customer@gmail.com"), got.pendingRecipients());
		assertTrue(new String(got.data, StandardCharsets.UTF_8).contains("Subject: Your order"));
	}

	@Test
	void wrongPasswordKeepsMailQueuedInsteadOfBouncing() {
		Map<String, Result> r = deliverer("wrong").deliverToDomain("gmail.com", "shop@example.com",
				Arrays.asList("customer@gmail.com"), "Subject: x\r\n\r\ny\r\n".getBytes(StandardCharsets.US_ASCII));
		assertEquals(Status.TEMPORARY_FAILURE, r.get("customer@gmail.com").status);
		assertTrue(r.get("customer@gmail.com").detail.contains("login"), r.toString());
		assertTrue(received.isEmpty());
	}

	@Test
	void parsesRelayTlsModes() {
		Config c = new Config();
		c.relayHost = "smtp.example.com";
		c.relayTls = "ssl";
		assertEquals(SmtpClient.TlsMode.IMPLICIT, c.relayRoute().tls);
		c.relayTls = "starttls";
		assertEquals(SmtpClient.TlsMode.STARTTLS, c.relayRoute().tls);
	}
}
