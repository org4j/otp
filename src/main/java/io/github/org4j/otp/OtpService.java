package io.github.org4j.otp;

import io.github.org4j.error.exception.GeneralException;
import io.github.org4j.valkey.ValkeyExceptionStatus;
import io.github.org4j.valkey.ValkeyKeys;
import io.github.org4j.valkey.ValkeyScript;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Issues and checks one-time codes. Each call is one Lua script in Valkey, so the limits hold and a
 * code works once even under concurrent requests. Valkey keeps keyed hashes of the code, the
 * subject, the device, the address and the flow token; only a code's note is kept as given.
 *
 * <p>A flow has its own codes, limits and flow tokens, and names the metrics. The subject is
 * compared exactly, so each spelling of it has limits of its own. A code is compared in any letter
 * case.
 */
public class OtpService {

  private static final Logger log = LoggerFactory.getLogger(OtpService.class);

  private static final SecureRandom RANDOM = new SecureRandom();

  private static final ValkeyScript<List<Object>> ISSUE = script(OtpConstants.ISSUE_SCRIPT);
  private static final ValkeyScript<List<Object>> VERIFY = script(OtpConstants.VERIFY_SCRIPT);
  private static final ValkeyScript<List<Object>> CHECK = script(OtpConstants.CHECK_SCRIPT);
  private static final ValkeyScript<List<Object>> RECORD = script(OtpConstants.RECORD_SCRIPT);
  private static final ValkeyScript<List<Object>> FLOW_TOKEN =
      script(OtpConstants.FLOW_TOKEN_SCRIPT);
  private static final ValkeyScript<List<Object>> SPEND = script(OtpConstants.SPEND_SCRIPT);
  private static final ValkeyScript<List<Object>> WITHDRAW = script(OtpConstants.WITHDRAW_SCRIPT);

  private final ValkeyKeys valkey;
  private final OtpProperties properties;
  private final MeterRegistry meters;
  private final Consumer<OtpLocked> locked;
  private final SecretKeySpec key;
  private final String alphabet;

  /**
   * A service with the given limits that tells no one about lockouts.
   *
   * @throws IllegalStateException if the secret is missing
   */
  public OtpService(ValkeyKeys valkey, OtpProperties properties, MeterRegistry meters) {
    this(valkey, properties, meters, event -> {});
  }

  /**
   * A service with the given limits that hands each new lockout to {@code locked}.
   *
   * @throws IllegalStateException if the secret is missing
   */
  public OtpService(
      ValkeyKeys valkey,
      OtpProperties properties,
      MeterRegistry meters,
      Consumer<OtpLocked> locked) {
    if (properties.secret() == null || properties.secret().isBlank()) {
      throw new IllegalStateException(OtpConstants.SECRET_MISSING);
    }
    alphabet = properties.alphabet() == null ? OtpConstants.DIGITS : properties.alphabet();
    this.valkey = valkey;
    this.properties = properties;
    this.meters = meters;
    this.locked = locked;
    this.key =
        new SecretKeySpec(
            properties.secret().getBytes(StandardCharsets.UTF_8), OtpConstants.HASH_ALGORITHM);
  }

  /**
   * A new code for the subject, replacing any earlier one. The caller delivers it.
   *
   * @return {@code length} characters of the alphabet
   * @throws GeneralException as {@link #issue(OtpRequest)}
   */
  public String issue(String flow, String subject) {
    return issue(new OtpRequest(flow, subject, null, null)).code();
  }

  /**
   * A new code for the subject, bound to the device, replacing any earlier one. The caller delivers
   * it.
   *
   * @throws GeneralException {@link OtpExceptionStatus#OTP_SEND_LIMIT}, {@link
   *     OtpExceptionStatus#OTP_RESEND_TOO_EARLY} or {@link
   *     OtpExceptionStatus#OTP_ATTEMPTS_EXCEEDED}, each with Retry-After; {@link
   *     OtpExceptionStatus#OTP_UNAVAILABLE} without Valkey
   */
  public IssuedCode issue(OtpRequest request) {
    return issue(request, OtpConstants.NO_NOTE);
  }

  /**
   * As {@link #issue(OtpRequest)}, keeping {@code note} with the code; {@link #spendFlowToken}
   * gives it back. The note is stored as given, not hashed: an ID, say, never a secret. An empty
   * note is none.
   *
   * @throws GeneralException as {@link #issue(OtpRequest)}
   */
  public IssuedCode issue(OtpRequest request, String note) {
    return issue(request, note, randomCode());
  }

