package io.github.org4j.otp;

import org.jspecify.annotations.Nullable;

/**
 * A flow token that was just spent.
 *
 * @param note the note its code was issued with, or null without one
 */
public record SpentFlowToken(@Nullable String note) {}
