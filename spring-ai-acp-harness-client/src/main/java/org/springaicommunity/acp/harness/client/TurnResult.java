package org.springaicommunity.acp.harness.client;

import org.jspecify.annotations.Nullable;
import org.springaicommunity.acp.harness.AcpHarnessClientException;
import org.springaicommunity.acp.harness.client.AcpHarnessClient.AcpHarnessResponse;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;

/** A turn's events, added up into its answer. */
final class TurnResult {

	private final StringBuilder content = new StringBuilder();

	private AcpHarnessEvent.@Nullable Completed completion;

	private AcpHarnessEvent.@Nullable Failed failure;

	void accept(AcpHarnessEvent event) {
		switch (event) {
			case AcpHarnessEvent.Text text -> this.content.append(text.text());
			case AcpHarnessEvent.Completed completed -> this.completion = completed;
			case AcpHarnessEvent.Failed failed -> this.failure = failed;
			default -> {
			}
		}
	}

	AcpHarnessResponse response() {
		if (this.failure != null) {
			throw new AcpHarnessClientException("Agent turn failed", this.failure.cause());
		}
		if (this.completion == null) {
			// Would mean the terminal-event contract was broken upstream.
			throw new AcpHarnessClientException("Agent turn ended without a terminal event");
		}
		return new Response(this.content.toString(), this.completion);
	}

	private record Response(String content, AcpHarnessEvent.Completed completion) implements AcpHarnessResponse {
	}

}