  /**
   * As {@link #issue(OtpRequest, String)}, with a code the caller chose instead of a random one,
   * such as the known code of a test subject. Its limits, expiry and device are a random code's.
   *
   * @throws GeneralException as {@link #issue(OtpRequest)}
   */
  public IssuedCode issue(OtpRequest request, String note, String code) {
    List<OtpService.Limited> limits = limits(request);
    limits.forEach(this::check);
    ArrayList<Object> args = new ArrayList<Object>();
    args.add(String.valueOf(properties.maxSends()));
    args.add(String.valueOf(properties.sendWindow().toMillis()));
    args.add(codeHash(code, request.device()));
    args.add(String.valueOf(properties.ttl().toMillis()));
    args.add(String.valueOf(properties.maxAttempts()));
    args.add(String.valueOf(properties.resendAfter().toMillis()));
    args.add(note);
    args.addAll(waits(properties.sendWaits()));
    List<Object> result =
        run(
            () ->
                valkey.execute(
                    ISSUE,
                    subjectKeys(
                        request,
                        OtpConstants.KEY_SENDS,
                        OtpConstants.KEY_CODE,
                        OtpConstants.KEY_ATTEMPTS,
                        OtpConstants.KEY_LAST,
                        OtpConstants.KEY_NOTE),
                    args.toArray()));
    switch (status(result)) {
      case -1 -> throw refused(OtpExceptionStatus.OTP_SEND_LIMIT, result);
      case -2 -> throw refused(OtpExceptionStatus.OTP_RESEND_TOO_EARLY, result);
      case -3 -> throw refused(OtpExceptionStatus.OTP_ATTEMPTS_EXCEEDED, result);
      default ->
          meters
              .counter(OtpConstants.METER_ISSUED, OtpConstants.TAG_FLOW, request.flow())
              .increment();
    }
    // The code is out: a failure to count it must not withhold it.
    limits.forEach(this::record);
    return new IssuedCode(code, Instant.now().plus(properties.ttl()));
  }

  /**
   * Withdraws the subject's current code and its note, for a code the caller could not deliver: it
   * opens nothing. The send still counts toward the limits and waits.
   *
   * @throws GeneralException {@link OtpExceptionStatus#OTP_UNAVAILABLE} without Valkey
   */
  public void withdraw(OtpRequest request) {
    run(
        () ->
            valkey.execute(
                WITHDRAW, subjectKeys(request, OtpConstants.KEY_CODE, OtpConstants.KEY_NOTE)));
  }

  /**
   * Accepts the subject's current code once; returning normally means it was right.
   *
   * @throws GeneralException as {@link #verify(OtpRequest, String)}
   */
  public void verify(String flow, String subject, String code) {
    verify(new OtpRequest(flow, subject, null, null), code);
  }

  /**
   * Accepts the subject's current code once, from the device it was issued to; returning normally
   * means it was right. The code's note is dropped.
   *
   * @throws GeneralException {@link OtpExceptionStatus#OTP_INVALID}, {@link
   *     OtpExceptionStatus#OTP_EXPIRED}, {@link OtpExceptionStatus#OTP_ATTEMPTS_EXCEEDED} with
   *     Retry-After (also for the wrong code that locks), or {@link
   *     OtpExceptionStatus#OTP_UNAVAILABLE} without Valkey
   */
  public void verify(OtpRequest request, String code) {
    accept(request, code);
  }

  /**
   * Accepts the code as {@link #verify(OtpRequest, String)} does and opens the flow's next step
   * once, for {@code flow-token-ttl}, to the same subject on the same device. The step replaces the
   * subject's earlier one in the flow and takes over the code's note.
   *
   * @throws IllegalStateException if {@code flow-token-ttl} is not set; the code is not checked
   * @throws GeneralException as {@link #verify(OtpRequest, String)}; {@link
   *     OtpExceptionStatus#OTP_UNAVAILABLE} also when Valkey fails after the code was accepted,
   *     which spends the code
   */
  public IssuedFlowToken verifyForFlowToken(OtpRequest request, String code) {
    Duration ttl = properties.flowTokenTtl();
    if (ttl == null) {
      throw new IllegalStateException(OtpConstants.FLOW_TOKEN_TTL_MISSING);
    }
    String note = accept(request, code);
    byte[] bytes = new byte[OtpConstants.FLOW_TOKEN_BYTES];
    RANDOM.nextBytes(bytes);
    String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    run(
        () ->
            valkey.execute(
                FLOW_TOKEN,
                subjectKeys(request, OtpConstants.KEY_FLOW_TOKEN),
                flowTokenHash(token, request.device()),
                String.valueOf(ttl.toMillis()),
                note == null ? OtpConstants.NO_NOTE : note));
    return new IssuedFlowToken(token, Instant.now().plus(ttl));
  }

