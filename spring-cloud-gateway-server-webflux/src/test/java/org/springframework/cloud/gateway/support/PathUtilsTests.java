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

package org.springframework.cloud.gateway.support;

import java.io.IOException;
import java.net.URI;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.core.io.UrlResource;

import static org.assertj.core.api.Assertions.assertThat;

class PathUtilsTests {

	@ParameterizedTest
	@ValueSource(strings = { "classpath:../secret.pb", "classpath:..\\secret.pb", "classpath:proto/../secret.pb",
			"classpath:proto/..", "classpath:..", "classpath:WEB-INF/secret.pb", "classpath:META-INF/secret.pb",
			"classpath:%2e%2e%2fsecret.pb", "classpath:%252e%252e%252fsecret.pb",
			"classpath:%25252e%25252e%25252fsecret.pb", "classpath:proto/%2e%2e/secret.pb",
			"classpath:proto/%252e%252e/secret.pb", "classpath:proto/%2e%2e%5csecret.pb",
			"classpath:proto/%252e%252e%255csecret.pb", "classpath:%57EB-INF/secret.pb",
			"classpath:%254dETA-INF/secret.pb", "classpath:proto/secret%.pb", "classpath:proto/secret%2.pb",
			"classpath:proto/secret%GG.pb", "file:proto/../secret.pb", "file:/proto/../secret.pb",
			"file:/proto/%2e%2e/secret.pb", "https://example.org/proto/../secret.pb",
			"jar:file:/app.jar!/proto/../secret.pb", "classpath:proto#name/../secret.pb",
			"classpath:/proto?name/../secret.pb", "proto#name/../secret.pb", "proto?name/../secret.pb" })
	void rejectsInvalidResourceLocations(String location) {
		assertThat(PathUtils.isInvalidResourceLocation(location)).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = { "classpath:proto/hello.pb", "classpath:proto/hello..pb", "proto/hello.pb",
			"file:proto/hello.pb", "file:/proto/hello.pb", "file:/proto/hello%20world.pb", "file:/proto/hello+world.pb",
			"https://example.org/proto/hello.pb", "https://example.org/proto/hello%20world.pb",
			"jar:file:/app.jar!/proto/hello.pb", "classpath:proto/hello#world.pb", "classpath:proto/hello?world.pb" })
	void acceptsValidResourceLocations(String location) {
		assertThat(PathUtils.isInvalidResourceLocation(location)).isFalse();
	}

	@ParameterizedTest
	@ValueSource(strings = { "../secret.pb", "..\\secret.pb", "proto/../secret.pb", "proto\\..\\secret.pb", "..",
			"proto/.." })
	void rejectsParentDirectorySegmentsBeforeCleaningPaths(String path) {
		assertThat(PathUtils.isInvalidPath(path)).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = { "../secret.pb", "..\\secret.pb", "..", "WEB-INF/secret.pb", "META-INF/secret.pb",
			"%2e%2e%2fsecret.pb", "%252e%252e%252fsecret.pb", "%25252e%25252e%25252fsecret.pb", "secret%.pb" })
	void rejectsInvalidClasspathResourcesIncludingExactMatches(String path) throws IOException {
		Resource resource = new ClassPathResource(path);
		Resource root = new ClassPathResource("");
		assertThat(PathUtils.checkResource(resource, root, List.of(root))).isFalse();
		assertThat(PathUtils.checkResource(resource, resource, List.of(resource))).isFalse();
	}

	@Test
	void checksClasspathDirectoryBoundaries() throws IOException {
		Resource location = new ClassPathResource("proto");
		assertThat(PathUtils.checkResource(new ClassPathResource("proto/hello.pb"), location, null)).isTrue();
		assertThat(PathUtils.checkResource(new ClassPathResource("proto/../secret.pb"), location, null)).isFalse();
		assertThat(PathUtils.checkResource(new ClassPathResource("proto-other/hello.pb"), location, null)).isFalse();
	}

	@ParameterizedTest
	@ValueSource(strings = { "file:/proto/../secret.pb", "file:/proto/%2e%2e/secret.pb",
			"file:/proto/%252e%252e/secret.pb", "file:/proto/%2e%2e%5csecret.pb" })
	void rejectsUnnormalizedUrlResourcesIncludingExactMatches(String location) throws IOException {
		Resource resource = new UrlResource(URI.create(location));
		Resource root = new UrlResource(URI.create("file:/proto/"));
		assertThat(PathUtils.checkResource(resource, root, List.of(root))).isFalse();
		assertThat(PathUtils.checkResource(resource, resource, List.of(resource))).isFalse();
	}

	@Test
	void acceptsConfiguredFileDirectoryAndEncodedFilenames() throws IOException {
		DefaultResourceLoader loader = new DefaultResourceLoader();
		Resource location = loader.getResource("file:/proto/");
		assertThat(PathUtils.checkResource(loader.getResource("file:/proto/hello.pb"), location, null)).isTrue();
		assertThat(PathUtils.checkResource(loader.getResource("file:/proto/hello%20world.pb"), location, null))
			.isTrue();
		assertThat(PathUtils.checkResource(loader.getResource("file:/proto/hello+world.pb"), location, null)).isTrue();
		assertThat(PathUtils.checkResource(loader.getResource("file:/proto-other/hello.pb"), location, null)).isFalse();
	}

	@ParameterizedTest
	@ValueSource(strings = { "https://other.example/proto/hello.pb", "http://example.org/proto/hello.pb",
			"https://example.org:8443/proto/hello.pb", "https://example.org/proto-other/hello.pb",
			"https://example.org/outside/hello.pb?path=/../../proto/hello.pb" })
	void rejectsUrlsOutsideConfiguredOriginAndDirectory(String location) throws IOException {
		Resource root = new UrlResource(URI.create("https://example.org/proto/"));
		assertThat(PathUtils.checkResource(new UrlResource(URI.create(location)), root, null)).isFalse();
	}

	@Test
	void acceptsConfiguredUrlOriginAndDirectory() throws IOException {
		Resource root = new UrlResource(URI.create("https://example.org/proto/"));
		Resource resource = new UrlResource(URI.create("https://example.org/proto/hello%20world.pb"));
		assertThat(PathUtils.checkResource(resource, root, null)).isTrue();
	}

	@Test
	void checksOtherAllowedLocations() throws IOException {
		Resource resource = new ClassPathResource("second/hello.pb");
		Resource first = new ClassPathResource("first/");
		Resource second = new ClassPathResource("second/");
		assertThat(PathUtils.checkResource(resource, first, List.of(first, second))).isTrue();
	}

}
