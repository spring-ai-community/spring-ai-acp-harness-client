package org.springaicommunity.acp.harness.agent;

import org.junit.jupiter.api.condition.EnabledIf;
import org.springaicommunity.acp.harness.codex.CodexRuntime;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;
import org.springaicommunity.acp.harness.test.AcpHarnessProbe;

/**
 * {@link AcpHarnessAgentLiveSuite} against the real Codex ACP adapter. Skipped unless
 * Codex is signed in where it runs: point {@code CODEX_HOME} at a home signed in with an
 * API key.
 */
@EnabledIf("usable")
class CodexAgentLiveTests extends AcpHarnessAgentLiveSuite {

	static boolean usable() {
		return AcpHarnessProbe.isUsable(new CodexRuntime());
	}

	@Override
	protected AcpHarnessRuntime runtime() {
		return new CodexRuntime();
	}

}
