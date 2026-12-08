package com.swagspring.smtp;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** Delivers one message to one remote mail server (RFC 5321 client side, with opportunistic STARTTLS). */
public final class SmtpClient {

	/** Outcome for a single recipient. */
	public enum Status {
		DELIVERED, TEMPORARY_FAILURE, PERMANENT_FAILURE
	}

	public static final class Result {
		public final Status status;
		public final String detail;

		Result(Status status, String detail) {
			this.status = status;
			this.detail = detail;
		}

		@Override
		public String toString() {
			return status + " " + detail;
		}
	}

	static final class Reply {
		final int code;
		final List<String> lines;

		Reply(int code, List<String> lines) {
			this.code = code;
			this.lines = lines;
		}

		boolean ok() {
			return code >= 200 && code < 400;
		}

		boolean permanent() {
			return code >= 500;
		}

		String text() {
			return code + " " + String.join(" / ", lines);
		}
	}

	private final Config config;

	public SmtpClient(Config config) {
		this.config = config;
	}

	/** How TLS is used on a connection. */
	public enum TlsMode {
		/** Plain text only. */
		NONE,
		/** Upgrade with STARTTLS when offered, otherwise continue in plain text (normal MX-to-MX behaviour). */
		OPPORTUNISTIC,
		/** Fail unless STARTTLS succeeds (typical for relays on port 587). */
		STARTTLS,
		/** TLS from the first byte (relays on port 465). */
		IMPLICIT
	}

	/** Where and how to connect. */
	public static final class Route {
		final String host;
		final int port;
		final TlsMode tls;
		final boolean verifyCertificate;
		final String username;
		final String password;

		public Route(String host, int port, TlsMode tls, boolean verifyCertificate, String username,
				String password) {
			this.host = host;
			this.port = port;
			this.tls = tls;
			this.verifyCertificate = verifyCertificate;
			this.username = username;
			this.password = password;
		}

		@Override
		public String toString() {
			return host + ":" + port;
		}
	}

	/** Delivers to an MX host using the direct-delivery settings from the config. */
	public Map<String, Result> deliver(String host, String from, List<String> recipients, byte[] data)
			throws IOException {
		TlsMode tls = config.deliveryRequireTls ? TlsMode.STARTTLS : TlsMode.OPPORTUNISTIC;
		return deliver(new Route(host, config.deliveryPort, tls, config.deliveryVerifyTls, null, null), from,
				recipients, data);
	}

	/**
	 * Delivers through {@code route}. Throws IOException when the conversation could not get as far as
	 * per-recipient answers (connection refused, timeout, TLS or login failure...), so the caller can try
	 * another host or retry later.
	 */
	public Map<String, Result> deliver(Route route, String from, List<String> recipients, byte[] data)
			throws IOException {
		String host = route.host;
		Socket socket = new Socket();
		try {
			socket.connect(new InetSocketAddress(host, route.port), config.connectTimeoutSeconds * 1000);
			socket.setSoTimeout(config.readTimeoutSeconds * 1000);
			if (route.tls == TlsMode.IMPLICIT) {
				socket = startTls(socket, host, route.verifyCertificate);
			}
			Conn c = new Conn(socket);
			Reply greet = c.read();
			if (!greet.ok()) {
				return failAll(recipients, greet);
			}
			List<String> ext = ehlo(c);
			boolean secure = route.tls == TlsMode.IMPLICIT;
			if (!secure && route.tls != TlsMode.NONE) {
				boolean required = route.tls == TlsMode.STARTTLS;
				if (has(ext, "STARTTLS")) {
					Reply r = c.cmd("STARTTLS");
					if (r.code == 220) {
						socket = startTls(socket, host, route.verifyCertificate);
						c = new Conn(socket);
						ext = ehlo(c);
						secure = true;
					} else if (required) {
						throw new IOException(host + " refused STARTTLS: " + r.text());
					}
				} else if (required) {
					throw new IOException(host + " does not offer STARTTLS");
				}
			}
			if (route.username != null) {
				socket.setSoTimeout(config.connectTimeoutSeconds * 1000); // don't hang on a stalled login
				authenticate(c, ext, route, secure, socket);
				socket.setSoTimeout(config.readTimeoutSeconds * 1000);
			}

			String mailCmd = "MAIL FROM:<" + from + ">";
			if (has(ext, "SIZE")) {
				mailCmd += " SIZE=" + data.length;
			}
			if (has(ext, "8BITMIME") && !is7bit(data)) {
				mailCmd += " BODY=8BITMIME";
			}
			Reply mail = c.cmd(mailCmd);
			if (!mail.ok()) {
				c.quietQuit();
				return failAll(recipients, mail);
			}
			Map<String, Result> results = new LinkedHashMap<>();
			List<String> accepted = new ArrayList<>();
			for (String rcpt : recipients) {
				Reply r = c.cmd("RCPT TO:<" + rcpt + ">");
				if (r.ok()) {
					accepted.add(rcpt);
				} else {
					results.put(rcpt, result(r));
				}
			}
			if (accepted.isEmpty()) {
				c.quietQuit();
				return results;
			}
			Reply dataReply = c.cmd("DATA");
			if (dataReply.code != 354) {
				c.quietQuit();
				for (String rcpt : accepted) {
					results.put(rcpt, result(dataReply));
				}
				return results;
			}
			MessageUtil.writeDotStuffed(data, c.out);
			c.out.flush();
			Reply end = c.read();
			for (String rcpt : accepted) {
				results.put(rcpt, end.ok() ? new Result(Status.DELIVERED, host + ": " + end.text()) : result(end));
			}
			c.quietQuit();
			return results;
		} finally {
			try {
				socket.close();
			} catch (IOException ignored) {
				// nothing to do
			}
		}
	}

