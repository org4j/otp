package io.github.org4j.otp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

import io.github.org4j.error.exception.GeneralException;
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
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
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
      "org4j.otp.flow-token-ttl=5m"
    })
@Testcontainers
class OtpServiceIT {

  private static final String FLOW = "flow-a";
  private static final String SUBJECT = "subject-1";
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
      String code = otp.issue(FLOW, SUBJECT);
      otp.verify(FLOW, SUBJECT, code);
      assertThatThrownBy(() -> otp.verify(FLOW, SUBJECT, code))
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_EXPIRED));
    }

    @Test
    void aCodeWorksOnceEvenUnderConcurrentRequests() throws Exception {
      String code = otp.issue(FLOW, SUBJECT);
      assertThat(twentyAtOnce(() -> otp.verify(FLOW, SUBJECT, code)))
          .containsOnly(entry(ACCEPTED, 1L), entry(OtpExceptionStatus.OTP_EXPIRED, 19L));
    }

    @Test
    void aNewCodeReplacesTheLastOne() {
      String first = otp.issue(FLOW, SUBJECT);
      String second = otp.issue(FLOW, SUBJECT);
      if (!first.equals(second)) {
        assertThatThrownBy(() -> otp.verify(FLOW, SUBJECT, first))
            .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_INVALID));
      }
      otp.verify(FLOW, SUBJECT, second);
    }

    @Test
    void aChosenCodeWorksAsARandomOneDoes() {
      OtpRequest request = new OtpRequest(FLOW, SUBJECT, null, null);
      IssuedCode issued = otp.issue(request, "", "TEST42");

      assertThat(issued.code()).isEqualTo("TEST42");
      assertThatThrownBy(() -> otp.verify(FLOW, SUBJECT, "OTHER1"))
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_INVALID));
      otp.verify(FLOW, SUBJECT, "test42");
    }

    @Test
    void aCodeBelongsToItsFlow() {
      String code = otp.issue(FLOW, SUBJECT);
      assertThatThrownBy(() -> otp.verify("flow-b", SUBJECT, code))
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_EXPIRED));
      otp.verify(FLOW, SUBJECT, code);
    }

    @Test
    void neitherTheCodeNorTheSubjectIsStored() {
      String code = otp.issue(FLOW, SUBJECT);
      Set<String> keys = redis.keys("otp:*");
      assertThat(keys).isNotEmpty().noneMatch(key -> key.contains(SUBJECT));
      assertThat(keys.stream().map(key -> redis.opsForValue().get(key))).noneMatch(code::equals);
    }
  }

  @Nested
  class Withdrawing {

    private static final OtpRequest REQUEST = new OtpRequest(FLOW, SUBJECT, "device-a", null);

    @Test
    void aWithdrawnCodeOpensNothing() {
      String code = otp.issue(REQUEST, "request-1").code();
      otp.withdraw(REQUEST);
      assertThatThrownBy(() -> otp.verifyForFlowToken(REQUEST, code))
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
  class FlowTokens {

    private static final OtpRequest REQUEST = new OtpRequest(FLOW, SUBJECT, "device-a", null);

    @Test
    void aFlowTokenGivesBackItsCodesNoteOnce() {
      IssuedFlowToken flowToken =
          otp.verifyForFlowToken(REQUEST, otp.issue(REQUEST, "request-1").code());
      assertThat(otp.spendFlowToken(REQUEST, flowToken.token()).note()).isEqualTo("request-1");
      assertThatThrownBy(() -> otp.spendFlowToken(REQUEST, flowToken.token()))
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.FLOW_TOKEN_INVALID));
    }

    @Test
    void aNewCodeDropsTheLastCodesNote() {
      otp.issue(REQUEST, "request-1");
      IssuedFlowToken flowToken = otp.verifyForFlowToken(REQUEST, otp.issue(REQUEST).code());
      assertThat(otp.spendFlowToken(REQUEST, flowToken.token()).note()).isNull();
    }

    @Test
    void aPlainCheckDropsTheNote() {
      otp.verify(REQUEST, otp.issue(REQUEST, "request-1").code());
      assertThat(redis.keys("otp:*")).noneMatch(key -> key.endsWith(":note"));
    }

    @Test
    void aFlowTokenBelongsToItsFlowSubjectAndDevice() {
      IssuedFlowToken flowToken = otp.verifyForFlowToken(REQUEST, otp.issue(REQUEST).code());
      for (OtpRequest other :
          List.of(
              new OtpRequest("flow-b", SUBJECT, "device-a", null),
              new OtpRequest(FLOW, "subject-2", "device-a", null),
              new OtpRequest(FLOW, SUBJECT, "device-b", null))) {
        assertThatThrownBy(() -> otp.spendFlowToken(other, flowToken.token()))
            .satisfies(e -> assertStatus(e, OtpExceptionStatus.FLOW_TOKEN_INVALID));
      }
      otp.spendFlowToken(REQUEST, flowToken.token());
    }

    @Test
    void aNewFlowTokenReplacesTheLastOne() {
      IssuedFlowToken first = otp.verifyForFlowToken(REQUEST, otp.issue(REQUEST).code());
      IssuedFlowToken second = otp.verifyForFlowToken(REQUEST, otp.issue(REQUEST).code());
      assertThatThrownBy(() -> otp.spendFlowToken(REQUEST, first.token()))
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.FLOW_TOKEN_INVALID));
      otp.spendFlowToken(REQUEST, second.token());
    }

    @Test
    void aFlowTokenWorksOnceEvenUnderConcurrentRequests() throws Exception {
      IssuedFlowToken flowToken = otp.verifyForFlowToken(REQUEST, otp.issue(REQUEST).code());
      assertThat(twentyAtOnce(() -> otp.spendFlowToken(REQUEST, flowToken.token())))
          .containsOnly(entry(ACCEPTED, 1L), entry(OtpExceptionStatus.FLOW_TOKEN_INVALID, 19L));
    }

    @Test
    void aFlowTokenLivesItsTtl() {
      withService(
          new String[] {"org4j.otp.flow-token-ttl=2m"},
          service -> {
            service.verifyForFlowToken(REQUEST, service.issue(REQUEST).code());
            String key = redis.keys("otp:" + FLOW + ":*:flow-token").iterator().next();
            assertThat(redis.getExpire(key, TimeUnit.MILLISECONDS))
                .isGreaterThan(Duration.ofMinutes(1).toMillis())
                .isLessThanOrEqualTo(Duration.ofMinutes(2).toMillis());
          });
    }

    @Test
    void neitherTheTokenNorTheSubjectIsStored() {
      IssuedFlowToken flowToken =
          otp.verifyForFlowToken(REQUEST, otp.issue(REQUEST, "request-1").code());
      Set<String> keys = redis.keys("otp:*");
      assertThat(keys).noneMatch(key -> key.contains(SUBJECT) || key.contains(flowToken.token()));
      String flowTokenKey =
          keys.stream().filter(key -> key.endsWith(":flow-token")).findFirst().orElseThrow();
      assertThat(redis.opsForHash().values(flowTokenKey))
          .isNotEmpty()
          .noneMatch(value -> value.toString().contains(flowToken.token()));
    }
  }

  @Nested
  class Limits {

    @Test
    void wrongCodesLockAfterTheLimit() {
      String code = otp.issue(FLOW, SUBJECT);
      for (int i = 0; i < 2; i++) {
        assertThatThrownBy(() -> otp.verify(FLOW, SUBJECT, wrong(code)))
            .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_INVALID));
      }
      assertThatThrownBy(() -> otp.verify(FLOW, SUBJECT, wrong(code)))
          .as("the wrong code that locks says how long to wait")
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_ATTEMPTS_EXCEEDED))
          .satisfies(e -> assertThat(((GeneralException) e).getRetryAfter()).isPositive());
      assertThatThrownBy(() -> otp.verify(FLOW, SUBJECT, code))
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_ATTEMPTS_EXCEEDED))
          .satisfies(e -> assertThat(((GeneralException) e).getRetryAfter()).isPositive());
    }

    @Test
    void aNewCodeAfterALockoutStaysLocked() {
      String code = otp.issue(FLOW, SUBJECT);
      for (int i = 0; i < 3; i++) {
        assertThatThrownBy(() -> otp.verify(FLOW, SUBJECT, wrong(code)))
            .isInstanceOf(GeneralException.class);
      }
      assertThatThrownBy(() -> otp.issue(FLOW, SUBJECT))
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_ATTEMPTS_EXCEEDED))
          .satisfies(e -> assertThat(((GeneralException) e).getRetryAfter()).isPositive());
      assertThatThrownBy(() -> otp.verify(FLOW, SUBJECT, code))
          .as("not even the right code: guesses per window stay at max-attempts")
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_ATTEMPTS_EXCEEDED));
    }

    @Test
    void wrongCodesCountAcrossCodes() {
      String first = otp.issue(FLOW, SUBJECT);
      for (int i = 0; i < 2; i++) {
        assertThatThrownBy(() -> otp.verify(FLOW, SUBJECT, wrong(first)))
            .isInstanceOf(GeneralException.class);
      }
      String second = otp.issue(FLOW, SUBJECT);
      assertThatThrownBy(() -> otp.verify(FLOW, SUBJECT, wrong(second)))
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_ATTEMPTS_EXCEEDED));
      assertThatThrownBy(() -> otp.verify(FLOW, SUBJECT, second))
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_ATTEMPTS_EXCEEDED));
    }

    @Test
    void aRightCodeClearsTheWrongOnes() {
      String first = otp.issue(FLOW, SUBJECT);
      for (int i = 0; i < 2; i++) {
        assertThatThrownBy(() -> otp.verify(FLOW, SUBJECT, wrong(first)))
            .isInstanceOf(GeneralException.class);
      }
      otp.verify(FLOW, SUBJECT, first);
      String second = otp.issue(FLOW, SUBJECT);
      for (int i = 0; i < 2; i++) {
        assertThatThrownBy(() -> otp.verify(FLOW, SUBJECT, wrong(second)))
            .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_INVALID));
      }
      otp.verify(FLOW, SUBJECT, second);
    }

    @Test
    void sendsAreCapped() {
      otp.issue(FLOW, SUBJECT);
      otp.issue(FLOW, SUBJECT);
      assertThatThrownBy(() -> otp.issue(FLOW, SUBJECT))
          .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_SEND_LIMIT))
          .satisfies(
              e ->
                  assertThat(((GeneralException) e).getRetryAfter())
                      .isPositive()
                      .isLessThanOrEqualTo(Duration.ofMinutes(15)));
      otp.issue(FLOW, "subject-2");
    }

    @Test
    void aSecondCodeInsideTheCooldownWaits() {
      withService(
          new String[] {"org4j.otp.resend-after=1m"},
          service -> {
            service.issue(FLOW, SUBJECT);
            assertThatThrownBy(() -> service.issue(FLOW, SUBJECT))
                .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_RESEND_TOO_EARLY))
                .satisfies(
                    e ->
                        assertThat(((GeneralException) e).getRetryAfter())
                            .isPositive()
                            .isLessThanOrEqualTo(Duration.ofMinutes(1)));
          });
    }
  }

  // The optional limits: alphabet, lockout, send waits, devices and addresses.
  @Nested
  class Options {

    private static final String[] OPTIONS = {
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
      return new OtpRequest(FLOW, SUBJECT, device, "10.0.0.1");
    }

    @Test
    void codesUseTheAlphabetAndReturnTheirExpiry() {
      withService(
          OPTIONS,
          service -> {
            Instant before = Instant.now();
            IssuedCode issued = service.issue(from("device-a"));
            assertThat(issued.code()).matches("[2-9A-HJ-NP-Z]{6}");
            assertThat(issued.expiresAt())
                .isBetween(before.plusSeconds(58), Instant.now().plusSeconds(60));
          });
    }

    @Test
    void aCodeWorksInAnyLetterCaseOnlyOnItsDevice() {
      withService(
          OPTIONS,
          service -> {
            String code = service.issue(from("device-a")).code();
            assertThatThrownBy(() -> service.verify(from("device-b"), code))
                .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_INVALID));
            service.verify(from("device-a"), code.toLowerCase(Locale.ROOT));
          });
    }

    @Test
    void anEntryThatCannotBeReadIsMissing() {
      withService(
          OPTIONS,
          service -> {
            service.issue(from("device-a"));
            String key = redis.keys("otp:" + FLOW + ":*:code").iterator().next();
            redis.opsForValue().set(key, "not a hash");
            assertThatThrownBy(() -> service.verify(from("device-a"), "ABCDEF"))
                .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_EXPIRED));
            redis.delete(key);
            redis.opsForList().leftPush(key, "a list");
            assertThatThrownBy(() -> service.verify(from("device-a"), "ABCDEF"))
                .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_EXPIRED));
          });
    }

    @Test
    void wrongCodesLockForTheLockoutAndTellTheApp() {
      withContext(
          OPTIONS,
          context -> {
            ArrayList<OtpLocked> events = new ArrayList<OtpLocked>();
            OtpService service =
                new OtpService(
                    context.getBean(ValkeyKeys.class),
                    context.getBean(OtpProperties.class),
                    new SimpleMeterRegistry(),
                    events::add);
            String code = service.issue(from("device-a")).code();
            for (int i = 0; i < 2; i++) {
              assertThatThrownBy(() -> service.verify(from("device-a"), wrong(code)))
                  .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_INVALID));
            }
            assertThatThrownBy(() -> service.verify(from("device-a"), wrong(code)))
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
                      assertThat(event.flow()).isEqualTo(FLOW);
                      assertThat(event.subject()).isEqualTo(SUBJECT);
                      assertThat(event.until()).isAfter(Instant.now().plus(Duration.ofMinutes(14)));
                    });
            assertThatThrownBy(() -> service.issue(from("device-a")))
                .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_ATTEMPTS_EXCEEDED));
          });
    }

    @Test
    void theWaitGrowsWithTheCodesSent() {
      withService(
          concat(OPTIONS, "org4j.otp.send-waits[3]=5m"),
          service -> {
            for (int i = 0; i < 3; i++) {
              service.issue(from("device-a"));
            }
            assertThatThrownBy(() -> service.issue(from("device-a")))
                .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_RESEND_TOO_EARLY))
                .satisfies(
                    e ->
                        assertThat(((GeneralException) e).getRetryAfter())
                            .isGreaterThan(Duration.ofMinutes(4))
                            .isLessThanOrEqualTo(Duration.ofMinutes(5)));
          });
    }

    @Test
    void oneDeviceAndOneAddressAreLimitedAcrossSubjects() {
      withService(
          concat(
              OPTIONS,
              "org4j.otp.devices.max-sends=2",
              "org4j.otp.devices.resend-after=0s",
              "org4j.otp.addresses.max-sends=10",
              "org4j.otp.addresses.resend-after=1m"),
          service -> {
            service.issue(new OtpRequest(FLOW, "subject-1", "device-a", "10.0.0.1"));
            assertThatThrownBy(
                    () -> service.issue(new OtpRequest(FLOW, "subject-2", "device-b", "10.0.0.1")))
                .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_RESEND_TOO_EARLY));
            service.issue(new OtpRequest(FLOW, "subject-3", "device-a", "10.0.0.2"));
            assertThatThrownBy(
                    () -> service.issue(new OtpRequest(FLOW, "subject-4", "device-a", "10.0.0.3")))
                .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_SEND_LIMIT));
          });
    }
  }

  @Nested
  class Outages {

    @Test
    void withoutValkeyCodesFailClosed() throws Exception {
      int closed;
      try (ServerSocket socket = new ServerSocket(0)) {
        closed = socket.getLocalPort();
      }
      withService(
          new String[] {"spring.data.redis.port=" + closed, "spring.data.redis.timeout=1s"},
          service ->
              assertThatThrownBy(() -> service.issue(FLOW, SUBJECT))
                  .satisfies(e -> assertStatus(e, OtpExceptionStatus.OTP_UNAVAILABLE)));
    }
  }

  @Nested
  class Metrics {

    @Test
    void theCountersMove() {
      String code = otp.issue(FLOW, SUBJECT);
      assertThatThrownBy(() -> otp.verify(FLOW, SUBJECT, wrong(code)))
          .isInstanceOf(GeneralException.class);
      otp.verify(FLOW, SUBJECT, code);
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
            "org4j.otp.flow-token-ttl=5m")
        .withPropertyValues(properties)
        .run(test::accept);
  }

  // Each outcome is ACCEPTED or the status the call failed with.
  private static Map<Object, Long> twentyAtOnce(Runnable call) throws Exception {
    ConcurrentLinkedQueue<Object> outcomes = new ConcurrentLinkedQueue<Object>();
    try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
      CountDownLatch start = new CountDownLatch(1);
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
