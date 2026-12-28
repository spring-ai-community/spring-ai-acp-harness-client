package org.springaicommunity.acp.harness.runtime;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Writes the configuration file an adapter provisions for its agent.
 */
public final class ConfigFiles {

	private static final Logger logger = LoggerFactory.getLogger(ConfigFiles.class);

	private ConfigFiles() {
	}

	/**
	 * Replaces {@code file} with {@code content}, creating its directory.
	 * @throws UncheckedIOException naming the file, if it cannot be written
	 */
	public static void write(Path file, String content) {
		try {
			Files.createDirectories(file.getParent());
			Files.writeString(file, content, StandardCharsets.UTF_8);
			logger.debug("Wrote {}", file);
		}
		catch (IOException ex) {
			throw new UncheckedIOException("Could not write " + file, ex);
		}
	}

}
