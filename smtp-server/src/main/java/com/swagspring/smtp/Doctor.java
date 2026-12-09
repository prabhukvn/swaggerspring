package com.swagspring.smtp;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.RSAPublicKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import javax.naming.NamingException;

/**
 * Checks the DNS and network setup that decides whether Gmail, Outlook, Yahoo and others accept mail
 * delivered directly from this machine: reverse DNS, SPF, DKIM, DMARC, blocklists and port 25.
 */
public final class Doctor {

	/** DNS lookups, replaceable in tests. */
	public interface Dns {
		List<String> lookup(String name, String type) throws NamingException;
	}

	private final Config config;
	private final Dns dns;
	private int failures;
	private int warnings;

	public Doctor(Config config, Dns dns) {
		this.config = config;
		this.dns = dns;
	}

	/** Runs every check and prints a report; returns the number of failed checks. */
	public int run(String domain, String ip) {
		System.out.println("Checking direct-delivery setup for domain " + domain + ", hostname " + config.hostname
				+ ", sending IP " + (ip == null ? "(unknown)" : ip));
		System.out.println();

		if (ip == null) {
			fail("Sending IP", "this machine has no public IPv4 address of its own. On AWS/Lightsail and other "
					+ "clouds the static IP is mapped onto a private address: set public.ip= in the config or "
					+ "pass --ip. On a home connection, use a server with a static IP instead.");
		} else if (isPrivate(ip)) {
			fail("Sending IP", ip + " is a private address. Mail leaves through your router's public IP; pass "
					+ "--ip with that address.");
		}

		checkHostname(ip);
		checkSpf(domain, ip);
		checkDkim(domain);
		checkDmarc(domain);
		if (ip != null) {
			checkBlocklists(ip);
		}
		checkPort25();

		System.out.println();
		System.out.println(failures == 0 && warnings == 0 ? "All checks passed."
				: failures + " problem(s), " + warnings + " warning(s). Fix the problems before mailing customers.");
		return failures;
	}

	private void checkHostname(String ip) {
		String host = config.hostname;
		if (host == null || !host.contains(".") || host.startsWith("localhost")) {
			fail("Hostname", "'" + host + "' is not a fully qualified domain name. Set hostname= to e.g. "
					+ "mail.yourdomain.com (it is sent in EHLO and must match reverse DNS).");
			return;
		}
		List<String> addresses = safe(host, "A");
		if (addresses.isEmpty()) {
			fail("Hostname", host + " has no A record. Add one pointing to " + (ip == null ? "your IP" : ip) + ".");
		} else if (ip != null && !addresses.contains(ip)) {
			fail("Hostname", host + " points to " + addresses + ", not to the sending IP " + ip + ".");
		} else {
			ok("Hostname", host + " -> " + addresses);
		}
		if (ip == null) {
			return;
		}
		List<String> ptr = safe(reverseName(ip), "PTR");
		List<String> names = new ArrayList<>();
		for (String p : ptr) {
			names.add(stripDot(p).toLowerCase(Locale.ROOT));
		}
		if (names.isEmpty()) {
			fail("Reverse DNS", ip + " has no PTR record. Ask the owner of the IP (your hosting provider or ISP) "
					+ "to set it to " + host + ". Gmail rejects mail from IPs without one.");
		} else if (!names.contains(host.toLowerCase(Locale.ROOT))) {
			fail("Reverse DNS", ip + " resolves to " + names + ", not " + host + ". Change the PTR record or set "
					+ "hostname=" + names.get(0) + " (and make that name point back to " + ip + ").");
		} else {
			ok("Reverse DNS", ip + " -> " + host + " -> " + ip);
		}
	}

