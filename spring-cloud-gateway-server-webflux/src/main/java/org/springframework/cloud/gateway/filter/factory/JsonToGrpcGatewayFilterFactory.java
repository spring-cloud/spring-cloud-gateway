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
import java.io.InputStream;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import javax.net.ssl.SSLException;

import com.google.protobuf.DescriptorProtos;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.Descriptors;
import com.google.protobuf.Descriptors.DescriptorValidationException;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.ProtocolStringList;
import com.google.protobuf.util.JsonFormat;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ManagedChannel;
import io.grpc.MethodDescriptor;
import io.grpc.netty.NettyChannelBuilder;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.ClientCalls;
import io.netty.buffer.PooledByteBufAllocator;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jspecify.annotations.Nullable;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.cloud.gateway.config.GrpcSslConfigurer;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.NettyWriteResponseFilter;
import org.springframework.cloud.gateway.filter.OrderedGatewayFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.PathUtils;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.ResolvableType;
import org.springframework.core.env.Environment;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.NettyDataBufferFactory;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.core.log.LogMessage;
import org.springframework.http.codec.json.JacksonJsonDecoder;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.web.server.ServerWebExchange;

import static org.springframework.cloud.gateway.config.GatewayProperties.PREFIX;
import static org.springframework.cloud.gateway.support.GatewayToStringStyler.filterToStringCreator;

/**
 * This filter takes a JSON payload, transform it into a protobuf object, send it to a
 * given gRPC channel, and transform the response back to JSON.
 *
 * Making it transparent for the consumer that the service under the gateway is a gRPC
 * one.
 *
 * @author Alberto C. Ríos
 */
