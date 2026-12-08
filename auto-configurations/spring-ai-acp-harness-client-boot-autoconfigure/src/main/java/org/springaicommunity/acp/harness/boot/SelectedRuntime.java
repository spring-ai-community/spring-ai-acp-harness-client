package org.springaicommunity.acp.harness.boot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntimeProvider;
import org.springaicommunity.acp.harness.runtime.CommandAcpHarnessRuntime;

/**
 * The runtime {@code spring.ai.acp.harness.runtime} chose, resolved and validated before
 * anything is launched.
 *
 * <p>
 * A separate bean so that selecting a runtime and starting one are separate failures. A
 * typo in {@code spring.ai.acp.harness.runtime} should be a context-refresh error naming
 * the alternatives, not a process that fails to spawn.
 *
 * <p>
 * Registered adapters are searched first and {@link AcpHarnessRuntimeProvider}s only
 * after, so an application with both a compiled adapter and the registry on its classpath
 * gets the adapter for the agent it wrote one for — with its option ids, its
 * {@code _meta} tool names and, for Goose, its served transport — rather than a generic
 * download of the same binary. Last comes an id nobody knows but whose tier-3 block names
 * a {@code command}: that is a {@link CommandAcpHarnessRuntime}, which runs it.
 *
 * <p>
 * Left unset, {@code spring.ai.acp.harness.runtime} means the one adapter on the
 * classpath. There is no default agent: an application that added
 * {@code spring-ai-acp-harness-client-boot-starter-codex} has said which agent it wants,
 * and one with several adapters, or only the registry, has to say which.
 */
public record SelectedRuntime(AcpHarnessRuntime runtime) {

	private static final Logger logger = LoggerFactory.getLogger(SelectedRuntime.class);

	static SelectedRuntime from(List<AcpHarnessRuntime> available, AcpProperties properties) {
		return from(available, List.of(), properties);
	}

	static SelectedRuntime from(List<AcpHarnessRuntime> available, List<AcpHarnessRuntimeProvider> providers,
			AcpProperties properties) {
		requireDistinctIds(available);
		List<String> adapterIds = available.stream().map(AcpHarnessRuntime::id).sorted().toList();
		String id = properties.runtime();
		if (id == null || id.isBlank()) {
			AcpHarnessRuntime only = onlyAdapter(available, providers, adapterIds);
			requireKnownTierThreeRuntimes(properties, adapterIds, providers, only);
			return new SelectedRuntime(only);
		}

		AcpHarnessRuntime adapter = available.stream().filter(r -> r.id().equals(id)).findFirst().orElse(null);
		AcpHarnessRuntime selected = adapter != null ? adapter : fromProviders(providers, id, adapterIds, properties);

		requireKnownTierThreeRuntimes(properties, adapterIds, providers, selected);
		return new SelectedRuntime(selected);
	}

	/**
	 * The adapter an application meant by putting exactly one on its classpath.
	 *
	 * <p>
	 * Providers never count: the registry can supply dozens of agents, so its presence
	 * alone says nothing about which one to run.
	 */
	private static AcpHarnessRuntime onlyAdapter(List<AcpHarnessRuntime> available,
			List<AcpHarnessRuntimeProvider> providers, List<String> adapterIds) {
		if (available.size() == 1) {
			AcpHarnessRuntime only = available.getFirst();
			logger.info(
					"spring.ai.acp.harness.runtime is not set; using '{}', the only runtime adapter on the classpath",
					only.id());
			return only;
		}
		if (available.isEmpty()) {
			throw new IllegalStateException(
					"spring.ai.acp.harness.runtime is not set and no runtime adapter is on the classpath;"
							+ " add a runtime starter such as spring-ai-acp-harness-client-boot-starter-goose, or set spring.ai.acp.harness.runtime"
							+ " to an agent a runtime provider supplies" + suggestion(providers));
		}
		throw new IllegalStateException(
				"spring.ai.acp.harness.runtime is not set and more than one runtime adapter is on the"
						+ " classpath; set it to one of " + adapterIds);
	}

