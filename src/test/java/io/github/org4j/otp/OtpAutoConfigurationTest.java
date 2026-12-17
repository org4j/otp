package io.github.org4j.otp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.org4j.error.exception.GeneralException;
import io.github.org4j.valkey.ValkeyKeys;
import io.github.org4j.valkey.ValkeyScript;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentMatchers;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.event.EventListener;

class OtpAutoConfigurationTest {

  private static final String[] LIMITS = {
    "org4j.otp.secret=test-secret",
    "org4j.otp.length=6",
    "org4j.otp.ttl=5m",
    "org4j.otp.max-attempts=5",
    "org4j.otp.max-sends=3",
    "org4j.otp.send-window=15m",
    "org4j.otp.resend-after=60s",
    "org4j.otp.key-prefix=otp"
  };

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withConfiguration(AutoConfigurations.of(OtpAutoConfiguration.class))
          .withBean(ValkeyKeys.class, () -> mock(ValkeyKeys.class));

  static class Heard {
    final List<OtpLocked> events = new ArrayList<>();

    @EventListener
    void on(OtpLocked event) {
      events.add(event);
    }
  }

  @Nested
  class Startup {

    @Test
    void everyLimitSetStarts() {
      runner
          .withPropertyValues(LIMITS)
          .run(context -> assertThat(context).hasSingleBean(OtpService.class));
    }

    @Test
    void aLockoutReachesTheAppsListeners() {
      ValkeyKeys valkey = mock(ValkeyKeys.class);
      when(valkey.execute(
              ArgumentMatchers.<ValkeyScript<List<Long>>>any(), anyList(), any(Object[].class)))
          .thenReturn(List.of(-3L, 60_000L));
      new ApplicationContextRunner()
          .withConfiguration(AutoConfigurations.of(OtpAutoConfiguration.class))
          .withBean(ValkeyKeys.class, () -> valkey)
          .withBean(Heard.class)
          .withPropertyValues(LIMITS)
          .run(
              context -> {
                assertThatThrownBy(
                        () -> context.getBean(OtpService.class).verify("f", "s", "123456"))
                    .isInstanceOf(GeneralException.class);
                assertThat(context.getBean(Heard.class).events)
                    .singleElement()
                    .satisfies(event -> assertThat(event.subject()).isEqualTo("s"));
              });
    }

    @Test
    void withoutValkeyThereIsNoService() {
      new ApplicationContextRunner()
          .withConfiguration(AutoConfigurations.of(OtpAutoConfiguration.class))
          .withPropertyValues(LIMITS)
          .run(context -> assertThat(context).doesNotHaveBean(OtpService.class));
    }

    @Test
    void anAppsOwnServiceIsKept() {
      OtpService own =
          new OtpService(
              mock(ValkeyKeys.class),
              new OtpProperties(
                  "own",
                  6,
                  Duration.ofMinutes(5),
                  5,
                  3,
                  Duration.ofMinutes(15),
                  Duration.ZERO,
                  "otp"),
              new SimpleMeterRegistry());
      runner
          .withPropertyValues(LIMITS)
          .withBean(OtpService.class, () -> own)
          .run(context -> assertThat(context.getBean(OtpService.class)).isSameAs(own));
    }
  }

  @Nested
  class Limits {

    @Test
    void aMissingLimitStopsStartupNamingIt() {
      runner.run(
          context ->
              assertThat(context)
                  .getFailure()
                  .rootCause()
                  .hasMessageContaining("org4j.otp")
                  .hasMessageContaining("secret")
                  .hasMessageContaining("length")
                  .hasMessageContaining("ttl")
                  .hasMessageContaining("maxAttempts")
                  .hasMessageContaining("maxSends")
                  .hasMessageContaining("sendWindow")
                  .hasMessageContaining("resendAfter")
                  .hasMessageContaining("keyPrefix"));
    }

    @ParameterizedTest
    @CsvSource({
      "secret, ' '",
      "length, 3",
      "length, 11",
      "ttl, 0s",
      "max-attempts, 0",
      "max-sends, 0",
      "send-window, 0s",
      "resend-after, -1s",
      "key-prefix, ' '"
    })
    void anUnworkableLimitStopsStartup(String property, String value) {
      runner
          .withPropertyValues(LIMITS)
          .withPropertyValues("org4j.otp." + property + "=" + value)
          .run(context -> assertThat(context).hasFailed());
    }

    @ParameterizedTest
    @CsvSource({
      "alphabet, abcdef",
      "alphabet, 0",
      "alphabet, 0123456789АБ",
      "lockout, 0s",
      "send-waits[0], 1m",
      "send-waits[3], -1s",
      "devices.max-sends, 0",
      "addresses.resend-after, -1s",
      "flow-token-ttl, 0s",
      "flow-token-ttl, 500us"
    })
    void anUnworkableOptionalLimitStopsStartup(String property, String value) {
      runner
          .withPropertyValues(LIMITS)
          .withPropertyValues(
              "org4j.otp.devices.max-sends=5",
              "org4j.otp.devices.resend-after=0s",
              "org4j.otp.addresses.max-sends=5",
              "org4j.otp.addresses.resend-after=0s")
          .withPropertyValues("org4j.otp." + property + "=" + value)
          .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void everyOptionalLimitStarts() {
      runner
          .withPropertyValues(LIMITS)
          .withPropertyValues(
              "org4j.otp.alphabet=23456789ABCDEFGHJKLMNPQRSTUVWXYZ",
              "org4j.otp.lockout=15m",
              "org4j.otp.send-waits[1]=59s",
              "org4j.otp.send-waits[3]=5m",
              "org4j.otp.send-waits[5]=15m",
              "org4j.otp.send-waits[7]=60m",
              "org4j.otp.devices.max-sends=10",
              "org4j.otp.devices.resend-after=59s",
              "org4j.otp.addresses.max-sends=50",
              "org4j.otp.addresses.resend-after=0s",
              "org4j.otp.flow-token-ttl=5m")
          .run(
              context -> {
                OtpProperties properties = context.getBean(OtpProperties.class);
                assertThat(properties.sendWaits()).containsEntry(7, Duration.ofMinutes(60));
                assertThat(properties.flowTokenTtl()).isEqualTo(Duration.ofMinutes(5));
              });
    }

    // Valkey counts in milliseconds: a send window of 0 ms deletes the counters as they are
    // written, so no limit holds, and a lifetime of 0 ms makes every issue fail.
    @ParameterizedTest
    @CsvSource({"ttl", "send-window"})
    void aWindowShorterThanAMillisecondStopsStartup(String property) {
      runner
          .withPropertyValues(LIMITS)
          .withPropertyValues("org4j.otp." + property + "=500us")
          .run(
              context ->
                  assertThat(context)
                      .getFailure()
                      .rootCause()
                      .hasMessageContaining(property.equals("ttl") ? "ttl" : "sendWindow"));
    }

    @Test
    void noWaitBetweenCodesStarts() {
      runner
          .withPropertyValues(LIMITS)
          .withPropertyValues("org4j.otp.resend-after=0s")
          .run(context -> assertThat(context).hasSingleBean(OtpService.class));
    }
  }
}
