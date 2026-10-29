/*
 * Copyright 2016-present the original author or authors.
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

package org.springframework.cloud.gateway.mvc;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.Vector;
import java.util.function.Function;
import java.util.stream.Collectors;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.jspecify.annotations.Nullable;

import org.springframework.core.Conventions;
import org.springframework.core.MethodParameter;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.RequestEntity;
import org.springframework.http.RequestEntity.BodyBuilder;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.HttpMessageNotWritableException;
import org.springframework.util.ClassUtils;
import org.springframework.util.StringUtils;
import org.springframework.validation.BindingResult;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.RequestResponseBodyMethodProcessor;

/**
 * A <code>@RequestMapping</code> argument type that can proxy the request to a backend.
 * Spring will inject one of these into your MVC handler method, and you get return a
 * <code>ResponseEntity</code> that you get from one of the HTTP methods {@link #get()},
 * {@link #post()}, {@link #put()}, {@link #patch()}, {@link #delete()} etc. Example:
 *
 * <pre>
 * &#64;GetMapping("/proxy/{id}")
 * public ResponseEntity&lt;?&gt; proxy(@PathVariable Integer id, ProxyExchange&lt;?&gt; proxy)
 * 		throws Exception {
 * 	return proxy.uri("http://localhost:9000/foos/" + id).get();
 * }
 * </pre>
 *
 * <p>
 * By default the incoming request body and headers are sent intact to the downstream
 * service (with the exception of "excluded" headers). To manipulate the downstream
 * request there are "builder" style methods in {@link ProxyExchange}, but only the
 * {@link #uri(String)} is mandatory. You can change the excluded headers by calling the
 * {@link #excluded(String...)} method (the argument resolver will populate these with
 * some sensible defaults).
 * </p>
 * <p>
 * The type parameter <code>T</code> in <code>ProxyExchange&lt;T&gt;</code> is the type of
 * the response body, so it comes out in the {@link ResponseEntity} that you return from
 * your <code>@RequestMapping</code>. If you don't care about the type of the request and
 * response body (e.g. if it's just a passthru) then use a wildcard, or
 * <code>byte[]</code> or <code>Object</code>. Use a concrete type if you want to
 * transform or manipulate the response, or if you want to assert that it is convertible
 * to the type you declare.
 * </p>
 * <p>
 * To manipulate the response use the overloaded HTTP methods with a <code>Function</code>
 * argument and pass in code to transform the response. E.g.
 *
 * <pre>
 * &#64;PostMapping("/proxy")
 * public ResponseEntity&lt;Foo&gt; proxy(ProxyExchange&lt;Foo&gt; proxy) throws Exception {
 * 	return proxy.uri("http://localhost:9000/foos/") //
 * 			.post(response -> ResponseEntity.status(response.getStatusCode()) //
 * 					.headers(response.getHeaders()) //
 * 					.header("X-Custom", "MyCustomHeader") //
 * 					.body(response.getBody()) //
 * 			);
 * }
 *
 * </pre>
 *
 * </p>
 * <p>
 * The full machinery of Spring {@link HttpMessageConverter message converters} is applied
 * to the incoming request and response and also to the backend request. If you need
 * additional converters then they need to be added upstream in the MVC configuration and
 * also to the {@link RestTemplate} that is used in the backend calls (see the
 * {@link ProxyExchange#ProxyExchange(RestTemplate, NativeWebRequest, ModelAndViewContainer, WebDataBinderFactory, Type)
 * constructor} for details).
 * </p>
 * <p>
 * As well as the HTTP methods for a backend call you can also use
 * {@link #forward(String)} for a local in-container dispatch.
 * <p>
 * </p>
 *
 * @author Dave Syer
 *
 */
public class ProxyExchange<T> {

	private @Nullable URI uri;

	private @Nullable String uriTemplate;

	private @Nullable Map<String, ?> uriVariables;

	private RestTemplate rest;

	private @Nullable Object body;

	private RequestResponseBodyMethodProcessor delegate;

	private NativeWebRequest webRequest;

	private ModelAndViewContainer mavContainer;

	private WebDataBinderFactory binderFactory;

	private @Nullable Set<String> excluded;

	private HttpHeaders headers = new HttpHeaders();

	private Type responseType;

