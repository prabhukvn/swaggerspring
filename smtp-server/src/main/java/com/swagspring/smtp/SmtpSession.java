package com.swagspring.smtp;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.logging.Level;
import java.util.logging.Logger;

/** One SMTP conversation with a submitting client (RFC 5321 server side). */
final class SmtpSession implements Runnable {

	private static final Logger LOG = Logger.getLogger(SmtpSession.class.getName());
	private static final int MAX_LINE = 4096;

	private final Socket socket;
	private final Config config;
	private final MessageHandler handler;
	private InputStream in;
	private OutputStream out;

	private String helo;
	private boolean authenticated;
	private String mailFrom;
	private final List<String> rcpts = new ArrayList<>();

	SmtpSession(Socket socket, Config config, MessageHandler handler) {
		this.socket = socket;
		this.config = config;
		this.handler = handler;
	}

	@Override
	public void run() {
		String peer = socket.getRemoteSocketAddress().toString();
		try (Socket s = socket) {
			in = new BufferedInputStream(s.getInputStream());
			out = new BufferedOutputStream(s.getOutputStream());
			reply("220 " + config.hostname + " ESMTP ready");
			String line;
			while ((line = MessageUtil.readLine(in, MAX_LINE)) != null) {
				if (!handle(line)) {
					break;
				}
			}
		} catch (IOException e) {
			LOG.log(Level.FINE, "session with " + peer + " ended: " + e.getMessage());
		}
	}

	/** Returns false when the session should end. */
	private boolean handle(String line) throws IOException {
		int sp = line.indexOf(' ');
		String verb = (sp < 0 ? line : line.substring(0, sp)).toUpperCase(Locale.ROOT);
		String arg = sp < 0 ? "" : line.substring(sp + 1).trim();
		switch (verb) {
		case "EHLO":
			if (arg.isEmpty()) {
				reply("501 Syntax: EHLO hostname");
				break;
			}
			helo = arg;
			resetTransaction();
			List<String> ext = new ArrayList<>();
			ext.add(config.hostname + " greets " + arg);
			ext.add("SIZE " + config.maxMessageSize);
			ext.add("8BITMIME");
			ext.add("PIPELINING");
			if (config.authRequired()) {
				ext.add("AUTH PLAIN LOGIN");
			}
			ext.add("HELP");
			for (int i = 0; i < ext.size(); i++) {
				reply("250" + (i == ext.size() - 1 ? " " : "-") + ext.get(i), i == ext.size() - 1);
			}
			break;
		case "HELO":
			if (arg.isEmpty()) {
				reply("501 Syntax: HELO hostname");
				break;
			}
			helo = arg;
			resetTransaction();
			reply("250 " + config.hostname);
			break;
		case "AUTH":
			auth(arg);
			break;
		case "MAIL":
			mail(arg);
			break;
		case "RCPT":
			rcpt(arg);
			break;
		case "DATA":
			data();
			break;
		case "RSET":
			resetTransaction();
			reply("250 OK");
			break;
		case "NOOP":
			reply("250 OK");
			break;
		case "VRFY":
			reply("252 Cannot VRFY user, but will accept message and attempt delivery");
			break;
		case "HELP":
			reply("214 Commands: EHLO HELO AUTH MAIL RCPT DATA RSET NOOP QUIT");
			break;
		case "QUIT":
			reply("221 Bye");
			return false;
		case "STARTTLS":
			reply("502 STARTTLS not supported on the submission listener");
			break;
		default:
			reply("500 Command not recognized");
		}
		return true;
	}

	private void mail(String arg) throws IOException {
		if (helo == null) {
			reply("503 Send EHLO/HELO first");
			return;
		}
		if (config.authRequired() && !authenticated) {
			reply("530 Authentication required");
			return;
		}
		if (mailFrom != null) {
			reply("503 Nested MAIL command");
			return;
		}
		if (!arg.toUpperCase(Locale.ROOT).startsWith("FROM:")) {
			reply("501 Syntax: MAIL FROM:<address>");
			return;
		}
		String rest = arg.substring(5).trim();
		String addr = parsePath(rest);
		if (addr == null) {
			reply("501 Bad sender address syntax");
			return;
		}
		for (String param : rest.substring(rest.indexOf('>') + 1).trim().split("\\s+")) {
			if (param.toUpperCase(Locale.ROOT).startsWith("SIZE=")) {
				try {
					if (Long.parseLong(param.substring(5)) > config.maxMessageSize) {
						reply("552 Message size exceeds limit");
						return;
					}
				} catch (NumberFormatException e) {
					reply("501 Bad SIZE parameter");
					return;
				}
			}
		}
		mailFrom = addr;
		reply("250 OK");
	}

	private void rcpt(String arg) throws IOException {
		if (mailFrom == null) {
			reply("503 Need MAIL before RCPT");
			return;
		}
		if (!arg.toUpperCase(Locale.ROOT).startsWith("TO:")) {
			reply("501 Syntax: RCPT TO:<address>");
			return;
		}
		String addr = parsePath(arg.substring(3).trim());
		if (addr == null || addr.isEmpty() || addr.indexOf('@') <= 0 || addr.endsWith("@")) {
			reply("501 Bad recipient address syntax");
			return;
		}
		if (rcpts.size() >= config.maxRecipients) {
			reply("452 Too many recipients");
			return;
		}
		String refusal = handler.checkRecipient(addr);
		if (refusal != null) {
			reply(refusal);
			return;
		}
		rcpts.add(addr);
		reply("250 OK");
	}

