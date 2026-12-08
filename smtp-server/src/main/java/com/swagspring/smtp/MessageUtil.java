package com.swagspring.smtp;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Locale;
import java.util.UUID;

/** Helpers for raw RFC 5322 messages and SMTP line handling. */
public final class MessageUtil {

	private MessageUtil() {
	}

	public static final DateTimeFormatter RFC_5322_DATE =
			DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss Z", Locale.US);

	public static String now() {
		return ZonedDateTime.now().format(RFC_5322_DATE);
	}

	/** Reads one line terminated by LF (CR before it is dropped). Returns null at end of stream. */
	public static String readLine(InputStream in, int maxLength) throws IOException {
		byte[] raw = readLineBytes(in, maxLength);
		return raw == null ? null : new String(raw, StandardCharsets.ISO_8859_1);
	}

	public static byte[] readLineBytes(InputStream in, int maxLength) throws IOException {
		ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
		int b;
		while ((b = in.read()) != -1) {
			if (b == '\n') {
				byte[] line = buf.toByteArray();
				int len = line.length;
				if (len > 0 && line[len - 1] == '\r') {
					return java.util.Arrays.copyOf(line, len - 1);
				}
				return line;
			}
			if (buf.size() >= maxLength) {
				throw new IOException("Line too long");
			}
			buf.write(b);
		}
		return buf.size() == 0 ? null : buf.toByteArray();
	}

	/** Index of the blank line separating headers from body, or -1. Points at the first byte of "\r\n\r\n". */
	public static int headerEnd(byte[] msg) {
		for (int i = 0; i + 3 < msg.length; i++) {
			if (msg[i] == '\r' && msg[i + 1] == '\n' && msg[i + 2] == '\r' && msg[i + 3] == '\n') {
				return i;
			}
		}
		return -1;
	}

	public static String headerSection(byte[] msg) {
		int end = headerEnd(msg);
		return new String(msg, 0, end < 0 ? msg.length : end + 2, StandardCharsets.ISO_8859_1);
	}

	public static boolean hasHeader(byte[] msg, String name) {
		String lower = name.toLowerCase(Locale.ROOT) + ":";
		for (String line : headerSection(msg).split("\r\n")) {
			if (line.toLowerCase(Locale.ROOT).startsWith(lower)) {
				return true;
			}
		}
		return false;
	}

	public static byte[] prepend(String headerLines, byte[] msg) {
		byte[] h = headerLines.getBytes(StandardCharsets.ISO_8859_1);
		byte[] out = new byte[h.length + msg.length];
		System.arraycopy(h, 0, out, 0, h.length);
		System.arraycopy(msg, 0, out, h.length, msg.length);
		return out;
	}

	/** Adds Date and Message-ID headers when the client left them out. */
	public static byte[] ensureStandardHeaders(byte[] msg, String hostname) {
		StringBuilder add = new StringBuilder();
		if (!hasHeader(msg, "Date")) {
			add.append("Date: ").append(now()).append("\r\n");
		}
		if (!hasHeader(msg, "Message-ID")) {
			add.append("Message-ID: <").append(UUID.randomUUID()).append('@').append(hostname).append(">\r\n");
		}
		return add.length() == 0 ? msg : prepend(add.toString(), msg);
	}

	/** Writes message data with SMTP dot-stuffing, followed by the terminating ".". */
	public static void writeDotStuffed(byte[] data, OutputStream out) throws IOException {
		boolean lineStart = true;
		for (int i = 0; i < data.length; i++) {
			byte b = data[i];
			if (lineStart && b == '.') {
				out.write('.');
			}
			if (b == '\n' && (i == 0 || data[i - 1] != '\r')) {
				out.write('\r'); // normalise bare LF
			}
			out.write(b);
			lineStart = b == '\n';
		}
		if (!lineStart) {
			out.write('\r');
			out.write('\n');
		}
		out.write(".\r\n".getBytes(StandardCharsets.US_ASCII));
	}

	/** Builds a simple text/plain UTF-8 message. */
	public static byte[] buildTextMessage(String from, java.util.List<String> to, String subject, String body,
			String hostname) {
		StringBuilder sb = new StringBuilder();
		sb.append("From: ").append(from).append("\r\n");
		sb.append("To: ").append(String.join(", ", to)).append("\r\n");
		sb.append("Subject: ").append(encodeHeaderWord(subject)).append("\r\n");
		sb.append("Date: ").append(now()).append("\r\n");
		sb.append("Message-ID: <").append(UUID.randomUUID()).append('@').append(hostname).append(">\r\n");
		sb.append("MIME-Version: 1.0\r\n");
		sb.append("Content-Type: text/plain; charset=UTF-8\r\n");
		String normalised = body.replace("\r\n", "\n").replace("\n", "\r\n");
		if (isAscii(normalised)) {
			sb.append("Content-Transfer-Encoding: 7bit\r\n\r\n").append(normalised);
		} else {
			sb.append("Content-Transfer-Encoding: base64\r\n\r\n");
			sb.append(Base64.getMimeEncoder().encodeToString(normalised.getBytes(StandardCharsets.UTF_8)));
		}
		if (!sb.toString().endsWith("\r\n")) {
			sb.append("\r\n");
		}
		return sb.toString().getBytes(StandardCharsets.UTF_8);
	}

	static String encodeHeaderWord(String s) {
		if (isAscii(s)) {
			return s;
		}
		return "=?UTF-8?B?" + Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8)) + "?=";
	}

	static boolean isAscii(String s) {
		for (int i = 0; i < s.length(); i++) {
			if (s.charAt(i) > 127) {
				return false;
			}
		}
		return true;
	}
}