  /**
   * Spends a flow token from {@link #verifyForFlowToken}; returning normally means the step may go
   * on.
   *
   * @throws GeneralException {@link OtpExceptionStatus#FLOW_TOKEN_INVALID} if it is missing, spent,
   *     expired, or for another flow, subject or device; {@link OtpExceptionStatus#OTP_UNAVAILABLE}
   *     without Valkey
   */
  public SpentFlowToken spendFlowToken(OtpRequest request, String token) {
    List<Object> result =
        run(
            () ->
                valkey.execute(
                    SPEND,
                    subjectKeys(request, OtpConstants.KEY_FLOW_TOKEN),
                    flowTokenHash(token, request.device())));
    if (status(result) != 1) {
      throw rejected(request.flow(), new GeneralException(OtpExceptionStatus.FLOW_TOKEN_INVALID));
    }
    return new SpentFlowToken(note(result));
  }

  private @Nullable String accept(OtpRequest request, String code) {
    String flow = request.flow();
    long lockout = properties.lockout() == null ? 0 : properties.lockout().toMillis();
    List<Object> result =
        run(
            () ->
                valkey.execute(
                    VERIFY,
                    subjectKeys(
                        request,
                        OtpConstants.KEY_CODE,
                        OtpConstants.KEY_ATTEMPTS,
                        OtpConstants.KEY_NOTE),
                    String.valueOf(properties.maxAttempts()),
                    String.valueOf(properties.sendWindow().toMillis()),
                    codeHash(code, request.device()),
                    String.valueOf(lockout)));
    switch (status(result)) {
      case 1 ->
          meters.counter(OtpConstants.METER_VERIFIED, OtpConstants.TAG_FLOW, flow).increment();
      case -1 -> throw rejected(flow, new GeneralException(OtpExceptionStatus.OTP_INVALID));
      case -2 -> throw rejected(flow, refused(OtpExceptionStatus.OTP_ATTEMPTS_EXCEEDED, result));
      case -3 -> {
        GeneralException e = refused(OtpExceptionStatus.OTP_ATTEMPTS_EXCEEDED, result);
        // A failing listener must not turn the lockout answer into another error.
        try {
          locked.accept(
              new OtpLocked(flow, request.subject(), Instant.now().plus(e.getRetryAfter())));
        } catch (RuntimeException failure) {
          log.warn(OtpConstants.LOG_LOCKED_UNHANDLED, failure.getMessage(), failure);
        }
        throw rejected(flow, e);
      }
      default -> throw rejected(flow, new GeneralException(OtpExceptionStatus.OTP_EXPIRED));
    }
    return note(result);
  }

  private void check(Limited limited) {
    List<Object> result =
        run(
            () ->
                valkey.execute(CHECK, limited.keys(), String.valueOf(limited.limit().maxSends())));
    switch (status(result)) {
      case -1 -> throw refused(OtpExceptionStatus.OTP_SEND_LIMIT, result);
      case -2 -> throw refused(OtpExceptionStatus.OTP_RESEND_TOO_EARLY, result);
      default -> {}
    }
  }

  private void record(Limited limited) {
    ArrayList<Object> args = new ArrayList<Object>();
    args.add(String.valueOf(properties.sendWindow().toMillis()));
    args.add(String.valueOf(limited.limit().resendAfter().toMillis()));
    args.addAll(waits(limited.limit().sendWaits()));
    try {
      valkey.execute(RECORD, limited.keys(), args.toArray());
    } catch (RuntimeException e) {
      log.warn(OtpConstants.LOG_NOT_COUNTED, e.getMessage(), e);
    }
  }

  private record Limited(List<String> keys, OtpProperties.Limit limit) {}

