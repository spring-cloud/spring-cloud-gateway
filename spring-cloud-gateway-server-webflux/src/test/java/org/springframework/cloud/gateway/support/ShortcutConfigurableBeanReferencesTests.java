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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;

import org.springframework.beans.factory.FactoryBean;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.cloud.gateway.filter.factory.AddResponseHeaderGatewayFilterFactory;
import org.springframework.cloud.gateway.filter.factory.RequestRateLimiterGatewayFilterFactory;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.cloud.gateway.filter.ratelimit.RateLimiter;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.expression.common.TemplateParserContext;
import org.springframework.expression.spel.SpelEvaluationException;
import org.springframework.expression.spel.standard.SpelExpressionParser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

public class ShortcutConfigurableBeanReferencesTests {

	private static final String SECRET = "synthetic-secret";

	private final GenericApplicationContext context = new GenericApplicationContext();

	private final SpelExpressionParser parser = new SpelExpressionParser();

	private final SensitiveBean sensitiveBean = new SensitiveBean(SECRET);

	private final AtomicInteger lazyBeanCreations = new AtomicInteger();

	@BeforeEach
	void setUp() {
		context.registerBean("sensitiveBean", SensitiveBean.class, () -> sensitiveBean);
		context.registerBean("secretMap", Map.class, () -> Map.of("key", SECRET));
		context.registerBean("secretList", List.class, () -> List.of(SECRET));
		context.registerBean("secretArray", String[].class, () -> new String[] { SECRET });
		context.registerBean("secretString", String.class, () -> SECRET);
		context.registerBean("lazyBean", SensitiveBean.class, () -> {
			lazyBeanCreations.incrementAndGet();
			return new SensitiveBean(SECRET);
		}, definition -> definition.setLazyInit(true));
		context.registerAlias("sensitiveBean", "beanAlias");
		context.registerAlias("environment", "environmentAlias");
		context.refresh();
	}

	@AfterEach
	void close() {
		context.close();
	}

	@Test
	void evaluatorOnlySeesBeanNames() {
		Object value = parser.parseExpression("#{@sensitiveBean}", new TemplateParserContext())
			.getValue(new ShortcutConfigurable.GatewayEvaluationContext(context));
		assertThat(value).isEqualTo("sensitiveBean");
		assertThat(sensitiveBean.toStringCalls).hasValue(0);
	}

	@ParameterizedTest
	@ValueSource(strings = { "#{'' + @sensitiveBean}", "#{@sensitiveBean}#{''}", "#{'' + @secretMap}",
			"#{'' + @secretList}", "#{'' + @secretArray}", "#{'' + @secretString}" })
	void stringExpressionsDoNotExposeBeans(String expression) {
		ConfigurationService service = new ConfigurationService(context, () -> null, () -> null);
		var config = service.with(new AddResponseHeaderGatewayFilterFactory())
			.name("AddResponseHeader")
			.properties(Map.of("name", "X-Test", "value", expression))
			.bind();
		assertThat(config.getValue()).doesNotContain(SECRET);
		assertThat(sensitiveBean.toStringCalls).hasValue(0);
	}

	@ParameterizedTest
	@ValueSource(strings = { "#{@secretMap['key']}", "#{@secretList.?[true]}", "#{@secretList.![#this]}",
			"#{@sensitiveBean.value}", "#{@sensitiveBean.toString()}", "#{@sensitiveBean.toString}",
			"#{@secretMap['key'] = 'changed'}", "#{T(java.lang.String)}", "#{new java.lang.String('value')}" })
	void restrictiveModeRejectsBeanAccess(String expression) {
		assertThatThrownBy(() -> evaluate(expression)).isInstanceOf(SpelEvaluationException.class);
		assertThat(sensitiveBean.toStringCalls).hasValue(0);
	}

	@ParameterizedTest
	@ValueSource(strings = { "#{@secretList[0]}", "#{@secretArray[0]}", "#{@secretString[0]}" })
	void indexingCanOnlyReadBeanNameCharacters(String expression) {
		assertThat(evaluate(expression)).isEqualTo("s");
	}

