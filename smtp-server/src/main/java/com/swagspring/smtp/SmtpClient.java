package com.swagspring.smtp;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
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

	/**
	 * Delivers to {@code host}. Throws IOException when the conversation could not get as far as
	 * per-recipient answers (connection refused, timeout, TLS failure...), so the caller can try the next MX.
	 */
	public Map<String, Result> deliver(String host, String from, List<String> recipients, byte[] data)
			throws IOException {
		Socket socket = connect(host);
		try {
			socket.setSoTimeout(config.readTimeoutSeconds * 1000);
			Conn c = new Conn(socket);
			Reply greet = c.read();
			if (!greet.ok()) {
				return failAll(recipients, greet);
			}
			List<String> ext = ehlo(c);
			if (has(ext, "STARTTLS")) {
				Reply r = c.cmd("STARTTLS");
				if (r.code == 220) {
					socket = startTls(socket, host);
					c = new Conn(socket);
					ext = ehlo(c);
				} else if (config.deliveryRequireTls) {
					throw new IOException(host + " refused STARTTLS: " + r.text());
				}
			} else if (config.deliveryRequireTls) {
				throw new IOException(host + " does not offer STARTTLS");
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

	/** Connects to the first reachable address of {@code host}, from the configured source IP. */
	private Socket connect(String host) throws IOException {
		InetAddress bind = Config.notBlank(config.deliveryBindAddress)
				? InetAddress.getByName(config.deliveryBindAddress.trim())
				: null;
		List<InetAddress> addresses = new ArrayList<>();
		for (InetAddress a : InetAddress.getAllByName(host)) {
			if (bind != null && (bind instanceof Inet4Address) != (a instanceof Inet4Address)) {
				continue; // can't reach an IPv6 address from an IPv4 source, and vice versa
			}
			addresses.add(a);
		}
		if (config.deliveryPreferIpv4) {
			addresses.sort((x, y) -> Boolean.compare(!(x instanceof Inet4Address), !(y instanceof Inet4Address)));
		}
		if (addresses.isEmpty()) {
			throw new IOException(host + " has no address reachable from " + bind);
		}
		IOException last = null;
		for (InetAddress a : addresses) {
			Socket s = new Socket();
			try {
				if (bind != null) {
					s.bind(new InetSocketAddress(bind, 0));
				}
				s.connect(new InetSocketAddress(a, config.deliveryPort), config.connectTimeoutSeconds * 1000);
				return s;
			} catch (IOException e) {
				s.close();
				last = e;
			}
		}
		throw new IOException(host + ": " + last.getMessage(), last);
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

	private Socket startTls(Socket plain, String host) throws IOException {
		try {
			SSLSocketFactory factory;
			if (config.deliveryVerifyTls) {
				factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
			} else {
				SSLContext ctx = SSLContext.getInstance("TLS");
				ctx.init(null, new TrustManager[] { new TrustAll() }, null);
				factory = ctx.getSocketFactory();
			}
			SSLSocket ssl = (SSLSocket) factory.createSocket(plain, host, plain.getPort(), true);
			if (config.deliveryVerifyTls) {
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
