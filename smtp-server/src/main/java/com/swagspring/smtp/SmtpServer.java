package com.swagspring.smtp;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Listens for SMTP clients (mail submission) and hands accepted messages to a {@link MessageHandler}. */
public final class SmtpServer implements AutoCloseable {

	private static final Logger LOG = Logger.getLogger(SmtpServer.class.getName());

	private final Config config;
	private final MessageHandler handler;
	private final ExecutorService sessions = Executors.newCachedThreadPool(r -> {
		Thread t = new Thread(r, "smtp-session");
		t.setDaemon(true);
		return t;
	});
	private ServerSocket serverSocket;
	private Thread acceptThread;

	public SmtpServer(Config config, MessageHandler handler) {
		this.config = config;
		this.handler = handler;
	}

	public synchronized void start() throws IOException {
		serverSocket = new ServerSocket();
		serverSocket.setReuseAddress(true);
		serverSocket.bind(new InetSocketAddress(InetAddress.getByName(config.listenHost), config.listenPort));
		acceptThread = new Thread(this::acceptLoop, "smtp-accept");
		acceptThread.start();
		LOG.info("SMTP server listening on " + config.listenHost + ":" + getPort()
				+ (config.authRequired() ? " (AUTH required)" : ""));
	}

	public int getPort() {
		return serverSocket.getLocalPort();
	}

	private void acceptLoop() {
		while (!serverSocket.isClosed()) {
			try {
				Socket s = serverSocket.accept();
				s.setSoTimeout(config.readTimeoutSeconds * 1000);
				sessions.execute(new SmtpSession(s, config, handler));
			} catch (IOException e) {
				if (!serverSocket.isClosed()) {
					LOG.log(Level.WARNING, "accept failed", e);
				}
			}
		}
	}

	@Override
	public synchronized void close() throws IOException {
		if (serverSocket != null) {
			serverSocket.close();
		}
		sessions.shutdownNow();
	}
}
