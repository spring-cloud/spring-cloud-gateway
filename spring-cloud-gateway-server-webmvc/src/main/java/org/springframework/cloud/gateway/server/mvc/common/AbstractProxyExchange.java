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
import java.util.List;
import java.util.Objects;

import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.Nullable;

import org.springframework.cloud.gateway.server.mvc.config.GatewayMvcProperties;
import org.springframework.cloud.gateway.server.mvc.handler.ProxyExchange;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.util.StreamUtils;

/**
 * Common response body handling for servlet proxy exchanges.
 *
 * @author hjosugi
 */
public abstract class AbstractProxyExchange implements ProxyExchange {

	private final GatewayMvcProperties properties;

	protected AbstractProxyExchange(GatewayMvcProperties properties) {
		this.properties = properties;
	}

	/**
	 * Copy the upstream response body to the downstream response, then close the upstream
	 * response.
	 * <p>
	 * If reading a streaming response fails after the downstream response has been
	 * committed, the failure is rethrown as an {@link UpstreamResponseReadException} so
	 * that exception handlers can tell it apart from a disconnected client. Any other
	 * failure is rethrown unchanged.
	 * @param clientResponse the upstream response
	 * @param inputStream the response body, possibly replaced by a filter
	 * @param response the downstream response
	 * @throws UpstreamResponseReadException if reading a streaming response fails after
	 * the downstream response has been committed
	 * @throws IOException if any other I/O failure occurs
	 */
	protected void writeResponseBody(ClientHttpResponse clientResponse, InputStream inputStream,
			HttpServletResponse response) throws IOException {
		IOException failure = null;
		InputStream body = inputStream;

		try {
			if (isStreamingResponse(clientResponse)) {
				body = new StreamingInputStream(inputStream);
			}
			copyResponseBody(clientResponse, body, response.getOutputStream());
		}
		catch (IOException ex) {
			failure = ex;
			if (body instanceof StreamingInputStream stream && stream.readFailure == ex && response.isCommitted()) {
				throw new UpstreamResponseReadException(ex);
			}
			throw ex;
		}
		finally {
			closeResponse(clientResponse, inputStream, failure);
		}
	}

	protected int copyResponseBody(ClientHttpResponse clientResponse, InputStream inputStream,
			OutputStream outputStream) throws IOException {
		Objects.requireNonNull(clientResponse, "No ClientResponse specified");
		Objects.requireNonNull(inputStream, "No InputStream specified");
		Objects.requireNonNull(outputStream, "No OutputStream specified");

		int transferredBytes;

		if (isStreamingResponse(clientResponse)) {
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

	// Records a failed read of the upstream body so that writeResponseBody can tell it
	// apart from a failed write to the client. The exception is rethrown unchanged, so
	// subclasses that override copyResponseBody still see the original IOException.
	private static final class StreamingInputStream extends FilterInputStream {

		private @Nullable IOException readFailure;

		StreamingInputStream(InputStream inputStream) {
			super(inputStream);
		}

		@Override
		public int read(byte[] buffer) throws IOException {
			try {
				return this.in.read(buffer);
			}
			catch (IOException ex) {
				this.readFailure = ex;
				throw ex;
			}
		}

	}

}
