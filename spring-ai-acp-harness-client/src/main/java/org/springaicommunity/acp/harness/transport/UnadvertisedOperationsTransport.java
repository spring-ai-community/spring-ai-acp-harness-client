package org.springaicommunity.acp.harness.transport;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;
import org.springaicommunity.acp.harness.protocol.SessionOperation;

import com.agentclientprotocol.sdk.json.TypeRef;
import com.agentclientprotocol.sdk.spec.AcpClientTransport;
import com.agentclientprotocol.sdk.spec.AcpSchema;

import reactor.core.publisher.Mono;

/**
 * Adds to an agent's {@code initialize} answer the session operations it has but does not
 * mention.
 *
 * <p>
 * The SDK checks each optional method against the capabilities the agent advertised and
 * refuses to send one that is missing, with no way round for a method the protocol
 * defines. So an operation an adapter vouches for has to be there when the SDK reads the
 * answer, and the wire is the last place to put it. Nothing else is touched: every other
 * message passes through as it came, and an operation the agent did advertise keeps its
 * own value.
 *
 * @see org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime#unadvertisedOperations()
 */
public final class UnadvertisedOperationsTransport implements AcpClientTransport {

	private static final TypeRef<Map<String, Object>> OBJECT = new TypeRef<>() {
	};

	private static final String INITIALIZE = "initialize";

	private final AcpClientTransport delegate;

	private final Set<SessionOperation> operations;

	/** The id of the initialize request, until its answer has been seen. */
	private volatile @Nullable Object initializeId;

	public UnadvertisedOperationsTransport(AcpClientTransport delegate, Set<SessionOperation> operations) {
		this.delegate = delegate;
		this.operations = Set.copyOf(operations);
	}

	@Override
	public Mono<Void> connect(Function<Mono<AcpSchema.JSONRPCMessage>, Mono<AcpSchema.JSONRPCMessage>> handler) {
		return delegate.connect(inbound -> handler.apply(inbound.map(this::complete)));
	}

	@Override
	public Mono<Void> sendMessage(AcpSchema.JSONRPCMessage message) {
		if (message instanceof AcpSchema.JSONRPCRequest request && INITIALIZE.equals(request.method())) {
			initializeId = request.id();
		}
		return delegate.sendMessage(message);
	}

	private AcpSchema.JSONRPCMessage complete(AcpSchema.JSONRPCMessage message) {
		Object expected = initializeId;
		if (expected == null || !(message instanceof AcpSchema.JSONRPCResponse response)
				|| !String.valueOf(expected).equals(String.valueOf(response.id()))) {
			return message;
		}
		initializeId = null;
		if (response.result() == null) {
			return message;
		}
		Map<String, Object> result = object(response.result());
		Map<String, Object> agent = object(result.get("agentCapabilities"));
		Map<String, Object> session = object(agent.get("sessionCapabilities"));
		for (SessionOperation operation : operations) {
			if (operation == SessionOperation.LOAD) {
				agent.put("loadSession", true);
			}
			else {
				// ACP signals these by presence; the value carries no meaning.
				session.putIfAbsent(operation.capability(), Map.of());
			}
		}
		if (!session.isEmpty()) {
			agent.put("sessionCapabilities", session);
		}
		result.put("agentCapabilities", agent);
		return new AcpSchema.JSONRPCResponse(response.jsonrpc(), response.id(), result, response.error());
	}

	/** A copy that can be added to, since what arrived may be immutable. */
	private Map<String, Object> object(@Nullable Object value) {
		return value == null ? new LinkedHashMap<>() : new LinkedHashMap<>(delegate.unmarshalFrom(value, OBJECT));
	}

	@Override
	public <T> T unmarshalFrom(Object data, TypeRef<T> type) {
		return delegate.unmarshalFrom(data, type);
	}

	@Override
	public <T> T unmarshalParams(Object data, TypeRef<T> type) {
		return delegate.unmarshalParams(data, type);
	}

	@Override
	public List<Integer> protocolVersions() {
		return delegate.protocolVersions();
	}

	@Override
	public void setExceptionHandler(Consumer<Throwable> handler) {
		delegate.setExceptionHandler(handler);
	}

	@Override
	public Mono<Void> awaitTermination() {
		return delegate.awaitTermination();
	}

	@Override
	public void close() {
		delegate.close();
	}

	@Override
	public Mono<Void> closeGracefully() {
		return delegate.closeGracefully();
	}

}
