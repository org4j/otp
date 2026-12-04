# otp

One-time codes for any module. Each issue and each check is one Lua script in Valkey, so the limits
hold and a code works once, even under concurrent requests.

```groovy
implementation libs.otp // needs Valkey (org4j.valkey.* and spring.data.redis.*)
```

```java
var code = otp.issue("registration", email); // the caller delivers it
otp.verify("registration", email, typedCode); // returns normally if right; never twice
```

The subject is compared exactly. Normalize it before both calls (lower-case an email, say), or each
spelling gets limits of its own.

With a device and network address, a code works only from that device, and requests are also
limited per device and per address:

```java
var request = new OtpRequest("sign-up", phone, deviceId, clientIp);
var issued = otp.issue(request); // issued.code() to send, issued.expiresAt() to show
otp.verify(request, typedCode);
```

Listen for `OtpLocked` (an application event) to tell the customer about a lockout.

A right code can open the flow's next step instead. The step token works once, for `step-ttl`,
from the same subject and device, and gives back the note the code was issued with:

```java
var issued = otp.issue(request, requestId); // the note: an ID, never a secret
var step = otp.verifyForStep(request, typedCode); // step.token() to the client, step.expiresAt()
var spent = otp.spendStep(request, step.token()); // later, before the next step goes on
spent.note(); // requestId, or null if the code had none
```

## How a code behaves

| When | Then |
|---|---|
| a code is issued | it replaces the subject's last code in that flow and lives `ttl` |
| the right code is checked | it is accepted once and the wrong guesses are cleared |
| two requests check the same code at once | one is accepted, the other gets `OTP_EXPIRED` |
| a code is checked in another flow | `OTP_EXPIRED`: each flow has its own codes and limits |
| a code is checked from another device | `OTP_INVALID`, and it counts as a wrong code |
| a code is typed in lower case | accepted |
| the stored entry can't be read | `OTP_EXPIRED`, as if missing |
| `max-attempts` wrong codes in a row, across codes | locked for `lockout` (else until the send window ends): no new code, not even the right one. That last wrong code already gets `OTP_ATTEMPTS_EXCEEDED`, and `OtpLocked` is published |
| `max-sends` codes in a send window | no more codes until the window ends |
| a code was sent less than `resend-after` ago, or less than `send-waits[n]` after the nth | no new code yet |
| a device or address reaches its own `max-sends` or wait | no new code for any subject from it |
| Valkey can't be reached | nothing is issued or accepted, `OTP_UNAVAILABLE` |

## How a step token behaves

| When | Then |
|---|---|
| a code is issued with a note | the note lives as long as the code; a new code without one drops it |
| the code is accepted by `verify` | its note is dropped |
| the code is accepted by `verifyForStep` | a step token for `step-ttl` replaces the subject's last one in that flow, and takes the note |
| the step token is spent | the step may go on, once; the note comes back |
| it is spent again, after `step-ttl`, or in another flow, for another subject or from another device | `OTP_STEP_INVALID` |
| two requests spend it at once | one goes on, the other gets `OTP_STEP_INVALID` |
| `step-ttl` is not set | `verifyForStep` throws `IllegalStateException` before checking the code |
| Valkey fails after the code was accepted | `OTP_UNAVAILABLE`, and the code is spent: ask for a new one |

## What Valkey keeps

| Key | Value |
|---|---|
| `<key-prefix>:<flow>:{<subject hash>}:code` | hash of the current code, for `ttl` |
| `…:attempts` | wrong codes in this send window |
| `…:sends` | codes sent in this send window |
| `…:last` | set for the wait after a code |
| `…:note` | the code's note as given, for `ttl` |
| `…:step` | hash of the step token, and the note, for `step-ttl` |
| `<key-prefix>:<flow>:device:{<device hash>}:sends`, `…:last` | the same for a device; `address` for a network address |

Every hash is HMAC-SHA256 keyed with `org4j.otp.secret`, with `code:`, `subject:`, `device:`,
`address:` or `step:` before hashing, so nothing stored can be read back but the note; the hash of a
code or a step token includes its device.
Hashes are compared in constant time. A subject's keys share one hash tag, so the scripts run on a
Valkey Cluster too.

## Properties

The first eight have no default: each is the service's policy, so the service sets every one. The
rest are optional and, unset, keep 1.0.0's behaviour. A missing or unworkable value stops startup,
naming the property.

