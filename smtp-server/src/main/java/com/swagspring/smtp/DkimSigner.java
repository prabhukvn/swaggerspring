package com.swagspring.smtp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/**
 * DKIM signer (RFC 6376, rsa-sha256, relaxed/relaxed). Without DKIM (plus SPF and a PTR record),
 * the big mailbox providers reject or junk mail sent directly from a machine.
 */
public final class DkimSigner {

	static final List<String> SIGNED_HEADERS = Arrays.asList("from", "to", "cc", "subject", "date", "message-id",
			"reply-to", "mime-version", "content-type", "content-transfer-encoding", "in-reply-to", "references");

	private final String domain;
	private final String selector;
	private final PrivateKey key;

	public DkimSigner(String domain, String selector, PrivateKey key) {
		this.domain = domain;
		this.selector = selector;
		this.key = key;
	}

	public static DkimSigner fromConfig(Config c) throws IOException, GeneralSecurityException {
		return new DkimSigner(c.dkimDomain.trim(), c.dkimSelector.trim(), loadPrivateKey(Path.of(c.dkimPrivateKey.trim())));
	}

	/** Reads an unencrypted PKCS#8 PEM ("BEGIN PRIVATE KEY") RSA key. */
	public static PrivateKey loadPrivateKey(Path pem) throws IOException, GeneralSecurityException {
		String text = new String(Files.readAllBytes(pem), StandardCharsets.US_ASCII);
		if (text.contains("BEGIN RSA PRIVATE KEY")) {
			throw new GeneralSecurityException("PKCS#1 key found; convert it with: "
					+ "openssl pkcs8 -topk8 -nocrypt -in old.pem -out new.pem");
		}
		String b64 = text.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
		return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(b64)));
	}

	/** Returns the message with a DKIM-Signature header prepended. */
	public byte[] sign(byte[] message) throws GeneralSecurityException {
		int end = MessageUtil.headerEnd(message);
		String headerText = new String(message, 0, end < 0 ? message.length : end + 2, StandardCharsets.ISO_8859_1);
		byte[] body = end < 0 ? new byte[0] : Arrays.copyOfRange(message, end + 4, message.length);

		String bh = Base64.getEncoder().encodeToString(
				MessageDigest.getInstance("SHA-256").digest(canonicalizeBody(body)));

		List<String[]> headers = parseHeaders(headerText);
		List<String> names = new ArrayList<>();
		StringBuilder canon = new StringBuilder();
		for (String wanted : SIGNED_HEADERS) {
			String[] h = lastHeader(headers, wanted);
			if (h != null) {
				names.add(wanted);
				canon.append(canonicalizeHeader(h[0], h[1])).append("\r\n");
			}
		}
		if (!names.contains("from")) {
			throw new GeneralSecurityException("message has no From header");
		}
		String value = "v=1; a=rsa-sha256; c=relaxed/relaxed; d=" + domain + "; s=" + selector + ";\r\n\tt="
				+ (System.currentTimeMillis() / 1000) + "; h=" + String.join(":", names) + ";\r\n\tbh=" + bh
				+ ";\r\n\tb=";
		canon.append(canonicalizeHeader("DKIM-Signature", value));

		Signature sig = Signature.getInstance("SHA256withRSA");
		sig.initSign(key);
		sig.update(canon.toString().getBytes(StandardCharsets.ISO_8859_1));
		String b = Base64.getEncoder().encodeToString(sig.sign());

		StringBuilder header = new StringBuilder("DKIM-Signature: ").append(value);
		for (int i = 0; i < b.length(); i += 72) {
			if (i > 0) {
				header.append("\r\n\t");
			}
			header.append(b, i, Math.min(b.length(), i + 72));
		}
		header.append("\r\n");
		return MessageUtil.prepend(header.toString(), message);
	}

	/** Splits a header block into [name, value] pairs, keeping folded continuation lines in the value. */
	static List<String[]> parseHeaders(String headerText) {
		List<String[]> out = new ArrayList<>();
		for (String line : headerText.split("\r\n")) {
			if (line.isEmpty()) {
				continue;
			}
			if ((line.charAt(0) == ' ' || line.charAt(0) == '\t') && !out.isEmpty()) {
				String[] last = out.get(out.size() - 1);
				last[1] = last[1] + "\r\n" + line;
			} else {
				int colon = line.indexOf(':');
				if (colon > 0) {
					out.add(new String[] { line.substring(0, colon), line.substring(colon + 1) });
				}
			}
		}
		return out;
	}

	private static String[] lastHeader(List<String[]> headers, String name) {
		for (int i = headers.size() - 1; i >= 0; i--) {
			if (headers.get(i)[0].trim().equalsIgnoreCase(name)) {
				return headers.get(i);
			}
		}
		return null;
	}

	static String canonicalizeHeader(String name, String value) {
		String v = value.replace("\r\n", "").replaceAll("[ \t]+", " ").trim();
		return name.trim().toLowerCase(Locale.ROOT) + ":" + v;
	}

	static byte[] canonicalizeBody(byte[] body) {
		String text = new String(body, StandardCharsets.ISO_8859_1);
		String[] lines = text.split("\r\n", -1);
		StringBuilder sb = new StringBuilder();
		for (String line : lines) {
			sb.append(line.replaceAll("[ \t]+", " ").replaceAll(" $", "")).append("\r\n");
		}
		String s = sb.toString();
		while (s.endsWith("\r\n\r\n")) {
			s = s.substring(0, s.length() - 2);
		}
		if (s.equals("\r\n")) {
			s = "";
		}
		return s.getBytes(StandardCharsets.ISO_8859_1);
	}
}
