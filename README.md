# otp

One-time codes for any module. Each issue and each check is one Lua script in Valkey, so the limits
hold and a code works once, even under concurrent requests.

```groovy
implementation libs.otp // needs Valkey (org4j.valkey.* and spring.data.redis.*)
```

```java
var code = otp.issue(flow, subject); // the caller delivers it
otp.verify(flow, subject, typedCode); // returns normally if right; never twice
```

The subject is compared exactly, so each spelling of it has limits of its own.

With a device and network address, a code works only from that device, and requests are also
limited per device and per address:

```java
var request = new OtpRequest(flow, subject, device, address);
var issued = otp.issue(request); // issued.code() to deliver, issued.expiresAt()
otp.verify(request, typedCode);
```

`OtpLocked`, an application event, is published when wrong codes lock a subject.

A right code can open the flow's next step instead. The flow token works once, for `flow-token-ttl`,
from the same subject and device, and gives back the note the code was issued with:

```java
var issued = otp.issue(request, note); // an ID, say; never a secret
var flowToken = otp.verifyForFlowToken(request, typedCode); // flowToken.token() to the client, flowToken.expiresAt()
var spent = otp.spendFlowToken(request, flowToken.token()); // later, before the next step goes on
spent.note(); // the note, or null if the code had none
```

If the code can't be delivered, `otp.withdraw(request)` deletes it and its note, so it opens
nothing; the send still counts toward the limits.

`OtpService` is built from the properties once Valkey is configured; a bean of your own replaces it.

## How a code behaves

| When | Then |
|---|---|
| a code is issued | it replaces the subject's last code in that flow and lives `ttl` |
| the right code is checked | it is accepted once and the wrong guesses are cleared |
| two requests check the same code at once | one is accepted, the other gets `OTP_EXPIRED` |
| a code is checked in another flow | `OTP_EXPIRED`: each flow has its own codes and limits |
| a code is checked from another device | `OTP_INVALID`, and it counts as a wrong code |
| a code is typed in lower case | accepted |
| the caller chooses the code (`issue(request, note, code)`), e.g. a test subject's known code | it behaves as a random code: the same limits, expiry and device |
| the stored entry can't be read | `OTP_EXPIRED`, as if missing |
| `max-attempts` wrong codes in a row, across codes | locked for `lockout` (else until the send window ends): no new code, not even the right one. That last wrong code already gets `OTP_ATTEMPTS_EXCEEDED`, and `OtpLocked` is published |
| `max-sends` codes in a send window | no more codes until the window ends |
| a code was sent less than `resend-after` ago, or less than `send-waits[n]` after the nth | no new code yet |
| a device or address reaches its own `max-sends` or wait | no new code for any subject from it |
| Valkey can't be reached | nothing is issued or accepted, `OTP_UNAVAILABLE` |

## How a flow token behaves

| When | Then |
|---|---|
| a code is issued with a note | the note lives as long as the code; a new code without one drops it |
| the code is accepted by `verify` | its note is dropped |
| the code is accepted by `verifyForFlowToken` | a flow token for `flow-token-ttl` replaces the subject's last one in that flow, and takes the note |
| the flow token is spent | the step may go on, once; the note comes back |
| it is spent again, after `flow-token-ttl`, or in another flow, for another subject or from another device | `FLOW_TOKEN_INVALID` |
| two requests spend it at once | one goes on, the other gets `FLOW_TOKEN_INVALID` |
| `flow-token-ttl` is not set | `verifyForFlowToken` throws `IllegalStateException` before checking the code |
| Valkey fails after the code was accepted | `OTP_UNAVAILABLE`, and the code is spent: ask for a new one |

## What Valkey keeps

| Key | Value |
|---|---|
| `<key-prefix>:<flow>:{<subject hash>}:code` | hash of the current code, for `ttl` |
| `…:attempts` | wrong codes in this send window |
| `…:sends` | codes sent in this send window |
| `…:last` | set for the wait after a code |
| `…:note` | the code's note as given, for `ttl`; `withdraw` deletes it with the code |
| `…:flow-token` | hash of the flow token, and the note, for `flow-token-ttl` |
| `<key-prefix>:<flow>:device:{<device hash>}:sends`, `…:last` | the same for a device; `address` for a network address |

Every hash is HMAC-SHA256 keyed with `org4j.otp.secret`, with `code:`, `subject:`, `device:`,
`address:` or `flow-token:` before hashing, so nothing stored can be read back but the note. The hash of a
code or a flow token includes its device. Hashes are compared in constant time. A subject's keys
share one hash tag, so the scripts run on a Valkey Cluster too.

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
| `org4j.otp.flow-token-ttl` | how long a flow token stays valid; needed only for flow tokens |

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
| `FLOW_TOKEN_INVALID` | 400 | the flow token is missing, spent, expired, or another flow's, subject's or device's |

## Metrics

In the app's meter registry, or the global one without it.

| Counter | Tags |
|---|---|
| `org4j.otp.issued` | `flow` |
| `org4j.otp.verified` | `flow` |
| `org4j.otp.rejected` | `flow`, `reason` (the error code) |

## Tests

`./gradlew test` runs on its own; `./gradlew integrationTest` starts Valkey in Docker.