| Property | What |
|---|---|
| `org4j.otp.secret` | key of the stored hashes, from Vault |
| `org4j.otp.length` | characters in a code, 4 to 10 |
| `org4j.otp.ttl` | how long a code stays valid; at least `1ms` |
| `org4j.otp.max-attempts` | wrong codes allowed per send window |
| `org4j.otp.max-sends` | codes sent to one subject per send window |
| `org4j.otp.send-window` | the window sends and wrong codes count in; at least `1ms` |
| `org4j.otp.resend-after` | wait between two codes; `0s` for none |
| `org4j.otp.key-prefix` | first part of every Valkey key |
| `org4j.otp.alphabet` | characters of a code, digits and capital letters; digits if unset |
| `org4j.otp.lockout` | how long `max-attempts` wrong codes lock; until the send window ends if unset |
| `org4j.otp.send-waits[n]` | wait after the nth code in a window, when longer than `resend-after` |
| `org4j.otp.devices.max-sends`, `.resend-after`, `.send-waits[n]` | the same limits per device, across subjects |
| `org4j.otp.addresses.max-sends`, `.resend-after`, `.send-waits[n]` | the same limits per network address |
| `org4j.otp.step-ttl` | how long a step token stays valid; needed only for step tokens |

Device and address limits are checked before the code and counted after it is issued, so a few
concurrent requests can pass the same last slot.

## Errors

| Code | Status | When |
|---|---|---|
| `OTP_EXPIRED` | 410 | the code expired, was used, or was never sent |
| `OTP_INVALID` | 400 | the code is wrong |
| `OTP_ATTEMPTS_EXCEEDED` | 429 | too many wrong codes in this window; `Retry-After` |
| `OTP_SEND_LIMIT` | 429 | too many codes sent in this window; `Retry-After` |
| `OTP_RESEND_TOO_EARLY` | 429 | a code was just sent; `Retry-After` |
| `OTP_UNAVAILABLE` | 503 | Valkey can't be reached |
| `OTP_STEP_INVALID` | 400 | the step token is missing, spent, expired, or another flow's, subject's or device's |

## Customer identity (SRS-IDENTITY)

The code rules of [org4j/identity's SRS](https://github.com/org4j/identity/blob/1.x/docs/srs.md):

```yaml
org4j.otp:
  alphabet: 23456789ABCDEFGHJKLMNPQRSTUVWXYZ # BRL-02: no I or O, no Cyrillic
  length: 6
  ttl: 59s
  max-attempts: 3        # BRL-03
  lockout: 15m
  send-window: 24h       # BRL-04: the count resets 24 hours after the first code
  max-sends: 100         # no hard cap in BRL-04; the waits below bound it
  resend-after: 59s      # no new code while one is valid
  send-waits: {3: 5m, 5: 15m, 7: 60m}
  devices: {max-sends: 10, resend-after: 59s}  # the SRS sets no numbers for these two
  addresses: {max-sends: 50, resend-after: 0s}
  step-ttl: 5m           # SET-03, 1 to 10 minutes
```

| Row | Met by |
|---|---|
| FR-01 | `SecureRandom` over `alphabet`; only the keyed hash bound to flow, phone and device is kept; `IssuedCode.expiresAt` |
| FR-02 | single use in one script, constant-time compare, any letter case, flow, phone and device; an unreadable entry is missing |
| FR-03 | wrong codes per flow and phone across codes, `lockout`, cleared by a right code; `OtpLocked` for the SMS |
| FR-04 | `resend-after` and `send-waits` per phone, `devices` and `addresses` apart |
| FR-05 | `verifyForStep`: one step token per flow and phone, bound to the device (the DPoP key), single use, `step-ttl` |
| ERR-01 – ERR-03 | `OTP_INVALID` / `OTP_EXPIRED`, `OTP_ATTEMPTS_EXCEEDED`, `OTP_RESEND_TOO_EARLY` / `OTP_SEND_LIMIT`, each with Retry-After where there is a wait |

FR-05's next step and whether the number has an account, FR-06 and FR-07 are the identity
service's. Integration tests `fr01…` to `fr05…` check each row.

## Metrics

In the app's meter registry, or the global one without it.

| Counter | Tags |
|---|---|
| `org4j.otp.issued` | `flow` |
| `org4j.otp.verified` | `flow` |
| `org4j.otp.rejected` | `flow`, `reason` (the error code) |

## Beans you can replace

| Bean | Default |
|---|---|
| `OtpService` | built from the properties once Valkey is configured |

## Tests

| Command | Covers |
|---|---|
| `./gradlew test` | codes, step tokens and keys, how every script answer becomes an error with `Retry-After`, Valkey down, the property checks |
| `./gradlew integrationTest` | a real Valkey: codes and step tokens single use under 20 concurrent requests, flows and devices apart, notes, nothing readable stored, lockout across codes, send limit, cooldown, Valkey down, counters, and FR-01 – FR-05 of the identity SRS |
