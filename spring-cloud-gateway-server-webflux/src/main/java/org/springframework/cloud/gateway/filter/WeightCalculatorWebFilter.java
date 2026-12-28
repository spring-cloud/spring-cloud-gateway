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

package org.springframework.cloud.gateway.filter;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Mono;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cloud.gateway.event.PredicateArgsEvent;
import org.springframework.cloud.gateway.event.RefreshRoutesEvent;
import org.springframework.cloud.gateway.event.RefreshRoutesResultEvent;
import org.springframework.cloud.gateway.event.RouteDeletedEvent;
import org.springframework.cloud.gateway.event.WeightDefinedEvent;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.support.ConfigurationService;
import org.springframework.cloud.gateway.support.WeightConfig;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.event.SmartApplicationListener;
import org.springframework.core.Ordered;
import org.springframework.core.log.LogMessage;
import org.springframework.core.style.ToStringCreator;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.WEIGHT_ATTR;

/**
 * @author Spencer Gibb
 * @author Alexey Nakidkin
 * @author fudian
 */
public class WeightCalculatorWebFilter implements WebFilter, Ordered, SmartApplicationListener {

	/**
	 * Order of Weight Calculator Web filter.
	 */
	public static final int WEIGHT_CALC_FILTER_ORDER = 10001;

	private static final Log log = LogFactory.getLog(WeightCalculatorWebFilter.class);

	private final ObjectProvider<RouteLocator> routeLocator;

	private final ConfigurationService configurationService;

	private Function<ServerWebExchange, Double> randomFunction = exchange -> ThreadLocalRandom.current().nextDouble();

	private int order = WEIGHT_CALC_FILTER_ORDER;

	private final Map<String, GroupWeightConfig> groupWeights = new ConcurrentHashMap<>();

	private final AtomicBoolean routeLocatorInitialized = new AtomicBoolean();

	private volatile boolean hasWeightPredicates;

	public WeightCalculatorWebFilter(ObjectProvider<RouteLocator> routeLocator,
			ConfigurationService configurationService) {
		this.routeLocator = routeLocator;
		this.configurationService = configurationService;
	}

	/* for testing */
	static Map<String, String> getWeights(ServerWebExchange exchange) {
		Map<String, String> weights = exchange.getAttribute(WEIGHT_ATTR);

		if (weights == null) {
			weights = new ConcurrentHashMap<>();
			exchange.getAttributes().put(WEIGHT_ATTR, weights);
		}
		return weights;
	}

	@Override
	public int getOrder() {
		return order;
	}

	public void setOrder(int order) {
		this.order = order;
	}

	public void setRandomSupplier(Supplier<Double> randomSupplier) {
		Objects.requireNonNull(randomSupplier, "randomSupplier may not be null");
		this.randomFunction = exchange -> randomSupplier.get();
	}

	public void setRandomFunction(Function<ServerWebExchange, Double> randomFunction) {
		Objects.requireNonNull(randomFunction, "randomFunction may not be null");
		this.randomFunction = randomFunction;
	}

	@Override
	public boolean supportsEventType(Class<? extends ApplicationEvent> eventType) {
		// from config file
		return PredicateArgsEvent.class.isAssignableFrom(eventType) ||
		// from java dsl
				WeightDefinedEvent.class.isAssignableFrom(eventType) ||
				// from actuator or custom call
				RouteDeletedEvent.class.isAssignableFrom(eventType) ||
				// force initialization
				RefreshRoutesEvent.class.isAssignableFrom(eventType)
				|| RefreshRoutesResultEvent.class.isAssignableFrom(eventType);
	}

	@Override
	public boolean supportsSourceType(@Nullable Class<?> sourceType) {
		return true;
	}

	@Override
	public void onApplicationEvent(ApplicationEvent event) {
		if (event instanceof PredicateArgsEvent) {
			handle((PredicateArgsEvent) event);
		}
		else if (event instanceof WeightDefinedEvent) {
			addWeightConfig(((WeightDefinedEvent) event).getWeightConfig());
		}
		else if (event instanceof RouteDeletedEvent deleted) {
			log.trace(LogMessage.format("Removing weight config for route %s", deleted.getRouteId()));
			removeWeightConfigs(deleted.getRouteId()::equals);
		}
		else if (event instanceof RefreshRoutesResultEvent result && hasWeightPredicates && routeLocator != null
				&& (result.isSuccess() || routeLocatorInitialized.get())) {
			routeLocator.ifAvailable(locator -> locator.getRoutes()
				.collectList()
				.subscribe(this::refreshWeights, error -> log.error("Failed to refresh route weights", error)));
		}
		else if (event instanceof RefreshRoutesEvent && routeLocator != null) {
			// forces initialization
			if (routeLocatorInitialized.compareAndSet(false, true)) {
				// on first time, block so that app fails to start if there are errors in
				// routes
				// see gh-1574
				routeLocator.ifAvailable(locator -> locator.getRoutes().blockLast());
			}
			else {
				// this preserves previous behaviour on refresh, this could likely go away
				routeLocator.ifAvailable(locator -> locator.getRoutes().subscribe());
			}
		}

	}

