# The spending plug-in

A ResearchZosho account service asks, before each use, whether the account may start it, and says, after it, what it came to.
Unless told otherwise it answers itself from its caps ([ACCOUNTS.md](ACCOUNTS.md), "Use and caps"). A service run for pay can
answer from a program of its own instead: the plug-in. This page is the whole protocol; a plug-in can be built from it alone.

```
researchzosho settings set accounts_spending https://billing.example.org/researchzosho
```

Restart the service after setting it. Unset, or `off`, the built-in caps answer again.

A program that only needs to hear when each use has ended, and decides nothing, takes the use-ended notice instead
([below](#the-use-ended-notice)). It is signed and sent the same way, and works with the built-in caps.

## Two calls

| call | when | the plug-in answers |
|---|---|---|
| `POST <accounts_spending>/may-start` | before each use starts | yes or no, within 5 seconds |
| `POST <accounts_spending>/spent` | after each use has ended | that it has taken it |
| `POST <accounts_spending>/account-deleted` | after an account is removed | that it has taken it (404 or 405: a plug-in without it) |
| `POST <accounts_spending>/values`, `/change-value` | when whoever runs the service looks at or changes the plug-in's values | its values, and what a change does ([below](#the-plug-ins-own-values); 404 or 405: a plug-in without them) |

`<accounts_spending>` is the setting exactly as written, without a slash at its end. Each request's body is a JWT (below), sent
with `Content-Type: application/jwt`. Use HTTPS between the service and the plug-in unless both are on one private network.

## The signature

Every body is a JWT in compact form, `base64url(header) "." base64url(claims) "." base64url(signature)`, base64url without
padding.

- The header is `{"alg":"ES256","typ":"rz-spend+jwt","kid":"<kid>"}`. The type keeps these tokens apart from the statements
  the same key signs for libraries.
- The signature is ECDSA on P-256 with SHA-256 over the ASCII bytes of `base64url(header) "." base64url(claims)`, written as
  `r || s`, 32 bytes each (64 bytes, as JWS writes ES256).
- The keys are the service's own, the ones its statements to its libraries are signed with, published at
  `<the service's address>/.well-known/jwks.json` as `{"keys":[{"kty":"EC","crv":"P-256","x":"…","y":"…","kid":"…","alg":"ES256","use":"sig"}]}`.

A plug-in checks each call, and answers 401 to one that fails any of these:

1. The header's `alg` is `ES256`, and its `kid` is a key of the service's JWKS. Keep the JWKS, and fetch it again when a `kid` is
   not in it.
2. The signature checks against that key.
3. `iss` is the service's name: `accounts_service` when it is set, else the address the service listens on.
4. `aud` is the plug-in's own address, as `accounts_spending` has it.
5. `exp` has not passed, and `iat` is not ahead of the plug-in's clock by more than a minute. A call is good for 300 seconds.

In Python with PyJWT:

```python
import jwt
keys = jwt.PyJWKClient("https://research.example.org/.well-known/jwks.json")
claims = jwt.decode(token, keys.get_signing_key_from_jwt(token).key, algorithms=["ES256"],
                    audience="https://billing.example.org/researchzosho", issuer="https://research.example.org")
```

## The claims both calls carry

| claim | what |
|---|---|
| `iss`, `aud`, `iat`, `exp` | as above; `iat` and `exp` in seconds since 1970 |
| `jti` | the use's id, `use_…`: the same on every call about that use (a `spent` told again with what came later has its own, below) |
| `kind` | `may_start` or `spent` |
| `use` | the use, below |

`use` is an object:

| field | what |
|---|---|
| `id` | the use's id, `use_…` (the `jti`, but for a `spent` told again) |
| `account` | the account's id, `acct_…`, which does not change |
| `account_name` | the name the account signs in with, as it is now |
| `account_ref` | only when the account has one: the reference the program that made it gave it ([ACCOUNTS.md](ACCOUNTS.md), "Running accounts from a program"), which the `account_deleted` notice carries too |
| `library` | the library's id, `lib_…` |
| `kind` | `research`, `translation`, `picture`, `other` (jobs); `chat` (a chat turn); `nightly` (a library's night, the keeper's); `add` (a page added by its address); `upload` (a document sent from a person's computer); `page` (a page's or a program's own call outside any run, not a job); `answer` (a quick answer, `library_quick`) and `verify` (a draft check, `library_verify`), neither of them a job |
| `entry` | the model entry the use runs on (`default` for the service's model) |
| `payer` | `operator`, or `own` when the person's own key carries the use's model |
| `estimate_dollars`, `estimate_minutes` | what the service expects the use to take, from this library's past uses |
| `job` | the job's id in the library, for a job; else empty |

## may-start

The claims also carry `lang` (the person's language, `en`, `ja`…), `month` (`2026-11`, by the service's clock) and
`month_totals`, the account's month so far, a list of
`{"kind":"model|search|fetch|background|helper|speech|storage","payer":"operator|own","quantity":…,"tokens":…,"bytes":…,"dollars":…,"estimated":…}`.
`quantity` is calls for `model`, searches, connections to the web for `fetch` (the account's work) and `background` (a library's
own, such as a check for a newer version), seconds for `helper` and `speech`, and megabyte-days for `storage`; `estimated` counts the model calls whose tokens were worked out from their size.

A use of a caller with no account ([ACCOUNTS.md](ACCOUNTS.md#callers-with-no-account)) carries one more claim, `address`: the
caller's address as the service counts it (behind a trusted proxy the forwarded one; an IPv6 address by its first 64 bits, written
with `/64`), for rules of your own. The use's `account` is then the one account every call with no account runs as. The service does
not write the address down, and no other call carries it. The free calls' counts (`limit.free`, `limit.free_total`) are the
service's and hold with a plug-in too; their dollars a day are yours to decide, as the month's are.

The answer is a 200 with a JSON object:

```json
{"yes": true, "said": "About $0.40; $3.10 left on your plan.", "ceiling_dollars": 2.5, "ceiling_minutes": 20}
{"yes": false, "said": "Your plan has no research left this month."}
```

| field | what |
|---|---|
| `yes` | true or false; required |
| `said` | the sentence the person is shown, in their language (`lang`); optional. On a no it is the reason, on a yes a line before the work |
| `ceiling_dollars` | the most the use may spend of the operator's dollars; -1 or missing for no limit |
| `ceiling_minutes` | the most minutes a job may run; -1 or missing for no limit |

**What no answer means.** Anything else is a no: no answer within 5 seconds (the connection included), an answer that is not
a 200, a body that is not JSON, or JSON whose `yes` is not true or false. The person is then told "The service could not check
this account's spending just now, so nothing was started. Ask again in a minute." A no without `said` is told "Whoever runs this
service does not let this start now." Nothing starts on a no, whatever its reason.

A use whose `payer` is `own` (the person's own key carries its model) still pays the operator for some of its calls (searches
without their key, helpers). When the answer gives it no `ceiling_dollars`, the service holds those to `accounts_own_use_ceiling`
($1 unless set, `off` for none); give it one of your own to hold them otherwise. A job past its `ceiling_minutes` is stopped by the
gates' watch as at its ceiling.

Once a use has started, the node's gates hold it to its ceiling: a call paid by the operator puts aside the most it may cost first,
and is not made when what the use spent and that most would pass its ceiling (until 0.8.5 the gates let a use go a tenth past it,
at least $0.25). With a plug-in the gates hold only that: the
built-in month, searches, fetches and storage caps are the plug-in's to decide in its answers. Work on a person's own key is
theirs and is not held to the ceiling.

## spent

The claims also carry `actual`, and beside it how and when the use ended:

| field | what |
|---|---|
| `dollars` | what the use came to, every payer |
| `model_tokens`, `searches`, `fetches` | counts under it |
| `estimated` | true when some of its model calls were counted from their size |
| `totals` | by kind and payer, in the form of `month_totals` |
| `ended`, `began_at`, `ended_at` | claims of their own, beside `actual`: how the use ended (`done`, `failed`, `stopped`, `capped` when a cap stopped it, or `refused` when the service did not start it after your yes), and when it began and ended, in ISO 8601 (`2026-12-09T10:00:00Z`) |

Any 2xx is taken. Anything else, or no answer within 10 seconds, is not taken.

**The outbox.** When a use ends, what it came to is written in the service's store, at the end of the outbox, before anything is
sent. The service sends the outbox in the order it was written, one at a time. When one is not taken it is sent again after 5
seconds, then after 10, 20, 40, and so on, never more than 10 minutes apart, until it is taken; nothing written after it is sent
meanwhile. One the plug-in refuses with a 4xx five times (it will never take it) is set aside: the operator's page lists it with
the answer it got and "Send it again", and what was written after it is sent. Nothing is dropped. One process of the service sends
at a time. The operator's page says how many wait.

So the same `spent` can come more than once, when the plug-in's 2xx was lost on the way back. Keep the `jti`s taken, and answer
2xx again to one already taken. On each try `iat` and `exp` are new; `jti` and everything else are as they were.

**What came later.** A call that began before its use ended can be counted after it. The service then tells the use's `spent` again,
with a `jti` of its own (the use's id, `~`, and the millionths of a dollar it came to now) and the whole of the use in `actual`. It
replaces what was told of that `use.id` before. The service closes a use that nobody ends (a library stopped in the middle of it) as
failed, and tells its `spent` the same way.

## account-deleted

When an account is removed, its open uses are closed first, each with its `spent`, so those come before the notice. The service
then writes a notice at the end of the outbox, sent as the rest are: `kind` `account_deleted`,
`jti` `del_` and the account's id, and `account`, the account's id (no name: the service has forgotten it). Forget what you keep of
that account and answer 2xx. A plug-in without this call answers 404 or 405, and the notice counts as taken.

## The use-ended notice

Whoever runs the service can name one address of a program of their own, and the service tells it there after each use of a
library has ended: which account and library, what kind of use, the job's number, how it ended, when, and what it came to. The
program decides nothing, and the built-in caps go on answering. It is apart from the plug-in: a service can have either, both, or
the same program at both addresses. A notice's `jti` is never a `spent`'s, so one program at both addresses can keep one table of
the `jti`s it has taken; `use.id` is what joins a use's `spent` and its notice.

```
researchzosho settings set accounts_notices https://ours.example.org/researchzosho
```

Restart the service after setting it. Unset, or `off`, no notice is written.

**The call.** `POST <accounts_notices>/use-ended`, the body a JWT sent with `Content-Type: application/jwt`, signed as
[above](#the-signature), with one difference: the header is `{"alg":"ES256","typ":"rz-notice+jwt","kid":"<kid>"}`. Check it as a
plug-in checks a call, with `aud` your own address as `accounts_notices` has it, without a slash at its end, and check that `typ`
is `rz-notice+jwt`. Answer
401 to one that fails, and any 2xx to take it.

**The claims.**

| claim | what |
|---|---|
| `iss`, `aud`, `iat`, `exp` | as for the plug-in's calls |
| `jti` | the notice's id: `end_` and the use's id (`end_use_…`), the same on every try; never the `jti` of a `spent` |
| `kind` | `use_ended` |
| `use` | `id`, the use's id; `account`, the account's id; `account_ref`, only when the account has one ([ACCOUNTS.md](ACCOUNTS.md#running-accounts-from-a-program)); `library`, the library's id; `kind`, as in the plug-in's `use`; `job`, the job's number in the library, empty when the use is no job; `payer`, `operator` or `own` |
| `ended` | `done`, `failed`, `stopped`, or `capped` when a cap stopped it |
| `began_at`, `ended_at` | when the use began and ended, in ISO 8601 |
| `actual` | what it came to, as in `spent` |

The notice holds no name, no words of a question, no title and no address. The job's number is the handle: the account's person
opens the library to see what the job was.

**Delivery.** Each notice is written in the service's store in the same step that closes the use, and sent from the outbox as
`spent` is: in order, one at a time, again 5 seconds on, then 10, 20, 40 and so on, never more than 10 minutes apart, until a 2xx
takes it. The notices wait in a line of their own, so a receiver that is down holds back no `spent` of a plug-in, and a plug-in
that is down holds back no notice. One your program refuses with a 4xx five times is set aside on the operator's page, and what
comes after it is sent. So the same notice can come more than once: keep the `jti`s taken, and answer 2xx again to one already
taken.

A use that was refused never started, and has no notice. A use nobody ends (a library stopped in the middle of it) is closed by the
service as `failed`, and its notice sent then. When more is counted under a use after it ended, its notice is sent again with the
whole in `actual` and a `jti` of its own (`end_`, the use's id, `~`, and the millionths of a dollar it came to now); it replaces what
was said of that `use.id` before. A notice still waiting when its use's new whole is written is not sent, so a receiver may get only
the later one.

## The plug-in's own values

Since 0.8.12 a plug-in may hand over the values it decides by (a free amount, a pause, a ceiling) and take a change of one. Whoever runs the
service then sees them on the operator's page, under the service's settings, and reads and changes them from the chat
([ACCOUNTS.md](ACCOUNTS.md#running-the-service-from-the-chat)). Both calls are optional. A plug-in without them answers 404 or 405,
and the service says nothing of them anywhere.

| call | the plug-in answers |
|---|---|
| `POST <accounts_spending>/values` | its values, and a few facts of today |
| `POST <accounts_spending>/change-value` | what a change would do, or that it is done |

Each body is a JWT signed as the other calls are ([The signature](#the-signature)), and checked the same way. The claims are `iss`,
`aud`, `iat`, `exp`, `jti` (new on each call), `kind` and `lang` (the language of the person who asks, `en`, `ja`…).

**values.** `kind` is `values`. The answer is a 200 with a JSON object:

```json
{"values": [{"name": "pool_day_dollars", "what": "All free use together in a day.", "value": "3.00", "type": "dollars"},
            {"name": "free_paused", "what": "Yes refuses every use we would pay for.", "value": "no", "type": "choice", "choices": ["yes", "no"]}],
 "today":  [{"what": "Free use spent today", "value": "$1.20"}, {"what": "Refused today", "value": "3"}]}
```

| field | what |
|---|---|
| `name` | the value's name: letters, digits and `_`, at most 64 |
| `what` | what it is, one sentence in `lang` |
| `value` | the value now, as text, at most 4,000 characters; a longer one is not shown |
| `type` | `dollars` (written 0.50), `number` (a whole number), `choice` (one of `choices`), or `text` |
| `choices` | for a `choice`, the values it may take |
| `today` | facts the plug-in wants its operator to see, each `what` and `value` as text, shown as given; at most 20 |

**change-value.** `kind` is `change_value`, and the claims also carry `name`, `value` (as text), `who` (the sign-in name of the account
that asks) and `confirm` (true or false). With `confirm` true they carry `before` too: the value the person was shown as the value now.

- Without `confirm`: change nothing, and answer `{"name": …, "before": …, "after": …, "changed": false}`, with the value now and the
  value as it would be kept.
- With `confirm`: change it only while the value is still `before`, and answer the same with `"changed": true`.
- To refuse, either way: `{"refused": "<one sentence in lang>"}`, with 200 or 400, and change nothing. The person is shown the sentence.

The service asks without `confirm` when the person asks for a change, to show them the value now and after, and with it once they
have confirmed the change on the service's own page. Without `confirm`, anything else than these answers, or none within 5 seconds, is
no change: the person is told the plug-in did not answer. With `confirm`, an answer that does not come may have been lost after the
change was made, so the service asks for the `values` once more. When the value is the new one, the change is done; otherwise the person
is told that it is not known whether it was made, and to look before asking again.

## What the plug-in is not asked

How much a call costs: the service prices model calls at its model entries' prices and searches at `search_price.<place>`, and
says the dollars. Whether a person may open a library: that is the service's. The plug-in answers about money and use only.
