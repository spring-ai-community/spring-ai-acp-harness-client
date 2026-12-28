package org.springaicommunity.acp.harness.mcp;

/**
 * Where an agent keeps the MCP servers a session declares. See {@link #mcpScope()}.
 */
public enum McpScope {

	/** Each session's servers are its own. */
	SESSION,

	/** One client per server name, shared by every session in the process. */
	PROCESS

}
