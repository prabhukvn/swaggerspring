package com.swagspring.smtp;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.logging.Logger;

import com.swagspring.smtp.SmtpClient.Result;
import com.swagspring.smtp.SmtpClient.Status;

/** Command-line entry point. */
public final class Main {

	private static final String USAGE = String.join("\n",
			"Usage: java -jar local-smtp-server.jar <command> [options]",
			"",
			"  serve   [--config FILE]                Run the SMTP server (default command)",
			"  send    --from ADDR --to ADDR[,ADDR] --subject TEXT (--body TEXT | --body-file FILE | --eml FILE)",
			"          [--config FILE]                Deliver one message right now, without the server",
			"  mx      DOMAIN [--config FILE]          Show the mail servers a domain's MX records point to",
			"  doctor  [--domain DOMAIN] [--ip PUBLIC_IP] [--config FILE]",
			"                                         Check reverse DNS, SPF, DKIM, DMARC, blocklists and port 25",
			"  genkey  --domain DOMAIN [--selector S] [--out FILE]",
			"                                         Create a DKIM key and print the DNS record to publish",
			"  dkim-record [--key FILE]               Print the public key (p= value) for an existing DKIM key",
			"",
			"Any setting can also be given as -Dsmtp.<name>=<value>, e.g. -Dsmtp.listen.port=2526");

	public static void main(String[] argv) throws Exception {
		List<String> args = new ArrayList<>(Arrays.asList(argv));
		String command = args.isEmpty() || args.get(0).startsWith("--") ? "serve" : args.remove(0);
		Map<String, String> opts = new HashMap<>();
		List<String> positional = new ArrayList<>();
		for (int i = 0; i < args.size(); i++) {
			String a = args.get(i);
			if (a.startsWith("--")) {
				if (i + 1 >= args.size()) {
					fail("missing value for " + a);
				}
				opts.put(a.substring(2), args.get(++i));
			} else {
				positional.add(a);
			}
		}
		Config config = Config.load(opts.containsKey("config") ? Path.of(opts.get("config")) : null);
		switch (command) {
		case "serve":
			serve(config);
			break;
		case "send":
			send(config, opts);
			break;
		case "mx":
			if (positional.isEmpty()) {
				fail("mx needs a domain");
			}
			for (String host : new MxResolver(config.dnsServer).resolve(positional.get(0))) {
				System.out.println(host);
			}
			break;
		case "genkey":
			genkey(opts);
			break;
		case "doctor":
			doctor(config, opts);
			break;
		case "dkim-record":
			System.out.println(Doctor.publicKeyBase64(Path.of(opts.containsKey("key") ? opts.get("key")
					: require(Collections.singletonMap("key", config.dkimPrivateKey), "key"))));
			break;
		case "help":
		case "-h":
			System.out.println(USAGE);
			break;
		default:
			fail("unknown command " + command);
		}
	}

	private static void doctor(Config config, Map<String, String> opts) {
		String domain = opts.get("domain");
		if (domain == null) {
			domain = config.dkimEnabled() ? config.dkimDomain.trim() : null;
		}
		if (domain == null && config.hostname.indexOf('.') > 0) {
			domain = config.hostname.substring(config.hostname.indexOf('.') + 1);
		}
		if (domain == null) {
			fail("doctor needs --domain (the domain in your From: addresses)");
		}
		String ip = opts.get("ip");
		if (ip == null && Config.notBlank(config.publicIp)) {
			ip = config.publicIp.trim();
		}
		if (ip == null) {
			ip = Config.notBlank(config.deliveryBindAddress) ? config.deliveryBindAddress.trim()
					: Doctor.detectPublicIp();
		}
		MxResolver dns = new MxResolver(config.dnsServer);
		int failures = new Doctor(config, dns::lookup).run(domain, ip);
		System.exit(failures == 0 ? 0 : 1);
	}

	private static void startupWarnings(Config config) {
		Logger log = Logger.getLogger(Main.class.getName());
		if (!config.hostname.contains(".") || config.hostname.startsWith("localhost")) {
			log.warning("hostname '" + config.hostname + "' is not a public FQDN; set hostname= to the name your "
					+ "IP's reverse DNS points to, or receivers will reject your mail");
		}
		if (!config.dkimEnabled()) {
			log.warning("DKIM is not configured; Gmail, Outlook and Yahoo will junk or reject unsigned mail. "
					+ "Run the genkey command.");
		}
		if (!"127.0.0.1".equals(config.listenHost) && !"localhost".equals(config.listenHost)
				&& !"::1".equals(config.listenHost) && !config.authRequired()) {
			log.warning("listening on " + config.listenHost + " WITHOUT authentication: this is an open relay. "
					+ "Set auth.username and auth.password.");
		}
	}

