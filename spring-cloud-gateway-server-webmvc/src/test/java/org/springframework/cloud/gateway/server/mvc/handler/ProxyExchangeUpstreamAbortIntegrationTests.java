/*
 * Copyright 2013-present the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.springframework.cloud.gateway.server.mvc.handler;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.gateway.server.mvc.common.AbstractProxyExchange;
import org.springframework.cloud.gateway.server.mvc.test.PermitAllSecurityConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for an upstream that aborts a streaming response body the gateway has already
 * committed.
 *
 * @author Ahmed Elgamal
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = { "spring.cloud.gateway.server.webmvc.function.enabled=false" })
class ProxyExchangeUpstreamAbortIntegrationTests {

	private static final Duration TIMEOUT = Duration.ofSeconds(30);

	private static final String EVENT = "data: one\n\n";

	/** The logger Tomcat reports a servlet that threw on. */
	private static final String CONTAINER_LOGGER_PREFIX = "org.apache.catalina.core.ContainerBase";

	private static AbortingUpstream upstream;

	@LocalServerPort
	private int port;

	private Logger rootLogger;

	private Logger proxyLogger;

	private @Nullable Level previousLevel;

	private ListAppender<ILoggingEvent> appender;

	@DynamicPropertySource
	static void gatewayRoute(DynamicPropertyRegistry registry) {
		registry.add("spring.cloud.gateway.server.webmvc.routes[0].id", () -> "upstream_abort");
		registry.add("spring.cloud.gateway.server.webmvc.routes[0].uri", () -> "http://localhost:" + upstream().port());
		registry.add("spring.cloud.gateway.server.webmvc.routes[0].predicates[0]", () -> "Path=/sse");
	}

	private static synchronized AbortingUpstream upstream() {
		if (upstream == null) {
			upstream = AbortingUpstream.listening();
		}
		return upstream;
	}

	@AfterAll
	static void stopUpstream() throws IOException {
		if (upstream != null) {
			upstream.close();
			upstream = null;
		}
	}

	@BeforeEach
	void captureLogging() {
		this.proxyLogger = (Logger) LoggerFactory.getLogger(AbstractProxyExchange.class);
		this.previousLevel = this.proxyLogger.getLevel();
		this.proxyLogger.setLevel(Level.DEBUG);
		this.rootLogger = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
		this.appender = new ListAppender<>();
		this.appender.start();
		this.rootLogger.addAppender(this.appender);
	}

	@AfterEach
	void stopCapturingLogging() {
		this.rootLogger.detachAppender(this.appender);
		this.appender.stop();
		this.proxyLogger.setLevel(this.previousLevel);
	}

	@Test
	void upstreamAbortOfACommittedResponseIsNotReportedAsAServerError() throws IOException {
		try (Socket socket = openStream()) {
			String event = readUntil(socket.getInputStream(), EVENT);
			// the event has reached the client, so the response is committed
			upstream().abortNow();
			String body = event + readUntilClosed(socket.getInputStream());

			assertThat(body).startsWith("HTTP/1.1 200").contains(EVENT);
			// the next two pin the container behaviour that the abort relies on
			assertThat(body).as("the chunked body must stay unterminated, so the client can tell it was truncated")
				.doesNotEndWith("0\r\n\r\n");
			assertThat(logged(Level.ERROR, CONTAINER_LOGGER_PREFIX))
				.as("the container must not report the abort as a servlet error")
				.isEmpty();
			assertThat(logged(Level.DEBUG, AbstractProxyExchange.class.getName())).singleElement().satisfies(logged -> {
				assertThat(logged.getFormattedMessage()).contains("Upstream aborted a committed response body");
				assertThat(logged.getThrowableProxy()).isNotNull();
			});
		}
	}

	private List<ILoggingEvent> logged(Level level, String loggerPrefix) {
		return this.appender.list.stream()
			.filter(event -> event.getLevel().equals(level) && event.getLoggerName().startsWith(loggerPrefix))
			.toList();
	}

	/**
	 * Asks for the proxied stream over a raw socket, so that the chunked framing the
	 * gateway and the container produce is visible.
	 */
	private Socket openStream() throws IOException {
		Socket socket = new Socket(InetAddress.getLoopbackAddress(), this.port);
		socket.setSoTimeout((int) TIMEOUT.toMillis());
		socket.getOutputStream()
			.write("GET /sse HTTP/1.1\r\nHost: localhost\r\nAccept: text/event-stream\r\n\r\n".getBytes(US_ASCII));
		socket.getOutputStream().flush();
		return socket;
	}

	private static String readUntil(InputStream inputStream, String expected) throws IOException {
		var received = new StringBuilder();
		int read;
		while ((read = inputStream.read()) != -1) {
			received.append((char) read);
			if (received.indexOf(expected) != -1) {
				break;
			}
		}
		return received.toString();
	}

	private static String readUntilClosed(InputStream inputStream) throws IOException {
		var received = new ByteArrayOutputStream();
		var buffer = new byte[1024];
		try {
			int readBytes;
			while ((readBytes = inputStream.read(buffer)) != -1) {
				received.write(buffer, 0, readBytes);
			}
		}
		catch (SocketException ex) {
			// the connection was reset rather than closed after the partial body
		}
		return received.toString(UTF_8);
	}

	@SpringBootConfiguration
	@EnableAutoConfiguration
	@Import(PermitAllSecurityConfiguration.class)
	protected static class TestConfiguration {

	}

	/**
	 * An upstream that answers with a chunked {@code text/event-stream}, writes one event
	 * and then resets the connection, which is what a backend does when it gives up on a
	 * stream it has already started.
	 */
	private static final class AbortingUpstream implements Closeable {

		private final CountDownLatch abort = new CountDownLatch(1);

		private final ServerSocket serverSocket;

		private static AbortingUpstream listening() {
			var upstream = new AbortingUpstream();
			var thread = new Thread(upstream::acceptUntilClosed, "aborting-upstream");
			thread.setDaemon(true);
			thread.start();
			return upstream;
		}

		private AbortingUpstream() {
			try {
				this.serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
			}
			catch (IOException ex) {
				throw new UncheckedIOException(ex);
			}
		}

		private int port() {
			return this.serverSocket.getLocalPort();
		}

		private void abortNow() {
			this.abort.countDown();
		}

		private void acceptUntilClosed() {
			while (!this.serverSocket.isClosed()) {
				try (Socket socket = this.serverSocket.accept()) {
					readRequestHead(socket.getInputStream());
					OutputStream outputStream = socket.getOutputStream();
					outputStream.write(("HTTP/1.1 200 OK\r\n" + "Content-Type: text/event-stream\r\n"
							+ "Transfer-Encoding: chunked\r\n" + "\r\n")
						.getBytes(US_ASCII));
					outputStream.write(chunk(EVENT));
					outputStream.flush();
					this.abort.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
					// reset the connection instead of ending the chunked body
					socket.setSoLinger(true, 0);
				}
				catch (IOException ex) {
					// the server socket was closed, or the gateway hung up
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
					return;
				}
			}
		}

		private static byte[] chunk(String payload) {
			byte[] body = payload.getBytes(UTF_8);
			return (Integer.toHexString(body.length) + "\r\n" + payload + "\r\n").getBytes(UTF_8);
		}

		private static void readRequestHead(InputStream inputStream) throws IOException {
			var head = new StringBuilder();
			int read;
			while ((read = inputStream.read()) != -1) {
				head.append((char) read);
				if (head.length() >= 4 && head.lastIndexOf("\r\n\r\n") == head.length() - 4) {
					return;
				}
			}
		}

		@Override
		public void close() throws IOException {
			this.serverSocket.close();
		}

	}

}
