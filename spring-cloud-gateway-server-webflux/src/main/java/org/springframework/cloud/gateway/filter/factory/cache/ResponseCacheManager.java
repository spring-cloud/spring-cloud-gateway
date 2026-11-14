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

package org.springframework.cloud.gateway.filter.factory.cache;

import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import org.springframework.cache.Cache;
import org.springframework.cloud.gateway.filter.factory.cache.LocalResponseCacheProperties.NoCacheStrategy;
import org.springframework.cloud.gateway.filter.factory.cache.LocalResponseCacheProperties.RequestOptions;
import org.springframework.cloud.gateway.filter.factory.cache.keygenerator.CacheKeyGenerator;
import org.springframework.cloud.gateway.filter.factory.cache.postprocessor.AfterCacheExchangeMutator;
import org.springframework.cloud.gateway.filter.factory.cache.postprocessor.RemoveHeadersAfterCacheExchangeMutator;
import org.springframework.cloud.gateway.filter.factory.cache.postprocessor.SetCacheDirectivesByMaxAgeAfterCacheExchangeMutator;
import org.springframework.cloud.gateway.filter.factory.cache.postprocessor.SetMaxAgeHeaderAfterCacheExchangeMutator;
import org.springframework.cloud.gateway.filter.factory.cache.postprocessor.SetResponseHeadersAfterCacheExchangeMutator;
import org.springframework.cloud.gateway.filter.factory.cache.postprocessor.SetStatusCodeAfterCacheExchangeMutator;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMessage;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.server.ServerWebExchange;

/**
 * @author Marta Medio
 * @author Ignacio Lozano
 */
public class ResponseCacheManager {

	private static final Log LOGGER = LogFactory.getLog(ResponseCacheManager.class);

	private static final Set<String> forbiddenCacheControlDirectives = Set.of("private", "no-store");

	private static final String VARY_WILDCARD = "*";

	final CacheKeyGenerator cacheKeyGenerator;

	final List<AfterCacheExchangeMutator> afterCacheExchangeMutators;

	private final Cache cache;

	private final boolean ignoreNoCacheUpdate;

	public ResponseCacheManager(CacheKeyGenerator cacheKeyGenerator, Cache cache, Duration configuredTimeToLive,
			RequestOptions requestOptions) {
		this.cacheKeyGenerator = cacheKeyGenerator;
		this.cache = cache;
		this.ignoreNoCacheUpdate = isSkipNoCacheUpdateActive(requestOptions);
		this.afterCacheExchangeMutators = List.of(new SetResponseHeadersAfterCacheExchangeMutator(),
				new SetStatusCodeAfterCacheExchangeMutator(),
				new RemoveHeadersAfterCacheExchangeMutator(HttpHeaders.PRAGMA, HttpHeaders.EXPIRES),
				new SetMaxAgeHeaderAfterCacheExchangeMutator(configuredTimeToLive, Clock.systemDefaultZone(),
						ignoreNoCacheUpdate),
				new SetCacheDirectivesByMaxAgeAfterCacheExchangeMutator());
	}

	private static boolean isSkipNoCacheUpdateActive(RequestOptions requestOptions) {
		return requestOptions != null
				&& requestOptions.getNoCacheStrategy().equals(NoCacheStrategy.SKIP_UPDATE_CACHE_ENTRY);
	}

	private static final List<HttpStatusCode> statusesToCache = Arrays.asList(HttpStatus.OK, HttpStatus.PARTIAL_CONTENT,
			HttpStatus.MOVED_PERMANENTLY);

	/**
	 * Looks up a cached response for a request.
	 * @param request the request
	 * @param metadataKey the metadata key
	 * @return the cached response, if present
	 * @deprecated in favor of {@link #getFromCache(ServerWebExchange, String)}, which
	 * also scopes the lookup to the matched route
	 */
	@Deprecated
	@SuppressWarnings("deprecation")
	public Optional<CachedResponse> getFromCache(ServerHttpRequest request, String metadataKey) {
		CachedResponseMetadata metadata = retrieveMetadata(metadataKey);
		String key = cacheKeyGenerator.generateKey(request,
				metadata != null ? metadata.varyOnHeaders() : Collections.emptyList());

		return getFromCache(key);
	}