	private void checkSpf(String domain, String ip) {
		List<String> records = spfRecords(domain);
		if (records.isEmpty()) {
			fail("SPF", domain + " has no SPF record. Add TXT \"v=spf1 ip4:" + (ip == null ? "YOUR_IP" : ip)
					+ " -all\" (or add ip4:... to your existing record).");
			return;
		}
		if (records.size() > 1) {
			fail("SPF", domain + " has " + records.size() + " SPF records; receivers treat that as an error. "
					+ "Merge them into one.");
			return;
		}
		if (ip == null) {
			warn("SPF", "record found (" + records.get(0) + ") but no sending IP to evaluate it against.");
			return;
		}
		String result = evaluateSpf(ip, domain, 0);
		if ("pass".equals(result)) {
			ok("SPF", ip + " is allowed by " + records.get(0));
		} else {
			fail("SPF", "result for " + ip + " is '" + result + "'. Add ip4:" + ip + " to " + records.get(0));
		}
	}

	private void checkDkim(String domain) {
		if (!config.dkimEnabled()) {
			fail("DKIM", "not configured. Run: genkey --domain " + domain + " and set the dkim.* settings. Gmail "
					+ "and Yahoo require DKIM or SPF alignment, and DKIM is what survives forwarding.");
			return;
		}
		if (!config.dkimDomain.trim().equalsIgnoreCase(domain)) {
			warn("DKIM", "signing domain " + config.dkimDomain + " differs from " + domain
					+ "; DMARC needs it to match the From: domain.");
		}
		String name = config.dkimSelector.trim() + "._domainkey." + config.dkimDomain.trim();
		String published = null;
		for (String txt : safe(name, "TXT")) {
			for (String tag : txt.split(";")) {
				String t = tag.trim();
				if (t.startsWith("p=")) {
					published = t.substring(2).replaceAll("\\s", "");
				}
			}
		}
		if (published == null) {
			fail("DKIM", "no public key at " + name + ". Publish the TXT record that genkey printed.");
			return;
		}
		try {
			String mine = publicKeyBase64(Path.of(config.dkimPrivateKey.trim()));
			if (mine.equals(published)) {
				ok("DKIM", name + " matches " + config.dkimPrivateKey);
			} else {
				fail("DKIM", "the key published at " + name + " does not match " + config.dkimPrivateKey
						+ "; every signature would fail.");
			}
		} catch (Exception e) {
			fail("DKIM", "cannot read private key " + config.dkimPrivateKey + ": " + e.getMessage());
		}
	}

	private void checkDmarc(String domain) {
		for (String txt : safe("_dmarc." + domain, "TXT")) {
			if (txt.trim().startsWith("v=DMARC1")) {
				ok("DMARC", txt.trim());
				return;
			}
		}
		fail("DMARC", "no record. Gmail and Yahoo require one for bulk senders. Add TXT at _dmarc." + domain
				+ ": \"v=DMARC1; p=none; rua=mailto:dmarc@" + domain + "\"");
	}

	private void checkBlocklists(String ip) {
		if (!(parse(ip) instanceof Inet4Address)) {
			return;
		}
		String[] p = ip.split("\\.");
		String rev = p[3] + "." + p[2] + "." + p[1] + "." + p[0];
		String[] lists = { "zen.spamhaus.org", "bl.spamcop.net", "b.barracudacentral.org" };
		for (String list : lists) {
			List<String> a = safe(rev + "." + list, "A");
			if (a.isEmpty()) {
				ok("Blocklist", "not listed on " + list);
			} else if (a.get(0).startsWith("127.255.255.") || a.get(0).equals("127.0.0.1")) {
				warn("Blocklist", list + " refused the query (it blocks public DNS resolvers); check manually.");
			} else {
				fail("Blocklist", ip + " is listed on " + list + " (" + a + "). Many receivers will reject your "
						+ "mail; follow the delisting steps on the list's website.");
			}
		}
	}

