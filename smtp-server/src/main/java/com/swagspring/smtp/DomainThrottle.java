package com.swagspring.smtp;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;

/**
 * Limits simultaneous connections and messages per hour to each recipient domain. Gmail, Outlook and
 * Yahoo throttle or block new IPs that send in bursts, so volume has to be ramped up gradually.
 */
final class DomainThrottle {

	private static final long HOUR = 3_600_000L;

	private final int maxConnections;
	private final int maxPerHour;
	private final Map<String, Integer> active = new HashMap<>();
	private final Map<String, Deque<Long>> recent = new HashMap<>();

	DomainThrottle(int maxConnections, int maxPerHour) {
		this.maxConnections = maxConnections;
		this.maxPerHour = maxPerHour;
	}

	/**
	 * Tries to start a delivery to {@code domain}. Returns 0 when it may go ahead (call {@link #release}
	 * afterwards), otherwise the number of seconds to wait before asking again.
	 */
	synchronized long tryAcquire(String domain, long now) {
		if (maxConnections > 0 && active.getOrDefault(domain, 0) >= maxConnections) {
			return 2;
		}
		if (maxPerHour > 0) {
			Deque<Long> times = recent.computeIfAbsent(domain, d -> new ArrayDeque<>());
			while (!times.isEmpty() && times.peekFirst() <= now - HOUR) {
				times.pollFirst();
			}
			if (times.size() >= maxPerHour) {
				return Math.max(1, (times.peekFirst() + HOUR - now) / 1000 + 1);
			}
			times.addLast(now);
		}
		active.merge(domain, 1, Integer::sum);
		return 0;
	}

	synchronized void release(String domain) {
		active.computeIfPresent(domain, (d, n) -> n <= 1 ? null : n - 1);
	}
}