	public void handle(PredicateArgsEvent event) {
		Map<String, Object> args = event.getArgs();

		if (args.isEmpty() || !hasRelevantKey(args)) {
			return;
		}

		WeightConfig config = new WeightConfig(event.getRouteId());

		this.configurationService.with(config).name(WeightConfig.CONFIG_PREFIX).normalizedProperties(args).bind();

		addWeightConfig(config);
	}

	private boolean hasRelevantKey(Map<String, Object> args) {
		return args.keySet().stream().anyMatch(key -> key.startsWith(WeightConfig.CONFIG_PREFIX + "."));
	}

	/* for testing */ void addWeightConfig(WeightConfig weightConfig) {
		hasWeightPredicates = true;
		addWeightConfig(weightConfig.getRouteId(), weightConfig);
	}

	private void refreshWeights(List<Route> routes) {
		Set<String> routeIds = new HashSet<>();
		for (Route route : routes) {
			routeIds.add(route.getId());
			route.getPredicate().accept(predicate -> {
				if (predicate.getConfig() instanceof WeightConfig weight) {
					addWeightConfig(route.getId(), weight);
				}
			});
		}
		removeWeightConfigs(id -> !routeIds.contains(id));
	}

	private void addWeightConfig(String routeId, WeightConfig weightConfig) {
		groupWeights.compute(weightConfig.getGroup(), (group, current) -> {
			if (current != null && Objects.equals(current.weights.get(routeId), weightConfig.getWeight())) {
				return current;
			}
			GroupWeightConfig config = current == null ? new GroupWeightConfig(group) : new GroupWeightConfig(current);
			config.weights.put(routeId, weightConfig.getWeight());
			return recalculate(config);
		});
	}

	private void removeWeightConfigs(Predicate<String> shouldRemove) {
		groupWeights.keySet().forEach(group -> groupWeights.computeIfPresent(group, (key, current) -> {
			if (current.weights.keySet().stream().noneMatch(shouldRemove)) {
				return current;
			}
			GroupWeightConfig config = new GroupWeightConfig(current);
			config.weights.keySet().removeIf(shouldRemove);
			return config.weights.isEmpty() ? null : recalculate(config);
		}));
	}

	private GroupWeightConfig recalculate(GroupWeightConfig config) {
		int weightsSum = config.weights.values().stream().mapToInt(Integer::intValue).sum();
		config.ranges.add(0.0);
		for (Map.Entry<String, Integer> entry : config.weights.entrySet()) {
			String routeId = entry.getKey();
			double normalizedWeight = entry.getValue() / (double) weightsSum;
			config.normalizedWeights.put(routeId, normalizedWeight);
			int index = config.rangeIndexes.size();
			config.rangeIndexes.put(index, routeId);
			config.ranges.add(config.ranges.get(index) + normalizedWeight);
		}

		if (log.isTraceEnabled()) {
			log.trace("Recalculated group weight config " + config);
		}
		return config;
	}

	/* for testing */ Map<String, GroupWeightConfig> getGroupWeights() {
		return groupWeights;
	}

	@Override
	public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
		Map<String, String> weights = getWeights(exchange);

		for (String group : groupWeights.keySet()) {
			GroupWeightConfig config = groupWeights.get(group);

			if (config == null) {
				if (log.isDebugEnabled()) {
					log.debug("No GroupWeightConfig found for group: " + group);
				}
				continue; // nothing we can do, but this is odd
			}

			// Usually, multiple threads accessing the same random object will have some
			// performance problems, so we can use ThreadLocalRandom by default
			double r = randomFunction.apply(exchange);

			List<Double> ranges = config.ranges;

			if (log.isTraceEnabled()) {
				log.trace("Weight for group: " + group + ", ranges: " + ranges + ", r: " + r);
			}

			for (int i = 0; i < ranges.size() - 1; i++) {
				if (r >= ranges.get(i) && r < ranges.get(i + 1)) {
					String routeId = config.rangeIndexes.get(i);
					weights.put(group, routeId);
					break;
				}
			}
		}

		if (log.isTraceEnabled()) {
			log.trace("Weights attr: " + weights);
		}

		return chain.filter(exchange);
	}

	/* for testing */ static class GroupWeightConfig {

		String group;

		LinkedHashMap<String, Integer> weights = new LinkedHashMap<>();

		LinkedHashMap<String, Double> normalizedWeights = new LinkedHashMap<>();

		LinkedHashMap<Integer, String> rangeIndexes = new LinkedHashMap<>();

		List<Double> ranges = new ArrayList<>();

		GroupWeightConfig(String group) {
			this.group = group;
		}

		GroupWeightConfig(GroupWeightConfig other) {
			this.group = other.group;
			this.weights = new LinkedHashMap<>(other.weights);
		}

		@Override
		public String toString() {
			return new ToStringCreator(this).append("group", group)
				.append("weights", weights)
				.append("normalizedWeights", normalizedWeights)
				.append("rangeIndexes", rangeIndexes)
				.toString();
		}

	}

}
