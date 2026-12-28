package org.springaicommunity.acp.harness.session;

import java.util.List;

import org.jspecify.annotations.Nullable;
import org.springaicommunity.acp.harness.config.AdvertisedSessionConfig;
import org.springaicommunity.acp.harness.config.SessionConfiguration;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;

import com.agentclientprotocol.sdk.spec.AcpSchema;

import reactor.core.publisher.Flux;

/**
 * One ACP conversation, as an application sees it: the name it chose, the id the agent
 * issued, and what the agent is set to there.
 *
 * <p>
 * Read-only. A session is opened, prompted and closed through {@code AcpHarnessClient}
 * and {@link AcpHarnessSessions}, and its options change with a turn's.
 */
public interface AcpHarnessSession {

	/** The name the application chose. */
	String name();

	/** The id the agent issued. */
	String sessionId();

	/** Who this session was opened for; null for a session opened on nobody's behalf. */
	@Nullable
	SessionPrincipal principal();

	/**
	 * What the agent sends on this session while no turn is running there, for a caller
	 * acting for {@code caller} (null for nobody).
	 *
	 * <p>
	 * An agent may write to a session nobody prompted: OpenCode 2.3 runs a turn of its
	 * own when a background subagent reports back after the turn that started it has
	 * ended, and streams the agent's reply then. Those updates arrive here, mapped as a
	 * turn's are, and are delivered to whoever is subscribed when they arrive; with
	 * nobody subscribed they are dropped.
	 *
	 * <p>
	 * Never emits a terminal event: the agent says when such a turn starts or ends in no
	 * way the protocol defines. Completes when the session is closed or forgotten.
	 * @throws SessionOwnershipException if the session belongs to someone else
	 */
	Flux<AcpHarnessEvent> unprompted(@Nullable SessionPrincipal caller);

	/**
	 * What the agent advertised when this session was created: the options it will
	 * accept, and the values it has for each.
	 */
	AdvertisedSessionConfig advertised();

	/**
	 * What the negotiated tier actually managed to apply. An application that asked for a
	 * model and got {@code on-unsupported: warn} can find out here which model it is
	 * really talking to.
	 */
	SessionConfiguration configuration();

	/**
	 * The agent's current configuration, as last observed. Seeded from
	 * {@link #advertised()} and refreshed by every {@code session/set_config_option}
	 * response and {@code config_option_update}.
	 */
	List<AcpSchema.SessionConfigOption> configOptions();

}
