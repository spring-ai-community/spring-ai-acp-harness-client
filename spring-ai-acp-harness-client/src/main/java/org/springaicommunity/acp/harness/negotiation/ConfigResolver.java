package org.springaicommunity.acp.harness.negotiation;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.config.AdvertisedSessionConfig;
import org.springaicommunity.acp.harness.config.OnUnsupported;
import org.springaicommunity.acp.harness.config.OptionResolution.Mechanism;
import org.springaicommunity.acp.harness.config.OptionResolution;
import org.springaicommunity.acp.harness.config.OriginalValue;
import org.springaicommunity.acp.harness.config.PortableOption;
import org.springaicommunity.acp.harness.config.ProviderSpec;
import org.springaicommunity.acp.harness.config.SessionConfiguration;
import org.springaicommunity.acp.harness.config.UnsupportedAcpHarnessOptionException;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;
import org.springaicommunity.acp.harness.session.DefaultAcpHarnessSession;

import com.agentclientprotocol.sdk.client.AcpAsyncClient;
import com.agentclientprotocol.sdk.spec.AcpSchema;

import reactor.core.publisher.Mono;

/**
 * Applies the negotiated tier — {@code model}, {@code provider}, {@code mode} — to a new
 * session.
 *
 * <p>
 * These are requests, not assignments. ACP standardizes the operations that set them but
 * not the option ids or the values, both of which each agent declares for itself, so a
 * portable {@code model: gpt-5.4-mini} cannot simply be pushed. What happens when an
 * agent cannot honor one is {@link OnUnsupported}'s decision, not this class's.
 *
 * <p>
 * <strong>Why it reads before it writes.</strong> The tempting design is to set
 * optimistically and treat an error as "unsupported". Measured against three live agents,
 * that is wrong: goose 1.51 <em>accepts</em> a model id it has never heard of, stores it,
 * and fails several seconds later inside the turn, where the provider's 404 arrives as
 * agent prose and reads like a bug in this library. An option that cannot be honored has
 * to be detected before the session is used, which means reading what the agent
 * advertised — see {@link AdvertisedSessionConfig} for how that is recovered, since the
 * SDK's {@code NewSessionResponse} drops it.
 *
 * <p>
 * Four mechanisms are tried in order of how much the protocol guarantees about them:
 *
 * <p>
 * <strong>Where the advertised list is not the authority.</strong> Reading before writing
 * assumes the agent knows what exists, which stops being true the moment an application
 * points it at an endpoint of its own: the list Goose 1.51 advertises is its own built-in
 * catalogue of vendor models, and a private gateway's models are not in it. Worse, it is
 * not even stable — Goose repopulates that list from the endpoint <em>after</em> the
 * provider is set, so of three sessions opened seconds apart against one process, the
 * third accepted a model the first two had refused. So when {@link ProviderSpec#isByo()},
 * the model is checked against {@link ModelCatalog} — the endpoint's own listing — and
 * sent whether or not the agent advertised it. What the agent then does with it is
 * reported honestly; what is no longer done is refusing a model that demonstrably exists.
 *
 * <ol>
 * <li>{@code session/set_config_option} against an advertised option — the modern path,
 * and the only one all three first-party runtimes support;</li>
 * <li>{@code session/set_mode}, for an agent still returning the older {@code modes}
 * state;</li>
 * <li>{@code providers/set}, for the provider alone, when the agent advertises that
 * capability;</li>
 * <li>the adapter's own out-of-band mapping, which already happened at launch.</li>
 * </ol>
 */
public final class ConfigResolver {

	private static final Logger logger = LoggerFactory.getLogger(ConfigResolver.class);

	private final AcpHarnessRuntime runtime;

	private final OnUnsupported onUnsupported;

	private final ModelCatalog catalog;

	/** One warning per option per runtime, not one per session. */
	private final Set<String> warned = ConcurrentHashMap.newKeySet();

	public ConfigResolver(AcpHarnessRuntime runtime, OnUnsupported onUnsupported) {
		this(runtime, onUnsupported, ModelCatalog.endpoint());
	}

