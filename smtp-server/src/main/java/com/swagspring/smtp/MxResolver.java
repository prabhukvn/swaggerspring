package com.swagspring.smtp;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Hashtable;
import java.util.List;

import javax.naming.NameNotFoundException;
import javax.naming.NamingEnumeration;
import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.DirContext;
import javax.naming.directory.InitialDirContext;

/** Finds the mail servers for a domain from its MX records, using the JDK's built-in DNS client. */
public class MxResolver {

	/** Thrown when the domain can never receive mail (does not exist, or publishes a null MX). */
	public static class PermanentDnsException extends Exception {
		private static final long serialVersionUID = 1L;

		PermanentDnsException(String msg) {
			super(msg);
		}
	}

	private final String dnsServer;

	public MxResolver(String dnsServer) {
		this.dnsServer = dnsServer;
	}

	/**
	 * Generic DNS lookup (A, AAAA, MX, TXT, PTR...). Returns the record values as text, or an empty list
	 * when the name or record type does not exist. TXT strings are unquoted and joined.
	 */
	public List<String> lookup(String name, String type) throws NamingException {
		DirContext ctx = new InitialDirContext(environment());
		try {
			Attribute attr = ctx.getAttributes(name, new String[] { type }).get(type);
			List<String> out = new ArrayList<>();
			if (attr != null) {
				NamingEnumeration<?> values = attr.getAll();
				while (values.hasMore()) {
					String v = values.next().toString();
					if ("TXT".equals(type)) {
						v = unquoteTxt(v);
					}
					out.add(v);
				}
			}
			return out;
		} catch (NameNotFoundException e) {
			return new ArrayList<>();
		} finally {
			ctx.close();
		}
	}

	static String unquoteTxt(String v) {
		v = v.trim();
		if (!v.startsWith("\"")) {
			return v;
		}
		StringBuilder sb = new StringBuilder();
		boolean in = false;
		for (int i = 0; i < v.length(); i++) {
			char c = v.charAt(i);
			if (c == '"') {
				in = !in;
			} else if (c == '\\' && in && i + 1 < v.length()) {
				sb.append(v.charAt(++i));
			} else if (in) {
				sb.append(c);
			}
		}
		return sb.toString();
	}

	private Hashtable<String, String> environment() {
		Hashtable<String, String> env = new Hashtable<>();
		env.put("java.naming.factory.initial", "com.sun.jndi.dns.DnsContextFactory");
		if (Config.notBlank(dnsServer)) {
			env.put("java.naming.provider.url", "dns://" + dnsServer.trim());
		}
		env.put("com.sun.jndi.dns.timeout.initial", "3000");
		env.put("com.sun.jndi.dns.timeout.retries", "3");
		return env;
	}

	/** Returns mail hosts ordered by preference (most preferred first). */
	public List<String> resolve(String domain) throws PermanentDnsException, NamingException {
		DirContext ctx = new InitialDirContext(environment());
		try {
			Attributes attrs;
			try {
				attrs = ctx.getAttributes(domain, new String[] { "MX" });
			} catch (NameNotFoundException e) {
				throw new PermanentDnsException("Domain " + domain + " does not exist");
			}
			Attribute mx = attrs.get("MX");
			List<String[]> records = new ArrayList<>();
			if (mx != null) {
				NamingEnumeration<?> values = mx.getAll();
				while (values.hasMore()) {
					String[] parts = values.next().toString().trim().split("\\s+");
					if (parts.length == 2) {
						records.add(parts);
					}
				}
			}
			if (records.isEmpty()) {
				// RFC 5321 5.1: no MX means the domain itself is the mail host.
				List<String> implicit = new ArrayList<>();
				implicit.add(domain);
				return implicit;
			}
			records.sort(Comparator.comparingInt(r -> Integer.parseInt(r[0])));
			List<String> hosts = new ArrayList<>();
			for (String[] r : records) {
				String host = r[1].endsWith(".") ? r[1].substring(0, r[1].length() - 1) : r[1];
				if (host.isEmpty()) {
					if (records.size() == 1) {
						throw new PermanentDnsException("Domain " + domain + " does not accept mail (null MX)");
					}
					continue;
				}
				hosts.add(host);
			}
			return hosts;
		} finally {
			ctx.close();
		}
	}
}