	@ParameterizedTest
	@ValueSource(strings = { "environment", "systemEnvironment", "systemProperties", "environmentAlias", "&environment",
			"&environmentAlias" })
	void infrastructureBeansAreDeniedInBothModes(String beanName) {
		assertThatThrownBy(() -> evaluate("#{@'" + beanName + "'}")).isInstanceOf(SpelEvaluationException.class);
		enableNonRestrictiveMode();
		allowBeans(name -> true);
		assertThatThrownBy(() -> evaluate("#{@'" + beanName + "'}")).isInstanceOf(SpelEvaluationException.class);
	}

	@Test
	void nonRestrictiveModeDeniesBeansWithoutPredicate() {
		enableNonRestrictiveMode();
		context.getBeanFactory().registerSingleton("unrelatedPredicate", (Predicate<String>) name -> true);
		assertThatThrownBy(() -> evaluate("#{@lazyBean.value}")).isInstanceOf(SpelEvaluationException.class)
			.hasMessageContaining(ShortcutConfigurable.BEAN_ACCESS_PREDICATE_NAME);
		assertThat(lazyBeanCreations).hasValue(0);
	}

	@Test
	void restrictiveReferencesOnlyInitializeBeansAfterEvaluation() {
		Object reference = parser.parseExpression("#{@lazyBean}", new TemplateParserContext())
			.getValue(new ShortcutConfigurable.GatewayEvaluationContext(context));
		assertThat(reference).isEqualTo("lazyBean");
		assertThat(lazyBeanCreations).hasValue(0);
		assertThat(evaluate("#{@lazyBean}")).isInstanceOf(SensitiveBean.class);
		assertThat(lazyBeanCreations).hasValue(1);
	}

	@Test
	void factoryBeanProductsAndFactoryReferencesRemainSupported() {
		FactoryBean<SensitiveBean> factory = new FactoryBean<>() {
			@Override
			public SensitiveBean getObject() {
				return sensitiveBean;
			}

			@Override
			public Class<?> getObjectType() {
				return SensitiveBean.class;
			}
		};
		context.getBeanFactory().registerSingleton("sensitiveFactory", factory);
		assertThat(evaluate("#{@sensitiveFactory}")).isSameAs(sensitiveBean);
		assertThat(evaluate("#{&sensitiveFactory}")).isSameAs(factory);
		enableNonRestrictiveMode();
		allowBeans("sensitiveFactory"::equals);
		assertThat(evaluate("#{@sensitiveFactory}")).isSameAs(sensitiveBean);
		assertThatThrownBy(() -> evaluate("#{&sensitiveFactory}")).isInstanceOf(SpelEvaluationException.class);
	}

	@Test
	void nonRestrictiveModeOnlyResolvesExplicitlyAllowedBeans() {
		enableNonRestrictiveMode();
		context.getBeanFactory().registerSingleton("unrelatedPredicate", (Predicate<String>) name -> true);
		allowBeans("sensitiveBean"::equals);
		assertThat(evaluate("#{@sensitiveBean.value}")).isEqualTo(SECRET);
		assertThatThrownBy(() -> evaluate("#{@secretMap['key']}")).isInstanceOf(SpelEvaluationException.class);
		assertThatThrownBy(() -> evaluate("#{@beanAlias.value}")).isInstanceOf(SpelEvaluationException.class);
		assertThatThrownBy(() -> evaluate("#{@sensitiveBean.value = 'changed'}"))
			.isInstanceOf(SpelEvaluationException.class);
	}