	public ConfigResolver(AcpHarnessRuntime runtime, @Nullable OnUnsupported onUnsupported,
			@Nullable ModelCatalog catalog) {
		this.runtime = runtime;
		this.onUnsupported = onUnsupported == null ? OnUnsupported.WARN : onUnsupported;
		this.catalog = catalog == null ? ModelCatalog.none() : catalog;
	}

	/**
	 * Applies every requested option to {@code session} and records what happened. An
	 * option an earlier call set and this one does not ask for goes back to what the
	 * agent had, so what a turn runs with depends on its own settings and not on the turn
	 * before it. The caller holds the session's turn permit.
	 *
	 * <p>
	 * Provider first: on an agent that scopes its model list by provider, asking for a
	 * model before the provider is set would be matched against the wrong list.
	 */
	public Mono<SessionConfiguration> apply(AcpAsyncClient client, DefaultAcpHarnessSession session,
			AcpHarnessSettings settings) {
		return Mono.defer(() -> {
			// As it was before this call set anything: a provider being set can change
			// the current model with it.
			AdvertisedSessionConfig before = session.advertised();
			return settle(client, session, settings, before, PortableOption.PROVIDER, settings.provider().id())
				.then(Mono
					.defer(() -> settle(client, session, settings, before, PortableOption.MODEL, settings.model())))
				.then(Mono.defer(() -> settle(client, session, settings, before, PortableOption.MODE, settings.mode())))
				.then(Mono.fromCallable(session::configuration));
		});
	}

	/**
	 * Same, waiting for the outcome, and only when there is something to change.
	 *
	 * <p>
	 * Re-sending the same three options before every turn would be wire traffic that
	 * cannot change anything, so this skips the work when the request is the one already
	 * applied. It does not skip when a turn carried per-request overrides, because then
	 * the request genuinely differs from the session's current state and the agent has to
	 * be told; nor on the turn after one, when an option nobody asks for any more has to
	 * go back to what it was.
	 */
	public void applyIfChanged(AcpAsyncClient client, DefaultAcpHarnessSession session, AcpHarnessSettings settings) {
		if (!isAlreadyRequested(session.configuration(), settings) || leavesBehind(session, settings)) {
			apply(client, session, settings).block(settings.timeout());
		}
	}

	private static boolean isAlreadyRequested(SessionConfiguration applied, AcpHarnessSettings settings) {
		return same(applied.of(PortableOption.MODEL).requested(), settings.model())
				&& same(applied.of(PortableOption.PROVIDER).requested(), settings.provider().id())
				&& same(applied.of(PortableOption.MODE).requested(), settings.mode());
	}

	private static boolean same(@Nullable String applied, @Nullable String requested) {
		return Objects.equals(blankToNull(applied), blankToNull(requested));
	}

	private static @Nullable String blankToNull(@Nullable String value) {
		return value == null || value.isBlank() ? null : value;
	}

	/**
	 * Whether an earlier call set an option that {@code settings} does not ask for.
	 */
	static boolean leavesBehind(DefaultAcpHarnessSession session, AcpHarnessSettings settings) {
		return session.originals().stream().anyMatch(original -> {
			String requested = switch (original.option()) {
				case PROVIDER -> settings.provider().id();
				case MODEL -> settings.model();
				case MODE -> settings.mode();
			};
			return requested == null || requested.isBlank();
		});
	}

	/**
	 * Resolves one option, undoes what earlier calls set for it, and records the outcome
	 * at once: when a later option fails, the next turn has to know that this one was
	 * changed.
	 */
	private Mono<OptionResolution> settle(AcpAsyncClient client, DefaultAcpHarnessSession session,
			AcpHarnessSettings settings, AdvertisedSessionConfig before, PortableOption option,
			@Nullable String value) {
		OptionResolution previous = session.configuration().of(option);
		Attempt attempt = new Attempt(before, new HashSet<>());
		return resolve(client, session, settings, attempt, option, value)
			.flatMap(resolution -> restore(client, session, settings, attempt, option, previous, resolution))
			.doOnNext(resolution -> {
				Map<PortableOption, OptionResolution> resolutions = new EnumMap<>(
						session.configuration().resolutions());
				resolutions.put(option, resolution);
				session.configuration(new SessionConfiguration(resolutions));
			});
	}

