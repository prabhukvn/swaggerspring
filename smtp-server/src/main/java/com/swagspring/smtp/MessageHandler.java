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
}