	private void checkPort25() {
		String host;
		try {
			List<String> mx = new MxResolver(config.dnsServer).resolve("gmail.com");
			host = mx.get(0);
		} catch (Exception e) {
			warn("Port 25", "could not look up gmail.com's MX (" + e.getMessage() + ")");
			return;
		}
		try (Socket s = new Socket()) {
			if (Config.notBlank(config.deliveryBindAddress)) {
				s.bind(new InetSocketAddress(InetAddress.getByName(config.deliveryBindAddress.trim()), 0));
			}
			s.connect(new InetSocketAddress(host, 25), 10_000);
			s.setSoTimeout(10_000);
			InputStream in = s.getInputStream();
			String banner = MessageUtil.readLine(in, 1024);
			s.getOutputStream().write("QUIT\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
			if (banner != null && banner.startsWith("220")) {
				ok("Port 25", "outbound connections work (" + host + " answered)");
			} else {
				fail("Port 25", host + " answered unexpectedly: " + banner);
			}
		} catch (IOException e) {
			fail("Port 25", "cannot connect to " + host + ":25 (" + e.getMessage() + "). Your ISP or cloud "
					+ "provider blocks outbound port 25; ask them to open it or use a host that allows it.");
		}
	}

	// ---- SPF evaluation (RFC 7208 subset: ip4, ip6, a, mx, include, redirect, all) ----

	private List<String> spfRecords(String domain) {
		List<String> out = new ArrayList<>();
		for (String txt : safe(domain, "TXT")) {
			if (txt.trim().toLowerCase(Locale.ROOT).startsWith("v=spf1")) {
				out.add(txt.trim());
			}
		}
		return out;
	}

	String evaluateSpf(String ip, String domain, int depth) {
		if (depth > 10) {
			return "permerror (too many lookups)";
		}
		List<String> records = spfRecords(domain);
		if (records.size() != 1) {
			return records.isEmpty() ? "none" : "permerror (multiple records)";
		}
		InetAddress addr = parse(ip);
		String redirect = null;
		String[] terms = records.get(0).split("\\s+");
		for (int i = 1; i < terms.length; i++) {
			String term = terms[i].toLowerCase(Locale.ROOT);
			if (term.startsWith("redirect=")) {
				redirect = term.substring(9);
				continue;
			}
			if (term.contains("=")) {
				continue; // other modifiers, e.g. exp=
			}
			char q = '+';
			if ("+-~?".indexOf(term.charAt(0)) >= 0) {
				q = term.charAt(0);
				term = term.substring(1);
			}
			boolean match;
			if (term.equals("all")) {
				match = true;
			} else if (term.startsWith("ip4:") || term.startsWith("ip6:")) {
				match = cidrMatch(addr, term.substring(4));
			} else if (term.equals("a") || term.startsWith("a:") || term.startsWith("a/")) {
				match = hostMatch(addr, target(term, 1, domain), prefix(term));
			} else if (term.equals("mx") || term.startsWith("mx:") || term.startsWith("mx/")) {
				match = false;
				for (String mx : safe(target(term, 2, domain), "MX")) {
					String[] parts = mx.trim().split("\\s+");
					if (parts.length == 2 && hostMatch(addr, stripDot(parts[1]), prefix(term))) {
						match = true;
						break;
					}
				}
			} else if (term.startsWith("include:")) {
				match = "pass".equals(evaluateSpf(ip, term.substring(8), depth + 1));
			} else {
				match = false; // exists:, ptr: not evaluated
			}
			if (match) {
				switch (q) {
				case '-':
					return "fail";
				case '~':
					return "softfail";
				case '?':
					return "neutral";
				default:
					return "pass";
				}
			}
		}
		return redirect != null ? evaluateSpf(ip, redirect, depth + 1) : "neutral";
	}

	private static String target(String term, int nameLength, String domain) {
		String rest = term.substring(nameLength);
		if (rest.startsWith(":")) {
			rest = rest.substring(1);
			int slash = rest.indexOf('/');
			return slash < 0 ? rest : rest.substring(0, slash);
		}
		return domain;
	}

	private static int prefix(String term) {
		int slash = term.indexOf('/');
		if (slash < 0) {
			return -1;
		}
		String p = term.substring(slash + 1);
		int dbl = p.indexOf("//");
		return Integer.parseInt(dbl >= 0 ? p.substring(0, dbl) : p.split("/")[0]);
	}

	private boolean hostMatch(InetAddress addr, String host, int prefix) {
		String type = addr instanceof Inet4Address ? "A" : "AAAA";
		for (String a : safe(host, type)) {
			if (cidrMatch(addr, a + (prefix >= 0 ? "/" + prefix : ""))) {
				return true;
			}
		}
		return false;
	}

	static boolean cidrMatch(InetAddress addr, String cidr) {
		int slash = cidr.indexOf('/');
		InetAddress net = parse(slash < 0 ? cidr : cidr.substring(0, slash));
		if (net == null || addr == null || net.getAddress().length != addr.getAddress().length) {
			return false;
		}
		int bits = net.getAddress().length * 8;
		int len = slash < 0 ? bits : Integer.parseInt(cidr.substring(slash + 1));
		BigInteger mask = len == 0 ? BigInteger.ZERO
				: BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE).shiftRight(bits - len).shiftLeft(bits - len);
		return new BigInteger(1, net.getAddress()).and(mask).equals(new BigInteger(1, addr.getAddress()).and(mask));
	}

