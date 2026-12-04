package io.github.org4j.otp;

import java.time.Instant;

/**
 * Published when a wrong code locks a subject.
 *
 * @param flow the flow the subject is locked in
 * @param subject who is locked
 * @param until when the lockout lifts
 */
public record OtpLocked(String flow, String subject, Instant until) {

  // The subject can name a person: keep it out of logs that print the event.
  @Override
  public String toString() {
    return "OtpLocked[flow=" + flow + ", until=" + until + "]";
  }
}
