package com.swagspring.smtp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class DkimSignerTest {

	@Test
	void relaxedBodyCanonicalization() {
		assertEquals("a b\r\n\r\nc\r\n", new String(DkimSigner.canonicalizeBody(
				"a  \t b \r\n\r\nc\r\n\r\n\r\n".getBytes(StandardCharsets.US_ASCII)), StandardCharsets.US_ASCII));
		assertEquals("", new String(DkimSigner.canonicalizeBody(new byte[0]), StandardCharsets.US_ASCII));
	}

	@Test
	void relaxedHeaderCanonicalization() {
		assertEquals("subject:hello there", DkimSigner.canonicalizeHeader("SubJect ", "  hello \r\n\t there  "));
	}

	@Test
	void signatureVerifiesWithThePublicKey() throws Exception {
		KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
		gen.initialize(2048);
		KeyPair kp = gen.generateKeyPair();
		byte[] msg = MessageUtil.buildTextMessage("me@example.org", Arrays.asList("you@example.net"), "Grüße",
				"Hello  there \n\nbye\n", "host.example.org");
		byte[] signed = new DkimSigner("example.org", "mail", kp.getPrivate()).sign(msg);

		// Independent verifier following RFC 6376 section 6.1.3.
		String headerText = MessageUtil.headerSection(signed);
		List<String[]> headers = DkimSigner.parseHeaders(headerText);
		String[] dkim = headers.get(0);
		assertEquals("DKIM-Signature", dkim[0]);
		Map<String, String> tags = new HashMap<>();
		for (String t : dkim[1].replaceAll("\\s", "").split(";")) {
			int eq = t.indexOf('=');
			tags.put(t.substring(0, eq), t.substring(eq + 1));
		}
		int end = MessageUtil.headerEnd(signed);
		byte[] body = Arrays.copyOfRange(signed, end + 4, signed.length);
		String bh = Base64.getEncoder().encodeToString(
				MessageDigest.getInstance("SHA-256").digest(DkimSigner.canonicalizeBody(body)));
		assertEquals(tags.get("bh"), bh);
		assertTrue(tags.get("h").startsWith("from:to:subject:date:message-id"), tags.get("h"));

		StringBuilder data = new StringBuilder();
		for (String name : tags.get("h").split(":")) {
			for (int i = headers.size() - 1; i >= 0; i--) {
				if (headers.get(i)[0].equalsIgnoreCase(name)) {
					data.append(DkimSigner.canonicalizeHeader(headers.get(i)[0], headers.get(i)[1])).append("\r\n");
					break;
				}
			}
		}
		String sigValueRemoved = dkim[1].replaceAll("b=[A-Za-z0-9+/=\\s]+$", "b=");
		data.append(DkimSigner.canonicalizeHeader(dkim[0], sigValueRemoved));
		Signature v = Signature.getInstance("SHA256withRSA");
		v.initVerify(kp.getPublic());
		v.update(data.toString().getBytes(StandardCharsets.ISO_8859_1));
		assertTrue(v.verify(Base64.getDecoder().decode(tags.get("b"))));
	}
}