	/**
	 * @param before what the agent advertised before this call set anything
	 * @param written the config option ids set for this option, null standing for the
	 * legacy modes state
	 */
	private record Attempt(AdvertisedSessionConfig before, Set<@Nullable String> written) {
	}

	/**
	 * Puts back every setting an earlier call changed for {@code option} and this one did
	 * not. Not only when nothing is requested: Codex has two settings in the mode family,
	 * and asking for one leaves the other where the last turn put it.
	 */
	private Mono<OptionResolution> restore(AcpAsyncClient client, DefaultAcpHarnessSession session,
			AcpHarnessSettings settings, Attempt attempt, PortableOption option, OptionResolution previous,
			OptionResolution resolution) {
		List<OriginalValue> stale = session.originals()
			.stream()
			.filter(original -> original.option() == option && !attempt.written().contains(original.configId()))
			.toList();
		if (stale.isEmpty()) {
			// providers/set, or an option with no current value: there is no way back, so
			// the session still has what it was given and must say so.
			boolean stuck = resolution.mechanism() == Mechanism.NOT_REQUESTED && previous.isApplied()
					&& previous.mechanism() != Mechanism.OUT_OF_BAND;
			return Mono.just(stuck ? previous : resolution);
		}
		Mono<OptionResolution> result = Mono.just(resolution);
		for (OriginalValue original : stale) {
			result = result.flatMap(outcome -> restore(client, session, settings, original, previous, outcome));
		}
		return result;
	}

	private Mono<OptionResolution> restore(AcpAsyncClient client, DefaultAcpHarnessSession session,
			AcpHarnessSettings settings, OriginalValue original, OptionResolution previous, OptionResolution outcome) {
		PortableOption option = original.option();
		String configId = original.configId();
		if (configId != null && !offers(session, settings, original, configId)) {
			// A model of a provider the session has since left. Sending it anyway is what
			// this class exists not to do.
			warnNotRestored(original, "the agent no longer offers it");
			return Mono.just(outcome.mechanism() == Mechanism.NOT_REQUESTED ? previous : outcome);
		}
		Mono<Void> sent = configId == null
				? client.setSessionMode(new AcpSchema.SetSessionModeRequest(session.sessionId(), original.value()))
					.then()
				: client
					.setSessionConfigOption(new AcpSchema.SetSessionConfigOptionRequest(session.sessionId(), configId,
							original.value(), null, null))
					.doOnNext(response -> session
						.advertised(session.advertised().withConfigOptions(response.configOptions())))
					.then();
		return sent.then(Mono.fromCallable(() -> {
			session.originals(session.originals().stream().filter(kept -> !kept.equals(original)).toList());
			logger.debug("Restored {}='{}' on session {}", option.propertyName(), original.value(),
					session.sessionId());
			return outcome;
		})).onErrorResume(error -> {
			String reason = "the agent rejected it: " + rootMessage(error);
			if (onUnsupported == OnUnsupported.FAIL) {
				return Mono.error(new UnsupportedAcpHarnessOptionException(option.propertyName(), original.value(),
						runtime.id(), reason, error));
			}
			warnNotRestored(original, reason);
			return Mono.just(outcome.mechanism() == Mechanism.NOT_REQUESTED ? previous : outcome);
		});
	}

	private void warnNotRestored(OriginalValue original, String reason) {
		if (onUnsupported != OnUnsupported.IGNORE && warned.add(runtime.id() + '/' + original.option() + "/restore")) {
			logger.warn("Runtime '{}' cannot go back to {}='{}' ({}); the session keeps what an earlier turn set.",
					runtime.id(), original.option().propertyName(), original.value(), reason);
		}
	}

	private static boolean offers(DefaultAcpHarnessSession session, AcpHarnessSettings settings, OriginalValue original,
			String configId) {
		AcpSchema.SessionConfigSelect select = session.advertised().select(configId, null);
		return select != null && (sendsUnadvertised(settings, original.option())
				|| original.value().equals(SelectMatcher.match(select, original.value(), null)));
	}

