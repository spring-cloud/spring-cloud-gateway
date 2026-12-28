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

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import org.apache.coyote.CloseNowException;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import org.springframework.cloud.gateway.server.mvc.config.GatewayMvcProperties;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIOException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link RestClientProxyExchange}.
 *
 * @author Goutam Adwant
 * @author Ahmed Elgamal
 */
class RestClientProxyExchangeTests {

	private final IOException upstreamAborted = new IOException("upstream aborted");

	private final MockHttpServletRequest servletRequest = MockMvcRequestBuilders.get("http://localhost/stream-sse-mvc")
		.buildRequest(null);

	@Test
	void exchangeWhenStreamingResponseCopyFailsThenDoesNotCloseClientResponse() {
		CloseAwareInputStream responseBody = new CloseAwareInputStream();
		TestClientHttpResponse clientResponse = new TestClientHttpResponse(responseBody);

		ServerResponse serverResponse = exchange(clientResponse);

		assertThatIOException()
			.isThrownBy(() -> serverResponse.writeTo(this.servletRequest, new ClientDisconnectedResponse(),
					Collections::emptyList))
			.withMessage("client disconnected");
		assertThat(clientResponse.closed).isFalse();
		assertThat(responseBody.closed).isTrue();
	}

	@Test
	void exchangeWhenUpstreamAbortsCommittedResponseThenAbortsTheClientConnection() {
		// the body answers one byte and then fails, and the streaming copy flushes that
		// byte, which is what commits the response
		CloseAwareInputStream responseBody = new CloseAwareInputStream(this.upstreamAborted, 1);
		TestClientHttpResponse clientResponse = new TestClientHttpResponse(responseBody);
		MockHttpServletResponse servletResponse = new MockHttpServletResponse();

		ServerResponse serverResponse = exchange(clientResponse);

		assertThatThrownBy(() -> serverResponse.writeTo(this.servletRequest, servletResponse, Collections::emptyList))
			.isInstanceOf(CloseNowException.class)
			.cause()
			.isSameAs(this.upstreamAborted);
		assertThat(servletResponse.isCommitted()).isTrue();
		assertThat(clientResponse.closed).isFalse();
		assertThat(responseBody.closed).isTrue();
	}

	@Test
	void exchangeWhenUpstreamAbortsUncommittedResponseThenFailsWithTheUpstreamFailure() {
		// the body fails on the first read, so nothing is written and nothing is flushed
		CloseAwareInputStream responseBody = new CloseAwareInputStream(this.upstreamAborted, 0);
		TestClientHttpResponse clientResponse = new TestClientHttpResponse(responseBody);
		MockHttpServletResponse servletResponse = new MockHttpServletResponse();

		ServerResponse serverResponse = exchange(clientResponse);

		assertThatThrownBy(() -> serverResponse.writeTo(this.servletRequest, servletResponse, Collections::emptyList))
			.isSameAs(this.upstreamAborted);
		assertThat(servletResponse.isCommitted()).isFalse();
	}

	@Test
	void exchangeWhenClientDisconnectsFromCommittedResponseThenFailsWithTheClientFailure() {
		CloseAwareInputStream responseBody = new CloseAwareInputStream();
		TestClientHttpResponse clientResponse = new TestClientHttpResponse(responseBody);
		ClientDisconnectedResponse servletResponse = new ClientDisconnectedResponse();
		servletResponse.setCommitted(true);

		ServerResponse serverResponse = exchange(clientResponse);

		assertThatThrownBy(() -> serverResponse.writeTo(this.servletRequest, servletResponse, Collections::emptyList))
			.isExactlyInstanceOf(IOException.class)
			.hasMessage("client disconnected");
	}

	private ServerResponse exchange(TestClientHttpResponse clientResponse) {
		RestClient restClient = mock(RestClient.class);
		RestClient.RequestBodyUriSpec requestSpec = mock(RestClient.RequestBodyUriSpec.class);

		when(restClient.method(HttpMethod.GET)).thenReturn(requestSpec);
		when(requestSpec.uri(any(URI.class))).thenReturn(requestSpec);
		when(requestSpec.headers(any())).thenReturn(requestSpec);
		when(requestSpec.exchange(any(), eq(false))).thenAnswer((invocation) -> {
			RestClient.RequestHeadersSpec.ExchangeFunction<ServerResponse> exchangeFunction = invocation.getArgument(0);
			return exchangeFunction.exchange(mock(HttpRequest.class), clientResponse);
		});

		RestClientProxyExchange proxyExchange = new RestClientProxyExchange(restClient, new GatewayMvcProperties());
		ServerRequest serverRequest = ServerRequest.create(this.servletRequest, Collections.emptyList());
		ProxyExchange.Request request = proxyExchange.request(serverRequest)
			.uri(URI.create("http://localhost:8781/stream-sse-mvc"))
			.build();

		return proxyExchange.exchange(request);
	}

	private static final class ClientDisconnectedResponse extends MockHttpServletResponse {

		private final ServletOutputStream outputStream = new ServletOutputStream() {
			@Override
			public void write(int b) {
			}

			@Override
			public void flush() throws IOException {
				throw new IOException("client disconnected");
			}

			@Override
			public boolean isReady() {
				return true;
			}

			@Override
			public void setWriteListener(WriteListener listener) {
			}
		};

		@Override
		public ServletOutputStream getOutputStream() {
			return this.outputStream;
		}

	}

	private static final class CloseAwareInputStream extends InputStream {

		private final AtomicInteger reads = new AtomicInteger();

		private final @Nullable IOException failure;

		private final int bytesBeforeFailure;

		private boolean closed;

		private CloseAwareInputStream() {
			this(null, 1);
		}

		/**
		 * @param failure the failure to answer with, as an upstream that abandons the
		 * body it has started does
		 * @param bytesBeforeFailure how many bytes to answer before it, one per read
		 */
		private CloseAwareInputStream(@Nullable IOException failure, int bytesBeforeFailure) {
			this.failure = failure;
			this.bytesBeforeFailure = bytesBeforeFailure;
		}

		@Override
		public int read() throws IOException {
			return read(new byte[1], 0, 1);
		}

		@Override
		public int read(byte[] b, int off, int len) throws IOException {
			if (this.reads.getAndIncrement() < this.bytesBeforeFailure) {
				b[off] = 'd';
				return 1;
			}
			if (this.failure != null) {
				throw this.failure;
			}
			return -1;
		}

		@Override
		public void close() {
			this.closed = true;
		}

	}

	private static final class TestClientHttpResponse
			implements RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse {

		private final CloseAwareInputStream body;

		private final HttpHeaders headers = new HttpHeaders();

		private boolean closed;

		private TestClientHttpResponse(CloseAwareInputStream body) {
			this(body, MediaType.TEXT_EVENT_STREAM);
		}

		private TestClientHttpResponse(CloseAwareInputStream body, MediaType contentType) {
			this.body = body;
			this.headers.setContentType(contentType);
		}

		@Override
		public HttpStatusCode getStatusCode() {
			return HttpStatus.OK;
		}

		@Override
		public String getStatusText() {
			return "OK";
		}

		@Override
		public HttpHeaders getHeaders() {
			return this.headers;
		}

		@Override
		public InputStream getBody() {
			return this.body;
		}

		@Override
		public void close() {
			this.closed = true;
		}

		@Override
		public <T> T bodyTo(Class<T> bodyType) {
			return null;
		}

		@Override
		public <T> T bodyTo(ParameterizedTypeReference<T> bodyType) {
			return null;
		}

		@Override
		public RestClientResponseException createException() {
			return null;
		}

	}

}
