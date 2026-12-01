package io.github.org4j.otp;

import java.time.Instant;

/**
 * A new code. Deliver {@code code} and show the customer only {@code expiresAt}.
 *
 * @param code the code to deliver
 * @param expiresAt when it stops working
 */
public record IssuedCode(String code, Instant expiresAt) {}