	public ProxyExchange(RestTemplate rest, NativeWebRequest webRequest, ModelAndViewContainer mavContainer,
			WebDataBinderFactory binderFactory, Type type) {
		this.responseType = type;
		this.rest = rest;
		this.webRequest = webRequest;
		this.mavContainer = mavContainer;
		this.binderFactory = binderFactory;
		this.delegate = new RequestResponseBodyMethodProcessor(rest.getMessageConverters());
	}

	/**
	 * Sets the body for the downstream request (if using {@link #post()}, {@link #put()}
	 * or {@link #patch()}). The body can be omitted if you just want to pass the incoming
	 * request downstream without changing it. If you want to transform the incoming
	 * request you can declare it as a <code>@RequestBody</code> in your
	 * <code>@RequestMapping</code> in the usual Spring MVC way.
	 * @param body the request body to send downstream
	 * @return this for convenience
	 */
	public ProxyExchange<T> body(Object body) {
		this.body = body;
		return this;
	}

	/**
	 * Sets a header for the downstream call.
	 * @param name Header name
	 * @param value Header values
	 * @return this for convenience
	 */
	public ProxyExchange<T> header(String name, String... value) {
		this.headers.put(name, Arrays.asList(value));
		return this;
	}

	/**
	 * Additional headers, or overrides of the incoming ones, to be used in the downstream
	 * call.
	 * @param headers the http headers to use in the downstream call
	 * @return this for convenience
	 */
	public ProxyExchange<T> headers(HttpHeaders headers) {
		this.headers.putAll(headers);
		return this;
	}

	/**
	 * Sets the names of excluded headers that are not passed downstream to the backend
	 * service.
	 * @param names the names of excluded headers
	 * @return this for convenience
	 */
	public ProxyExchange<T> excluded(String... names) {
		if (this.excluded == null) {
			this.excluded = new HashSet<>();
		}

		this.excluded.clear();
		for (String name : names) {
			this.excluded.add(name.toLowerCase(Locale.ROOT));
		}
		return this;
	}

	/**
	 * Sets the uri for the backend call when triggered by the HTTP methods.
	 * @param uri the backend uri to send the request to
	 * @return this for convenience
	 */
	public ProxyExchange<T> uri(URI uri) {
		this.uri = uri;
		this.uriTemplate = null;
		this.uriVariables = null;
		return this;
	}

	/**
	 * Sets the uri for the backend call when triggered by the HTTP methods.
	 * @param uri the backend uri to send the request to
	 * @return this for convenience
	 */
	public ProxyExchange<T> uri(String uri) {
		try {
			return this.uri(new URI(uri));
		}
		catch (URISyntaxException e) {
			throw new IllegalStateException("Cannot create URI", e);
		}
	}

	/**
	 * Sets the uri for the backend call using a URI template with variables. When a
	 * template is provided, the downstream {@link RestTemplate} call preserves the
	 * template pattern for observability (e.g. Micrometer URI tags).
	 * @param uriTemplate the URI template (e.g. {@code "http://service/foos/{id}"})
	 * @param uriVariables the variables to expand in the template
	 * @return this for convenience
	 */
	public ProxyExchange<T> uri(String uriTemplate, Map<String, ?> uriVariables) {
		this.uriTemplate = uriTemplate;
		this.uriVariables = uriVariables;
		this.uri = rest.getUriTemplateHandler().expand(uriTemplate, uriVariables);
		return this;
	}

