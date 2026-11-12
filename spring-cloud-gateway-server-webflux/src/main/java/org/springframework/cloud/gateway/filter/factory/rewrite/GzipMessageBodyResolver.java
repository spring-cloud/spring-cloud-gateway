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

package org.springframework.cloud.gateway.filter.factory.rewrite;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.util.FileCopyUtils;

public class GzipMessageBodyResolver implements MessageBodyDecoder, MessageBodyEncoder {

	/**
	 * Default limit on the decoded size, the same as the default {@code maxInMemorySize}
	 * of Spring's codecs.
	 */
	public static final int DEFAULT_MAX_DECODED_SIZE = 256 * 1024;

	private static final int BUFFER_SIZE = 8192;

	private final int maxDecodedSize;

	public GzipMessageBodyResolver() {
		this(DEFAULT_MAX_DECODED_SIZE);
	}

	/**
	 * Creates a resolver that refuses to decode more than the given number of bytes.
	 * @param maxDecodedSize the limit on the decoded size in bytes, or a negative value
	 * for no limit
	 */
	public GzipMessageBodyResolver(int maxDecodedSize) {
		this.maxDecodedSize = maxDecodedSize;
	}

	@Override
	public String encodingType() {
		return "gzip";
	}

	/**
	 * Decodes the gzip body.
	 * @throws DataBufferLimitException if the decoded body exceeds the configured limit
	 */
	@Override
	public byte[] decode(byte[] encoded) {
		try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(encoded))) {
			ByteArrayOutputStream decoded = new ByteArrayOutputStream(Math.min(encoded.length * 2, BUFFER_SIZE * 4));
			byte[] buffer = new byte[BUFFER_SIZE];
			int read;
			while ((read = gis.read(buffer)) != -1) {
				// check before copying so that the decoded size never exceeds the limit
				if (this.maxDecodedSize >= 0 && decoded.size() + read > this.maxDecodedSize) {
					throw new DataBufferLimitException(
							"Exceeded limit on max bytes to buffer : " + this.maxDecodedSize);
				}
				decoded.write(buffer, 0, read);
			}
			return decoded.toByteArray();
		}
		catch (IOException e) {
			throw new IllegalStateException("couldn't decode body from gzip", e);
		}
	}

	@Override
	public byte[] encode(DataBuffer original) {
		try {
			ByteArrayOutputStream bis = new ByteArrayOutputStream();
			GZIPOutputStream gos = new GZIPOutputStream(bis);
			FileCopyUtils.copy(original.asInputStream(), gos);
			return bis.toByteArray();
		}
		catch (IOException e) {
			throw new IllegalStateException("couldn't encode body to gzip", e);
		}
	}

}
