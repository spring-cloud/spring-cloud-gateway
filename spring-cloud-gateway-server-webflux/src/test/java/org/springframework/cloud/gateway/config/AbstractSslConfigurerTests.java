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

package org.springframework.cloud.gateway.config;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URL;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.ResourceUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * Tests for the lifecycle of streams used to load SSL material.
 *
 * @author jiangyuan
 */
class AbstractSslConfigurerTests {

	private final HttpClientProperties.Ssl ssl = new HttpClientProperties.Ssl();

	private final HttpClientSslConfigurer configurer = new HttpClientSslConfigurer(this.ssl, new ServerProperties(),
			new DefaultSslBundleRegistry());

	@Test
	void closesTrustedCertificateStream() throws IOException {
		this.ssl.setTrustedX509Certificates(List.of("classpath:single-cert.pem"));
		try (MockedStatic<ResourceUtils> resources = mockStatic(ResourceUtils.class)) {
			CloseTrackingInputStream stream = mockResourceStream(resources, "single-cert.pem");
			assertThat(this.configurer.getTrustedX509CertificatesForTrustManager()).hasSize(1);
			assertThat(stream.closed).as("trusted certificate stream closed").isTrue();
		}
	}

	@Test
	void closesKeyStoreStream() throws Exception {
		this.ssl.setKeyStore("classpath:scg-keystore.p12");
		this.ssl.setKeyStoreType("PKCS12");
		this.ssl.setKeyStorePassword("scg1234");
		try (MockedStatic<ResourceUtils> resources = mockStatic(ResourceUtils.class)) {
			CloseTrackingInputStream stream = mockResourceStream(resources, "scg-keystore.p12");
			assertThat(this.configurer.createKeyStore().size()).isEqualTo(1);
			assertThat(stream.closed).as("key store stream closed").isTrue();
		}
	}

	private static CloseTrackingInputStream mockResourceStream(MockedStatic<ResourceUtils> resources, String fileName)
			throws IOException {
		CloseTrackingInputStream stream = new CloseTrackingInputStream(
				new ClassPathResource(fileName).getContentAsByteArray());
		URL url = mock(URL.class);
		when(url.openStream()).thenReturn(stream);
		resources.when(() -> ResourceUtils.getURL("classpath:" + fileName)).thenReturn(url);
		return stream;
	}

	private static class CloseTrackingInputStream extends ByteArrayInputStream {

		private boolean closed;

		CloseTrackingInputStream(byte[] bytes) {
			super(bytes);
		}

		@Override
		public void close() {
			this.closed = true;
		}

	}

}