	public @Nullable String path() {
		return (String) this.webRequest.getAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE,
				WebRequest.SCOPE_REQUEST);
	}

	public @Nullable String path(String prefix) {
		String path = path();
		if (path == null) {
			return null;
		}
		if (!path.startsWith(prefix)) {
			throw new IllegalArgumentException("Path does not start with prefix (" + prefix + "): " + path);
		}
		return path.substring(prefix.length());
	}

	public void forward(String path) {
		HttpServletRequest request = this.webRequest.getNativeRequest(HttpServletRequest.class);
		HttpServletResponse response = this.webRequest.getNativeResponse(HttpServletResponse.class);
		try {
			Objects.requireNonNull(request, "HttpServletRequest is required");
			Objects.requireNonNull(response, "HttpServletResponse is required");
			request.getRequestDispatcher(path)
				.forward(new BodyForwardingHttpServletRequest(request, response), response);
		}
		catch (Exception e) {
			throw new IllegalStateException("Cannot forward request", e);
		}
	}

	public ResponseEntity<T> get() {
		Objects.requireNonNull(this.uri, "URI is required");
		Object body = body();
		BodyBuilder builder = headers((BodyBuilder) RequestEntity.get(uri));
		if (body != null) {
			return exchange(builder.body(body));
		}
		else {
			return exchange(builder.build());
		}
	}

	public <S> ResponseEntity<S> get(Function<ResponseEntity<T>, ResponseEntity<S>> converter) {
		return converter.apply(get());
	}

	public ResponseEntity<T> head() {
		Objects.requireNonNull(this.uri, "URI is required");
		RequestEntity<?> requestEntity = headers((BodyBuilder) RequestEntity.head(uri)).build();
		return exchange(requestEntity);
	}

	public <S> ResponseEntity<S> head(Function<ResponseEntity<T>, ResponseEntity<S>> converter) {
		return converter.apply(head());
	}

	public ResponseEntity<T> options() {
		Objects.requireNonNull(this.uri, "URI is required");
		RequestEntity<?> requestEntity = headers((BodyBuilder) RequestEntity.options(uri)).build();
		return exchange(requestEntity);
	}

	public <S> ResponseEntity<S> options(Function<ResponseEntity<T>, ResponseEntity<S>> converter) {
		return converter.apply(options());
	}

	public ResponseEntity<T> post() {
		Objects.requireNonNull(this.uri, "URI is required");
		Object body = body();
		BodyBuilder builder = headers(RequestEntity.post(uri));
		if (body != null) {
			return exchange(builder.body(body));
		}
		else {
			return exchange(builder.build());
		}
	}

	public <S> ResponseEntity<S> post(Function<ResponseEntity<T>, ResponseEntity<S>> converter) {
		return converter.apply(post());
	}

	public ResponseEntity<T> delete() {
		Objects.requireNonNull(this.uri, "URI is required");
		Object body = body();
		BodyBuilder builder = headers((BodyBuilder) RequestEntity.delete(uri));
		if (body != null) {
			return exchange(builder.body(body));
		}
		else {
			return exchange(builder.build());
		}
	}

	public <S> ResponseEntity<S> delete(Function<ResponseEntity<T>, ResponseEntity<S>> converter) {
		return converter.apply(delete());
	}

	public ResponseEntity<T> put() {
		Objects.requireNonNull(this.uri, "URI is required");
		Object body = body();
		BodyBuilder builder = headers(RequestEntity.put(uri));
		if (body != null) {
			return exchange(builder.body(body));
		}
		else {
			return exchange(builder.build());
		}
	}

	public <S> ResponseEntity<S> put(Function<ResponseEntity<T>, ResponseEntity<S>> converter) {
		return converter.apply(put());
	}

	public ResponseEntity<T> patch() {
		Objects.requireNonNull(this.uri, "URI is required");
		Object body = body();
		BodyBuilder builder = headers(RequestEntity.patch(uri));
		if (body != null) {
			return exchange(builder.body(body));
		}
		else {
			return exchange(builder.build());
		}
	}

	public <S> ResponseEntity<S> patch(Function<ResponseEntity<T>, ResponseEntity<S>> converter) {
		return converter.apply(patch());
	}

	private ResponseEntity<T> exchange(RequestEntity<?> requestEntity) {
		Type type = this.responseType;
		if (type instanceof TypeVariable || type instanceof WildcardType) {
			type = Object.class;
		}
		if (this.uriTemplate != null && this.uriVariables != null) {
			return rest.exchange(this.uriTemplate, Objects.requireNonNull(requestEntity.getMethod()),
					new HttpEntity<>(requestEntity.getBody(), requestEntity.getHeaders()),
					ParameterizedTypeReference.forType(type), this.uriVariables);
		}
		return rest.exchange(requestEntity, ParameterizedTypeReference.forType(type));
	}

	private void addHeaders(HttpHeaders headers) {
		ArrayList<String> headerNames = new ArrayList<>();
		webRequest.getHeaderNames().forEachRemaining(headerNames::add);
		Set<String> filteredKeys = filterHeaderKeys(headerNames);
		filteredKeys.stream()
			.filter(key -> !headers.containsHeader(key))
			.forEach(header -> headers.addAll(header, Arrays.asList(webRequest.getHeaderValues(header))));
	}

	private BodyBuilder headers(BodyBuilder builder) {
		proxy();
		for (String name : filterHeaderKeys(headers)) {
			List<String> values = headers.get(name);
			if (values != null) {
				builder.header(name, values.toArray(new String[0]));
			}
		}
		builder.headers(this::addHeaders);
		return builder;
	}

	private Set<String> filterHeaderKeys(HttpHeaders headers) {
		return filterHeaderKeys(headers.headerNames());
	}

	private Set<String> filterHeaderKeys(Collection<String> headerNames) {
		final Set<String> excludedHeaders = this.excluded != null ? this.excluded : Collections.emptySet();
		return headerNames.stream()
			.filter(header -> !excludedHeaders.contains(header.toLowerCase(Locale.ROOT)))
			.collect(Collectors.toSet());
	}

	private void proxy() {
		HttpServletRequest request = webRequest.getNativeRequest(HttpServletRequest.class);
		Objects.requireNonNull(request, "Request is required");
		try {
			URI uri = new URI(request.getRequestURL().toString());
			appendForwarded(uri);
			appendXForwarded(uri);
		}
		catch (URISyntaxException e) {
			throw new IllegalStateException("Cannot create URI for request: " + request.getRequestURL());
		}
	}

	private void appendXForwarded(URI uri) {
		// Append the legacy headers if they were already added upstream
		String host = headers.getFirst("x-forwarded-host");
		if (host == null) {
			return;
		}
		host = host + "," + uri.getHost();
		headers.set("x-forwarded-host", host);
		String proto = headers.getFirst("x-forwarded-proto");
		if (proto == null) {
			return;
		}
		proto = proto + "," + uri.getScheme();
		headers.set("x-forwarded-proto", proto);
	}

	private void appendForwarded(URI uri) {
		String forwarded = headers.getFirst("forwarded");
		if (forwarded != null) {
			forwarded = forwarded + ",";
		}
		else {
			forwarded = "";
		}
		String forwardedHeader = webRequest.getHeader("host");
		if (forwardedHeader != null) {
			forwarded = forwarded + forwarded(uri, forwardedHeader);
		}
		headers.set("forwarded", forwarded);
	}

	/**
	 * Quotes the value (RFC 7239 section 4) unless it only consists of RFC 7230 token
	 * characters plus {@code :}, {@code [} and {@code ]}, escaping {@code \} and
	 * {@code "} inside the quoted-string. This keeps characters such as {@code ;} and
	 * {@code ,} (legal in a Host header) from being interpreted as Forwarded delimiters.
	 * {@code host:port} and bracketed IPv6 values are intentionally left unquoted, as
	 * they always have been, because none of those characters is a delimiter.
	 */
	/* for testing */ static String quoteIfNeeded(String value) {
		boolean token = !value.isEmpty();
		for (int i = 0; i < value.length() && token; i++) {
			char c = value.charAt(i);
			token = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
					|| "!#$%&'*+-.^_`|~:[]".indexOf(c) >= 0;
		}
		if (token) {
			return value;
		}
		StringBuilder quoted = new StringBuilder(value.length() + 2).append('"');
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (c == '"' || c == '\\') {
				quoted.append('\\');
			}
			quoted.append(c);
		}
		return quoted.append('"').toString();
	}

	/* for testing */ static String forwarded(URI uri, String hostHeader) {
		if (StringUtils.hasText(hostHeader)) {
			return "host=" + quoteIfNeeded(hostHeader);
		}
		if ("http".equals(uri.getScheme())) {
			return "host=" + uri.getHost();
		}
		return String.format("host=%s;proto=%s", uri.getHost(), uri.getScheme());
	}

	private @Nullable Object body() {
		if (body != null) {
			return body;
		}
		body = getRequestBody();
		return body;
	}

	/**
	 * Search for the request body if it was already deserialized using
	 * <code>@RequestBody</code>. If it is not found then deserialize it in the same way
	 * that it would have been for a <code>@RequestBody</code>.
	 * @return the request body
	 */
	private @Nullable Object getRequestBody() {
		for (String key : mavContainer.getModel().keySet()) {
			if (key.startsWith(BindingResult.MODEL_KEY_PREFIX)) {
				BindingResult result = (BindingResult) mavContainer.getModel().get(key);
				return result.getTarget();
			}
		}
		MethodParameter input = new MethodParameter(ClassUtils.getMethod(BodyGrabber.class, "body", Object.class), 0);
		try {
			delegate.resolveArgument(input, mavContainer, webRequest, binderFactory);
		}
		catch (Exception e) {
			throw new IllegalStateException("Cannot resolve body", e);
		}
		String name = Conventions.getVariableNameForParameter(input);
		BindingResult result = (BindingResult) mavContainer.getModel().get(BindingResult.MODEL_KEY_PREFIX + name);
		if (result == null) {
			return null;
		}
		return result.getTarget();
	}

	protected static class BodyGrabber {

		public Object body(@RequestBody(required = false) Object body) {
			return body;
		}

	}

	protected static class BodySender {

		@ResponseBody
		public @Nullable Object body() {
			return null;
		}

	}

	/**
	 * A servlet request wrapper that can be safely passed downstream to an internal
	 * forward dispatch, caching its body, and making it available in converted form using
	 * Spring message converters.
	 *
	 */
	class BodyForwardingHttpServletRequest extends HttpServletRequestWrapper {

		private HttpServletRequest request;

		private HttpServletResponse response;

		BodyForwardingHttpServletRequest(HttpServletRequest request, HttpServletResponse response) {
			super(request);
			this.request = request;
			this.response = response;
		}

		private @Nullable List<String> header(String name) {
			return headers.get(name);
		}

		@Override
		public ServletInputStream getInputStream() throws IOException {
			Object body = body();
			MethodParameter output = new MethodParameter(ClassUtils.getMethod(BodySender.class, "body"), -1);
			ServletOutputToInputConverter response = new ServletOutputToInputConverter(this.response);
			ServletWebRequest webRequest = new ServletWebRequest(this.request, response);
			try {
				delegate.handleReturnValue(body, output, mavContainer, webRequest);
			}
			catch (HttpMessageNotWritableException | HttpMediaTypeNotAcceptableException e) {
				throw new IllegalStateException("Cannot convert body", e);
			}
			return response.getInputStream();
		}

		@Override
		public Enumeration<String> getHeaderNames() {
			Set<String> names = headers.headerNames();
			if (names.isEmpty()) {
				return super.getHeaderNames();
			}
			Set<String> result = new LinkedHashSet<>(names);
			result.addAll(Collections.list(super.getHeaderNames()));
			return new Vector<String>(result).elements();
		}

		@Override
		public Enumeration<String> getHeaders(String name) {
			List<String> list = header(name);
			if (list != null) {
				return new Vector<String>(list).elements();
			}
			return super.getHeaders(name);
		}

		@Override
		public String getHeader(String name) {
			List<String> list = header(name);
			if (list != null && !list.isEmpty()) {
				return list.iterator().next();
			}
			return super.getHeader(name);
		}

	}

}

