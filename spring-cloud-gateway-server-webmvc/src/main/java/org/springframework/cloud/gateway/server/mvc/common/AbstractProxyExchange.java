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

package org.springframework.cloud.gateway.server.mvc.common;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Serial;
import java.util.List;
import java.util.Objects;

import jakarta.servlet.http.HttpServletResponse;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.apache.coyote.CloseNowException;
import org.jspecify.annotations.Nullable;

import org.springframework.cloud.gateway.server.mvc.config.GatewayMvcProperties;
import org.springframework.cloud.gateway.server.mvc.handler.ProxyExchange;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.util.ClassUtils;
import org.springframework.util.StreamUtils;

public abstract class AbstractProxyExchange implements ProxyExchange {

	private static final Log log = LogFactory.getLog(AbstractProxyExchange.class);

	private static final boolean CLOSE_NOW_PRESENT = ClassUtils.isPresent("org.apache.coyote.CloseNowException", null);

	private final GatewayMvcProperties properties;

	protected AbstractProxyExchange(GatewayMvcProperties properties) {
		this.properties = properties;
	}

	/**
	 * Copies the upstream response body to the client and closes the upstream response.
	 * This is the entry point for an exchange; it adds to {@link #copyResponseBody} what
	 * to make of a failure of the copy.
	 * <p>
	 * An upstream that abandons a streaming body the gateway has already committed is an
	 * everyday event for a proxy rather than a failed request, so the exchange ends by
	 * asking the container to drop the connection to the client, which leaves the body
	 * unterminated and the client able to tell that it is truncated, instead of reporting
	 * a servlet error for a response that can no longer carry one. A buffered response,
	 * and a streaming response that fails before anything reaches the client, fail the
	 * request as they did before.
	 * @param clientResponse the upstream response
	 * @param inputStream the upstream response body
	 * @param servletResponse the response to the client
	 * @throws IOException if the request has to fail with the copy failure
	 */
	protected void writeResponseBody(ClientHttpResponse clientResponse, InputStream inputStream,
			HttpServletResponse servletResponse) throws IOException {
		Objects.requireNonNull(clientResponse, "No ClientResponse specified");
		Objects.requireNonNull(inputStream, "No InputStream specified");
		Objects.requireNonNull(servletResponse, "No HttpServletResponse specified");

		// read a streaming body through a stream that marks its own failures, so that
		// they can be told apart from the failures of the connection to the client. A
		// buffered body is copied as before, so that the copy keeps whatever the stream
		// it was given can do.
		InputStream body = isStreamingResponse(clientResponse) ? new UpstreamResponseBody(inputStream) : inputStream;

		IOException copyException = null;
		try {
			copyResponseBody(clientResponse, body, servletResponse.getOutputStream());
		}
		catch (UpstreamAbortedException ex) {
			IOException upstreamFailure = ex.getCause();
			copyException = upstreamFailure;
			if (!servletResponse.isCommitted()) {
				// nothing has reached the client yet, so the request can still fail
				throw upstreamFailure;
			}
			if (log.isDebugEnabled()) {
				log.debug("Upstream aborted a committed response body, aborting the connection to the client",
						upstreamFailure);
			}
			throw abortClientConnection(upstreamFailure);
		}
		catch (IOException ex) {
			// the client disconnected, which the container reports as it does today
			copyException = ex;
			throw ex;
		}
		finally {
			closeResponse(clientResponse, inputStream, copyException);
		}
	}

	protected int copyResponseBody(ClientHttpResponse clientResponse, InputStream inputStream,
			OutputStream outputStream) throws IOException {
		Objects.requireNonNull(clientResponse, "No ClientResponse specified");
		Objects.requireNonNull(inputStream, "No InputStream specified");
		Objects.requireNonNull(outputStream, "No OutputStream specified");

		int transferredBytes;

		if (isStreamingMediaType(properties.getStreamingMediaTypes(), clientResponse.getHeaders().getContentType())) {
			transferredBytes = copyResponseBodyWithFlushing(inputStream, outputStream);
		}
		else {
			transferredBytes = StreamUtils.copy(inputStream, outputStream);
		}

		return transferredBytes;
	}

