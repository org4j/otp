package io.github.org4j.otp;

import java.time.Instant;

/**
 * A step token. The client sends {@code token} with the flow's next step; show it only {@code
 * expiresAt}.
 *
 * @param token spend it with {@link OtpService#spendStep}
 * @param expiresAt when it stops working
 */
public record IssuedStep(String token, Instant expiresAt) {

  // The token opens the next step: keep it out of logs that print the record.
  @Override
  public String toString() {
    return "IssuedStep[expiresAt=" + expiresAt + "]";
  }
}
