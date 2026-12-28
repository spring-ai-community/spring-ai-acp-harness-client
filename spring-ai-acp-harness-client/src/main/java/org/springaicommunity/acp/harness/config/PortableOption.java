package org.springaicommunity.acp.harness.config;

import java.util.Locale;

import org.jspecify.annotations.Nullable;

/**
 * The options that {@code spring.ai.acp.harness.*} can express and ACP may or may not be
 * able to honor.
 */
public enum PortableOption {

	MODEL("model", "model"), PROVIDER("provider", null), MODE("mode", "mode");

	private final String defaultConfigId;

	private final @Nullable String defaultCategory;

	PortableOption(String defaultConfigId, @Nullable String defaultCategory) {
		this.defaultConfigId = defaultConfigId;
		this.defaultCategory = defaultCategory;
	}

	public String defaultConfigId() {
		return defaultConfigId;
	}

	/**
	 * The ACP {@code category} this option corresponds to, where the protocol names one.
	 * There is no standard category for a provider, which is why that one is null.
	 */
	public @Nullable String defaultCategory() {
		return defaultCategory;
	}

	/**
	 * The lower-case name used in property names, log lines and exception messages.
	 */
	public String propertyName() {
		return name().toLowerCase(Locale.ROOT);
	}

}
