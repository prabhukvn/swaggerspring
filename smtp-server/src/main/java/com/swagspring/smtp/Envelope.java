package com.swagspring.smtp;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** A message plus its SMTP envelope (sender and the recipients still waiting for delivery). */
public final class Envelope {

	public final String id;
	public final String from;
	public final byte[] data;
	/** When the message was first accepted (epoch millis); used for the retry deadline. */
	public final long queuedAt;
	private final Set<String> pending;

	public Envelope(String from, Collection<String> recipients, byte[] data) {
		this(UUID.randomUUID().toString().replace("-", "").substring(0, 16), from, recipients, data);
	}

	public Envelope(String id, String from, Collection<String> recipients, byte[] data) {
		this(id, from, recipients, data, System.currentTimeMillis());
	}

	public Envelope(String id, String from, Collection<String> recipients, byte[] data, long queuedAt) {
		this.queuedAt = queuedAt;
		this.id = id;
		this.from = from;
		this.data = data;
		this.pending = new LinkedHashSet<>(recipients);
	}

	public synchronized List<String> pendingRecipients() {
		return new ArrayList<>(pending);
	}

	/** Marks a recipient as done (delivered or permanently failed); returns true if none remain. */
	public synchronized boolean complete(String recipient) {
		pending.remove(recipient);
		return pending.isEmpty();
	}

	public static String domainOf(String address) {
		int at = address.lastIndexOf('@');
		return at < 0 ? "" : address.substring(at + 1).toLowerCase();
	}
}