	// ---- helpers ----

	static String publicKeyBase64(Path privateKeyPem) throws Exception {
		RSAPrivateCrtKey k = (RSAPrivateCrtKey) DkimSigner.loadPrivateKey(privateKeyPem);
		return Base64.getEncoder().encodeToString(KeyFactory.getInstance("RSA")
				.generatePublic(new RSAPublicKeySpec(k.getModulus(), k.getPublicExponent())).getEncoded());
	}

	/** First public IPv4 address of this machine, or null when it only has private ones (NAT). */
	public static String detectPublicIp() {
		try {
			for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
				for (InetAddress a : Collections.list(ni.getInetAddresses())) {
					if (a instanceof Inet4Address && !isPrivate(a.getHostAddress())) {
						return a.getHostAddress();
					}
				}
			}
		} catch (IOException e) {
			// fall through
		}
		return null;
	}

	static boolean isPrivate(String ip) {
		InetAddress a = parse(ip);
		return a == null || a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress()
				|| a.isAnyLocalAddress() || cidrMatch(a, "100.64.0.0/10")
				|| (a instanceof Inet6Address && (a.getAddress()[0] & 0xfe) == 0xfc);
	}

	static String reverseName(String ip) {
		InetAddress a = parse(ip);
		byte[] b = a.getAddress();
		StringBuilder sb = new StringBuilder();
		if (a instanceof Inet4Address) {
			for (int i = 3; i >= 0; i--) {
				sb.append(b[i] & 0xff).append('.');
			}
			return sb.append("in-addr.arpa").toString();
		}
		for (int i = b.length - 1; i >= 0; i--) {
			sb.append(Integer.toHexString(b[i] & 0xf)).append('.').append(Integer.toHexString((b[i] >> 4) & 0xf))
					.append('.');
		}
		return sb.append("ip6.arpa").toString();
	}

	/** Parses a literal IP without any DNS lookup; null if it isn't one. */
	static InetAddress parse(String ip) {
		if (ip == null || !(ip.contains(":") || ip.matches("[0-9.]+"))) {
			return null;
		}
		try {
			return InetAddress.getByName(ip);
		} catch (IOException e) {
			return null;
		}
	}

	private static String stripDot(String s) {
		return s.endsWith(".") ? s.substring(0, s.length() - 1) : s;
	}

	private List<String> safe(String name, String type) {
		try {
			return dns.lookup(name, type);
		} catch (NamingException e) {
			warn("DNS", "lookup of " + type + " " + name + " failed: " + e.getMessage());
			return new ArrayList<>();
		}
	}

	private void ok(String check, String msg) {
		System.out.println("[ OK ] " + check + ": " + msg);
	}

	private void warn(String check, String msg) {
		warnings++;
		System.out.println("[WARN] " + check + ": " + msg);
	}

	private void fail(String check, String msg) {
		failures++;
		System.out.println("[FAIL] " + check + ": " + msg);
	}
}
