package io.github.org4j.otp;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.time.Duration;
import java.util.Map;
import org.hibernate.validator.constraints.time.DurationMin;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.validation.annotation.Validated;

/**
 * Every limit up to {@code key-prefix} is the service's policy, so each one is required: none has a
 * default, and a missing or unworkable one stops startup, naming the property. Valkey counts time
 * in whole milliseconds, so a lifetime or window shorter than one would expire at once and stops
 * startup too. The rest are optional and, unset, leave 1.0.0's behaviour.
 *
 * @param secret key of the HMAC-SHA256 hashes stored for each code and subject
 * @param length characters in a code, 4 to 10
 * @param ttl how long a code stays valid
 * @param maxAttempts wrong codes allowed in a row, across codes
 * @param maxSends codes sent to one subject in one send window
 * @param sendWindow the window {@code max-sends} counts in, from the first code
 * @param resendAfter how long after a code the next one may be sent; 0 for no wait
 * @param keyPrefix the first part of every Valkey key the library writes
 * @param alphabet the characters a code is made of: digits and capital letters; digits when unset
 * @param lockout how long {@code max-attempts} wrong codes lock the subject; until the send window
 *     ends when unset
 * @param sendWaits after the nth code in a window, the wait before the next, when longer than
 *     {@code resend-after}
 * @param devices limits on codes requested from one device
 * @param addresses limits on codes requested from one network address
 * @param flowTokenTtl how long a flow token stays valid; needed only for flow tokens
 */
@Validated
@ConfigurationProperties(OtpConstants.PROPERTIES_PREFIX)
public record OtpProperties(
    @NotBlank String secret,
    @NotNull @Min(4) @Max(10) Integer length,
    @NotNull @DurationMin(millis = 1) Duration ttl,
    @NotNull @Positive Integer maxAttempts,
    @NotNull @Positive Integer maxSends,
    @NotNull @DurationMin(millis = 1) Duration sendWindow,
    @NotNull @DurationMin(nanos = 0) Duration resendAfter,
    @NotBlank String keyPrefix,
    @Nullable @Pattern(regexp = "[0-9A-Z]{2,}") String alphabet,
    @Nullable @DurationMin(millis = 1) Duration lockout,
    @Nullable Map<@Positive Integer, @NotNull @DurationMin(nanos = 0) Duration> sendWaits,
    @Nullable @Valid Limit devices,
    @Nullable @Valid Limit addresses,
    @Nullable @DurationMin(millis = 1) Duration flowTokenTtl) {

  // Several constructors: Spring binds through this one.
  @ConstructorBinding
  public OtpProperties {}

  /** The 1.0.0 limits: digit codes, locked until the window ends, no device or address limits. */
  public OtpProperties(
      String secret,
      Integer length,
      Duration ttl,
      Integer maxAttempts,
      Integer maxSends,
      Duration sendWindow,
      Duration resendAfter,
      String keyPrefix) {
    this(
        secret,
        length,
        ttl,
        maxAttempts,
        maxSends,
        sendWindow,
        resendAfter,
        keyPrefix,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  /** The 1.1.0 limits: no flow tokens. */
  public OtpProperties(
      String secret,
      Integer length,
      Duration ttl,
      Integer maxAttempts,
      Integer maxSends,
      Duration sendWindow,
      Duration resendAfter,
      String keyPrefix,
      @Nullable String alphabet,
      @Nullable Duration lockout,
      @Nullable Map<Integer, Duration> sendWaits,
      @Nullable Limit devices,
      @Nullable Limit addresses) {
    this(
        secret,
        length,
        ttl,
        maxAttempts,
        maxSends,
        sendWindow,
        resendAfter,
        keyPrefix,
        alphabet,
        lockout,
        sendWaits,
        devices,
        addresses,
        null);
  }

  /**
   * Codes requested from one device or network address, counted in the send window across subjects.
   *
   * @param maxSends codes in one send window
   * @param resendAfter wait after each code; 0 for none
   * @param sendWaits after the nth code, the wait before the next, when longer than {@code
   *     resend-after}
   */
  public record Limit(
      @NotNull @Positive Integer maxSends,
      @NotNull @DurationMin(nanos = 0) Duration resendAfter,
      @Nullable Map<@Positive Integer, @NotNull @DurationMin(nanos = 0) Duration> sendWaits) {}
}
