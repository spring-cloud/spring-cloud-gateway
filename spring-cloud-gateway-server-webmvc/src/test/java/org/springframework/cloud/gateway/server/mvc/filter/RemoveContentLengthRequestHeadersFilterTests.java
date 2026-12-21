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

package org.springframework.cloud.gateway.server.mvc.filter;

import java.util.Collections;

import org.junit.jupiter.api.Test;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.web.servlet.function.ServerRequest;

import static org.assertj.core.api.Assertions.assertThat;

public class RemoveContentLengthRequestHeadersFilterTests {

	@Test
	public void keepsContentLengthOfCopiedBody() {
		MockHttpServletRequest servletRequest = MockMvcRequestBuilders.put("http://localhost/file")
			.contentType(MediaType.APPLICATION_OCTET_STREAM)
			.content("abcdef")
			.buildRequest(null);

		assertThat(testFilter(servletRequest).getContentLength()).isEqualTo(6);
	}

	@Test
	public void removesContentLengthOfFormPost() {
		MockHttpServletRequest servletRequest = MockMvcRequestBuilders.post("http://localhost/form")
			.contentType(MediaType.APPLICATION_FORM_URLENCODED)
			.content("a=b!")
			.buildRequest(null);

		assertThat(testFilter(servletRequest).headerNames()).doesNotContain(HttpHeaders.CONTENT_LENGTH);
	}

	private HttpHeaders testFilter(MockHttpServletRequest servletRequest) {
		ServerRequest request = ServerRequest.create(servletRequest, Collections.emptyList());
		return new RemoveContentLengthRequestHeadersFilter().apply(request.headers().asHttpHeaders(), request);
	}

}