	/**
	 * Remembers what a setting held, before the first change to it; later ones would only
	 * remember this client's own.
	 */
	private static void remember(DefaultAcpHarnessSession session, Attempt attempt, PortableOption option,
			@Nullable String configId, @Nullable String current) {
		attempt.written().add(configId);
		boolean known = session.originals()
			.stream()
			.anyMatch(original -> original.option() == option && Objects.equals(original.configId(), configId));
		if (known || current == null || current.isBlank()) {
			return;
		}
		List<OriginalValue> originals = new ArrayList<>(session.originals());
		originals.add(new OriginalValue(option, configId, current));
		session.originals(originals);
	}

	/**
	 * Forgets a change the agent refused. Not one it never answered, which it may have
	 * made.
	 */
	private static void notWritten(DefaultAcpHarnessSession session, Attempt attempt, @Nullable String configId,
			List<OriginalValue> known, Throwable error) {
		if (!(error instanceof TimeoutException)) {
			attempt.written().remove(configId);
			session.originals(known);
		}
	}

	private Mono<OptionResolution> resolve(AcpAsyncClient client, DefaultAcpHarnessSession session,
			AcpHarnessSettings settings, Attempt attempt, PortableOption option, @Nullable String value) {
		if (value == null || value.isBlank()) {
			return Mono.just(OptionResolution.notRequested(option));
		}
		String refusal = endpointRefusal(settings, option, value);
		if (refusal != null) {
			return unsupported(option, value, refusal, null);
		}
		return viaConfigOption(client, session, settings, attempt, option, value)
			.switchIfEmpty(Mono.defer(() -> viaLegacyState(client, session, attempt, option, value)))
			.switchIfEmpty(Mono.defer(() -> viaProviders(client, settings, option, value)))
			.switchIfEmpty(Mono.defer(() -> viaRuntime(settings, option, value)))
			.switchIfEmpty(Mono.defer(() -> unsupported(option, value, noMechanism(session), null)))
			// A mechanism that failed must not hide one that already succeeded: Codex
			// rejects
			// providers/set over an SDK field-name mismatch, while its config.toml has
			// been
			// carrying that same provider since launch.
			.onErrorResume(error -> error instanceof UnsupportedAcpHarnessOptionException ? Mono.error(error)
					: viaRuntime(settings, option, value).switchIfEmpty(Mono.defer(
							() -> unsupported(option, value, "the agent rejected it: " + rootMessage(error), error))));
	}

	/**
	 * The good path. Walks the adapter's config ids, then the portable categories, and
	 * takes the first advertised option that actually offers the requested value.
	 *
	 * <p>
	 * An option that exists but does not offer the value is the interesting case: it
	 * means the agent understands the question and the answer is no. That ends resolution
	 * here rather than falling through to a weaker mechanism, and the message names what
	 * it does offer.
	 */
	private Mono<OptionResolution> viaConfigOption(AcpAsyncClient client, DefaultAcpHarnessSession session,
			AcpHarnessSettings settings, Attempt attempt, PortableOption option, String value) {
		AdvertisedSessionConfig advertised = session.advertised();
		String qualifier = option == PortableOption.MODEL ? settings.provider().id() : null;

		List<String> ids = runtime.configIdsFor(option);
		List<String> categories = runtime.configCategoriesFor(option);
		AcpSchema.SessionConfigSelect present = null;

		for (String key : concat(ids, categories)) {
			AcpSchema.SessionConfigSelect candidate = advertised.select(key, key);
			if (candidate == null) {
				continue;
			}
			present = candidate;
			String matched = SelectMatcher.match(present, value, qualifier);
			if (matched != null) {
				return set(client, session, attempt, option, value, present, matched, Mechanism.CONFIG_OPTION);
			}
		}

		if (present == null) {
			return Mono.empty();
		}
		if (sendsUnadvertised(settings, option)) {
			// The option exists, the value is not in its list, and the list is not the
			// authority here.
			return set(client, session, attempt, option, value, present, value, Mechanism.ENDPOINT);
		}
		return unsupported(option, value,
				"the agent's '" + present.id() + "' option offers " + SelectMatcher.examples(present), null);
	}

