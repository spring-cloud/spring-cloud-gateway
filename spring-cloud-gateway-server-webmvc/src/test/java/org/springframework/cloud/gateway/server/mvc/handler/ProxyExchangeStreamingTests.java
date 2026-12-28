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

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.util.Collections;
import java.util.stream.Stream;

import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import org.springframework.cloud.gateway.server.mvc.common.UpstreamResponseReadException;
import org.springframework.cloud.gateway.server.mvc.config.GatewayMvcProperties;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.client.RestClient;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;
import org.springframework.web.util.DisconnectedClientHelper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIOException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verify the direction and timing of I/O failures during proxy response writes.
 *
 * @author hjosugi
 */
class ProxyExchangeStreamingTests {

	private final InputStream input = mock(InputStream.class);

	private final MockClientHttpResponse upstream = spy(new MockClientHttpResponse(input, 200));

	private final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/stream");

	private final MockHttpServletResponse response = new MockHttpServletResponse();

	private final IOException failure = new IOException("Connection reset by peer");

	@ParameterizedTest
	@MethodSource("exchanges")
	void identifiesReadFailureAfterFirstFlush(ExchangeFactory factory) throws Exception {
		when(input.read(any(byte[].class))).thenReturn(1).thenThrow(failure);
		IOException closeFailure = new IOException("close failed");
		doThrow(closeFailure).when(input).close();
		ServerResponse proxied = exchange(factory, MediaType.TEXT_EVENT_STREAM);

		assertThatThrownBy(() -> proxied.writeTo(request, response, Collections::emptyList))
			.isInstanceOf(ServletException.class)
			.cause()
			.isInstanceOf(UpstreamResponseReadException.class)
			.hasCause(failure)
			.satisfies(ex -> assertThat(DisconnectedClientHelper.isClientDisconnectedException(ex)).isFalse());
		assertThat(failure).hasSuppressedException(closeFailure);
		assertThat(response.isCommitted()).isTrue();
		verify(input).close();
		verify(upstream, never()).close();
	}

	@ParameterizedTest
	@MethodSource("exchanges")
	void identifiesPrematureEndOfStreamAfterFirstFlush(ExchangeFactory factory) throws Exception {
		// The JDK HttpClient reports a connection closed before the terminating chunk as
		// an IOException caused by an EOFException.
		IOException prematureEnd = new IOException("closed", new EOFException("EOF reached while reading"));
		assertThat(DisconnectedClientHelper.isClientDisconnectedException(prematureEnd)).isTrue();
		when(input.read(any(byte[].class))).thenReturn(1).thenThrow(prematureEnd);
		ServerResponse proxied = exchange(factory, MediaType.TEXT_EVENT_STREAM);

		assertThatThrownBy(() -> proxied.writeTo(request, response, Collections::emptyList))
			.isInstanceOf(ServletException.class)
			.cause()
			.isInstanceOf(UpstreamResponseReadException.class)
			.hasCause(prematureEnd)
			.satisfies(ex -> assertThat(DisconnectedClientHelper.isClientDisconnectedException(ex)).isFalse());
		assertThat(response.isCommitted()).isTrue();
		verify(input).close();
	}

	@ParameterizedTest
	@MethodSource("exchanges")
	void preservesReadFailureBeforeCommit(ExchangeFactory factory) throws Exception {
		when(input.read(any(byte[].class))).thenThrow(failure);
		ServerResponse proxied = exchange(factory, MediaType.TEXT_EVENT_STREAM);

		assertThatIOException().isThrownBy(() -> proxied.writeTo(request, response, Collections::emptyList))
			.isSameAs(failure);
		assertThat(response.isCommitted()).isFalse();
		verify(input).close();
		verify(upstream, never()).close();
	}

	@ParameterizedTest
	@MethodSource("exchanges")
	void preservesDownstreamWriteFailureAfterCommit(ExchangeFactory factory) throws Exception {
		when(input.read(any(byte[].class))).thenReturn(1, -1);
		ServletOutputStream output = mock(ServletOutputStream.class);
		doThrow(failure).when(output).write(any(byte[].class), anyInt(), anyInt());

		MockHttpServletResponse downstream = spy(response);
		when(downstream.getOutputStream()).thenReturn(output);
		downstream.setCommitted(true);
		ServerResponse proxied = exchange(factory, MediaType.TEXT_EVENT_STREAM);

		assertThatIOException().isThrownBy(() -> proxied.writeTo(request, downstream, Collections::emptyList))
			.isSameAs(failure);
		verify(input).close();
		verify(upstream, never()).close();
	}

	@ParameterizedTest
	@MethodSource("exchanges")
	void preservesNonStreamingFailure(ExchangeFactory factory) throws Exception {
		when(input.transferTo(any(OutputStream.class))).thenThrow(failure);
		ServerResponse proxied = exchange(factory, MediaType.APPLICATION_JSON);
		response.setCommitted(true);

		assertThatIOException().isThrownBy(() -> proxied.writeTo(request, response, Collections::emptyList))
			.isSameAs(failure);
		verify(upstream).close();
	}

	@ParameterizedTest
	@MethodSource("exchanges")
	void closesSuccessfulResponseNormally(ExchangeFactory factory) throws Exception {
		when(input.read(any(byte[].class))).thenReturn(1, -1);
		ServerResponse proxied = exchange(factory, MediaType.TEXT_EVENT_STREAM);

		proxied.writeTo(request, response, Collections::emptyList);

		assertThat(response.getContentAsByteArray()).hasSize(1);
		verify(upstream).close();
	}

	private ServerResponse exchange(ExchangeFactory factory, MediaType contentType) {
		upstream.getHeaders().setContentType(contentType);
		ProxyExchange exchange = factory.create((uri, method) -> {
			MockClientHttpRequest clientRequest = new MockClientHttpRequest(method, uri);
			clientRequest.setResponse(upstream);
			return clientRequest;
		}, new GatewayMvcProperties());

		ServerRequest serverRequest = ServerRequest.create(request, Collections.emptyList());
		return exchange.exchange(exchange.request(serverRequest).uri(URI.create("http://localhost/stream")).build());
	}

	static Stream<ExchangeFactory> exchanges() {
		return Stream.of(ClientHttpRequestFactoryProxyExchange::new,
				(factory, properties) -> new RestClientProxyExchange(
						RestClient.builder().requestFactory(factory).build(), properties));
	}

	@FunctionalInterface
	interface ExchangeFactory {

		ProxyExchange create(ClientHttpRequestFactory factory, GatewayMvcProperties properties);

	}

}
