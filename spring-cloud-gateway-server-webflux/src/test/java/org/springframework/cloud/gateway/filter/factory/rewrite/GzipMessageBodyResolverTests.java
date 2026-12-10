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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.Test;

import org.springframework.core.io.buffer.DataBufferLimitException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GzipMessageBodyResolverTests {

	@Test
	void decodesBodyWithinLimit() throws IOException {
		byte[] plain = "hello gzip".getBytes(StandardCharsets.UTF_8);

		byte[] decoded = new GzipMessageBodyResolver(1024).decode(gzip(plain));

		assertThat(decoded).isEqualTo(plain);
	}

	@Test
	void decodesBodyExactlyAtLimit() throws IOException {
		byte[] plain = new byte[20_000];

		byte[] decoded = new GzipMessageBodyResolver(plain.length).decode(gzip(plain));

		assertThat(decoded).hasSize(plain.length);
	}

	@Test
	void rejectsBodyOneByteOverLimit() throws IOException {
		byte[] plain = new byte[20_001];

		assertThatThrownBy(() -> new GzipMessageBodyResolver(20_000).decode(gzip(plain)))
			.isInstanceOf(DataBufferLimitException.class);
	}

	@Test
	void rejectsHighlyCompressedBodyThatExpandsPastLimit() throws IOException {
		byte[] compressed = gzip(new byte[4 * 1024 * 1024]);
		assertThat(compressed.length).isLessThan(8 * 1024);

		assertThatThrownBy(() -> new GzipMessageBodyResolver(1024).decode(compressed))
			.isInstanceOf(DataBufferLimitException.class);
	}

	@Test
	void rejectsWhileDecompressingNotAfterwards() throws IOException {
		// the trailer is missing, so inflating the whole stream fails with a different
		// error than the limit; only a decode that stops at the limit never reaches it
		byte[] truncated = withoutTrailer(gzip(new byte[64 * 1024]));

		assertThatThrownBy(() -> new GzipMessageBodyResolver(-1).decode(truncated))
			.isInstanceOf(IllegalStateException.class)
			.hasCauseInstanceOf(IOException.class);
		assertThatThrownBy(() -> new GzipMessageBodyResolver(1024).decode(truncated))
			.isInstanceOf(DataBufferLimitException.class);
	}

	@Test
	void defaultLimitIsCodecDefault() throws IOException {
		GzipMessageBodyResolver resolver = new GzipMessageBodyResolver();

		assertThat(resolver.decode(gzip(new byte[GzipMessageBodyResolver.DEFAULT_MAX_DECODED_SIZE])))
			.hasSize(256 * 1024);
		assertThatThrownBy(() -> resolver.decode(gzip(new byte[GzipMessageBodyResolver.DEFAULT_MAX_DECODED_SIZE + 1])))
			.isInstanceOf(DataBufferLimitException.class);
	}

	@Test
	void negativeLimitMeansUnlimited() throws IOException {
		byte[] plain = new byte[1024 * 1024];

		assertThat(new GzipMessageBodyResolver(-1).decode(gzip(plain))).hasSize(plain.length);
	}

	@Test
	void invalidGzipStillFailsWithIllegalState() {
		assertThatThrownBy(() -> new GzipMessageBodyResolver(1024).decode("not gzip".getBytes(StandardCharsets.UTF_8)))
			.isInstanceOf(IllegalStateException.class);
	}

	/** Drops the 8 byte gzip trailer (CRC-32 and size). */
	static byte[] withoutTrailer(byte[] gzip) {
		return Arrays.copyOf(gzip, gzip.length - 8);
	}

	private static byte[] gzip(byte[] plain) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
			gzip.write(plain);
		}
		return out.toByteArray();
	}

}