	private void data() throws IOException {
		if (rcpts.isEmpty()) {
			reply("503 Need RCPT before DATA");
			return;
		}
		reply("354 End data with <CR><LF>.<CR><LF>");
		ByteArrayOutputStream body = new ByteArrayOutputStream();
		boolean tooBig = false;
		while (true) {
			byte[] line = MessageUtil.readLineBytes(in, 1 << 20);
			if (line == null) {
				throw new IOException("connection closed during DATA");
			}
			if (line.length == 1 && line[0] == '.') {
				break;
			}
			if (tooBig) {
				continue;
			}
			int off = line.length > 0 && line[0] == '.' ? 1 : 0; // dot-unstuffing
			body.write(line, off, line.length - off);
			body.write('\r');
			body.write('\n');
			if (body.size() > config.maxMessageSize) {
				tooBig = true;
			}
		}
		if (tooBig) {
			resetTransaction();
			reply("552 Message size exceeds limit");
			return;
		}
		byte[] msg = MessageUtil.ensureStandardHeaders(body.toByteArray(), config.hostname);
		String received = "Received: from " + helo + " (" + socket.getInetAddress().getHostAddress() + ")\r\n"
				+ "\tby " + config.hostname + " with ESMTP;\r\n\t" + MessageUtil.now() + "\r\n";
		msg = MessageUtil.prepend(received, msg);
		try {
			String id = handler.accept(new Envelope(mailFrom, rcpts, msg));
			reply("250 OK queued as " + id);
		} catch (Exception e) {
			LOG.log(Level.WARNING, "could not queue message", e);
			reply("451 Local error, try again later");
		}
		resetTransaction();
	}

	private void auth(String arg) throws IOException {
		if (!config.authRequired()) {
			reply("503 AUTH not enabled");
			return;
		}
		if (authenticated) {
			reply("503 Already authenticated");
			return;
		}
		String[] parts = arg.split("\\s+", 2);
		String mech = parts[0].toUpperCase(Locale.ROOT);
		String user;
		String pass;
		if ("PLAIN".equals(mech)) {
			String resp = parts.length > 1 ? parts[1] : challenge("");
			String decoded = decode(resp);
			if (decoded == null) {
				return;
			}
			String[] f = decoded.split("\0", -1);
			if (f.length != 3) {
				reply("501 Malformed AUTH PLAIN");
				return;
			}
			user = f[1];
			pass = f[2];
		} else if ("LOGIN".equals(mech)) {
			user = decode(parts.length > 1 ? parts[1] : challenge("VXNlcm5hbWU6"));
			if (user == null) {
				return;
			}
			pass = decode(challenge("UGFzc3dvcmQ6"));
			if (pass == null) {
				return;
			}
		} else {
			reply("504 Unrecognized authentication type");
			return;
		}
		boolean ok = MessageDigest.isEqual(user.getBytes(StandardCharsets.UTF_8),
				config.authUsername.getBytes(StandardCharsets.UTF_8))
				& MessageDigest.isEqual(pass.getBytes(StandardCharsets.UTF_8),
						config.authPassword.getBytes(StandardCharsets.UTF_8));
		if (ok) {
			authenticated = true;
			reply("235 Authentication successful");
		} else {
			reply("535 Authentication credentials invalid");
		}
	}

	private String challenge(String b64) throws IOException {
		reply("334 " + b64);
		String line = MessageUtil.readLine(in, MAX_LINE);
		if (line == null) {
			throw new IOException("connection closed during AUTH");
		}
		return line.trim();
	}

	private String decode(String b64) throws IOException {
		if ("*".equals(b64)) {
			reply("501 Authentication cancelled");
			return null;
		}
		try {
			return new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8);
		} catch (IllegalArgumentException e) {
			reply("501 Invalid base64");
			return null;
		}
	}

	/** Extracts the address from "&lt;user@host&gt; params"; returns "" for the null sender &lt;&gt;. */
	static String parsePath(String s) {
		int lt = s.indexOf('<');
		int gt = s.indexOf('>');
		String addr;
		if (lt == 0 && gt > lt) {
			addr = s.substring(1, gt);
		} else if (lt < 0 && gt < 0) {
			addr = s.split("\\s+")[0];
		} else {
			return null;
		}
		int colon = addr.indexOf(':'); // drop obsolete source route "@a,@b:user@host"
		if (addr.startsWith("@") && colon > 0) {
			addr = addr.substring(colon + 1);
		}
		if (addr.chars().anyMatch(c -> c <= ' ' || c == '<' || c == '>')) {
			return null;
		}
		return addr;
	}

	private void resetTransaction() {
		mailFrom = null;
		rcpts.clear();
	}

	private void reply(String line) throws IOException {
		reply(line, true);
	}

	private void reply(String line, boolean flush) throws IOException {
		out.write((line + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
		if (flush) {
			out.flush();
		}
	}
}
