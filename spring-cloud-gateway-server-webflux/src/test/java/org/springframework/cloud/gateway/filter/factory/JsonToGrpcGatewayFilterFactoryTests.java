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

package org.springframework.cloud.gateway.filter.factory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.cloud.gateway.config.GrpcSslConfigurer;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.ResourceLoader;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.cloud.gateway.filter.factory.JsonToGrpcGatewayFilterFactory.VALID_PROTO_DESCRIPTOR_PREFIXES_KEY;

class JsonToGrpcGatewayFilterFactoryTests {

	@ParameterizedTest
	@ValueSource(strings = { "classpath:../secret.pb", "classpath:..\\secret.pb", "classpath:proto/../secret.pb",
			"classpath:WEB-INF/secret.pb", "classpath:META-INF/secret.pb", "classpath:%2e%2e%2fsecret.pb",
			"classpath:%252e%252e%252fsecret.pb", "classpath:%25252e%25252e%25252fsecret.pb",
			"classpath:proto/%2e%2e%5csecret.pb", "classpath:proto/%252e%252e%255csecret.pb",
			"classpath:proto/secret%GG.pb", "file:src/main/proto/../hiddenproto/hello.pb",
			"file:src/main/proto/%2e%2e/hiddenproto/hello.pb", "file:src/main/proto/%252e%252e/hiddenproto/hello.pb",
			"classpath:proto#name/../secret.pb", "classpath:/proto?name/../secret.pb" })
	void rejectsInvalidDescriptorsBeforeResolvingResources(String descriptor) {
		ResourceLoader loader = mock(ResourceLoader.class);
		MockEnvironment environment = new MockEnvironment().withProperty(VALID_PROTO_DESCRIPTOR_PREFIXES_KEY,
				"classpath:,classpath*:,file:src/main/proto");
		JsonToGrpcGatewayFilterFactory factory = factory(loader, environment);

		assertThatIllegalArgumentException().isThrownBy(() -> factory.apply(config(descriptor)))
			.withMessage("Invalid proto-descriptor prefix: %s", descriptor);
		verifyNoInteractions(loader);
	}

	@ParameterizedTest
	@ValueSource(strings = { "file:/proto/hello.pb", "https://example.org/proto/hello.pb" })
	void rejectsNonClasspathDescriptorsByDefault(String descriptor) {
		JsonToGrpcGatewayFilterFactory factory = factory(new DefaultResourceLoader(), new MockEnvironment());
		assertThatIllegalArgumentException().isThrownBy(() -> factory.apply(config(descriptor)))
			.withMessage("Invalid proto-descriptor prefix: %s", descriptor);
	}

	@Test
	void acceptsClasspathDescriptorsByDefault() {
		JsonToGrpcGatewayFilterFactory factory = factory(new DefaultResourceLoader(), new MockEnvironment());
		assertThat(factory.apply(config("classpath:proto/hello.pb"))).isNotNull();
	}

	@Test
	void acceptsExplicitlyConfiguredFileDirectory(@TempDir Path directory) throws IOException {
		Path allowed = Files.createDirectory(directory.resolve("proto"));
		Path descriptor = Files.writeString(allowed.resolve("hello world.pb"), "descriptor fixture");
		DefaultResourceLoader loader = new DefaultResourceLoader();
		JsonToGrpcGatewayFilterFactory factory = factory(loader,
				new MockEnvironment().withProperty(VALID_PROTO_DESCRIPTOR_PREFIXES_KEY, allowed.toUri().toString()));

		assertThat(factory.apply(config(descriptor.toUri().toString()))).isNotNull();
		assertThat(loader.getResource(descriptor.toUri().toString()).getContentAsByteArray())
			.isEqualTo(Files.readAllBytes(descriptor));
	}

	@Test
	void rejectsSiblingOfExplicitlyConfiguredFileDirectory(@TempDir Path directory) throws IOException {
		Path allowed = Files.createDirectory(directory.resolve("proto"));
		Path sibling = Files.createDirectory(directory.resolve("proto-other"));
		Path descriptor = Files.writeString(sibling.resolve("hello.pb"), "outside fixture");
		JsonToGrpcGatewayFilterFactory factory = factory(new DefaultResourceLoader(),
				new MockEnvironment().withProperty(VALID_PROTO_DESCRIPTOR_PREFIXES_KEY, allowed.toUri().toString()));

		assertThatIllegalArgumentException().isThrownBy(() -> factory.apply(config(descriptor.toUri().toString())));
	}

	@Test
	void rejectsTraversalToExistingFile(@TempDir Path directory) throws IOException {
		Path allowed = Files.createDirectory(directory.resolve("proto"));
		Files.writeString(directory.resolve("outside.pb"), "outside fixture");
		JsonToGrpcGatewayFilterFactory factory = factory(new DefaultResourceLoader(),
				new MockEnvironment().withProperty(VALID_PROTO_DESCRIPTOR_PREFIXES_KEY, allowed.toUri().toString()));

		assertThatIllegalArgumentException().isThrownBy(() -> factory.apply(config(allowed.toUri() + "../outside.pb")));
	}

	private JsonToGrpcGatewayFilterFactory factory(ResourceLoader loader, MockEnvironment environment) {
		JsonToGrpcGatewayFilterFactory factory = new JsonToGrpcGatewayFilterFactory(mock(GrpcSslConfigurer.class),
				loader);
		factory.setEnvironment(environment);
		return factory;
	}

	private JsonToGrpcGatewayFilterFactory.Config config(String descriptor) {
		return new JsonToGrpcGatewayFilterFactory.Config().setProtoDescriptor(descriptor)
			.setService("HelloService")
			.setMethod("hello");
	}

}