	protected void closeResponse(ClientHttpResponse clientResponse, InputStream inputStream,
			@Nullable IOException copyException) {
		Objects.requireNonNull(clientResponse, "No ClientResponse specified");
		Objects.requireNonNull(inputStream, "No InputStream specified");

		if (copyException != null && isStreamingResponse(clientResponse)) {
			// Avoid ClientHttpResponse.close(), which may drain an infinite stream
			// before closing the response.
			try {
				inputStream.close();
			}
			catch (IOException ex) {
				copyException.addSuppressed(ex);
			}
			return;
		}

		clientResponse.close();
	}

	/**
	 * Returns the failure to throw so that the container drops the connection to the
	 * client, leaving the body unterminated, rather than reporting an error of its own.
	 * The Servlet API has no way to abort a response that is already committed, so this
	 * deliberately depends on a container internal: Tomcat ends the connection for
	 * {@code CloseNowException} and logs it at debug level rather than as a servlet
	 * error, verified against Tomcat 11.0.29 and covered by
	 * {@code ProxyExchangeUpstreamAbortIntegrationTests}. It still looks for an error
	 * page, so the dispatch a committed response cannot carry remains. Other containers
	 * have no equivalent and get the upstream failure, as they did before; the check is
	 * for Tomcat on the classpath rather than for the container in use, which at worst
	 * means another container is handed a failure it treats as any other.
	 * @param upstreamFailure the failure of the upstream response body
	 * @return the failure to throw
	 */
	private static IOException abortClientConnection(IOException upstreamFailure) {
		return CLOSE_NOW_PRESENT ? Tomcat.closeNow(upstreamFailure) : upstreamFailure;
	}

	private boolean isStreamingResponse(ClientHttpResponse clientResponse) {
		return isStreamingMediaType(properties.getStreamingMediaTypes(), clientResponse.getHeaders().getContentType());
	}

	private static boolean isStreamingMediaType(List<MediaType> streamingMediaTypes, @Nullable MediaType mediaType) {
		for (var streamingMediaType : streamingMediaTypes) {
			if (streamingMediaType.equalsTypeAndSubtype(mediaType)) {
				return true;
			}
		}
		return false;
	}

	private int copyResponseBodyWithFlushing(InputStream inputStream, OutputStream outputStream) throws IOException {
		int readBytes;
		var totalReadBytes = 0;
		var buffer = new byte[properties.getStreamingBufferSize()];

		while ((readBytes = inputStream.read(buffer)) != -1) {
			outputStream.write(buffer, 0, readBytes);
			outputStream.flush();
			if (totalReadBytes < Integer.MAX_VALUE) {
				try {
					totalReadBytes = Math.addExact(totalReadBytes, readBytes);
				}
				catch (ArithmeticException e) {
					totalReadBytes = Integer.MAX_VALUE;
				}
			}
		}

		outputStream.flush();

		return totalReadBytes;
	}

	/**
	 * Isolates the Tomcat reference, so that it is only loaded where Tomcat is on the
	 * classpath.
	 */
	private static final class Tomcat {

		private Tomcat() {
		}

		private static IOException closeNow(IOException cause) {
			return new CloseNowException(cause);
		}

	}

	/**
	 * The upstream response body, which marks its own failures so that the failures of
	 * the connection to the client, reported by the output stream of the copy, are not
	 * mistaken for them.
	 */
	private static final class UpstreamResponseBody extends FilterInputStream {

		private UpstreamResponseBody(InputStream inputStream) {
			super(inputStream);
		}

		@Override
		public int read() throws IOException {
			try {
				return super.read();
			}
			catch (IOException ex) {
				throw new UpstreamAbortedException(ex);
			}
		}

		@Override
		public int read(byte[] buffer, int offset, int length) throws IOException {
			try {
				return super.read(buffer, offset, length);
			}
			catch (IOException ex) {
				throw new UpstreamAbortedException(ex);
			}
		}

	}

	private static final class UpstreamAbortedException extends IOException {

		@Serial
		private static final long serialVersionUID = 1L;

		private UpstreamAbortedException(IOException cause) {
			super(cause);
		}

		@Override
		public IOException getCause() {
			return (IOException) super.getCause();
		}

	}

}
