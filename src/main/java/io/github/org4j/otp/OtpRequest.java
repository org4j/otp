package io.github.org4j.otp;

import org.jspecify.annotations.Nullable;

/**
 * Who asks for or checks a code.
 *
 * @param flow the step the code opens ({@code "sign-up"}, {@code "recovery"}); its codes, limits
 *     and step tokens are its own
 * @param subject who gets the code, a phone number say, normalized: it is compared exactly
 * @param device the requesting device; a code and a step token work only from it. Requests from it
 *     are limited by {@code org4j.otp.devices}
 * @param address the requesting network address, limited by {@code org4j.otp.addresses}
 */
public record OtpRequest(
    String flow, String subject, @Nullable String device, @Nullable String address) {}
