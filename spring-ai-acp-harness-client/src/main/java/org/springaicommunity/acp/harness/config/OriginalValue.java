package org.springaicommunity.acp.harness.config;

import org.jspecify.annotations.Nullable;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime.PortableOption;

/**
 * What one of the agent's own settings held before this client first changed it.
 *
 * @param option the portable option it was changed for
 * @param configId the agent's config option, or null for the legacy {@code modes} state
 * @param value what to set to undo the change
 */
public record OriginalValue(PortableOption option, @Nullable String configId, String value) {
}
