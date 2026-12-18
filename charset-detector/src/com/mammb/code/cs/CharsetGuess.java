package com.mammb.code.cs;

import java.nio.charset.Charset;

/**
 * Result of charset detection.
 *
 * @param charset detected charset
 * @param unitBytes minimum code-unit size in bytes (1 for UTF-8/MS932, 2 for UTF-16, 4 for UTF-32)
 * @param confidence confidence score in the range {@code 0.0..1.0}
 * @param hasBom {@code true} if determined from a Byte Order Mark
 * @param resolvedOffset byte offset at which the guess was finalized (or BOM length / processed bytes)
 */
public record CharsetGuess(
    Charset charset,
    int unitBytes,
    double confidence,
    boolean hasBom,
    long resolvedOffset
) { }
