package io.github.org4j.otp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

import io.github.org4j.error.GeneralException;
import io.github.org4j.valkey.ValkeyAutoConfiguration;
import io.github.org4j.valkey.ValkeyKeys;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(
    classes = OtpServiceIT.App.class,
    properties = {
      "org4j.valkey.service=otp-service",
      "org4j.otp.secret=test-secret",
      "org4j.otp.length=6",
      "org4j.otp.ttl=5m",
      "org4j.otp.max-attempts=3",
      "org4j.otp.max-sends=2",
      "org4j.otp.send-window=15m",
      "org4j.otp.resend-after=0s",
      "org4j.otp.key-prefix=otp",
      "org4j.otp.step-ttl=5m"
    })
@Testcontainers
class OtpServiceIT {

  private static final String FLOW = "registration";
  private static final String EMAIL = "aziza@example.uz";
  private static final String ACCEPTED = "accepted";

  @Container
  @ServiceConnection(name = "redis")
  static final GenericContainer<?> VALKEY =
      new GenericContainer<>(ResourceBundle.getBundle("images").getString("valkey"))
          .withExposedPorts(6379);

  @Configuration(proxyBeanMethods = false)
  @EnableAutoConfiguration
  static class App {
    @Bean
    SimpleMeterRegistry meters() {
      return new SimpleMeterRegistry();
    }
  }

  @Autowired StringRedisTemplate redis;
  @Autowired OtpService otp;
  @Autowired SimpleMeterRegistry meters;

  @BeforeEach
  void emptyValkey() {
    redis.getConnectionFactory().getConnection().serverCommands().flushAll();
  }

  @Nested
  class Codes {

