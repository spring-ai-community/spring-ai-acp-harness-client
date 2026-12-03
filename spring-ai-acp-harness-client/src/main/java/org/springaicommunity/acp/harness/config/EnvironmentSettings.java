package org.springaicommunity.acp.harness.config;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Which of this JVM's environment variables an agent starts with, and every command it
 * has this client run.
 *
 * <p>
 * By default, all of them: a child process inherits its parent's environment unless
 * somebody stops it, and an application that has never thought about this has an agent
 * that works. But the JVM's environment is where an application keeps its own secrets (an
 * OIDC client secret, {@code VCAP_SERVICES} with every bound service's credentials, a
 * database password), and an agent that can run {@code env} can read them all.
 * {@code inherit: false} starts the agent from a short {@link #BASELINE} of variables a
 * process needs to function and nothing else, plus the names in {@code passThrough} and
 * whatever its adapter declares as the agent's own. The variables the adapter and the
 * application set for the agent (its provider credentials, the tier-3 {@code env} block)
 * are added on top either way.
 *
 * <p>
 * The same rule covers the agent's process, whether stdio or a supervised server, and the
 * commands it runs through {@code terminal/*}. A terminal is this client's process, not
 * the agent's, and without that it would be the way around the rule.
 *
 * <p>
 * A name ending in {@code *} matches by prefix ({@code LC_*}). Matching ignores case, so
 * Windows' {@code Path} is {@code PATH}.
 *
 * @param inherit whether the agent sees the whole of this JVM's environment
 * @param passThrough names, or prefixes ending in {@code *}, passed through in addition
 * to {@link #BASELINE} when {@code inherit} is false; ignored when it is true
 */
public record EnvironmentSettings(boolean inherit, List<String> passThrough) {

	/**
	 * What every agent is started with when it inherits nothing: where to find programs
	 * and a home, locale and time zone, a temp directory, the XDG directories adapters
	 * resolve their agents' files against, and where the system's CA certificates are.
	 * Locations and preferences, none of them a credential.
	 */
	public static final List<String> BASELINE = List.of("PATH", "HOME", "USER", "LOGNAME", "SHELL", "TERM", "LANG",
			"LC_*", "TZ", "TMPDIR", "XDG_*", "SSL_CERT_FILE", "SSL_CERT_DIR");

	public EnvironmentSettings {
		passThrough = passThrough == null ? List.of() : List.copyOf(passThrough);
		passThrough.forEach(EnvironmentSettings::requirePattern);
	}

	/** Everything this JVM has, which is what a child process gets by default. */
	public static EnvironmentSettings inherited() {
		return new EnvironmentSettings(true, List.of());
	}

	/** Only {@link #BASELINE} and {@code passThrough}. */
	public static EnvironmentSettings isolated(List<String> passThrough) {
		return new EnvironmentSettings(false, passThrough);
	}

	/**
	 * These settings with {@code more} passed through as well, such as the names a
	 * runtime adapter declares its agent reads.
	 */
	public EnvironmentSettings withPassThrough(Collection<String> more) {
		if (more.isEmpty()) {
			return this;
		}
		List<String> combined = new ArrayList<>(passThrough);
		more.stream().filter(name -> !combined.contains(name)).forEach(combined::add);
		return new EnvironmentSettings(inherit, combined);
	}

	/** Whether the variable called {@code name} reaches the agent. */
	public boolean passes(String name) {
		return inherit || BASELINE.stream().anyMatch(pattern -> matches(pattern, name))
				|| passThrough.stream().anyMatch(pattern -> matches(pattern, name));
	}

	/**
	 * The part of {@code parent} that reaches the agent, for a launcher that builds the
	 * environment from scratch.
	 */
	public Map<String, String> filter(Map<String, String> parent) {
		Map<String, String> passed = new LinkedHashMap<>();
		parent.forEach((name, value) -> {
			if (passes(name)) {
				passed.put(name, value);
			}
		});
		return passed;
	}

	/**
	 * Narrows, in place, an environment that started as this JVM's, as
	 * {@link ProcessBuilder#environment()} does.
	 */
	public void narrow(Map<String, String> processEnvironment) {
		if (!inherit) {
			processEnvironment.keySet().removeIf(name -> !passes(name));
		}
	}

	private static boolean matches(String pattern, String name) {
		if (pattern.endsWith("*")) {
			String prefix = pattern.substring(0, pattern.length() - 1);
			return name.regionMatches(true, 0, prefix, 0, prefix.length());
		}
		return pattern.equalsIgnoreCase(name);
	}

	private static void requirePattern(String pattern) {
		Validation.requireText(pattern, "environment pass-through entry");
		String name = pattern.endsWith("*") ? pattern.substring(0, pattern.length() - 1) : pattern;
		if (name.isEmpty()) {
			throw new IllegalArgumentException("environment pass-through entry '" + pattern
					+ "' would pass every variable; use inherit: true for that");
		}
		try {
			Validation.requireEnvName(name);
		}
		catch (IllegalArgumentException ex) {
			throw new IllegalArgumentException(
					"environment pass-through entry must be a variable name, or a prefix ending in '*', but was '"
							+ pattern + "'",
					ex);
		}
	}

}
