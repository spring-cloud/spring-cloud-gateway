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

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.BeanFactoryUtils;
import org.springframework.context.expression.BeanFactoryResolver;
import org.springframework.core.env.Environment;
import org.springframework.expression.AccessException;
import org.springframework.expression.BeanResolver;
import org.springframework.expression.ConstructorResolver;
import org.springframework.expression.EvaluationContext;
import org.springframework.expression.Expression;
import org.springframework.expression.IndexAccessor;
import org.springframework.expression.MethodResolver;
import org.springframework.expression.OperatorOverloader;
import org.springframework.expression.PropertyAccessor;
import org.springframework.expression.TypeComparator;
import org.springframework.expression.TypeConverter;
import org.springframework.expression.TypeLocator;
import org.springframework.expression.TypedValue;
import org.springframework.expression.common.TemplateParserContext;
import org.springframework.expression.spel.ast.BeanReference;
import org.springframework.expression.spel.standard.SpelExpression;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.SimpleEvaluationContext;
import org.springframework.lang.Nullable;
import org.springframework.util.Assert;

import static org.springframework.context.ConfigurableApplicationContext.ENVIRONMENT_BEAN_NAME;
import static org.springframework.context.ConfigurableApplicationContext.SYSTEM_ENVIRONMENT_BEAN_NAME;
import static org.springframework.context.ConfigurableApplicationContext.SYSTEM_PROPERTIES_BEAN_NAME;

/**
 * @author Spencer Gibb
 */
public interface ShortcutConfigurable {

	/**
	 * Name of the predicate controlling bean access in non-restrictive expressions.
	 */
	String BEAN_ACCESS_PREDICATE_NAME = "gatewaySpelBeanAccessPredicate";

	static String normalizeKey(String key, int entryIdx, ShortcutConfigurable argHints, Map<String, String> args) {
		// RoutePredicateFactory has name hints and this has a fake key name
		// replace with the matching key hint
		if (key.startsWith(NameUtils.GENERATED_NAME_PREFIX) && !argHints.shortcutFieldOrder().isEmpty()
				&& entryIdx < args.size() && entryIdx < argHints.shortcutFieldOrder().size()) {
			key = argHints.shortcutFieldOrder().get(entryIdx);
		}
		return key;
	}

	static Object getValue(SpelExpressionParser parser, BeanFactory beanFactory, String entryValue) {
		Object value;
		String rawValue = entryValue;
		if (rawValue != null) {
			rawValue = rawValue.trim();
		}
		if (rawValue != null && rawValue.startsWith("#{") && entryValue.endsWith("}")) {
			// assume it's spel
			GatewayEvaluationContext context = new GatewayEvaluationContext(beanFactory);
			Expression expression = parser.parseExpression(entryValue, new TemplateParserContext());
			value = expression.getValue(context);
			if (context.restrictive && expression instanceof SpelExpression spelExpression
					&& spelExpression.getAST() instanceof BeanReference) {
				// Resolve direct bean references only after expression evaluation.
				value = beanFactory.getBean((String) value);
			}
		}
		else {
			value = entryValue;
		}
		return value;
	}

	default ShortcutType shortcutType() {
		return ShortcutType.DEFAULT;
	}

	/**
	 * Returns hints about the number of args and the order for shortcut parsing.
	 * @return the list of hints
	 */
	default List<String> shortcutFieldOrder() {
		return Collections.emptyList();
	}

	default String shortcutFieldPrefix() {
		return "";
	}

	enum ShortcutType {

		/**
		 * Default shortcut type.
		 */
		DEFAULT {
			@Override
			public Map<String, Object> normalize(Map<String, String> args, ShortcutConfigurable shortcutConf,
					SpelExpressionParser parser, BeanFactory beanFactory) {
				Map<String, Object> map = new HashMap<>();
				int entryIdx = 0;
				for (Map.Entry<String, String> entry : args.entrySet()) {
					String key = normalizeKey(entry.getKey(), entryIdx, shortcutConf, args);
					Object value = getValue(parser, beanFactory, entry.getValue());

					map.put(key, value);
					entryIdx++;
				}
				return map;
			}
		},

		/**
		 * List shortcut type.
		 */
		GATHER_LIST {
			@Override
			public Map<String, Object> normalize(Map<String, String> args, ShortcutConfigurable shortcutConf,
					SpelExpressionParser parser, BeanFactory beanFactory) {
				Map<String, Object> map = new HashMap<>();
				// field order should be of size 1
				List<String> fieldOrder = shortcutConf.shortcutFieldOrder();
				Assert.isTrue(fieldOrder != null && fieldOrder.size() == 1,
						"Shortcut Configuration Type GATHER_LIST must have shortcutFieldOrder of size 1");
				String fieldName = fieldOrder.get(0);
				map.put(fieldName,
						args.values()
							.stream()
							.map(value -> getValue(parser, beanFactory, value))
							.collect(Collectors.toList()));
				return map;
			}
		},

