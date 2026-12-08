package com.swagspring.smtp;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

import javax.naming.NamingException;

import com.swagspring.smtp.SmtpClient.Result;
import com.swagspring.smtp.SmtpClient.Status;

/** Looks up a domain's MX hosts and tries them in order until one answers. */
public final class DirectDeliverer {

	private static final Logger LOG = Logger.getLogger(DirectDeliverer.class.getName());

	private final MxResolver resolver;
	private final SmtpClient client;

	public DirectDeliverer(MxResolver resolver, SmtpClient client) {
		this.resolver = resolver;
		this.client = client;
	}

	/** All recipients must belong to {@code domain}. Never throws: every recipient gets a result. */
	public Map<String, Result> deliverToDomain(String domain, String from, List<String> recipients, byte[] data) {
		List<String> hosts;
		try {
			hosts = resolver.resolve(domain);
		} catch (MxResolver.PermanentDnsException e) {
			return all(recipients, Status.PERMANENT_FAILURE, e.getMessage());
		} catch (NamingException e) {
			return all(recipients, Status.TEMPORARY_FAILURE, "DNS lookup for " + domain + " failed: " + e);
		}
		String lastError = "no mail hosts for " + domain;
		for (String host : hosts) {
			try {
				LOG.fine("delivering to " + host + " for " + recipients);
				return client.deliver(host, from, recipients, data);
			} catch (IOException e) {
				lastError = host + ": " + e.getMessage();
				LOG.info("could not deliver via " + lastError);
			}
		}
		return all(recipients, Status.TEMPORARY_FAILURE, lastError);
	}

	private static Map<String, Result> all(List<String> recipients, Status status, String detail) {
		Map<String, Result> m = new LinkedHashMap<>();
		for (String r : recipients) {
			m.put(r, new Result(status, detail));
		}
		return m;
	}
}