/**
 * Convenience class that converts an incoming request input stream into a form that can
 * be easily deserialized to a Java object using Spring message converters. It is only
 * used in a local forward dispatch, in which case there is a danger that the request body
 * will need to be read and analysed more than once. Apart from using the message
 * converters the other main feature of this class is that the request body is cached and
 * can be read repeatedly as necessary.
 *
 * @author Dave Syer
 *
 */
class ServletOutputToInputConverter extends HttpServletResponseWrapper {

	private StringBuilder builder = new StringBuilder();

	ServletOutputToInputConverter(HttpServletResponse response) {
		super(response);
	}

	@Override
	public void setContentType(String type) {
	}

	@Override
	public void setCharacterEncoding(String charset) {
	}

	@Override
	public void setHeader(String name, String value) {
		if (!HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(name)) {
			super.setHeader(name, value);
		}
	}

	@Override
	public void addHeader(String name, String value) {
		if (!HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(name)) {
			super.addHeader(name, value);
		}
	}

	@Override
	public ServletOutputStream getOutputStream() throws IOException {
		return new ServletOutputStream() {

			@Override
			public void write(int b) throws IOException {
				builder.append(Character.valueOf((char) b));
			}

			@Override
			public void setWriteListener(WriteListener listener) {
			}

			@Override
			public boolean isReady() {
				return true;
			}
		};
	}

	public ServletInputStream getInputStream() {
		ByteArrayInputStream body = new ByteArrayInputStream(builder.toString().getBytes());
		return new ServletInputStream() {

			@Override
			public int read() throws IOException {
				return body.read();
			}

			@Override
			public void setReadListener(ReadListener listener) {
			}

			@Override
			public boolean isReady() {
				return true;
			}

			@Override
			public boolean isFinished() {
				return body.available() <= 0;
			}
		};
	}

}