	public Optional<CachedResponse> getFromCache(ServerWebExchange exchange, String metadataKey) {
		CachedResponseMetadata metadata = retrieveMetadata(metadataKey);
		String key = resolveKey(exchange, metadata != null ? metadata.varyOnHeaders() : Collections.emptyList());

		return getFromCache(key);
	}

	public Flux<DataBuffer> processFromUpstream(String metadataKey, ServerWebExchange exchange, Flux<DataBuffer> body) {
		final ServerHttpResponse response = exchange.getResponse();
		final CachedResponseMetadata metadata = new CachedResponseMetadata(response.getHeaders().getVary());
		final String key = resolveKey(exchange, metadata.varyOnHeaders());
		Objects.requireNonNull(response.getStatusCode(), "Response status code must not be null");
		CachedResponse.Builder cachedResponseBuilder = CachedResponse.create(response.getStatusCode())
			.headers(response.getHeaders());
		CachedResponse toProcess = cachedResponseBuilder.build();
		afterCacheExchangeMutators.forEach(processor -> processor.accept(exchange, toProcess));

		// Note: `map` instead of `doOnNext
		// `doOnNext` is only for side-effect operations (like logging or emitting other
		// events). Order is not guaranteed. In some cases, the signal is not in order and
		// the object will be corrupted in cache
		return body.map(dataBuffer -> {
			ByteBuffer byteBuffer = dataBuffer.toByteBuffer().asReadOnlyBuffer();
			cachedResponseBuilder.appendToBody(byteBuffer);
			return dataBuffer;
		}).doOnComplete(() -> {
			CachedResponse responseToCache = cachedResponseBuilder.timestamp(toProcess.timestamp()).build();
			saveMetadataInCache(metadataKey, metadata);
			saveInCache(key, responseToCache);
		});
	}

	private Optional<CachedResponse> getFromCache(String key) {
		CachedResponse cachedResponse;
		try {
			cachedResponse = cache.get(key, CachedResponse.class);
		}
		catch (RuntimeException anyException) {
			LOGGER.error("Error reading from cache. Data will not come from cache.", anyException);
			cachedResponse = null;
		}
		return Optional.ofNullable(cachedResponse);
	}

	public String resolveMetadataKey(ServerWebExchange exchange) {
		return cacheKeyGenerator.generateMetadataKey(exchange);
	}

	public String resolveKey(ServerWebExchange exchange, List<String> varyOnHeaders) {
		return cacheKeyGenerator.generateKey(exchange, varyOnHeaders);
	}

	Mono<Void> processFromCache(ServerWebExchange exchange, String metadataKey, CachedResponse cachedResponse) {
		final ServerHttpResponse response = exchange.getResponse();

		afterCacheExchangeMutators.forEach(processor -> processor.accept(exchange, cachedResponse));
		saveMetadataInCache(metadataKey, new CachedResponseMetadata(cachedResponse.headers().getVary()));

		return response
			.writeWith(Flux.fromIterable(cachedResponse.body()).map(data -> response.bufferFactory().wrap(data)));
	}

	private @Nullable CachedResponseMetadata retrieveMetadata(String metadataKey) {
		CachedResponseMetadata metadata;
		try {
			metadata = cache.get(metadataKey, CachedResponseMetadata.class);
		}
		catch (RuntimeException anyException) {
			LOGGER.error("Error reading from cache. Metadata Data will not come from cache.", anyException);
			metadata = null;
		}
		return metadata;
	}

	boolean isResponseCacheable(ServerHttpResponse response) {
		return isStatusCodeToCache(response) && isCacheControlAllowed(response) && !isVaryWildcard(response)
				&& !isSettingCookies(response);
	}