	/**
	 * Whether a value the agent did not advertise should be sent regardless.
	 *
	 * <p>
	 * Only the model, and only for an endpoint the application named. Mode and provider
	 * are the agent's own vocabulary, which it does know the whole of; inventing values
	 * for those would be guessing rather than deferring to something better informed.
	 */
	private static boolean sendsUnadvertised(AcpHarnessSettings settings, PortableOption option) {
		return option == PortableOption.MODEL && settings.provider().isByo();
	}

	/**
	 * Why the endpoint says this model is wrong, when it is in a position to say so.
	 *
	 * <p>
	 * This is the check that replaces the advertised list for a bring-your-own endpoint,
	 * and it is a better one: it names the models actually being served rather than the
	 * ones the agent shipped knowing about, and it fires before a turn is spent instead
	 * of arriving as agent prose inside one. An endpoint that publishes no listing
	 * refuses nothing.
	 * @return the refusal, or null when the endpoint does serve the model or did not say
	 */
	private @Nullable String endpointRefusal(AcpHarnessSettings settings, PortableOption option, String value) {
		if (option != PortableOption.MODEL || !settings.provider().isByo()) {
			return null;
		}
		List<String> models = catalog.modelsOf(settings.provider());
		if (models == null || models.stream().anyMatch(model -> model.equalsIgnoreCase(value))) {
			return null;
		}
		return "the endpoint at " + settings.provider().findApiBase() + " serves " + String.join(", ", models);
	}

	private Mono<OptionResolution> set(AcpAsyncClient client, DefaultAcpHarnessSession session, Attempt attempt,
			PortableOption option, String requested, AcpSchema.SessionConfigSelect select, String value,
			Mechanism mechanism) {
		String configId = select.id();
		AcpSchema.SessionConfigSelect earlier = attempt.before().select(configId, null);
		List<OriginalValue> known = session.originals();
		remember(session, attempt, option, configId, (earlier == null ? select : earlier).currentValue());
		return client
			.setSessionConfigOption(
					new AcpSchema.SetSessionConfigOptionRequest(session.sessionId(), configId, value, null, null))
			.doOnError(error -> notWritten(session, attempt, configId, known, error))
			.map(response -> {
				session.advertised(session.advertised().withConfigOptions(response.configOptions()));
				logger.debug("Set {}='{}' on session {} via config option '{}'{}", option.propertyName(), value,
						session.sessionId(), configId,
						mechanism == Mechanism.ENDPOINT ? " (not advertised; the endpoint serves it)" : "");
				return OptionResolution.applied(option, requested, value, mechanism, "session/set_config_option "
						+ configId + (mechanism == Mechanism.ENDPOINT ? " (not advertised by the agent)" : ""));
			});
	}

	/**
	 * {@code session/set_mode}, for an agent that returns the older {@code modes} state
	 * and no mode config option. Codex returns both shapes; an agent written before
	 * {@code configOptions} existed returns only this one. There is no model counterpart:
	 * {@code session/set_model} never became stable ACP, and acp-core 0.80.0 cannot send
	 * it.
	 */
	private Mono<OptionResolution> viaLegacyState(AcpAsyncClient client, DefaultAcpHarnessSession session,
			Attempt attempt, PortableOption option, String value) {
		AdvertisedSessionConfig advertised = session.advertised();
		return switch (option) {
			case MODE -> {
				AcpSchema.SessionModeState state = advertised.findModes();
				yield state == null ? Mono.empty()
						: state.availableModes()
							.stream()
							.filter(m -> matches(value, m.id(), m.name()))
							.findFirst()
							.map(mode -> {
								List<OriginalValue> known = session.originals();
								remember(session, attempt, option, null, state.currentModeId());
								return client
									.setSessionMode(new AcpSchema.SetSessionModeRequest(session.sessionId(), mode.id()))
									.doOnError(error -> notWritten(session, attempt, null, known, error))
									.thenReturn(OptionResolution.applied(option, value, mode.id(),
											Mechanism.SESSION_MODE, "session/set_mode"));
							})
							.orElseGet(Mono::empty);
			}
			case MODEL, PROVIDER -> Mono.empty();
		};
	}