	private static void serve(Config config) throws Exception {
		startupWarnings(config);
		DkimSigner signer = config.dkimEnabled() ? DkimSigner.fromConfig(config) : null;
		DirectDeliverer deliverer = new DirectDeliverer(new MxResolver(config.dnsServer), new SmtpClient(config));
		DeliveryQueue queue = new DeliveryQueue(config, deliverer, signer, new BounceTracker(config));
		queue.start();
		SmtpServer server = new SmtpServer(config, queue);
		server.start();
		System.out.println("Local SMTP server on " + config.listenHost + ":" + server.getPort() + ", hostname "
				+ config.hostname + (signer != null ? ", DKIM d=" + config.dkimDomain : ", DKIM off")
				+ ". Point your mail client or app at it.");
		CountDownLatch stop = new CountDownLatch(1);
		Runtime.getRuntime().addShutdownHook(new Thread(() -> {
			try {
				server.close();
			} catch (Exception ignored) {
				// shutting down
			}
			queue.close();
			stop.countDown();
		}));
		stop.await();
	}

	private static void send(Config config, Map<String, String> opts) throws Exception {
		String from = require(opts, "from");
		List<String> to = new ArrayList<>();
		for (String t : require(opts, "to").split(",")) {
			if (!t.trim().isEmpty()) {
				to.add(t.trim());
			}
		}
		byte[] data;
		if (opts.containsKey("eml")) {
			data = MessageUtil.ensureStandardHeaders(Files.readAllBytes(Path.of(opts.get("eml"))), config.hostname);
		} else {
			String body = opts.containsKey("body-file")
					? new String(Files.readAllBytes(Path.of(opts.get("body-file"))), StandardCharsets.UTF_8)
					: require(opts, "body");
			data = MessageUtil.buildTextMessage(from, to, opts.getOrDefault("subject", ""), body, config.hostname);
		}
		if (config.dkimEnabled()) {
			data = DkimSigner.fromConfig(config).sign(data);
		}
		DirectDeliverer deliverer = new DirectDeliverer(new MxResolver(config.dnsServer), new SmtpClient(config));
		BounceTracker tracker = new BounceTracker(config);
		Envelope env = new Envelope(from, to, data);
		boolean allOk = true;
		Map<String, List<String>> byDomain = new LinkedHashMap<>();
		for (String r : to) {
			if (tracker.isSuppressed(r)) {
				System.out.println(r + ": SKIPPED (on the suppression list after an earlier hard bounce)");
				allOk = false;
				continue;
			}
			byDomain.computeIfAbsent(Envelope.domainOf(r), d -> new ArrayList<>()).add(r);
		}
		for (Map.Entry<String, List<String>> e : byDomain.entrySet()) {
			for (Map.Entry<String, Result> r : deliverer.deliverToDomain(e.getKey(), from, e.getValue(), data)
					.entrySet()) {
				System.out.println(r.getKey() + ": " + r.getValue());
				if (r.getValue().status != Status.TEMPORARY_FAILURE) {
					tracker.record(env, r.getKey(), r.getValue());
				}
				allOk &= r.getValue().status == Status.DELIVERED;
			}
		}
		System.exit(allOk ? 0 : 1);
	}

	private static void genkey(Map<String, String> opts) throws Exception {
		String domain = require(opts, "domain");
		String selector = opts.getOrDefault("selector", "mail");
		Path out = Path.of(opts.getOrDefault("out", "dkim-private.pem"));
		KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
		gen.initialize(2048);
		KeyPair kp = gen.generateKeyPair();
		String pem = "-----BEGIN PRIVATE KEY-----\n"
				+ Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
						.encodeToString(kp.getPrivate().getEncoded())
				+ "\n-----END PRIVATE KEY-----\n";
		Files.write(out, pem.getBytes(StandardCharsets.US_ASCII));
		String pub = Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());
		System.out.println("Private key written to " + out.toAbsolutePath() + " (keep it secret).");
		System.out.println();
		System.out.println("Publish this TXT record in DNS:");
		System.out.println("  Name:  " + selector + "._domainkey." + domain);
		System.out.println("  Value: v=DKIM1; k=rsa; p=" + pub);
		System.out.println();
		System.out.println("Then set in your config file:");
		System.out.println("  dkim.domain=" + domain);
		System.out.println("  dkim.selector=" + selector);
		System.out.println("  dkim.private.key=" + out.toAbsolutePath());
	}

	private static String require(Map<String, String> opts, String name) {
		String v = opts.get(name);
		if (v == null) {
			fail("--" + name + " is required");
		}
		return v;
	}

	private static void fail(String msg) {
		System.err.println("error: " + msg);
		System.err.println();
		System.err.println(USAGE);
		System.exit(2);
	}
}