	private static AcpHarnessRuntime fromProviders(List<AcpHarnessRuntimeProvider> providers, String id,
			List<String> adapterIds, AcpProperties properties) {
		for (AcpHarnessRuntimeProvider provider : providers) {
			AcpHarnessRuntime resolved = provider.forId(id);
			if (resolved != null) {
				logger.info("No adapter claims runtime '{}'; it was resolved from a runtime provider", id);
				return resolved;
			}
		}
		if (hasCommand(properties, id)) {
			logger.info("No adapter or runtime provider knows runtime '{}'; running its configured command", id);
			return new CommandAcpHarnessRuntime(id);
		}
		throw new IllegalStateException("No AcpHarnessRuntime registered for spring.ai.acp.harness.runtime='" + id
				+ "'; registered runtimes are " + adapterIds + suggestion(providers)
				+ ". To run an agent nobody knows, set spring.ai.acp.harness.runtimes." + id + ".command");
	}

	/** Whether the application said how to start {@code id} itself. */
	private static boolean hasCommand(AcpProperties properties, String id) {
		return properties.optionsFor(id).text(CommandAcpHarnessRuntime.COMMAND_OPTION) != null;
	}

	/**
	 * Names a few of the agents a provider could have supplied, without printing a
	 * catalogue.
	 *
	 * <p>
	 * The registry has 41 entries. An error message that listed all of them would push
	 * the part an operator needs — their own typo, and the adapters they actually have —
	 * off the top of the terminal.
	 */
	private static String suggestion(List<AcpHarnessRuntimeProvider> providers) {
		List<String> known = providers.stream().flatMap(provider -> provider.knownIds().stream()).sorted().toList();
		if (known.isEmpty()) {
			return "";
		}
		return ", and " + known.size() + " more are available from the ACP registry ("
				+ String.join(", ", known.subList(0, Math.min(5, known.size()))) + ", …)";
	}

	/**
	 * A tier-3 block naming a runtime nobody can supply is nearly always a typo, and
	 * quietly doing nothing is the failure mode that cost the most time in the format
	 * this replaces.
	 *
	 * <p>
	 * What counts as known widened in M4 and had to be bounded carefully. Accepting any
	 * id a provider enumerates would let {@code spring.ai.acp.harness.runtimes.gemini}
	 * pass on a machine with the registry jar and fail on one without it, which is a
	 * difference no application wants to discover in production. So the id of the runtime
	 * actually selected always passes, whatever supplied it, and the rest must be an
	 * adapter, an id a provider will vouch for now, or a block that names its own
	 * {@code command} and so could be run if selected.
	 */
	private static void requireKnownTierThreeRuntimes(AcpProperties properties, List<String> adapterIds,
			List<AcpHarnessRuntimeProvider> providers, AcpHarnessRuntime selected) {
		Set<String> known = new LinkedHashSet<>(adapterIds);
		known.add(selected.id());
		List<String> unknown = new ArrayList<>();
		for (String id : properties.runtimes().keySet()) {
			if (known.contains(id)) {
				continue;
			}
			if (hasCommand(properties, id) || providers.stream().anyMatch(provider -> provider.forId(id) != null)) {
				continue;
			}
			unknown.add(id);
		}
		if (!unknown.isEmpty()) {
			throw new IllegalStateException("spring.ai.acp.harness.runtimes has options for unregistered runtime(s) "
					+ unknown + "; registered runtimes are " + adapterIds + suggestion(providers));
		}
	}

	/**
	 * Two adapters claiming the same agent is a configuration error, not a tie to be
	 * broken.
	 *
	 * <p>
	 * It happens when an application contributes its own adapter for an agent this
	 * library also ships one for: the bundled registration only backs off from a bean of
	 * the same <em>name</em>, so a differently named bean leaves both registered. Picking
	 * one silently would mean the agent an application actually gets depends on bean
	 * ordering, which is exactly the kind of surprise this library exists to remove — so
	 * the message says how to replace the bundled one instead.
	 */
	private static void requireDistinctIds(List<AcpHarnessRuntime> available) {
		Map<String, List<AcpHarnessRuntime>> byId = available.stream()
			.collect(Collectors.groupingBy(AcpHarnessRuntime::id));
		List<String> duplicated = byId.entrySet()
			.stream()
			.filter(e -> e.getValue().size() > 1)
			.map(Map.Entry::getKey)
			.sorted(Comparator.naturalOrder())
			.toList();
		if (!duplicated.isEmpty()) {
			throw new IllegalStateException("More than one AcpHarnessRuntime is registered for " + duplicated
					+ "; to replace a bundled adapter, declare your bean with the same name as the one it replaces"
					+ " (for example @Bean(\"gooseHarnessRuntime\"))");
		}
	}
}