	boolean isNoCacheRequestWithoutUpdate(ServerHttpRequest request) {
		return LocalResponseCacheUtils.isNoCacheRequest(request) && ignoreNoCacheUpdate;
	}

	private boolean isStatusCodeToCache(ServerHttpResponse response) {
		return statusesToCache.contains(response.getStatusCode());
	}

	boolean isRequestCacheable(ServerHttpRequest request) {
		return HttpMethod.GET.equals(request.getMethod()) && !hasRequestBody(request) && isCacheControlAllowed(request);
	}

	private boolean isVaryWildcard(ServerHttpResponse response) {
		HttpHeaders headers = response.getHeaders();
		List<String> varyValues = headers.getOrEmpty(HttpHeaders.VARY);

		return varyValues.stream().anyMatch(VARY_WILDCARD::equals);
	}

	/**
	 * A cached response is replayed to every client that resolves to the same key, so a
	 * response that sets a cookie must not be cached: the cookie, typically a session or
	 * CSRF token, would be handed to other clients.
	 */
	private boolean isSettingCookies(ServerHttpResponse response) {
		return !response.getHeaders().getOrEmpty(HttpHeaders.SET_COOKIE).isEmpty() || !response.getCookies().isEmpty();
	}

	private boolean isCacheControlAllowed(HttpMessage request) {
		HttpHeaders headers = request.getHeaders();
		List<String> cacheControlHeader = headers.getOrEmpty(HttpHeaders.CACHE_CONTROL);

		return cacheControlHeader.stream().noneMatch(ResponseCacheManager::hasForbiddenDirective);
	}

	/**
	 * A {@code Cache-Control} value is a comma separated list of directives. Directive
	 * names are case insensitive and can have an argument, either a token or a
	 * quoted-string (e.g. {@code private="Set-Cookie"}). A quoted-string can contain
	 * commas and backslash-escaped characters, so commas inside quotes do not separate
	 * directives. An unterminated quoted-string is malformed and is treated as
	 * forbidden, so the message is not cached.
	 */
	private static boolean hasForbiddenDirective(String cacheControl) {
		boolean inQuotes = false;
		boolean escaped = false;
		int directiveStart = 0;
		for (int i = 0; i < cacheControl.length(); i++) {
			char c = cacheControl.charAt(i);
			if (inQuotes) {
				if (escaped) {
					escaped = false;
				}
				else if (c == '\\') {
					escaped = true;
				}
				else if (c == '"') {
					inQuotes = false;
				}
			}
			else if (c == '"') {
				inQuotes = true;
			}
			else if (c == ',') {
				if (isForbiddenDirective(cacheControl.substring(directiveStart, i))) {
					return true;
				}
				directiveStart = i + 1;
			}
		}
		return inQuotes || isForbiddenDirective(cacheControl.substring(directiveStart));
	}

	private static boolean isForbiddenDirective(String directive) {
		int argumentSeparator = directive.indexOf('=');
		String name = argumentSeparator >= 0 ? directive.substring(0, argumentSeparator) : directive;
		return forbiddenCacheControlDirectives.contains(name.trim().toLowerCase(Locale.ROOT));
	}

	private static boolean hasRequestBody(ServerHttpRequest request) {
		return request.getHeaders().getContentLength() > 0;
	}

	private void saveInCache(String cacheKey, CachedResponse cachedResponse) {
		try {
			cache.put(cacheKey, cachedResponse);
		}
		catch (RuntimeException anyException) {
			LOGGER.error("Error writing into cache. Data will not be cached", anyException);
		}
	}

	private void saveMetadataInCache(String metadataKey, CachedResponseMetadata metadata) {
		try {
			cache.put(metadataKey, metadata);
		}
		catch (RuntimeException anyException) {
			LOGGER.error("Error writing into cache. Data will not be cached", anyException);
		}
	}

}