	@Test
	void typedRateLimiterArgumentsStillResolveToBeans() {
		KeyResolver keyResolver = exchange -> Mono.just("key");
		RateLimiter<?> rateLimiter = mock(RateLimiter.class);
		context.getBeanFactory().registerSingleton("myKeyResolver", keyResolver);
		context.getBeanFactory().registerSingleton("myRateLimiter", rateLimiter);
		ConfigurationService service = new ConfigurationService(context, () -> null, () -> null);
		var config = service.with(new RequestRateLimiterGatewayFilterFactory(rateLimiter, keyResolver))
			.name("RequestRateLimiter")
			.properties(Map.of("key-resolver", "#{@myKeyResolver}", "rate-limiter", "#{@myRateLimiter}"))
			.bind();
		assertThat(config.getKeyResolver()).isSameAs(keyResolver);
		assertThat(config.getRateLimiter()).isSameAs(rateLimiter);
	}

	@Test
	void aliasesAndQuotedBeanReferencesResolveAfterEvaluation() {
		assertThat(evaluate("#{ @'beanAlias' }")).isSameAs(sensitiveBean);
	}

	@Test
	void missingBeanReferencesFail() {
		assertThatThrownBy(() -> evaluate("#{@missingBean}")).isInstanceOf(NoSuchBeanDefinitionException.class);
	}

	@ParameterizedTest
	@ValueSource(strings = { "sensitiveBean", "secretString", "secretList", "secretArray", "secretMap" })
	void directBeanReferencesStillResolveToBeanInstances(String beanName) {
		assertThat(evaluate("#{@" + beanName + "}")).isSameAs(context.getBean(beanName));
	}

	@Test
	void literalsAndComputedStringsAreNotResolvedAsBeans() {
		assertThat(evaluate("sensitiveBean")).isEqualTo("sensitiveBean");
		assertThat(evaluate("#{'sensitiveBean'}")).isEqualTo("sensitiveBean");
		assertThat(evaluate("#{'' + @sensitiveBean}")).isEqualTo("sensitiveBean");
		assertThat(evaluate("#{6 * 7}")).isEqualTo(42);
		assertThat(evaluate(null)).isNull();
	}

	@ParameterizedTest
	@EnumSource(value = ShortcutConfigurable.ShortcutType.class, names = { "GATHER_LIST", "GATHER_LIST_TAIL_FLAG" })
	void gatheredReferencesAreResolvedBeforeBinding(ShortcutConfigurable.ShortcutType type) {
		ShortcutConfigurable hints = new ShortcutConfigurable() {
			@Override
			public List<String> shortcutFieldOrder() {
				return type == ShortcutType.GATHER_LIST ? List.of("beans") : List.of("beans", "flag");
			}
		};
		Map<String, String> args = new LinkedHashMap<>();
		args.put("_genkey_0", "#{@sensitiveBean}");
		if (type == ShortcutConfigurable.ShortcutType.GATHER_LIST_TAIL_FLAG) {
			args.put("_genkey_1", "false");
		}
		Map<String, Object> normalized = type.normalize(args, hints, parser, context);
		assertThat((List<?>) normalized.get("beans")).singleElement().isSameAs(sensitiveBean);
		if (type == ShortcutConfigurable.ShortcutType.GATHER_LIST_TAIL_FLAG) {
			assertThat(normalized).containsEntry("flag", "false");
		}
	}

	private Object evaluate(String expression) {
		return ShortcutConfigurable.getValue(parser, context, expression);
	}

	private void enableNonRestrictiveMode() {
		context.getEnvironment()
			.getPropertySources()
			.addFirst(new MapPropertySource("mode",
					Map.of("spring.cloud.gateway.server.webflux.restrictive-property-accessor.enabled", false)));
	}

	private void allowBeans(Predicate<String> predicate) {
		context.getBeanFactory().registerSingleton(ShortcutConfigurable.BEAN_ACCESS_PREDICATE_NAME, predicate);
	}

	public static class SensitiveBean {

		private final String value;

		private final AtomicInteger toStringCalls = new AtomicInteger();

		public SensitiveBean(String value) {
			this.value = value;
		}

		public String getValue() {
			return this.value;
		}

		@Override
		public String toString() {
			this.toStringCalls.incrementAndGet();
			return this.value;
		}

	}

}