    @Test
    void aCodeWorksOnce() {
      var code = otp.issue(FLOW, EMAIL);
      otp.verify(FLOW, EMAIL, code);
      assertThatThrownBy(() -> otp.verify(FLOW, EMAIL, code))
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_EXPIRED));
    }

    @Test
    void aCodeWorksOnceEvenUnderConcurrentRequests() throws Exception {
      var code = otp.issue(FLOW, EMAIL);
      assertThat(twentyAtOnce(() -> otp.verify(FLOW, EMAIL, code)))
          .containsOnly(entry(ACCEPTED, 1L), entry(OtpExceptionStatus.OTP_EXPIRED, 19L));
    }

    @Test
    void aNewCodeReplacesTheLastOne() {
      var first = otp.issue(FLOW, EMAIL);
      var second = otp.issue(FLOW, EMAIL);
      if (!first.equals(second)) {
        assertThatThrownBy(() -> otp.verify(FLOW, EMAIL, first))
            .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_INVALID));
      }
      otp.verify(FLOW, EMAIL, second);
    }

    @Test
    void aCodeBelongsToItsFlow() {
      var code = otp.issue(FLOW, EMAIL);
      assertThatThrownBy(() -> otp.verify("password-reset", EMAIL, code))
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_EXPIRED));
      otp.verify(FLOW, EMAIL, code);
    }

    @Test
    void neitherTheCodeNorTheEmailIsStored() {
      var code = otp.issue(FLOW, EMAIL);
      var keys = redis.keys("otp:*");
      assertThat(keys).isNotEmpty().noneMatch(key -> key.contains(EMAIL));
      assertThat(keys.stream().map(key -> redis.opsForValue().get(key))).noneMatch(code::equals);
    }
  }

  @Nested
  class Withdrawing {

    private static final OtpRequest REQUEST = new OtpRequest(FLOW, EMAIL, "key-a", null);

    @Test
    void aWithdrawnCodeOpensNothing() {
      var code = otp.issue(REQUEST, "request-1").code();
      otp.withdraw(REQUEST);
      assertThatThrownBy(() -> otp.verifyForStep(REQUEST, code))
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_EXPIRED));
      assertThat(redis.keys("otp:*"))
          .noneMatch(key -> key.endsWith(":code") || key.endsWith(":note"));
    }

    @Test
    void aWithdrawnCodeStillCountsTowardTheLimits() {
      otp.issue(REQUEST);
      otp.withdraw(REQUEST);
      otp.issue(REQUEST);
      assertThatThrownBy(() -> otp.issue(REQUEST))
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_SEND_LIMIT));
    }

    @Test
    void withdrawingWithNoCodeDoesNothing() {
      otp.withdraw(REQUEST);
      otp.verify(REQUEST, otp.issue(REQUEST).code());
    }
  }

  @Nested
  class Steps {

    private static final OtpRequest REQUEST = new OtpRequest(FLOW, EMAIL, "key-a", null);

    @Test
    void aStepGivesBackItsCodesNoteOnce() {
      var step = otp.verifyForStep(REQUEST, otp.issue(REQUEST, "request-1").code());
      assertThat(otp.spendStep(REQUEST, step.token()).note()).isEqualTo("request-1");
      assertThatThrownBy(() -> otp.spendStep(REQUEST, step.token()))
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_STEP_INVALID));
    }

    @Test
    void aNewCodeDropsTheLastCodesNote() {
      otp.issue(REQUEST, "request-1");
      var step = otp.verifyForStep(REQUEST, otp.issue(REQUEST).code());
      assertThat(otp.spendStep(REQUEST, step.token()).note()).isNull();
    }

    @Test
    void aPlainCheckDropsTheNote() {
      otp.verify(REQUEST, otp.issue(REQUEST, "request-1").code());
      assertThat(redis.keys("otp:*")).noneMatch(key -> key.endsWith(":note"));
    }

    @Test
    void aStepBelongsToItsFlowSubjectAndDevice() {
      var step = otp.verifyForStep(REQUEST, otp.issue(REQUEST).code());
      for (var other :
          List.of(
              new OtpRequest("password-reset", EMAIL, "key-a", null),
              new OtpRequest(FLOW, "another@example.uz", "key-a", null),
              new OtpRequest(FLOW, EMAIL, "key-b", null))) {
        assertThatThrownBy(() -> otp.spendStep(other, step.token()))
            .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_STEP_INVALID));
      }
      otp.spendStep(REQUEST, step.token());
    }

    @Test
    void aNewStepReplacesTheLastOne() {
      var first = otp.verifyForStep(REQUEST, otp.issue(REQUEST).code());
      var second = otp.verifyForStep(REQUEST, otp.issue(REQUEST).code());
      assertThatThrownBy(() -> otp.spendStep(REQUEST, first.token()))
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_STEP_INVALID));
      otp.spendStep(REQUEST, second.token());
    }

    @Test
    void aStepWorksOnceEvenUnderConcurrentRequests() throws Exception {
      var step = otp.verifyForStep(REQUEST, otp.issue(REQUEST).code());
      assertThat(twentyAtOnce(() -> otp.spendStep(REQUEST, step.token())))
          .containsOnly(entry(ACCEPTED, 1L), entry(OtpExceptionStatus.OTP_STEP_INVALID, 19L));
    }

    @Test
    void aStepLivesStepTtl() {
      withService(
          new String[] {"org4j.otp.step-ttl=2m"},
          service -> {
            service.verifyForStep(REQUEST, service.issue(REQUEST).code());
            var key = redis.keys("otp:" + FLOW + ":*:step").iterator().next();
            assertThat(redis.getExpire(key, TimeUnit.MILLISECONDS))
                .isGreaterThan(Duration.ofMinutes(1).toMillis())
                .isLessThanOrEqualTo(Duration.ofMinutes(2).toMillis());
          });
    }

    @Test
    void neitherTheTokenNorTheSubjectIsStored() {
      var step = otp.verifyForStep(REQUEST, otp.issue(REQUEST, "request-1").code());
      var keys = redis.keys("otp:*");
      assertThat(keys).noneMatch(key -> key.contains(EMAIL) || key.contains(step.token()));
      var stepKey = keys.stream().filter(key -> key.endsWith(":step")).findFirst().orElseThrow();
      assertThat(redis.opsForHash().values(stepKey))
          .isNotEmpty()
          .noneMatch(value -> value.toString().contains(step.token()));
    }
  }

  @Nested
  class Limits {

    @Test
    void wrongCodesLockAfterTheLimit() {
      var code = otp.issue(FLOW, EMAIL);
      for (int i = 0; i < 2; i++) {
        assertThatThrownBy(() -> otp.verify(FLOW, EMAIL, wrong(code)))
            .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_INVALID));
      }
      assertThatThrownBy(() -> otp.verify(FLOW, EMAIL, wrong(code)))
          .as("the wrong code that locks says how long to wait")
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_ATTEMPTS_EXCEEDED))
          .satisfies(e -> assertThat(((GeneralException) e).getRetryAfter()).isPositive());
      assertThatThrownBy(() -> otp.verify(FLOW, EMAIL, code))
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_ATTEMPTS_EXCEEDED))
          .satisfies(e -> assertThat(((GeneralException) e).getRetryAfter()).isPositive());
    }

    @Test
    void aNewCodeAfterALockoutStaysLocked() {
      var code = otp.issue(FLOW, EMAIL);
      for (int i = 0; i < 3; i++) {
        assertThatThrownBy(() -> otp.verify(FLOW, EMAIL, wrong(code)))
            .isInstanceOf(GeneralException.class);
      }
      assertThatThrownBy(() -> otp.issue(FLOW, EMAIL))
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_ATTEMPTS_EXCEEDED))
          .satisfies(e -> assertThat(((GeneralException) e).getRetryAfter()).isPositive());
      assertThatThrownBy(() -> otp.verify(FLOW, EMAIL, code))
          .as("not even the right code: guesses per window stay at max-attempts")
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_ATTEMPTS_EXCEEDED));
    }

    @Test
    void wrongCodesCountAcrossCodes() {
      var first = otp.issue(FLOW, EMAIL);
      for (int i = 0; i < 2; i++) {
        assertThatThrownBy(() -> otp.verify(FLOW, EMAIL, wrong(first)))
            .isInstanceOf(GeneralException.class);
      }
      var second = otp.issue(FLOW, EMAIL);
      assertThatThrownBy(() -> otp.verify(FLOW, EMAIL, wrong(second)))
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_ATTEMPTS_EXCEEDED));
      assertThatThrownBy(() -> otp.verify(FLOW, EMAIL, second))
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_ATTEMPTS_EXCEEDED));
    }

    @Test
    void aRightCodeClearsTheWrongOnes() {
      var first = otp.issue(FLOW, EMAIL);
      for (int i = 0; i < 2; i++) {
        assertThatThrownBy(() -> otp.verify(FLOW, EMAIL, wrong(first)))
            .isInstanceOf(GeneralException.class);
      }
      otp.verify(FLOW, EMAIL, first);
      var second = otp.issue(FLOW, EMAIL);
      for (int i = 0; i < 2; i++) {
        assertThatThrownBy(() -> otp.verify(FLOW, EMAIL, wrong(second)))
            .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_INVALID));
      }
      otp.verify(FLOW, EMAIL, second);
    }

    @Test
    void sendsAreCapped() {
      otp.issue(FLOW, EMAIL);
      otp.issue(FLOW, EMAIL);
      assertThatThrownBy(() -> otp.issue(FLOW, EMAIL))
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_SEND_LIMIT))
          .satisfies(
              e ->
                  assertThat(((GeneralException) e).getRetryAfter())
                      .isPositive()
                      .isLessThanOrEqualTo(Duration.ofMinutes(15)));
      otp.issue(FLOW, "another@example.uz");
    }

    @Test
    void aSecondCodeInsideTheCooldownWaits() {
      withService(
          new String[] {"org4j.otp.resend-after=1m"},
          service -> {
            service.issue(FLOW, EMAIL);
            assertThatThrownBy(() -> service.issue(FLOW, EMAIL))
                .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_RESEND_TOO_EARLY))
                .satisfies(
                    e ->
                        assertThat(((GeneralException) e).getRetryAfter())
                            .isPositive()
                            .isLessThanOrEqualTo(Duration.ofMinutes(1)));
          });
    }
  }

  // The identity service's rules from SRS-IDENTITY and BRD BRL-02 to BRL-04; each test names its
  // row.
  @Nested
  class IdentityRules {

    private static final String SIGN_UP = "sign-up";
    private static final String PHONE = "+998901234567";
    private static final String[] RULES = {
      "org4j.otp.alphabet=23456789ABCDEFGHJKLMNPQRSTUVWXYZ",
      "org4j.otp.length=6",
      "org4j.otp.ttl=59s",
      "org4j.otp.max-attempts=3",
      "org4j.otp.lockout=15m",
      "org4j.otp.max-sends=100",
      "org4j.otp.send-window=24h",
      "org4j.otp.resend-after=0s"
    };

    private static OtpRequest from(String device) {
      return new OtpRequest(SIGN_UP, PHONE, device, "10.0.0.1");
    }

    @Test
    void fr01CodesUseTheAlphabetAndReturnTheirExpiry() {
      withService(
          RULES,
          service -> {
            var before = Instant.now();
            var issued = service.issue(from("phone-a"));
            assertThat(issued.code()).matches("[2-9A-HJ-NP-Z]{6}");
            assertThat(issued.expiresAt())
                .isBetween(before.plusSeconds(58), Instant.now().plusSeconds(60));
          });
    }

    @Test
    void fr02ACodeWorksInAnyLetterCaseOnlyOnItsDevice() {
      withService(
          RULES,
          service -> {
            var code = service.issue(from("phone-a")).code();
            assertThatThrownBy(() -> service.verify(from("phone-b"), code))
                .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_INVALID));
            service.verify(from("phone-a"), code.toLowerCase(Locale.ROOT));
          });
    }

    @Test
    void fr02AnEntryThatCannotBeReadIsMissing() {
      withService(
          RULES,
          service -> {
            service.issue(from("phone-a"));
            var key = redis.keys("otp:" + SIGN_UP + ":*:code").iterator().next();
            redis.opsForValue().set(key, "not a hash");
            assertThatThrownBy(() -> service.verify(from("phone-a"), "ABCDEF"))
                .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_EXPIRED));
            redis.delete(key);
            redis.opsForList().leftPush(key, "a list");
            assertThatThrownBy(() -> service.verify(from("phone-a"), "ABCDEF"))
                .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_EXPIRED));
          });
    }

    @Test
    void fr03ThreeWrongCodesLockForFifteenMinutesAndTellTheApp() {
      withContext(
          RULES,
          context -> {
            var events = new ArrayList<OtpLocked>();
            var service =
                new OtpService(
                    context.getBean(ValkeyKeys.class),
                    context.getBean(OtpProperties.class),
                    new SimpleMeterRegistry(),
                    events::add);
            var code = service.issue(from("phone-a")).code();
            for (int i = 0; i < 2; i++) {
              assertThatThrownBy(() -> service.verify(from("phone-a"), wrong(code)))
                  .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_INVALID));
            }
            assertThatThrownBy(() -> service.verify(from("phone-a"), wrong(code)))
                .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_ATTEMPTS_EXCEEDED))
                .satisfies(
                    e ->
                        assertThat(((GeneralException) e).getRetryAfter())
                            .isGreaterThan(Duration.ofMinutes(14))
                            .isLessThanOrEqualTo(Duration.ofMinutes(15)));
            assertThat(events)
                .singleElement()
                .satisfies(
                    event -> {
                      assertThat(event.flow()).isEqualTo(SIGN_UP);
                      assertThat(event.subject()).isEqualTo(PHONE);
                      assertThat(event.until()).isAfter(Instant.now().plus(Duration.ofMinutes(14)));
                    });
            assertThatThrownBy(() -> service.issue(from("phone-a")))
                .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_ATTEMPTS_EXCEEDED));
          });
    }

    @Test
    void fr05ARightCodeOpensOneStepForItsFlowPhoneAndKey() {
      withService(
          concat(RULES, "org4j.otp.step-ttl=5m"),
          service -> {
            var code = service.issue(from("key-a"), "request-1").code();
            var before = Instant.now();
            var step = service.verifyForStep(from("key-a"), code);
            assertThat(step.expiresAt())
                .isBetween(before.plus(Duration.ofMinutes(5)), Instant.now().plusSeconds(300));
            assertThatThrownBy(() -> service.spendStep(from("key-b"), step.token()))
                .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_STEP_INVALID));
            assertThat(service.spendStep(from("key-a"), step.token()).note())
                .isEqualTo("request-1");
            assertThatThrownBy(() -> service.spendStep(from("key-a"), step.token()))
                .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_STEP_INVALID));
          });
    }

    @Test
    void fr04TheWaitGrowsWithTheCodesSent() {
      withService(
          concat(RULES, "org4j.otp.send-waits[3]=5m"),
          service -> {
            for (int i = 0; i < 3; i++) {
              service.issue(from("phone-a"));
            }
            assertThatThrownBy(() -> service.issue(from("phone-a")))
                .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_RESEND_TOO_EARLY))
                .satisfies(
                    e ->
                        assertThat(((GeneralException) e).getRetryAfter())
                            .isGreaterThan(Duration.ofMinutes(4))
                            .isLessThanOrEqualTo(Duration.ofMinutes(5)));
          });
    }

    @Test
    void fr04OneDeviceAndOneAddressAreLimitedAcrossPhones() {
      withService(
          concat(
              RULES,
              "org4j.otp.devices.max-sends=2",
              "org4j.otp.devices.resend-after=0s",
              "org4j.otp.addresses.max-sends=10",
              "org4j.otp.addresses.resend-after=1m"),
          service -> {
            service.issue(new OtpRequest(SIGN_UP, "+998900000001", "phone-a", "10.0.0.1"));
            assertThatThrownBy(
                    () ->
                        service.issue(
                            new OtpRequest(SIGN_UP, "+998900000002", "phone-b", "10.0.0.1")))
                .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_RESEND_TOO_EARLY));
            service.issue(new OtpRequest(SIGN_UP, "+998900000003", "phone-a", "10.0.0.2"));
            assertThatThrownBy(
                    () ->
                        service.issue(
                            new OtpRequest(SIGN_UP, "+998900000004", "phone-a", "10.0.0.3")))
                .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_SEND_LIMIT));
          });
    }
  }

  @Nested
  class Outages {

    @Test
    void withoutValkeyCodesFailClosed() throws Exception {
      int closed;
      try (var socket = new ServerSocket(0)) {
        closed = socket.getLocalPort();
      }
      withService(
          new String[] {"spring.data.redis.port=" + closed, "spring.data.redis.timeout=1s"},
          service ->
              assertThatThrownBy(() -> service.issue(FLOW, EMAIL))
                  .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_UNAVAILABLE)));
    }
  }

  @Nested
  class Metrics {

    @Test
    void theCountersMove() {
      var code = otp.issue(FLOW, EMAIL);
      assertThatThrownBy(() -> otp.verify(FLOW, EMAIL, wrong(code)))
          .isInstanceOf(GeneralException.class);
      otp.verify(FLOW, EMAIL, code);
      assertThat(meters.counter("org4j.otp.issued", "flow", FLOW).count()).isPositive();
      assertThat(meters.counter("org4j.otp.verified", "flow", FLOW).count()).isPositive();
      assertThat(
              meters.counter("org4j.otp.rejected", "flow", FLOW, "reason", "OTP_INVALID").count())
          .isPositive();
    }
  }

  private static void withService(String[] properties, Consumer<OtpService> test) {
    withContext(properties, context -> test.accept(context.getBean(OtpService.class)));
  }

  private static void withContext(String[] properties, Consumer<ApplicationContext> test) {
    new ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                DataRedisAutoConfiguration.class,
                ValkeyAutoConfiguration.class,
                OtpAutoConfiguration.class))
        .withPropertyValues(
            "spring.data.redis.host=" + VALKEY.getHost(),
            "spring.data.redis.port=" + VALKEY.getMappedPort(6379),
            "org4j.valkey.service=otp-service",
            "org4j.otp.secret=test-secret",
            "org4j.otp.length=6",
            "org4j.otp.ttl=5m",
            "org4j.otp.max-attempts=5",
            "org4j.otp.max-sends=3",
            "org4j.otp.send-window=15m",
            "org4j.otp.resend-after=0s",
            "org4j.otp.key-prefix=otp",
            "org4j.otp.step-ttl=5m")
        .withPropertyValues(properties)
        .run(test::accept);
  }

  // Each outcome is ACCEPTED or the status the call failed with.
  private static Map<Object, Long> twentyAtOnce(Runnable call) throws Exception {
    var outcomes = new ConcurrentLinkedQueue<Object>();
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var start = new CountDownLatch(1);
      for (int i = 0; i < 20; i++) {
        pool.submit(
            () -> {
              start.await();
              try {
                call.run();
                outcomes.add(ACCEPTED);
              } catch (GeneralException e) {
                outcomes.add(e.getStatus());
              }
              return null;
            });
      }
      start.countDown();
    }
    return outcomes.stream()
        .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
  }

  private static String[] concat(String[] first, String... more) {
    return Stream.concat(Arrays.stream(first), Arrays.stream(more)).toArray(String[]::new);
  }

  private static String wrong(String code) {
    return code.equals("222222") ? "333333" : "222222";
  }

  private static void assertStatus(Throwable e, OtpExceptionStatus status) {
    assertThat(((GeneralException) e).getStatus()).isEqualTo(status);
  }
}