  private List<Limited> limits(OtpRequest request) {
    ArrayList<OtpService.Limited> limits = new ArrayList<Limited>(2);
    if (request.device() != null && properties.devices() != null) {
      limits.add(
          limited(request.flow(), OtpConstants.KEY_DEVICE, request.device(), properties.devices()));
    }
    if (request.address() != null && properties.addresses() != null) {
      limits.add(
          limited(
              request.flow(), OtpConstants.KEY_ADDRESS, request.address(), properties.addresses()));
    }
    return limits;
  }

  private Limited limited(String flow, String kind, String value, OtpProperties.Limit limit) {
    List<String> keys =
        keys(
            flow + ":" + kind,
            hash(kind + ":" + value),
            OtpConstants.KEY_SENDS,
            OtpConstants.KEY_LAST);
    return new Limited(keys, limit);
  }

  private static List<String> waits(@Nullable Map<Integer, Duration> waits) {
    if (waits == null) {
      return List.of();
    }
    ArrayList<String> pairs = new ArrayList<String>();
    new TreeMap<>(waits)
        .forEach(
            (nth, wait) -> {
              pairs.add(String.valueOf(nth));
              pairs.add(String.valueOf(wait.toMillis()));
            });
    return pairs;
  }

  private GeneralException rejected(String flow, GeneralException e) {
    meters
        .counter(
            OtpConstants.METER_REJECTED,
            OtpConstants.TAG_FLOW,
            flow,
            OtpConstants.TAG_REASON,
            e.getStatus().getType())
        .increment();
    return e;
  }

  private static GeneralException refused(OtpExceptionStatus status, List<Object> result) {
    long wait = ((Number) result.get(1)).longValue();
    return new GeneralException(status).retryAfter(Duration.ofMillis(Math.max(1, wait)));
  }

  private static int status(List<Object> result) {
    return ((Number) result.getFirst()).intValue();
  }

  private static @Nullable String note(List<Object> result) {
    return result.size() > 2 ? (String) result.get(2) : null;
  }

  private static List<Object> run(Supplier<List<Object>> script) {
    try {
      return script.get();
    } catch (GeneralException e) {
      if (e.getStatus() != ValkeyExceptionStatus.VALKEY_UNAVAILABLE) {
        throw e;
      }
      // ValkeyKeys has logged why.
      throw new GeneralException(OtpExceptionStatus.OTP_UNAVAILABLE);
    } catch (RuntimeException e) {
      log.warn(OtpConstants.LOG_UNAVAILABLE, e.getMessage(), e);
      throw new GeneralException(OtpExceptionStatus.OTP_UNAVAILABLE);
    }
  }

  // The cast changes only the static type: Spring uses the class to choose a multi-bulk reply.
  @SuppressWarnings("unchecked")
  private static ValkeyScript<List<Object>> script(String path) {
    return ValkeyScript.ofClassPath(path, (Class<List<Object>>) (Class<?>) List.class);
  }

  private List<String> subjectKeys(OtpRequest request, String... parts) {
    return keys(request.flow(), hash(OtpConstants.HASH_SUBJECT + request.subject()), parts);
  }

  private List<String> keys(String namespace, String hashed, String... parts) {
    return Arrays.stream(parts)
        .map(
            part ->
                OtpConstants.KEY_FORMAT.formatted(properties.keyPrefix(), namespace, hashed, part))
        .toList();
  }

  private String randomCode() {
    StringBuilder code = new StringBuilder(properties.length());
    for (int i = 0; i < properties.length(); i++) {
      code.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
    }
    return code.toString();
  }

  // Without a device the hash is 1.0.0's, so codes issued before an upgrade still work.
  private String codeHash(String code, @Nullable String device) {
    String normalized = OtpConstants.HASH_CODE + code.toUpperCase(Locale.ROOT);
    return hash(device == null ? normalized : normalized + OtpConstants.HASH_BOUND_TO + device);
  }

  private String flowTokenHash(String token, @Nullable String device) {
    String bound = OtpConstants.HASH_FLOW_TOKEN + token;
    return hash(device == null ? bound : bound + OtpConstants.HASH_BOUND_TO + device);
  }

  private String hash(String value) {
    try {
      Mac mac = Mac.getInstance(OtpConstants.HASH_ALGORITHM);
      mac.init(key);
      return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }
}