public class JsonToGrpcGatewayFilterFactory extends AbstractGatewayFilterFactory<JsonToGrpcGatewayFilterFactory.Config>
		implements EnvironmentAware, DisposableBean {

	private static Log log = LogFactory.getLog(JsonToGrpcGatewayFilterFactory.class);

	/**
	 * The default list of valid proto descriptor prefixes.
	 */
	public static final List<String> DEFAULT_VALID_PREFIXES = List.of(ResourcePatternResolver.CLASSPATH_URL_PREFIX,
			ResourcePatternResolver.CLASSPATH_ALL_URL_PREFIX);

	/**
	 * The configuration key for valid proto descriptor prefixes.
	 */
	public static final String VALID_PROTO_DESCRIPTOR_PREFIXES_KEY = PREFIX
			+ ".json-to-grpc.valid-proto-descriptor-prefixes";

	private final GrpcSslConfigurer grpcSslConfigurer;

	private final ResourceLoader resourceLoader;

	private final ConcurrentHashMap<String, ChannelHolder> channels = new ConcurrentHashMap<>();

	@SuppressWarnings("NullAway")
	private Environment environment = null;

	public JsonToGrpcGatewayFilterFactory(GrpcSslConfigurer grpcSslConfigurer, ResourceLoader resourceLoader) {
		super(Config.class);
		this.grpcSslConfigurer = grpcSslConfigurer;
		this.resourceLoader = resourceLoader;
	}

	@Override
	public void setEnvironment(Environment environment) {
		this.environment = environment;
	}

	@Override
	public void destroy() {
		channels.values().forEach(ChannelHolder::shutdown);
		channels.clear();
	}

	/**
	 * Returns the channel cached for the route, creating it if absent. If the route's
	 * target host/port changed (e.g. after a route refresh), the old channel is replaced
	 * and shut down.
	 */
	private ManagedChannel getManagedChannel(Route route) {
		URI uri = route.getUri();
		String host = uri.getHost();
		int port = uri.getPort();
		ChannelHolder holder = channels.compute(route.getId(), (id, existing) -> {
			if (existing != null && existing.host().equals(host) && existing.port() == port) {
				return existing;
			}
			if (existing != null) {
				// graceful: lets in-flight calls on the old channel complete
				existing.channel().shutdown();
			}
			return new ChannelHolder(host, port, createManagedChannel(host, port));
		});
		return holder.channel();
	}

	private ManagedChannel createManagedChannel(String host, int port) {
		NettyChannelBuilder nettyChannelBuilder = NettyChannelBuilder.forAddress(host, port);
		try {
			return grpcSslConfigurer.configureSsl(nettyChannelBuilder);
		}
		catch (SSLException e) {
			throw new RuntimeException(e);
		}
	}

	@Override
	public List<String> shortcutFieldOrder() {
		return Arrays.asList("service", "method", "protoDescriptor");
	}

	@Override
	@SuppressWarnings("unchecked")
	public GatewayFilter apply(Config config) {
		List<String> validPrefixes = environment.getProperty(VALID_PROTO_DESCRIPTOR_PREFIXES_KEY, List.class,
				DEFAULT_VALID_PREFIXES);
		if (config.getProtoDescriptor() != null) {
			if (PathUtils.isInvalidResourceLocation(config.getProtoDescriptor())) {
				throw new IllegalArgumentException(
						String.format("Invalid proto-descriptor prefix: %s", config.getProtoDescriptor()));
			}
			List<Resource> validResources = validPrefixes.stream().map(resourceLoader::getResource).toList();
			Resource descriptorFile = resourceLoader.getResource(config.getProtoDescriptor());
			if (validResources.stream().noneMatch(resource -> {
				try {
					return PathUtils.checkResource(descriptorFile, resource, validResources);
				}
				catch (IOException e) {
					// if it fails, it is not valid
					log.debug(LogMessage.format("ProtoDescriptor is not valid %s for resource %s", descriptorFile,
							resource), e);
					return false;
				}
			})) {
				throw new IllegalArgumentException(
						String.format("Invalid proto-descriptor prefix: %s", config.getProtoDescriptor()));
			}
		}

		GatewayFilter filter = new GatewayFilter() {
			@Override
			public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
				GRPCResponseDecorator modifiedResponse = new GRPCResponseDecorator(exchange, config);

				ServerWebExchangeUtils.setAlreadyRouted(exchange);
				return modifiedResponse.writeWith(exchange.getRequest().getBody())
					.then(chain.filter(exchange.mutate().response(modifiedResponse).build()));
			}

			@Override
			public String toString() {
				return filterToStringCreator(JsonToGrpcGatewayFilterFactory.this).toString();
			}
		};

		int order = NettyWriteResponseFilter.WRITE_RESPONSE_FILTER_ORDER - 1;
		return new OrderedGatewayFilter(filter, order);
	}

	public static class Config {

		private @Nullable String protoDescriptor;

		private @Nullable String service;

		private @Nullable String method;

		public @Nullable String getProtoDescriptor() {
			return protoDescriptor;
		}

		public Config setProtoDescriptor(String protoDescriptor) {
			this.protoDescriptor = protoDescriptor;
			return this;
		}

		public @Nullable String getService() {
			return service;
		}

		public Config setService(String service) {
			this.service = service;
			return this;
		}

		public @Nullable String getMethod() {
			return method;
		}

		public Config setMethod(String method) {
			this.method = method;
			return this;
		}

	}

	class GRPCResponseDecorator extends ServerHttpResponseDecorator {

		private final ServerWebExchange exchange;

		private final Descriptors.Descriptor descriptor;

		private final ObjectReader objectReader;

		private final ClientCall<DynamicMessage, DynamicMessage> clientCall;

		private final ObjectNode objectNode;

		GRPCResponseDecorator(ServerWebExchange exchange, Config config) {
			super(exchange.getResponse());
			this.exchange = exchange;
			try {
				Descriptors.MethodDescriptor methodDescriptor = getMethodDescriptor(config);
				Descriptors.ServiceDescriptor serviceDescriptor = methodDescriptor.getService();
				Descriptors.Descriptor outputType = methodDescriptor.getOutputType();
				this.descriptor = methodDescriptor.getInputType();

				clientCall = createClientCallForType(config, serviceDescriptor, outputType);

				ObjectMapper objectMapper = JsonMapper.builder()
					.configure(SerializationFeature.FAIL_ON_EMPTY_BEANS, false)
					.build();
				objectReader = objectMapper.readerFor(JsonNode.class);
				objectNode = objectMapper.createObjectNode();

			}
			catch (IOException | Descriptors.DescriptorValidationException e) {
				throw new RuntimeException(e);
			}
		}

		@Override
		public Mono<Void> writeWith(Publisher<? extends DataBuffer> body) {
			exchange.getResponse().getHeaders().set("Content-Type", "application/json");

			return getDelegate().writeWith(deserializeJSONRequest().map(callGRPCServer())
				.map(serialiseGRPCResponse())
				.map(wrapGRPCResponse())
				.cast(DataBuffer.class)
				.last());
		}

		private ClientCall<DynamicMessage, DynamicMessage> createClientCallForType(Config config,
				Descriptors.ServiceDescriptor serviceDescriptor, Descriptors.Descriptor outputType) {
			MethodDescriptor.Marshaller<DynamicMessage> marshaller = ProtoUtils
				.marshaller(DynamicMessage.newBuilder(outputType).build());
			MethodDescriptor<DynamicMessage, DynamicMessage> methodDescriptor = MethodDescriptor
				.<DynamicMessage, DynamicMessage>newBuilder()
				.setType(MethodDescriptor.MethodType.UNKNOWN)
				.setFullMethodName(
						MethodDescriptor.generateFullMethodName(serviceDescriptor.getFullName(), config.getMethod()))
				.setRequestMarshaller(marshaller)
				.setResponseMarshaller(marshaller)
				.build();
			Channel channel = getManagedChannel();
			return channel.newCall(methodDescriptor, CallOptions.DEFAULT);
		}

		private Descriptors.MethodDescriptor getMethodDescriptor(Config config)
				throws IOException, Descriptors.DescriptorValidationException {
			Objects.requireNonNull(config.getProtoDescriptor(), "Proto Descriptor must not be null");
			Resource descriptorFile = resourceLoader.getResource(config.getProtoDescriptor());
			FileDescriptorSet fileDescriptorSet;
			try (InputStream inputStream = descriptorFile.getInputStream()) {
				fileDescriptorSet = FileDescriptorSet.parseFrom(inputStream);
			}
			DescriptorProtos.FileDescriptorProto fileProto = fileDescriptorSet.getFile(0);
			Descriptors.FileDescriptor fileDescriptor = Descriptors.FileDescriptor.buildFrom(fileProto,
					dependencies(fileDescriptorSet, fileProto.getDependencyList()));

			Descriptors.ServiceDescriptor serviceDescriptor = fileDescriptor.findServiceByName(config.getService());
			if (serviceDescriptor == null) {
				throw new NoSuchElementException("No Service found");
			}

			List<Descriptors.MethodDescriptor> methods = serviceDescriptor.getMethods();

			return methods.stream()
				.filter(method -> method.getName().equals(config.getMethod()))
				.findFirst()
				.orElseThrow(() -> new NoSuchElementException("No Method found"));
		}

		private FileDescriptor[] dependencies(FileDescriptorSet input, ProtocolStringList list) {
			FileDescriptor[] deps = new FileDescriptor[list.size()];
			for (int i = 0; i < list.size(); i++) {
				String name = list.get(i);
				FileDescriptorProto file = findFileByName(input, name);
				if (file == null) {
					throw new IllegalStateException("Missing dependency: " + name);
				}
				try {
					deps[i] = FileDescriptor.buildFrom(file, dependencies(input, file.getDependencyList()));
				}
				catch (DescriptorValidationException e) {
					throw new IllegalStateException("Invalid descriptor: " + file.getName(), e);
				}
			}
			return deps;
		}

		private @Nullable FileDescriptorProto findFileByName(FileDescriptorSet input, String name) {
			for (FileDescriptorProto file : input.getFileList()) {
				if (file.getName().equals(name)) {
					return file;
				}
			}
			return null;
		}

		private ManagedChannel getManagedChannel() {
			Route route = (Route) exchange.getAttributes().get(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
			return JsonToGrpcGatewayFilterFactory.this
				.getManagedChannel(Objects.requireNonNull(route, "Route not found in exchange attributes"));
		}

		private Function<JsonNode, DynamicMessage> callGRPCServer() {
			return jsonRequest -> {
				try {
					DynamicMessage.Builder builder = DynamicMessage.newBuilder(descriptor);
					JsonFormat.parser().merge(jsonRequest.toString(), builder);
					return ClientCalls.blockingUnaryCall(clientCall, builder.build());
				}
				catch (IOException e) {
					throw new RuntimeException(e);
				}
			};
		}

		private Function<DynamicMessage, Object> serialiseGRPCResponse() {
			return gRPCResponse -> {
				try {
					return objectReader
						.readValue(JsonFormat.printer().omittingInsignificantWhitespace().print(gRPCResponse));
				}
				catch (IOException e) {
					throw new RuntimeException(e);
				}
			};
		}

		private Flux<JsonNode> deserializeJSONRequest() {
			return exchange.getRequest().getBody().mapNotNull(dataBufferBody -> {
				if (dataBufferBody.capacity() == 0) {
					return objectNode;
				}
				ResolvableType targetType = ResolvableType.forType(JsonNode.class);
				return new JacksonJsonDecoder().decode(dataBufferBody, targetType, null, null);
			}).cast(JsonNode.class);
		}

		private Function<Object, DataBuffer> wrapGRPCResponse() {
			return jsonResponse -> new NettyDataBufferFactory(new PooledByteBufAllocator())
				.wrap(Objects.requireNonNull(new ObjectMapper().writeValueAsBytes(jsonResponse)));
		}

	}

	private record ChannelHolder(String host, int port, ManagedChannel channel) {

		void shutdown() {
			channel.shutdown();
			try {
				if (!channel.awaitTermination(5, TimeUnit.SECONDS)) {
					channel.shutdownNow();
				}
			}
			catch (InterruptedException e) {
				channel.shutdownNow();
				Thread.currentThread().interrupt();
			}
		}
	}

}