	private List<String> ehlo(Conn c) throws IOException {
		Reply r = c.cmd("EHLO " + config.hostname);
		if (r.ok()) {
			List<String> ext = new ArrayList<>();
			for (int i = 1; i < r.lines.size(); i++) {
				ext.add(r.lines.get(i).toUpperCase(Locale.ROOT));
			}
			return ext;
		}
		Reply helo = c.cmd("HELO " + config.hostname);
		if (!helo.ok()) {
			throw new IOException("HELO rejected: " + helo.text());
		}
		return new ArrayList<>();
	}

	/** Logs in to a relay. Failures throw IOException so the mail stays queued instead of bouncing. */
	private void authenticate(Conn c, List<String> ext, Route route, boolean secure, Socket socket)
			throws IOException {
		if (!secure && !socket.getInetAddress().isLoopbackAddress()) {
			throw new IOException("refusing to send the password for " + route + " over an unencrypted connection");
		}
		String mechs = "";
		for (String e : ext) {
			if (e.startsWith("AUTH ") || e.startsWith("AUTH=")) {
				mechs += " " + e.substring(5) + " ";
			}
		}
		Reply r;
		if (mechs.contains(" PLAIN ")) {
			r = c.cmd("AUTH PLAIN " + b64("\0" + route.username + "\0" + route.password));
		} else if (mechs.contains(" LOGIN ")) {
			r = c.cmd("AUTH LOGIN");
			if (r.code == 334) {
				r = c.cmd(b64(route.username));
			}
			if (r.code == 334) {
				r = c.cmd(b64(route.password));
			}
		} else {
			throw new IOException(route + " offers no supported AUTH mechanism (PLAIN or LOGIN)");
		}
		if (r.code != 235) {
			c.quietQuit();
			throw new IOException("login to " + route + " failed: " + r.text());
		}
	}

	private static String b64(String s) {
		return java.util.Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
	}

	private Socket startTls(Socket plain, String host, boolean verify) throws IOException {
		try {
			SSLSocketFactory factory;
			if (verify) {
				factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
			} else {
				SSLContext ctx = SSLContext.getInstance("TLS");
				ctx.init(null, new TrustManager[] { new TrustAll() }, null);
				factory = ctx.getSocketFactory();
			}
			SSLSocket ssl = (SSLSocket) factory.createSocket(plain, host, plain.getPort(), true);
			if (verify) {
				SSLParameters params = ssl.getSSLParameters();
				params.setEndpointIdentificationAlgorithm("HTTPS");
				ssl.setSSLParameters(params);
			}
			ssl.startHandshake();
			return ssl;
		} catch (GeneralSecurityException e) {
			throw new IOException("TLS setup failed", e);
		}
	}

	private static Map<String, Result> failAll(List<String> recipients, Reply r) {
		Map<String, Result> m = new LinkedHashMap<>();
		for (String rcpt : recipients) {
			m.put(rcpt, result(r));
		}
		return m;
	}

	private static Result result(Reply r) {
		return new Result(r.permanent() ? Status.PERMANENT_FAILURE : Status.TEMPORARY_FAILURE, r.text());
	}

	private static boolean has(List<String> ext, String name) {
		for (String e : ext) {
			if (e.equals(name) || e.startsWith(name + " ")) {
				return true;
			}
		}
		return false;
	}

	private static boolean is7bit(byte[] data) {
		for (byte b : data) {
			if (b < 0) {
				return false;
			}
		}
		return true;
	}

	private static final class Conn {
		final InputStream in;
		final OutputStream out;

		Conn(Socket s) throws IOException {
			in = new BufferedInputStream(s.getInputStream());
			out = new BufferedOutputStream(s.getOutputStream());
		}

		Reply cmd(String line) throws IOException {
			out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
			out.flush();
			return read();
		}

		Reply read() throws IOException {
			List<String> lines = new ArrayList<>();
			while (true) {
				String line = MessageUtil.readLine(in, 4096);
				if (line == null) {
					throw new IOException("connection closed by server");
				}
				if (line.length() < 3) {
					throw new IOException("malformed reply: " + line);
				}
				lines.add(line.length() > 4 ? line.substring(4) : "");
				if (line.length() == 3 || line.charAt(3) != '-') {
					try {
						return new Reply(Integer.parseInt(line.substring(0, 3)), lines);
					} catch (NumberFormatException e) {
						throw new IOException("malformed reply: " + line);
					}
				}
			}
		}

		void quietQuit() {
			try {
				cmd("QUIT");
			} catch (IOException ignored) {
				// the message is already handled
			}
		}
	}

	private static final class TrustAll implements X509TrustManager {
		@Override
		public void checkClientTrusted(X509Certificate[] chain, String authType) {
		}

		@Override
		public void checkServerTrusted(X509Certificate[] chain, String authType) {
		}

		@Override
		public X509Certificate[] getAcceptedIssuers() {
			return new X509Certificate[0];
		}
	}
}
