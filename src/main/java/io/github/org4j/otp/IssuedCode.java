package io.github.org4j.otp;

import java.time.Instant;

/**
 * A new code to deliver, and when it expires.
 *
 * @param code the code to deliver
 * @param expiresAt when it stops working
 */
public record IssuedCode(String code, Instant expiresAt) {

  // The code opens what it guards: keep it out of logs that print the record.
  @Override
  public String toString() {
    return "IssuedCode[expiresAt=" + expiresAt + "]";
  }
}
