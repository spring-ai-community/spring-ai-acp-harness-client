package org.springaicommunity.acp.harness.test;

import java.nio.file.Path;
import java.time.Duration;

import org.junit.jupiter.api.io.TempDir;
import org.springaicommunity.acp.harness.client.AcpHarnessClient;
import org.springaicommunity.acp.harness.client.AcpHarnessClientFactory;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;

/**
 * The client against a real JSON-RPC wire, with no subprocess.
 *
 * <p>
 * What this covers that the core's unit tests cannot: those mock {@code AcpAsyncClient},
 * so they prove the turn and resolution logic but never the format. Both of the acp-core
 * gaps this library works around are format gaps, invisible to a mock and reproducible
 * here.
 */
abstract class WireTestSupport {

	@TempDir
	Path workspace;

	static final Duration LIMIT = Duration.ofSeconds(10);

	AcpHarnessSettings.Builder settings() {
		return AcpHarnessSettings.builder("scripted", workspace).timeout(LIMIT);
	}

	AcpHarnessClient connect(ScriptedAcpAgent agent, AcpHarnessSettings settings) {
		return AcpHarnessClientFactory.connect(new ScriptedRuntime(), settings, agent.transport());
	}

	AcpHarnessClient connect(ScriptedAcpAgent agent, AcpHarnessSettings settings,
			org.springaicommunity.acp.harness.process.AcpHarnessLogWatcher watcher) {
		return AcpHarnessClientFactory.connect(new ScriptedRuntime(), settings, agent.transport(),
				org.springaicommunity.acp.harness.observation.AcpHarnessObservations.NONE, watcher);
	}

	/** A watcher over a log written by hand, standing in for one the agent wrote. */
	org.springaicommunity.acp.harness.process.AcpHarnessLogWatcher watcher(java.nio.file.Path logs) {
		org.springaicommunity.acp.harness.process.AcpHarnessLogWatcher watcher = new org.springaicommunity.acp.harness.process.AcpHarnessLogWatcher(
				logs, line -> line.startsWith("FAILED ") ? org.springaicommunity.acp.harness.runtime.AcpHarnessNotice
					.warning(line.substring(7).split(" ")[0], line) : null);
		watcher.start();
		return watcher;
	}

}
