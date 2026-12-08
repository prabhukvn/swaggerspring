package com.swagspring.smtp;

/** Receives each message accepted by the SMTP listener. */
public interface MessageHandler {

	/**
	 * Takes ownership of an accepted message.
	 *
	 * @return the queue id reported to the client
	 * @throws Exception to make the server answer the DATA command with a temporary failure
	 */
	String accept(Envelope envelope) throws Exception;

	/**
	 * Called for each RCPT TO. Return null to accept the recipient, or a full SMTP reply
	 * (e.g. "550 ...") to refuse it.
	 */
	default String checkRecipient(String recipient) {
		return null;
	}
}