	/**
	 * {@code providers/set}, gated on the agent advertising the capability.
	 *
	 * <p>
	 * {@code providers/list} is deliberately not consulted first. It would only confirm
	 * that the id exists, and setting and reading the error answers the same question in
	 * one call. (Before acp-core 0.80.0 the SDK also spelled the id {@code id} where the
	 * schema, and Codex, say {@code providerId}, so neither method could reach Codex.)
	 */
	private Mono<OptionResolution> viaProviders(AcpAsyncClient client, AcpHarnessSettings settings,
			PortableOption option, String value) {
		if (option != PortableOption.PROVIDER || !supportsProviders(client)) {
			return Mono.empty();
		}
		return client.setProvider(setProviderRequest(value, settings.provider()))
			.thenReturn(OptionResolution.applied(option, value, value, Mechanism.PROVIDERS_SET, "providers/set"));
	}

	/**
	 * A {@code providers/set} carrying only what was configured.
	 */
	// The SDK types apiType and baseUrl as required, as the unstable schema does, but
	// checks neither and omits a null from the JSON. Sending only what was configured
	// leaves the agent to judge a provider without them, as before acp-core 0.80.0.
	@SuppressWarnings("NullAway")
	private static AcpSchema.SetProviderRequest setProviderRequest(String providerId, ProviderSpec provider) {
		return new AcpSchema.SetProviderRequest(providerId, provider.apiType(),
				provider.baseUrl() == null ? null : provider.baseUrl().toString(), provider.headers());
	}

	private boolean supportsProviders(AcpAsyncClient client) {
		try {
			return client.getAgentCapabilities() != null && client.getAgentCapabilities().supportsProviders();
		}
		catch (RuntimeException ex) {
			// Capabilities are only known after initialize(); a client that is not there
			// yet has none.
			return false;
		}
	}

	private Mono<OptionResolution> viaRuntime(AcpHarnessSettings settings, PortableOption option, String value) {
		if (!runtime.appliedOutOfBand(option, settings)) {
			return Mono.empty();
		}
		logger.debug("Runtime '{}' carried {}='{}' outside the protocol", runtime.id(), option.propertyName(), value);
		return Mono.just(OptionResolution.applied(option, value, value, Mechanism.OUT_OF_BAND,
				"applied by the " + runtime.id() + " adapter at launch"));
	}

	private static String noMechanism(DefaultAcpHarnessSession session) {
		return session.advertised().isEmpty() ? "the agent advertised no configurable options"
				: "the agent has no option for it";
	}

	private Mono<OptionResolution> unsupported(PortableOption option, String value, String detail,
			@Nullable Throwable cause) {
		return switch (onUnsupported) {
			case FAIL -> Mono.error(new UnsupportedAcpHarnessOptionException(option.propertyName(), value, runtime.id(),
					detail, cause));
			case WARN -> Mono.fromCallable(() -> {
				warnOnce(option, value, detail);
				return OptionResolution.unsupported(option, value, detail);
			});
			case IGNORE -> Mono.just(OptionResolution.unsupported(option, value, detail));
		};
	}

	private void warnOnce(PortableOption option, String value, String detail) {
		if (warned.add(runtime.id() + '/' + option)) {
			logger.warn(
					"Runtime '{}' cannot honor {}='{}' ({}); continuing with the agent's own default. "
							+ "Set spring.ai.acp.harness.on-unsupported=fail to make this an error.",
					runtime.id(), option.propertyName(), value, detail);
		}
	}

	private static boolean matches(String request, @Nullable String id, @Nullable String name) {
		return request.equalsIgnoreCase(id) || request.equalsIgnoreCase(name);
	}

	private static List<String> concat(List<String> first, List<String> second) {
		List<String> all = new ArrayList<>(first);
		second.stream().filter(s -> !all.contains(s)).forEach(all::add);
		return all;
	}

	private static String rootMessage(Throwable error) {
		Throwable cause = error;
		while (cause.getCause() != null && cause.getCause() != cause) {
			cause = cause.getCause();
		}
		return cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
	}

}
