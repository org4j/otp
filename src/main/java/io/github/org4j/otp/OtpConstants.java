package io.github.org4j.otp;

/**
 * The library's Valkey keys, scripts, meters and messages; only the properties' prefix is public.
 */
public final class OtpConstants {

  /** Every property of this library starts with it. */
  public static final String PROPERTIES_PREFIX = "org4j.otp";

  static final String KEY_FORMAT = "%s:%s:{%s}:%s";
  static final String KEY_CODE = "code";
  static final String KEY_ATTEMPTS = "attempts";
  static final String KEY_SENDS = "sends";
  static final String KEY_LAST = "last";
  static final String KEY_NOTE = "note";
  static final String KEY_FLOW_TOKEN = "flow-token";
  static final String KEY_DEVICE = "device";
  static final String KEY_ADDRESS = "address";

  static final String HASH_ALGORITHM = "HmacSHA256";
  static final String HASH_CODE = "code:";
  static final String HASH_SUBJECT = "subject:";
  static final String HASH_FLOW_TOKEN = "flow-token:";
  static final String HASH_BOUND_TO = ":device:";

  static final String DIGITS = "0123456789";
  static final String NO_NOTE = "";
  static final int FLOW_TOKEN_BYTES = 32;

  static final String ISSUE_SCRIPT = "otp/issue.lua";
  static final String VERIFY_SCRIPT = "otp/verify.lua";
  static final String CHECK_SCRIPT = "otp/check.lua";
  static final String RECORD_SCRIPT = "otp/record.lua";
  static final String FLOW_TOKEN_SCRIPT = "otp/flow-token.lua";
  static final String SPEND_SCRIPT = "otp/spend.lua";
  static final String WITHDRAW_SCRIPT = "otp/withdraw.lua";

  static final String METER_ISSUED = "org4j.otp.issued";
  static final String METER_VERIFIED = "org4j.otp.verified";
  static final String METER_REJECTED = "org4j.otp.rejected";
  static final String TAG_FLOW = "flow";
  static final String TAG_REASON = "reason";

  static final String LOG_UNAVAILABLE = "One-time codes unavailable: {}";
  static final String LOG_NOT_COUNTED =
      "A code was sent but not counted for its device or address: {}";
  static final String LOG_LOCKED_UNHANDLED = "A lockout listener failed: {}";
  static final String SECRET_MISSING =
      "Set org4j.otp.secret: codes are stored as HMACs keyed with it.";
  static final String FLOW_TOKEN_TTL_MISSING =
      "Set org4j.otp.flow-token-ttl to hand out flow tokens.";

  private OtpConstants() {}
}