		/**
		 * List is all elements except last which is a boolean flag.
		 */
		GATHER_LIST_TAIL_FLAG {
			@Override
			public Map<String, Object> normalize(Map<String, String> args, ShortcutConfigurable shortcutConf,
					SpelExpressionParser parser, BeanFactory beanFactory) {
				Map<String, Object> map = new HashMap<>();
				// field order should be of size 1
				List<String> fieldOrder = shortcutConf.shortcutFieldOrder();
				Assert.isTrue(fieldOrder != null && fieldOrder.size() == 2,
						"Shortcut Configuration Type GATHER_LIST_HEAD must have shortcutFieldOrder of size 2");
				List<String> values = new ArrayList<>(args.values());
				if (!values.isEmpty()) {
					// strip boolean flag if last entry is true or false
					int lastIdx = values.size() - 1;
					String lastValue = values.get(lastIdx);
					if ("true".equalsIgnoreCase(lastValue) || "false".equalsIgnoreCase(lastValue)
							|| lastValue == null) {
						values = values.subList(0, lastIdx);
						map.put(fieldOrder.get(1), getValue(parser, beanFactory, lastValue));
					}
				}
				String fieldName = fieldOrder.get(0);
				map.put(fieldName,
						values.stream()
							.map(value -> getValue(parser, beanFactory, value))
							.collect(Collectors.toList()));
				return map;
			}
		};

		public abstract Map<String, Object> normalize(Map<String, String> args, ShortcutConfigurable shortcutConf,
				SpelExpressionParser parser, BeanFactory beanFactory);

	}

	class GatewayBeanFactoryResolver extends BeanFactoryResolver {

		private final BeanFactory beanFactory;

		private final boolean restrictive;

		private final Predicate<String> beanAccessPredicate;

		public GatewayBeanFactoryResolver(BeanFactory beanFactory) {
			this(beanFactory, true, beanName -> false);
		}

		GatewayBeanFactoryResolver(BeanFactory beanFactory, boolean restrictive,
				Predicate<String> beanAccessPredicate) {
			super(beanFactory);
			this.beanFactory = beanFactory;
			this.restrictive = restrictive;
			this.beanAccessPredicate = beanAccessPredicate;
		}

		@Override
		public Object resolve(EvaluationContext context, String beanName) throws AccessException {
			checkBeanName(beanName);
			for (String alias : this.beanFactory.getAliases(beanName)) {
				checkBeanName(alias);
			}
			if (this.restrictive) {
				return beanName;
			}
			if (!this.beanAccessPredicate.test(beanName)) {
				throw new AccessException("Bean '" + beanName + "' is not allowed by " + BEAN_ACCESS_PREDICATE_NAME);
			}
			return super.resolve(context, beanName);
		}

		private void checkBeanName(String beanName) throws AccessException {
			String name = BeanFactoryUtils.transformedBeanName(beanName);
			if (ENVIRONMENT_BEAN_NAME.equals(name) || SYSTEM_ENVIRONMENT_BEAN_NAME.equals(name)
					|| SYSTEM_PROPERTIES_BEAN_NAME.equals(name)) {
				throw new AccessException("Bean '" + beanName + "' is not accessible in Gateway expressions");
			}
		}

	}

	class GatewayEvaluationContext implements EvaluationContext {

		private final BeanFactoryResolver beanFactoryResolver;

		private final SimpleEvaluationContext delegate;

		private final boolean restrictive;

		public GatewayEvaluationContext(BeanFactory beanFactory) {
			Environment env = beanFactory.getBean(Environment.class);
			this.restrictive = env.getProperty(
					"spring.cloud.gateway.server.webflux.restrictive-property-accessor.enabled", Boolean.class, true);
			this.beanFactoryResolver = new GatewayBeanFactoryResolver(beanFactory, this.restrictive,
					this.restrictive ? beanName -> false : getBeanAccessPredicate(beanFactory));
			if (restrictive) {
				delegate = SimpleEvaluationContext.forPropertyAccessors().withAssignmentDisabled().build();
			}
			else {
				delegate = SimpleEvaluationContext.forReadOnlyDataBinding().build();
			}
		}

		@SuppressWarnings("unchecked")
		private static Predicate<String> getBeanAccessPredicate(BeanFactory beanFactory) {
			return beanFactory.containsBean(BEAN_ACCESS_PREDICATE_NAME)
					? beanFactory.getBean(BEAN_ACCESS_PREDICATE_NAME, Predicate.class) : beanName -> false;
		}

		@Override
		public TypedValue getRootObject() {
			return delegate.getRootObject();
		}

		@Override
		public List<PropertyAccessor> getPropertyAccessors() {
			return delegate.getPropertyAccessors();
		}

		@Override
		public List<ConstructorResolver> getConstructorResolvers() {
			return delegate.getConstructorResolvers();
		}

		@Override
		public List<MethodResolver> getMethodResolvers() {
			return delegate.getMethodResolvers();
		}

		@Override
		@Nullable
		public BeanResolver getBeanResolver() {
			return this.beanFactoryResolver;
		}

		@Override
		public TypeLocator getTypeLocator() {
			return delegate.getTypeLocator();
		}

		@Override
		public TypeConverter getTypeConverter() {
			return delegate.getTypeConverter();
		}

		@Override
		public TypeComparator getTypeComparator() {
			return delegate.getTypeComparator();
		}

		@Override
		public OperatorOverloader getOperatorOverloader() {
			return delegate.getOperatorOverloader();
		}

		@Override
		public void setVariable(String name, Object value) {
			delegate.setVariable(name, value);
		}

		@Override
		@Nullable
		public Object lookupVariable(String name) {
			return delegate.lookupVariable(name);
		}

		@Override
		public List<IndexAccessor> getIndexAccessors() {
			return delegate.getIndexAccessors();
		}

		@Override
		public TypedValue assignVariable(String name, Supplier<TypedValue> valueSupplier) {
			return delegate.assignVariable(name, valueSupplier);
		}

		@Override
		public boolean isAssignmentEnabled() {
			return delegate.isAssignmentEnabled();
		}

	}

}
