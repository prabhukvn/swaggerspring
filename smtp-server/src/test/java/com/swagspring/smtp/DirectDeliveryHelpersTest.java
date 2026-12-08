package com.swagspring.smtp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.swagspring.smtp.SmtpClient.Result;
import com.swagspring.smtp.SmtpClient.Status;

class DirectDeliveryHelpersTest {

	private static Result perm(String detail) {
		return new Result(Status.PERMANENT_FAILURE, detail);
	}

	@Test
	void classifiesHardBounces() {
		assertTrue(BounceTracker.isBadAddress(perm("550 5.1.1 The email account that you tried to reach does not exist")));
		assertTrue(BounceTracker.isBadAddress(perm("550 5.5.0 Requested action not taken: mailbox unavailable")));
		assertTrue(BounceTracker.isBadAddress(perm("Domain nowhere.invalid does not exist")));
		assertFalse(BounceTracker.isBadAddress(perm("550 5.7.1 Message rejected due to spam content")));
		assertFalse(BounceTracker.isBadAddress(perm("554 5.7.1 Service unavailable; Client host blocked using Spamhaus")));
		assertFalse(BounceTracker.isBadAddress(perm("550 5.7.26 Unauthenticated email ... DMARC policy")));
		assertFalse(BounceTracker.isBadAddress(new Result(Status.TEMPORARY_FAILURE, "450 4.1.1 user unknown")));
	}

	@Test
	void jsonQuoting() {
		assertEquals("\"a\\\"b\\\\c\\nd\"", BounceTracker.quote("a\"b\\c\nd"));
	}

	@Test
	void throttleLimitsConnectionsAndHourlyVolume() {
		DomainThrottle t = new DomainThrottle(2, 3);
		long now = 1_000_000L;
		assertEquals(0, t.tryAcquire("gmail.com", now));
		assertEquals(0, t.tryAcquire("gmail.com", now));
		assertTrue(t.tryAcquire("gmail.com", now) > 0, "third concurrent connection must wait");
		assertEquals(0, t.tryAcquire("yahoo.com", now), "other domains are independent");
		t.release("gmail.com");
		assertEquals(0, t.tryAcquire("gmail.com", now + 1000));
		t.release("gmail.com");
		t.release("gmail.com");
		long wait = t.tryAcquire("gmail.com", now + 2000);
		assertTrue(wait > 3500 && wait <= 3600, "4th message in the hour waits ~1h, got " + wait);
		assertEquals(0, t.tryAcquire("gmail.com", now + 3_600_001L));
	}

	@Test
	void spfEvaluation() {
		Map<String, List<String>> dns = new HashMap<>();
		dns.put("TXT example.com", Arrays.asList("v=spf1 mx include:_spf.example.net ~all", "google-site-verification=x"));
		dns.put("MX example.com", Collections.singletonList("10 mail.example.com."));
		dns.put("A mail.example.com", Collections.singletonList("203.0.113.10"));
		dns.put("TXT _spf.example.net", Collections.singletonList("v=spf1 ip4:198.51.100.0/24 ip6:2001:db8::/32 -all"));
		dns.put("TXT redirected.com", Collections.singletonList("v=spf1 redirect=example.com"));
		dns.put("TXT strict.com", Collections.singletonList("v=spf1 a:mail.example.com/24 -all"));
		Doctor d = new Doctor(new Config(), (name, type) -> dns.getOrDefault(type + " " + name, Collections.emptyList()));

		assertEquals("pass", d.evaluateSpf("203.0.113.10", "example.com", 0), "via mx");
		assertEquals("pass", d.evaluateSpf("198.51.100.77", "example.com", 0), "via include ip4 range");
		assertEquals("pass", d.evaluateSpf("2001:db8::25", "example.com", 0), "via include ip6 range");
		assertEquals("softfail", d.evaluateSpf("192.0.2.1", "example.com", 0));
		assertEquals("pass", d.evaluateSpf("203.0.113.10", "redirected.com", 0));
		assertEquals("pass", d.evaluateSpf("203.0.113.200", "strict.com", 0), "a with /24");
		assertEquals("fail", d.evaluateSpf("203.0.114.1", "strict.com", 0));
		assertEquals("none", d.evaluateSpf("203.0.113.10", "nospf.com", 0));
	}

	@Test
	void addressHelpers() {
		assertEquals("4.3.2.1.in-addr.arpa", Doctor.reverseName("1.2.3.4"));
		assertTrue(Doctor.reverseName("2001:db8::1").startsWith("1.0.0.0."));
		assertTrue(Doctor.reverseName("2001:db8::1").endsWith("8.b.d.0.1.0.0.2.ip6.arpa"));
		assertTrue(Doctor.isPrivate("192.168.1.5"));
		assertTrue(Doctor.isPrivate("10.0.0.1"));
		assertTrue(Doctor.isPrivate("100.70.1.1"));
		assertFalse(Doctor.isPrivate("203.0.113.10"));
		assertEquals("v=spf1 a -all", MxResolver.unquoteTxt("\"v=spf1 a\" \" -all\""));
	}
}
