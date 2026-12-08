/*
 * Copyright © 2012 Broadcom Inc. and/or its subsidiaries. All Rights Reserved.
 * Copyright 2012-present the original author or authors.
 */

package org.springframework.cloud.gateway.server.mvc;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.server.mvc.test.PermitAllSecurityConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(classes = RedirectToShortcutBindingTests.TestApplication.class,
		webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = { "spring.cloud.gateway.server.webmvc.routes[0].id=redirect-shortcut",
				"spring.cloud.gateway.server.webmvc.routes[0].uri=no://op",
				"spring.cloud.gateway.server.webmvc.routes[0].predicates[0]=Path=/redirect/**",
				"spring.cloud.gateway.server.webmvc.routes[0].filters[0]=RedirectTo=302,https://example.org/,true,true" })
class RedirectToShortcutBindingTests {

	@Autowired
	private TestRestTemplate restTemplate;

	@Test
	void redirectToBindsAllShortcutArguments() {
		ResponseEntity<Void> response = restTemplate.getForEntity("/redirect/test?foo=bar", Void.class);

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FOUND);
		assertThat(response.getHeaders().getFirst(HttpHeaders.LOCATION))
			.isEqualTo("https://example.org/redirect/test?foo=bar");
	}

	@SpringBootConfiguration
	@EnableAutoConfiguration
	@Import(PermitAllSecurityConfiguration.class)
	static class TestApplication {

	}

}
