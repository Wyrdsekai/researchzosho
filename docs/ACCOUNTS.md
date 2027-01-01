# Several accounts on one ResearchZosho

One ResearchZosho can serve several people, each with an account and a library of their own. A person lets others into their
library to read it, or to read and write. A program signs in with a key. This is off unless you turn it on: with it off,
ResearchZosho is one library and one keeper, as it always was. Several accounts run on Linux only in 0.8.0; the one-library
program runs on Linux, macOS and Windows as before.

## Turn it on

```
researchzosho settings set accounts on
researchzosho accounts add "Your Name" --admin      # prints a link; open it and choose your password
researchzosho serve                                  # the account service, at http://127.0.0.1:4649
```

`serve` is now the account service. It starts each account's library the first time that account asks for it, and stops them
when it stops. Your own library, the one this computer had before, is not served while accounts are on. Nothing in it is
changed. To go back to it, run `researchzosho settings set accounts off` and start the service again. A computer set up only to
serve accounts needs no library of its own: the three commands above are all it takes. Its models are added there the same way
(`researchzosho models add <name> <host> <model id>`, or `researchzosho settings set drive gemini` with the word of a host), and
no library is made by either.

## A public service, set up and updated

For people you do not know, on a server of your own with Docker Engine and Docker Compose:

```
researchzosho accounts setup public --domain research.example.org
cd researchzosho-research.example.org && docker compose up -d
docker compose exec service researchzosho accounts add "Your Name" --admin     # prints a link; open it and choose your password
docker compose exec service researchzosho models add <name> <host> <model id>  # the model the libraries use
```

The setup writes a folder (`--folder` names it) with:

- `compose.yml`: Caddy in front, which gets the certificate for the name by itself the first time it is asked (point the name at
  the server first); PostgreSQL, with a password made for it; a proxy to Docker; and the service. Each library runs in a
  container of its own, with no network. Only Caddy has ports on the server, 80 and 443 (`--http-port`, `--https-port`). Caddy
  and the service are on a network of their own, Caddy at a fixed address that Docker gives no other container (`RZ_FRONT_NET`,
  `RZ_CADDY_AT`, `RZ_FRONT_RANGE` in `.env`: 10.249.73.0/29, 10.249.73.2 and 10.249.73.4/30; change them, and `trusted_proxy` in
  `data/config`, if that network is in use on the server); the service and PostgreSQL are on another.
- `.env`: the name, the image, the folder of the data, the user the service runs as, and the database's password. It is readable
  by its owner alone.
- `Caddyfile`: the name, and the way to the service.
- `data/config`: the service's settings: accounts on, each library in a container, sign-up as `--signup` says (`invited`, unset:
  you make each account; `domain`; `anyone`), the address people reach it at, and Caddy's address as the one proxy whose
  forwarded address is believed. The caps and the rate limits hold at their defaults, which are those of a service open to the public. Change a setting
  with `docker compose exec service researchzosho settings set <name> <value>`.
- `data/`: the accounts' libraries, the file of the key that seals the persons' own keys (`data/keys`), and the libraries' sockets.
  The service sees it at the same path as the server, because Docker is handed these paths for each library's container. The
  master key of encrypted libraries, once you make it, is `data/home/accounts-master.key` ([ENCRYPTION.md](ENCRYPTION.md)).

**Docker's socket.** The service manages its libraries' containers through Docker. Docker's own socket is root on the server, and
only a proxy (`tecnativa/docker-socket-proxy`) holds it. The proxy lets through the calls on containers and images and refuses the
rest (volumes, networks, the swarm, the system). It has no network: it listens on a socket in `data/docker` that the user who ran
the setup alone opens, and only the service's container has that folder. Caddy, PostgreSQL and the libraries cannot reach it.

The proxy does not make the service less than root on the server. Making a container is as strong as root: a container can be
made privileged, or with the server's own folders in it, and the proxy lets every container call through. Whoever can make the
service do what it should not can do that too. Run the service on a server of its own.

**Two machines.** With `--nodes 2 --private <this server's private address> --node-address <the second's>`, the service and
PostgreSQL run on this server, and a node on the second makes and runs the libraries, each on its own disk. The setup writes
`compose.node.yml` and `node-data/config` beside the rest; copy them with `.env` to a folder of the same path on the second
server, and start the node there with `docker compose -f compose.node.yml up -d`. The database, the service and the node answer
each other on the private network (`--db-port`, `--service-port`, `--node-port`; 5432, 4649 and 4690 unless set), never on a
public one. A new library is made on the node with the fewest libraries. The second server's proxy to Docker listens on a socket in
`node-data/docker`, as the first's does, and has no port on that server either.

The node counts and caps by the service's settings, not by its own file: the spending plug-in's address, the paid search places'
prices, the model entries with their prices, and the model the libraries use. They are kept in the store ([Changing the service's
settings](#changing-the-services-settings)), and the node reads them from there within seconds of a change. Keys are not among them:
the keys of the model's host and of the paid search places are set on each machine that runs libraries.

**Updating.** In the folder:

```
researchzosho accounts update 0.8.1
```

It fetches the image of that version (or uses the one the server has, when it is not published), writes it into `.env` and into
the settings that name an image, makes the service's container again from it and waits until it answers. The store's steps are
only ever added, so what still runs the version before keeps working meanwhile. With one machine, the libraries stop with the old
service and start again from the new image at their next request. With two, the command says the line to run on the second machine
after it: the node is made again there, and its libraries start again from the new image at their next request (a node's libraries
run the image its `.env` names, unless `accounts.image` in its `node-data/config` names another). A running job goes on from the
work it kept. Nothing is changed when the image can be found nowhere. When the service cannot be made again from the new image, or
does not answer within three minutes, `.env` and both settings files are put back as they were and the service is made again from
the image it ran before; the command says which.

## Changing the service's settings

Since 0.8.11 the settings that belong to the whole service are kept in its store, not in each machine's settings file. On a
machine of the service (one with `accounts` on), `researchzosho settings set <name> <value>` writes the store, says that it holds
for the whole service, and every process of the service and every node goes by the new value within a few seconds, with no
restart. `settings unset <name>` puts the default back for the whole service. `researchzosho settings` marks them as the whole
service's. The operator's page has the ones changed most often under "The service's settings": who may make an account, the free
calls and their tools, the rate limits, and the assistants' own apps. Each change is written to the audit log with the value
before and after, who made it and how.

These are the whole service's: `accounts_signup`, `oidc_allowed_domain`, `accounts_address`, `session_days`, `accounts_free`,
`accounts_free_tools`, `accounts_let_in`, `accounts_uploads`, `accounts_terms`, `accounts_privacy`, every `limit.*`, `accounts_oauth` with `accounts_oauth_idle_days`, `accounts_oauth_sites` and
`accounts_oauth_register`, `accounts_sleep_after`, `accounts_nights`, `accounts_nights_at_once`, `accounts_takeover_after`,
`accounts_copy_after`, `accounts_delete_days`, `accounts_audit_days`, `log_words`, `mcp_agent_tools`, `accounts_spending`,
`accounts_notices`, `accounts_encryption`, the model the libraries use (`drive`, `model`), the model entries with their prices
(`models add`, `models set` and `models remove` write them to the store too), and `search_price.<place>`.

Everything else stays in each machine's own file: its folders, addresses and ports, `accounts_store`, `accounts_service`, the
key files, `accounts_runner` and `accounts_image`, memory and processors, `trusted_proxy`, the identity provider (`oidc_issuer`,
`oidc_client_id`, `oidc_client_secret`, `oidc_name`), and every key. A key is never written to the store, and neither is a value
with a password in it: an address such as `https://user:password@…` is refused.

**The first start.** When a process of the service starts, each of these settings that its file or its environment sets is
copied into the store, unless the store already has it, and the log names each one copied. When two processes start together,
the first one's values stand. From then on the store decides: a value in a machine's file or environment that differs from the
store's is not used, and the service's first lines and `researchzosho status` name each one. An environment variable counts as
the file does: a compose file's value is copied at the first start, and a later `settings set` overrules it. A node copies
nothing into the store; its first lines name each of these settings that it goes by from its own file because the store has none.

A library is given `log_words`, `mcp_agent_tools` and the model when it starts, so a change reaches a running library at its next
start. A change of `accounts_spending` between the plug-in and the built-in caps takes effect when the service starts again. When
the store cannot be reached, `settings set` of one of these settings is refused and nothing is written to the file; a running
process goes on with the values it read last. A process of an earlier version does not read these from the store and goes by its
own file until it is updated.

## Accounts

```
researchzosho accounts                                 # the accounts and their libraries
researchzosho accounts add "Ann Example" [--mail ann@example.org]
researchzosho accounts link "Ann Example"              # a new link, for a forgotten password
researchzosho accounts suspend "Ann Example"           # frozen at once; nothing deleted (unsuspend gives it back)
researchzosho accounts remove "Ann Example" [--grace]  # deleted at once, with its libraries; --grace: frozen, removed after 30 days
researchzosho accounts keep "Ann Example"              # a deletion called off within its 30 days
researchzosho accounts handover ann-example "Ben Example"           # a library given to one of its people
researchzosho accounts audit ["Ann Example"] [--days 30]            # what was done
researchzosho accounts library "Ann Example" "Harbour history"      # another library kept by Ann
researchzosho accounts member ann-example "Ben Example" read        # or write, or remove
researchzosho accounts key "Ann Example" --write "her agent"        # a key, shown once
```

When the service encrypts libraries, or keeps one that is encrypted, `accounts` ends each library's line with its state:
`encrypted`, `not encrypted`, or what comes next for it, such as `not encrypted yet: encrypted once nobody has used it for ten
minutes` or `being encrypted: 12 of 480 files` ([Encrypted libraries](#encrypted-libraries)).

`accounts add` makes the account and its library and prints a join link. The link works once, for seven days. The person opens
it and chooses a password; from then on they sign in with their name and that password.

**Through your identity provider.** Set `oidc_issuer`, `oidc_client_id` and `oidc_client_secret` as [the cloud guide](CLOUD.md)
says, with the callback `https://<your address>/login/oidc/callback`. The sign-in page then offers "Sign in with <provider>".
`accounts_signup` says who gets an account by signing in for the first time:

| `accounts_signup` | who |
|---|---|
| `invited` (as shipped) | nobody. You make each account. A person whose account has their mail address is signed in to it. |
| `anyone` | whoever the provider signs in, with a verified mail address |
| `domain` | people of the mail domains in `oidc_allowed_domain` |

An invitation into a library lets its person into that library, whatever `accounts_signup` says. The account it makes for someone
new has a library of its own only where the sign-up rule would have given one: under `anyone`, or under `domain` for a mail
address the provider vouched for in an allowed domain. Under `invited`, and for anyone else under `domain`, it opens the library
it was for and nothing beside it.

A sign-in is finished only in the browser that began it: the browser keeps a short-lived cookie with a hash of the sign-in's
state, and the provider's answer must come back with it. A sign-in the service refuses goes back to the sign-in page, which says
why: the provider did not vouch for the mail address, the address's domain makes no account here, or the service makes accounts by
hand. A note on the sign-in or account page is shown only when the service wrote it (the page's address carries the service's mark
of it).

**Signing out.** "Sign out" is a button (a link from elsewhere signs nobody out). A browser signed in through the provider is sent
on to the provider's own sign-out when its discovery document names one (`end_session_endpoint`, as Keycloak's does), with the
sign-in's identity token and the way back to `<your address>/login`; register that address with the provider as one it may send
the browser back to. A provider that names none (Google) is not signed out of: the page says that the person may still be
signed in there on this computer.

**Showing it is you again.** Making a key for a program, keeping a key of your own, deleting a library and deleting the account
ask for your password when your last sign-in or proof is more than five minutes old; an account that signs in only through the
provider signs in there again (the service asks the provider for a new sign-in and checks the time it says it was made), then
does it again. A key of your own is never sent back in that page: it asks for it again beside your password. A key is made on
the account page, never through a library's own page.

## Suspending and deleting an account

**Suspend** freezes an account at once, and deletes nothing. Within a minute each library it is let into stops sending it changes (its webhooks), as it does for someone taken out of a library. Its browsers are signed out. Its program keys and own keys are kept,
and refused with the sentence "Whoever runs this service has suspended this account. Ask them." Its running work stops after the
call it is making and waits, kept, as at a cap. The libraries it keeps open for nobody, the people let into them included, and
go to sleep as soon as they are quiet; their nights do not run. `accounts unsuspend` gives everything back as it was; the person
resumes the stopped work.

**Delete.** A person who deletes their own account on their account page has a grace of 30 days (`accounts_delete_days`):
the account is frozen the same way, they can sign in, and their account page shows the day and "Keep my account". Whoever
runs the service deletes an account at once (`accounts remove`, or Delete on the operator page), as a moderation. They can
give it the grace instead (`accounts remove "<name>" --grace`, or "Delete with 30 days of grace instead" on the page); in
those days the person cannot keep the account, and only the operator can, with `accounts keep` or Keep it on the page. On a person's own page, deleting
asks them to type their sign-in name, and for each library they keep with other people in it, whether to hand it to one of them
(who keeps it from then on, and its storage counts on theirs) or let it go with the account. A library is never handed over
without its keeper's word; whoever runs the service can hand one over with `accounts handover`.

**What a removed account leaves behind.** On its day, the account's libraries are removed, with their copies and anything set
aside for them. Its name, sign-in name, mail address, password, sessions, program keys, own keys, join links, sign-ins through an
identity provider, sign-in attempts, the counts that held its rate limits, its caps and the ref a program gave it are deleted, and its place in other
people's libraries ends. What stays is only what
the service's bills need:

- the account's id (a string of letters and digits) and the day it was made, under the name "a deleted account";
- the record of each use it made (what kind, which model, when, what it cost), and what it spent each month, under that id. These
  hold no name, no mail address and no address of the computer it came from. They stay as long as whoever runs the service keeps
  its records; the program removes none of them by itself;
- its entries in the audit log, with the act, the day and the id, and nothing else: the address and any detail are cleared at
  removal. They go when the log removes its old entries, 400 days after each was written (`accounts_audit_days`).

With a spending plug-in, what is waiting in the outbox for it keeps the account's id, and its ref when a program gave it one, and
loses its name; what the plug-in was told before is the plug-in's.

## The audit log

The service writes down, one entry an act: sign-ins and failed sign-ins (with the address they came from; a name that is nobody's
is not written down), signing out everywhere, program keys made and revoked, own keys set and taken away, passwords changed,
people let into a library, changed and taken out, caps changed, accounts made, suspended, let back, deleted, kept and removed, and
libraries made, moved, taken in, released, deleted, restored, handed over and packed to take home, operator keys made and
revoked, the service's settings and (since 0.8.12) the spending plug-in's values changed, and limits an account reached (below), at most
once a minute for each account. A change asked for in the chat and confirmed on the service's page says so. Each entry says when, who did it (an
account, the command line, the service itself, or a program by its operator key's label), how (a browser, a key, the command line,
an operator key), to which account and library, and from which address. Nothing changes an entry once written, except clearing a removed account's addresses and details.

Whoever runs the service reads it whole with `researchzosho accounts audit` (one account's with its name; `--days` for how far
back). A person sees what was done with their own account in the last 90 days under "Recent activity" on their account page.
Entries are kept 400 days (`accounts_audit_days`).

## What the logs keep of what people ask

The logs of a service keep nothing of what people ask: not the words of a question, not a report's title, not the address of a
page. Where a line is written about such a thing, it keeps the number of the run or report and, for the library's tools, who
asked. This holds for each library's circulation log, research log and log of what it sent to subscribed programs, each library's
own log (`serve.log` in its folder), the service's and the nodes' logs, and the library's spending ledger. The audit log and the
store's uses and spending never held any of it. Three working records of each library, which it reads back by a report's id, keep
whole ids, and an id carries words of the report's title: SECURITY.md names them.

This is the setting `log_words`: unset, it is `none` under a service and `keep` in a library of one's own. Up to 0.8.7 a library
under a service kept the first words of each question in its circulation log, and the research log quoted a run's sub-questions;
after the update they keep none of it. Whoever runs the service can keep them as before:

```
researchzosho settings set log_words keep
```

It holds for every library under the service, on every machine, and a library's keeper cannot change it. A library's own records
are not touched: its runs, their records, its reports and its catalogue keep the person's words, because they are the person's
library. [SECURITY.md](../SECURITY.md) ("What the logs keep of what people ask") says exactly what is and is not kept out.

## Rate limits

The service limits how often one address or one account may ask it. Each limit is a setting, `limit.<name>`, written as a number
per period: `120 per minute`, `10 per 10 minutes`, or `120 per minute, burst 30` (up to 30 at once, then 2 a second). `off` turns
a limit off. The single-person program has none of these.

| setting | what it counts | unset |
|---|---|---|
| `limit.signin` | failed sign-ins from one address | 10 per 10 minutes |
| `limit.signup` | accounts made from one address by signing up through the identity provider; and the invitations one account makes into its libraries | 5 per hour |
| `limit.join` | join links opened from one address | 20 per hour |
| `limit.changes` | changes to one account's password or own keys, a wrong current password counted | 20 per hour |
| `limit.address` | requests from one address with no account signed in | 120 per minute |
| `limit.api` | API and MCP calls with one account's keys | 120 per minute, burst 30 |
| `limit.pages` | requests from one account's browsers: the pages, and what they ask for by themselves | 300 per minute |
| `limit.free` | free calls from one address with no account ([below](#callers-with-no-account)), in any 24 hours | 5 per day |
| `limit.free_total` | free calls from every address together, in any 24 hours | 200 per day |
| `limit.register` | new apps from one address: registered by asking, or their descriptions fetched ([below](#signing-in-from-an-assistant)) | 30 per hour |
| `limit.operator` | requests with one operator key ([below](#running-accounts-from-a-program)), from whatever address | 600 per minute, burst 60 |

A name tried wrongly 10 times in 10 minutes from one address also waits 10 minutes there, whatever `limit.signin` says: wrong
passwords from somewhere else do not lock its person out.
The service's own files (`/static/`, the icon), `/healthz`, and what its libraries and nodes ask of it are not counted.

**Where the counts are kept.** The first four, the free calls' two and the registrations are counted in the store, one row an act, so every process
of the service reads the same count. Those rows hold the address or the account's id they count (a free call's, a mark worked out
from the address with the service's own key, never the address itself), and are removed once they are older than the longest of these
limits' windows, a day as they are set. The other four are counted
in each process's memory, each process holding its share: the limit divided among the service's processes seen in the last minute
(each writes itself down in the store every 20 seconds, and takes itself out when it stops). With a router that spreads requests
across the processes, the whole limit holds; one that keeps an account on one process gives it that process's share.

**The address.** Behind a proxy named in `trusted_proxy`, the address the proxy forwards counts; from anywhere else, the
connection's. A trusted proxy that forwards no address counts as one address. An IPv6 address counts by its first 64 bits, the
network one household or one machine is given.

**What a refused request is told.** HTTP 429 with `Retry-After` in seconds, and one sentence, such as "Too many requests from this
account. Try again in 40 seconds.":

- a program gets the protocol's error: `error.code` `rate_limited`, the sentence in `error.message`, the seconds in `error.retry_after`;
- an MCP call gets a JSON-RPC error with `data.code` `rate_limited` and `data.retry_after`, answered 200 with `Retry-After` as
  every MCP error of the library is, so the host's model reads the sentence (an MCP client told 429 reports a broken connection);
- a browser sees the sentence on the page it was on: the sign-in page, the account page, or for a library's page a page of its own
  with a link to try again; in the chat, in place of the reply.

A refused request does nothing: no password is checked, no join code is looked at, nothing is changed. A limit an account reached
is written to the audit log as `limit_reached` with the limit's name, at most once a minute for each account. A limit reached by an
address with no account is not written down.

## What a person sees

After signing in, a person is in their own library: the same pages as any ResearchZosho. "Account" in the header opens their
account page: this month against their caps, their own keys, the libraries they can open, the keys of their programs, and for each
library they keep, its people.

**Terms and a privacy policy.** A service that has them says where they are (0.8.12):

```
researchzosho settings set accounts_terms https://<your site>/terms
researchzosho settings set accounts_privacy https://<your site>/privacy
```

Every page the service answers itself links to them in its foot: the sign-in page, a join link's page, the account page, the page
that asks to connect an app. An app that signs in reads them in the sign-in's description (`op_tos_uri`, `op_policy_uri`). The
pages of a library do not carry them; "Account" in their header leads to a page that does. Unset, nothing is linked or said.

- **Let someone in.** On the account page, under the library's people: a name for them and "read" or "read and write". You get a
  link to send them; the name is only for you to know the link by, and is matched against no account, so the page is the same
  whoever it is. Whoever opens the link is let in, once, within seven days: someone signed in here with one button; someone not
  signed in signs in first, or makes an account with a name and a password of their own choosing, or signs in through the
  identity provider. The links not taken yet are listed under the library's people, each with **Withdraw**. Opening your own link
  lets nobody in.
- **Open another library.** A person let into a library opens it from their account page. Their browser shows one library at a
  time.
- **Remove someone.** Their next request to that library is refused, and their keys for it stop working.
- **Make a library.** Under their libraries: a title, and it is theirs, up to `libraries_per_account` (3 unless set). What all their
  libraries hold together counts against `storage_mb`. **Let it go** beside a library they keep takes it out of service after a
  page that asks; it is kept aside for 30 days, when whoever runs the service can bring it back, and then removed. The keys
  made for it and the apps connected to it open nothing from that moment and are no longer listed on the account page (since
  0.8.12; until then they stayed listed as if they stood). They are kept with the library, and stand again if it is brought back;
  `researchzosho accounts` marks such an app "out of service".
- **Take it home.** Beside each library a person keeps: the whole library as one file, `<name>.rzlib.zip`, with its shelves, its
  reports, its jobs' records, its search index and its own settings. ResearchZosho on their own computer opens it with
  `researchzosho take <file>`. A program with a key made for the library gets the same file at `GET /v1/library/archive`. The
  format and what is left out are in [LIBRARY_ARCHIVE.md](LIBRARY_ARCHIVE.md).
- **See what was done with your libraries.** Under "Recent activity" on the account page, "Uses of your libraries" lists every use
  of a library you keep, whoever made it, and your own uses of libraries others keep, the latest first, thirty at a time. Each says
  when it began, what it was (a research run, a chat turn, a quick answer, the library's night…), in which library, the job's
  number when it was a job, who made it, what it came to, and how it ended. Who made it is you in a browser, one of your
  keys by its label, an app by its name, the service itself, or one of the library's people by their name. No words of a question
  are kept there: open the library and find the job by its number to see what it was. Uses from before this list are marked "not
  recorded" for who made them. See [The uses of a library](#the-uses-of-a-library).

## Programs

A key is for one account and one library, and reads it or reads and writes it. A person makes one on their account page, sees it
once, and gives it to the program. An assistant can also sign in by itself, without a key: see
[Signing in from an assistant](#signing-in-from-an-assistant).

```
curl -H 'Authorization: Bearer rz_…' https://<your address>/v1/status
claude mcp add --transport http zosho https://<your address>/mcp --header 'Authorization: Bearer rz_…'
researchzosho connect https://<your address> rz_…        # the command line of another computer
```

`/mcp` is the address to give an assistant (Claude, ChatGPT or another agent). It shows the assistant the seven tools made for it:
a quick answer from the web, a draft checked against the pages it cites, a research run started, how a run is doing and its result,
a run stopped, a report read in full, and what the library already holds. There each tool either reads or changes, never both. `/rpc` at the same address is the same, with every tool, for a
program that needs them all. Both take the same key and are held to the same limits. Whoever runs the service can change the seven:

```
researchzosho settings set mcp_agent_tools "library_quick, library_verify, library_research, library_job, library_job_stop, library_get, library_ask"
```

The tools are listed in that order. A name that is no tool is left out, and `settings set` and `researchzosho status` say so.

Connected, a person has the library's people and their own keys at the command line too:

```
researchzosho access                                   # who keeps the library, and who is let in
researchzosho access invite "Ben Example" read         # or write; prints a link to send
researchzosho access remove "Ben Example"
researchzosho access keys
researchzosho access key new "a script" --read         # or --write; shown once
researchzosho access key revoke K-1a2b3c4d
```

The routes are the library's own ([the protocol](LIBRARY_PROTOCOL.md)). `/v1/access` lists a library's people, lets someone in,
removes them, and makes and revokes the caller's keys.

A program that starts research runs from a queue that may deliver a job twice, or that asks again after a time-out, sends a key of
its own with each run: the header `Idempotency-Key` on `POST /v1/research`, or `idempotency_key` over MCP. For seven days a second
ask with the same key and the same question is the first run, however that run has ended, and starts no second use of the account's
month. Since 0.8.8 the same key with another question is refused ("This key was used for another ask. Send a new key for a new
ask."): it starts no run, and the only use it makes is the model's first reading of the question, which every question gets. Before
0.8.8 it got the first run while that run waited or ran. The key is the caller's own: another account's same key is another key. It
works through the service as in a library of one's own.

## Running accounts from a program

A program that runs ResearchZosho for other people (a service's sign-up and billing, a company that gives each of its staff a
library, an application that keeps a library for each of its own users) can do what `researchzosho accounts` does without a person
at the command line: make an account with its library, give it a key, suspend it, remove it, and take its library out. It does
this with an operator key.

```
researchzosho accounts operator-key new "the sign-up program"     # shown once
researchzosho accounts operator-key list
researchzosho accounts operator-key revoke O-1a2b3c4d
```

An operator key begins with `rzop_`. The service keeps only its hash, as it does for every key. Its label is one of a kind,
because the audit log names the program by it: everything the key changes, and each library it takes out, is written down with
the label as who and "operator key" as how. What it only reads is not written down.

**What it can do.** It makes accounts, each with a library of its own. On the accounts that do not run the service it reads and
lists them, makes and revokes their keys, suspends them and lets them back, removes them or keeps them from removal, takes their
libraries out, reads and sets their caps, and reads their month's use and the uses of their libraries.

**What it cannot do, and what it can reach all the same.** Sent to a library's own address, or to `/mcp`, it is refused: it does
not use a library itself. It does not see the accounts that run the service, does not act on them, and makes none, and it does not
change the service's own caps or settings. But it can take out, whole, any library an account it sees keeps, reports and all; and
it can make a key that opens such a library. So whoever holds it can read every library of every ordinary account. It makes keys
only for a library the account keeps, never for one the account is only let into.

The key it makes for an account is an ordinary key of that account's, the same as `accounts key` makes. The program keeps it and
opens that account's library with it, as any program does ([Programs](#programs)). A person can still be let in later, with
`accounts link` or through the identity provider.

Revoking an operator key does not revoke the keys it made for accounts: they are the accounts' own, and work until they are
revoked one by one. To find them, look in the audit log (`researchzosho accounts audit`) for `key_made` entries made by the
operator key's label; each names its account. Revoke each with `DELETE …/keys/<id>` (below), using another operator key, or have
the person revoke it on their account page. Suspending an account also stops every key of its at once.

Every request sends the operator key as `Authorization: Bearer rzop_…`, with JSON in and out, at the service's own address. In
the examples `$OP` holds the operator key and `$A` an account's id.

**Make an account.**

```
curl -X POST https://<your address>/v1/operator/accounts -H "Authorization: Bearer $OP" -H 'Content-Type: application/json' \
     -d '{"name": "Ann Example", "mail": "ann@mail.example", "ref": "user-1042"}'
```

The answer is `{"account": {…}, "existed": false}`, with 201. `mail` may be left out. `ref` is a reference of the program's own:
one line of text, up to 200 characters, one of a kind on the service. `name`, `mail` and `ref` are text, in quotes; anything else is
refused. Asked again with a ref the service has, the answer is that account as it is, with `"existed": true` and 200, whatever name
or mail the second request carried. Nothing is made or changed, so a program that asks twice gets one account.

While another request is still making the account with that ref (it has no library yet, and was made less than ten minutes ago),
the answer is 503 with `Retry-After`: ask again in a moment. An account with that ref that keeps no library because its library was
handed to one of its people is answered as it is once those ten minutes have passed, with `"existed": true` and no library listed.
When the account's library cannot be made, the answer is 503 with a plain sentence, and no account is left: the same request, asked
again, makes it.

The name is the account's sign-in name, and it is one of a kind on the service: a second account with the same name is refused.
So a program sends a name of its own for each account, or leaves the name out and lets the ref stand for it (the ref must then fit
a name: at most 120 characters).

An account reads as:

```
{"id": "a…", "name": "Ann Example", "mail": "ann@mail.example", "ref": "user-1042", "state": "active",
 "made_at": "2026-12-09T10:00:00Z",
 "libraries": [{"id": "lib_…", "name": "ann-example", "title": "Ann Example", "level": "keeper", "encryption": "plain"}]}
```

`state` is `active`, `suspended`, or `deleting`, with `remove_at`, the moment it will be removed. Each library's `encryption` is
`encrypted` (also while it waits to be opened), `plain`, `pending` (to be encrypted) or `converting`. While a library is being
encrypted or opened, or when that stopped, it also has `conversion`: `to` (`encrypted` or `plain`), `files_done`, `files`,
`bytes_done`, `bytes`, `since` (when it began, in milliseconds since 1970), `node` (the machine doing it), and, when it stopped,
`stopped` with why and `next_try`, when it is tried again (in milliseconds since 1970): within a minute when it had begun, a day
after it stopped when it had not.

**Read one, or list them.**

```
curl -H "Authorization: Bearer $OP" https://<your address>/v1/operator/accounts/$A
curl -H "Authorization: Bearer $OP" 'https://<your address>/v1/operator/accounts?ref=user-1042'
curl -H "Authorization: Bearer $OP" 'https://<your address>/v1/operator/accounts?limit=50'
```

A list is one page, in the order the accounts were made: `{"accounts": […], "next_cursor": "…"}`. Send that `cursor` with the next
request for the next page; `next_cursor` is null on the last. `limit` is 1 to 200, 50 unless sent.

**A key for its library.**

```
curl -X POST https://<your address>/v1/operator/accounts/$A/keys -H "Authorization: Bearer $OP" -H 'Content-Type: application/json' \
     -d '{"level": "write", "label": "the app"}'
curl -H "Authorization: Bearer $OP" https://<your address>/v1/operator/accounts/$A/keys
curl -X DELETE -H "Authorization: Bearer $OP" https://<your address>/v1/operator/accounts/$A/keys/K-1a2b3c4d
```

Making one answers `{"secret": "rz_…", "key": {"id", "label", "level", "library", "made_at", "used_day"}}`, with 201. The secret
is shown this once. `level` is `read` unless it says `write`. `library` names one of the libraries the account keeps, by its id or
name; without it the key is for the first library it keeps. A library the account is only let into gets no key this way, and an
account that keeps no library gets none (`forbidden`). The list holds the keys' ids, labels, levels and libraries, never a key
itself.

**Suspend, let back, remove, keep.**

```
curl -X POST -H "Authorization: Bearer $OP" https://<your address>/v1/operator/accounts/$A/suspend
curl -X POST -H "Authorization: Bearer $OP" https://<your address>/v1/operator/accounts/$A/unsuspend
curl -X POST -H "Authorization: Bearer $OP" https://<your address>/v1/operator/accounts/$A/remove
curl -X POST -H "Authorization: Bearer $OP" -H 'Content-Type: application/json' -d '{"grace": true}' \
     https://<your address>/v1/operator/accounts/$A/remove
curl -X POST -H "Authorization: Bearer $OP" https://<your address>/v1/operator/accounts/$A/keep
```

These are `accounts suspend`, `unsuspend`, `remove`, `remove --grace` and `keep`, as
[above](#suspending-and-deleting-an-account). Removed at once, the answer is `{"id": "…", "removed": true}`. With the days of
grace it is `"removed": false`, the moment in `remove_at`, and the account.

**Take its library out.**

```
curl -H "Authorization: Bearer $OP" -o library.rzlib.zip https://<your address>/v1/operator/accounts/$A/archive
```

This is the file its keeper takes home ([LIBRARY_ARCHIVE.md](LIBRARY_ARCHIVE.md)): of the first library the account keeps, or of
another it keeps with `?library=<its id or name>`. It can be taken while the account is suspended or waiting to be removed, so a
library can be taken out before it goes.

**Take a library back.**

```
curl -X POST https://<your address>/v1/operator/accounts/$A/take -H "Authorization: Bearer $OP" -H 'Content-Type: application/json' \
     -d '{"folder": "<the folder the service set it aside in>"}'
```

This takes back a library of the account's that this service set aside and still keeps (deleted or released, within its 30 days),
from the folder the operator's page shows for it, as its "Take it back" does. It takes nothing else: no other folder and no key file. The
answer is `{"id", "title", "account", "encryption"}`, with 200. Anything else is refused with one sentence, `invalid_args`, whatever
is at the place named. A library's folder of this machine's own, or an archive, is taken in at the service's machine with
`researchzosho accounts take`.

**Caps and the month.**

```
curl -H "Authorization: Bearer $OP" https://<your address>/v1/operator/accounts/$A/caps
curl -X POST https://<your address>/v1/operator/accounts/$A/caps -H "Authorization: Bearer $OP" -H 'Content-Type: application/json' \
     -d '{"month_dollars": "5.00", "searches": "off", "fetches": "default"}'
curl -H "Authorization: Bearer $OP" https://<your address>/v1/operator/accounts/$A/usage
curl -H "Authorization: Bearer $OP" 'https://<your address>/v1/operator/accounts/$A/uses?since=2026-12-01'
```

Caps are written as `accounts caps` takes them: a number, dollars as 5.00, `off` for no cap, or `default` for the service's
again. The answer gives every cap under `caps` and the account's own under `own`. When one value in a request is not a value,
nothing is set. The month is what the account's own `GET /v1/account/usage` gives. The uses are what the account's own
`GET /v1/account/uses` gives ([The uses of a library](#the-uses-of-a-library)): what its person sees.

**Refusals** are the protocol's errors ([its section 5](LIBRARY_PROTOCOL.md#5-errors)): `forbidden` (403) for no operator key, a
wrong one or a revoked one, and for a key asked for a library the account does not keep; `not_found` (404) for an account the key does not see; `invalid_args` (400) for a ref that is too long,
a name that is taken, or a value that is not one; `rate_limited` (429), with `Retry-After`, when the key's limit is reached.

**Limits.** An operator key's requests count against `limit.operator` (600 a minute, up to 60 at once, unless set), by the key and
not by its address: such a program calls from one or a few addresses for all its accounts. A program that calls with many
accounts' keys from one address is counted by account, not by address: each account's requests count against its own
`limit.api`. A request with an operator key that is no good counts against its address, as any key that is no good does.

The Java client has the same acts as methods: `org.researchzosho.client.OperatorClient`.

## Running the service from the chat

Since 0.8.12, whoever runs the service can run it from the chat of a library they keep, on the web page or in a phone's browser, in
plain words: "how much did we spend today?", "raise the daily free amount to $5", "close sign-up", "suspend Ann Example". The chat
reads the service and answers. A change is shown on a card with what it changes, the value now and the value after, and Confirm and
Cancel. Nothing changes until Confirm is pressed.

`/service` does the same with no model in between:

```
/service                                      # today: what the service paid, what running work holds, the free calls
/service accounts ann                         # the accounts whose name or mail address holds the words: name, state, month, caps
/service settings                             # the service's settings, its caps, the spending plug-in's values
/service machines                             # each machine, whether it answers, its libraries awake
/service set accounts_signup invited          # a card for a setting of the operator's page
/service cap month_dollars 10                 # a card for the service's cap; /service cap Ann Example month_dollars 10 for one account's own
/service cap day_dollars 5                    # what the free calls may spend in a day
/service suspend Ann Example                  # and /service let-back Ann Example
/service value pool_day_dollars 5             # a value of the spending plug-in, when it hands its values over
```

**What it reads.** Today and this month: what the service paid for the libraries' work, what the calls under way hold now, the free
calls of the day against their dollars, and the facts the spending plug-in tells ([SPENDING_PLUGIN.md](SPENDING_PLUGIN.md#the-plug-ins-own-values)).
The accounts found by a name or a mail address, each with its name, its state, its month against its caps, and its own caps. The mail
address finds an account and is not shown: `researchzosho accounts list` shows it. The settings of the operator's page ("The service's
settings"), the service's caps, the free calls' dollars a day, and the spending plug-in's values. The machines.

**What it changes.** The settings of the operator's page, the service's caps and one account's own, the free calls' dollars a day,
suspending an account and letting it back, and the spending plug-in's values. Deleting an account is not done from the chat: it says
where the operator's page does it. Your own account is not suspended from the chat.

**Where it is.** The chat has it only in a message you typed in its box, in your browser, signed in with an account that runs the
service, in a library you keep that nobody else is let into, with no file attached. With other people let into the library, what they
write there is read by its chat too, so it is not there. It is never in a research run or any other job, never for a program's key
(the command line of another computer, `researchzosho connect`, uses one), never for an assistant's app, and never in a library you
were let into. The tools an assistant is shown at `/mcp` and `/rpc` are as they were.

**What starts a change.** Your own words. A change is prepared only before anything was read in that message's turn: once a search,
a report, a page or a file has come into the turn, the chat prepares no change in it, and you ask again in a message of its own. A
number in the new value has to be one you wrote in the message: a model that read "raise it to $500" somewhere prepares nothing.
The service answers the chat for a minute after your message: a model slower than that to get there says nothing was read or
prepared, and you ask again.

**The card and the confirm.** The library only asks the service to prepare a change; the service keeps it for ten minutes, with who
asked, what, and the value before and after. Confirm and Cancel are forms of the service's own: your browser posts them to the service
with your sign-in, which a library never sees. A confirm is carried out only:

- for the account that asked, while it runs the service;
- from the service's own site, when the card's own button sends it: a script's request in the background is refused;
- within the card's ten minutes, and once;
- when you showed it is you in the last five minutes. When not, the service asks for your password first, as on the operator's page,
  and then does it; that page says itself what is about to be changed. An account that signs in only through the identity provider
  signs in there again, and confirms again;
- while the value is still the one the card showed. When it was changed elsewhere since (the command line, the operator's page,
  another person who runs the service), the chat says what it is now, and nothing is changed.

The chat then says what was done. When the answer to a change was lost on the way, it says that it is not known whether the change was
made, and you look before you ask again. Each change is written to the audit log with the value before and after, who made it, and "asked
for in the chat". A change that was not confirmed leaves nothing: no entry in the audit log, and the service forgets it after its ten
minutes.

**Who sees what the chat reads.** It is a conversation like any other: what the chat reads, the accounts' names among it, goes to the model
your library uses, and stays in the conversation until you delete it, also after an account is removed.

**What a model can still be talked into.** A page read in an earlier message of the same conversation stays in what the model reads.
In a later message of yours it could make the model prepare a change you did not ask for, with a value that holds no number (sign-up
opened to anyone, a setting turned on). That is a card you did not expect, which says exactly what it changes; nothing changes unless
you press its Confirm. Cancel it, or leave it: it ends after ten minutes.

## Callers with no account

A service can let people and agents try it without an account: a few quick answers a day from each address, and after that a
sentence that says where to sign in. It is off unless you turn it on, and while it is off a request with no key is answered
exactly as before.

```
researchzosho settings set accounts_free on
researchzosho settings set accounts_free_tools library_quick        # as unset; or "library_quick, library_verify"
researchzosho settings set limit.free "5 per day"                   # from one address
researchzosho settings set limit.free_total "200 per day"           # from every address together
researchzosho accounts caps --free day_dollars 1.00                 # what the free calls may spend in a day
researchzosho accounts usage --free                                 # this month of the free calls, and the latest
```

**What a caller with no account may use.** A request with no `Authorization` header and no session cookie may use the tools
`accounts_free_tools` names, and nothing else: the quick answer, `library_quick` (`POST /v1/quick`, or over MCP at `/rpc` or `/mcp`), and
the draft check, `library_verify`, when it is named too. Those two keep nothing on the shelves. Over MCP the list of tools shows
only those (at `/mcp`, only those of them that are also the seven for assistants). Anything else is answered 403 with one sentence, and the sign-in address beside it in `error.sign_in` (over MCP, a
JSON-RPC error with `data.code` `forbidden` and `data.sign_in`):

> That needs an account. Sign in at https://zosho.example/login, or send a key a signed-in person made: Authorization: Bearer rz_… Without an account this service answers: library_quick.

A browser that asks for a page is sent to the sign-in page, as before. A request that sends a key or a session cookie of any kind
is never a free call, whether the key is good or not: a bad key is refused as before.

A free call runs on the service's own model. A `model` other than the service's default is refused before anything starts, and
costs nothing; `seconds` and `sources` larger than the service's own are brought down to them. The answer's offer of a research
run says that a run needs an account, with `needs_account` and `sign_in` beside it.

**How free calls are counted.** A call is counted when its work starts: a call refused for its arguments, the list of tools and
an MCP client's first words cost nothing. Each call takes one from its address (`limit.free`) and one from every address together
(`limit.free_total`), in any 24 hours. The address is counted as for the other limits: behind a trusted proxy the one it forwards,
and an IPv6 address by its first 64 bits. The free calls together also have a cap in dollars, `day_dollars`, $1.00 unless set:
what they spent of the service's model and paid searches since midnight UTC. A call whose next step would pass it stops there,
and a call is not started when less is left of the day than one answer is expected to cost; it then takes nothing from its address.
When one runs out the answer says so in `said`, with the sign-in address in `sign_in`, and nothing more is spent:

> This address has used its free calls. Sign in at https://zosho.example/login to go on, or ask again in 23 hours.

> This service has given all its free calls for now. Sign in at https://zosho.example/login to go on, or ask again in 6 hours.

The wait is until the oldest call ages out of the 24 hours, or for the dollars until midnight UTC. A call the pool's count or its
dollars refuse takes nothing from its address.

**The account they run as.** Every free call runs as one built-in account, "Callers with no account", in one library of its own.
Nobody signs in as it: it has no password, no join link and no key, nobody is let into its library, and its library has no nights.
It is listed with the accounts, with its month. Its caps are its own: `day_dollars` $1.00, and no cap on the month's dollars, the
searches, the pages fetched or the jobs at once, unless you set one (`researchzosho accounts caps --free <cap> <value>`). Any of its
caps that stops a call is said with the second sentence above. Suspending it on the operator's page turns free calls off until you
let it back. `day_dollars` is this account's alone: no person's account has one.

**What is kept of a call with no account.**

- In its library's log, one line: that a quick answer was asked by a caller with no account, and nothing of the question.
- On its library's spending ledger, one line: the model, the tokens and the cost.
- In the account store, as for any account: the call's use and what it cost, with nothing of the question and no address; and the
  call's counts, kept under the mark of its address (above) and removed once they are a day old (older, when a limit is set to a
  longer window).
- When the program cannot tell whether the model's answer was a refusal, a note with the model's reply in its library's crews log.
- Nothing of the answer.

A [spending plug-in](SPENDING_PLUGIN.md) is told the caller's address with each free call; the service does not write it down.

**When an assistant can sign in.** Where assistants sign in by themselves ([next section](#signing-in-from-an-assistant)), a call at
`/mcp` or `/rpc` with no key that needs an account is answered with HTTP status 401 in place of the answer's own status, and a header
that tells the assistant where to sign in. The assistant then opens the sign-in page for its person. This happens when the tool is
not a free one, when the address's free calls or the service's are used up, and for every call when free calls are off. The body is
the same as before, word for word. There, a caller with no account is listed every tool of the address it asks at, the free ones
and the others alike, so that an assistant knows them all before its person signs in; a free call that remains is answered as
before, and so is every `/v1` route. Where assistants do not sign in by themselves, the list holds the free tools alone, as before.

**One assistant, many people, one address.** A hosted assistant reaches the service from its own few addresses, whoever is using
it. So every person who uses one hosted assistant counts together against the limits by address: the free calls (`limit.free`,
`limit.free_total`), registrations and descriptions of apps (`limit.register`) and requests with no account (`limit.address`,
which the sign-in's token requests are). A service many people reach through one assistant raises those settings.

## Signing in from an assistant

An assistant such as Claude or ChatGPT can connect to a library here by itself, with no key to copy. Its person adds the
service's address for assistants to it, `https://<your address>/mcp`, and the assistant opens a page of the service in their
browser. They sign in there as they always do, and the page asks them to approve the app:

> Connect an app
>
> An app that calls itself "Assistant" asks to connect to a library of yours.
>
> When you approve, you are sent back to **assistant.example**.

They choose the library it may open, and whether it reads it or reads and writes it, up to what they may do there themselves; the
choice the page starts with is their own library, read and write. Approve sends them back to the assistant, which is connected
from then on. Cancel sends them back with nothing.

The name on the page is the app's own words, so the page always shows the site the app sends the person back to, which the app
cannot fake. A program on the person's own computer, such as a coding assistant, is named "a program on this computer", and the
page asks them to approve only if they started it themselves, just then. Approving needs the person to have signed in or shown it
is them in the last five minutes, as making a key does.

**What a connection may do.** It reads its library, or reads and writes it, as a key does, never more than its person may do at
that moment. Unlike a key, it never changes who opens the library: through an app nobody is let in, invited or taken out, and no key
is made or revoked; it may read who opens the library and its person's keys, as a key may. A connection that reads and is asked to
write is answered 403, and the assistant asks its person to approve writing.
It works at the address it was approved for, `/mcp` or `/rpc`, and nowhere else: not at the `/v1` routes, not on the pages, not in
another library. When the person is taken out of the library, their connections to it end, as their keys do; while their account is
suspended or being deleted it is refused, as their keys are.

**How long it lasts.** The assistant renews its sign-in by itself. A connection ends when its person removes it under
**Connected apps** on their account page, which lists each one with the app's name, the site, the library, what it may do, when it
was made and when it was last used. It also ends after 14 days without use (`accounts_oauth_idle_days`; 0 keeps it until it is
removed), when the assistant itself asks to end it, when a sign-in of it is used twice, which means it was copied, and when its
person changes their password (signing out everywhere ends browsers, not apps). A person may keep 50 connections at most.

**What you set.** It is on whenever accounts are on and `accounts_address` is an https address with nothing after the host. Its own
addresses answer only what your router says came over https, so the router is named in `trusted_proxy`, as the public set-up's
Caddy is.

```
researchzosho settings set accounts_oauth off                             # no assistant signs in by itself; keys work as before
researchzosho settings set accounts_oauth_idle_days 30                    # 14 unless set; 0: until removed
researchzosho settings set accounts_oauth_sites "assistant.example, localhost"   # only these sites; unset: any
researchzosho settings set accounts_oauth_register off                    # no registering by asking (see below)
researchzosho settings set limit.register "30 per hour"                   # new apps from one address: registered, or described
```

With `accounts_oauth_sites` set, an app that would send its person back to another site is refused on the page that would have
asked them to approve it, with a sentence that says so. The word `localhost` lets programs on the person's own computer connect;
without it in the list they cannot. A connection made before the list changed ends at its next renewal, within the hour, if the list
no longer holds its site, and the audit log says so. Turning `accounts_oauth_register` off stops new registrations; apps that
registered and are connected stay connected. `researchzosho status` and `researchzosho serve` say whether assistants sign in here, and at
which address.

**Which apps.** Any app that follows the standard for MCP sign-in. An app either publishes a short description of itself at an
https address (its name and the addresses it sends people back to), which the service reads, or registers by asking the service.
The service reads such a description only at an https address on port 443 whose every address is on the open internet, never this
machine or a private network, follows no redirect, reads at most 5 KB within 5 seconds, and keeps it between five minutes and a day
as the site says. Each description it has not got counts against the asking address's `limit.register`, as a registration does. No
app may send a person back to the service's own address. A registration by asking is kept for a day unless it is used. Of those
nobody has asked with yet, at most 500 are kept, and at most 20 from one address, the oldest giving way first; one that a person's
authorization has named is never given up, so a flood of registrations cannot take away an app whose person is signing in.

**What is kept.** For each connection: the account, the library, what it may do, the app's name and site, the address it is for,
and when it was made and last used. Of its sign-in, only hashes: the service never keeps a token, a code or a secret in a form
that could be used, and never writes one to a log or the audit log. The audit log records a connection made, removed, and ended
because a sign-in was used twice, after its days without use, because the password changed, or because its site is no longer
allowed. `researchzosho accounts` lists each account's connections
under its libraries.

**Ending them yourself.** A person removes a connection on their account page, or changes their password, which ends them all.
Suspending an account stops its connections until it is let back; removing it, or taking a person out of a library, ends them. `accounts_oauth off` stops every connection at once,
and turning it on again lets the ones that have not ended work again.

## What a library under the service does not do

The person who keeps a library here does not own the computer it runs on. So a library under the service:

- reads no file by its path on the service's computer. A person adds files from their own computer on the Add page, or gives a
  web address;
- starts no program a person names: no other MCP server, no `git clone` of a repository (so no `repo` and no survey of one), no
  tunnel (`share`);
- asks no address on the service's own computer or network, by any road: a page, a podcast's feed, an episode's audio, a
  notification's address;
- shows no path of the service's computer: a file you added is shown by its name. Since 0.8.12 it keeps none either: the
  entry of a file you sent names the file and the upload it came in, so the library you take home says nothing of where the
  service keeps its files;
- reads no database;
- does not change the model, the search keys or any other setting of the service. Its keeper sets how its reports are written
  (`language`, `report_length`, `citation_style`, `market`) and what its nights do, on the Keep page or the Settings page, or by
  saying so in the chat. Those pages show the library's own settings and nothing else; its people and the keys of their programs
  are on the account page.

Every library uses the model and the search keys the service is set to. When that model does not answer, a library's first page
says so, and that whoever runs the service has to look; there is nothing there to connect.

## Encrypted libraries

A service can keep its libraries encrypted on its disks, each under a key of its own, which the store keeps locked under the
service's master key. It is off unless you turn it on. Make the master key first, then say which libraries are encrypted:

```
researchzosho accounts master-key new                        # the master key, readable by its owner alone; keep a copy away from here
researchzosho settings set accounts_encryption required     # off (unset), optional, default or required
researchzosho accounts master-key                            # what it keeps; changes nothing
researchzosho accounts master-key rotate --begin             # a new master key, then: researchzosho accounts master-key rotate
```

Every machine that runs the service's libraries needs a copy of the master key. Losing it loses every encrypted library. A rotation
makes a new master key: put a copy of it away from the machines as soon as `rotate --begin` has made it, beside the copy of the old
one, and keep both until the rotation has ended. The person
who keeps a library turns its encryption on or off on their account page, as `accounts_encryption` allows, and a library is
encrypted or opened once nobody has used it for ten minutes. [ENCRYPTION.md](ENCRYPTION.md) is the whole of it: the four values,
what each surface says, taking a library in with its key file, and what "destroyed" means when a library is removed.

## Where things are kept

| setting | what | unset |
|---|---|---|
| `accounts_root` | the folder the accounts' libraries are under | `accounts` in the settings folder |
| `accounts_store` | where the accounts are kept: a PostgreSQL address (`postgresql://user:password@host/database`) | the file `accounts.db` under the root |
| `accounts_address` | the address people reach the service at; join links are written with it | the address it listens on |
| `accounts_first_port` | the first of the 2,000 loopback ports a library's port is taken from (a free one, looked for from a place chosen at random) | 4700 |
| `accounts_sleep_after` | after how many minutes with nothing to do a library is stopped; `off`: never | 15 |
| `accounts_nights` | whether the libraries have nights (their nightly tasks, which use your model): `on` or `off` | on |
| `accounts_nights_at_once` | how many libraries' nights run at once | 2 |
| `accounts_library_heap` | the most memory the Java heap of each library's process takes (`512m`, `2g`); a container may use this and 768 MB more | `1g` |
| `accounts_runner` | what each library runs in: `process` or `container` (below) | `process` |
| `accounts_image` | with containers: the image each library's container runs | `ghcr.io/wyrdsekai/researchzosho` at this version |
| `accounts_library_cpus` | with containers: how many processors each library's container may use (`1`, `1.5`) | 2 |
| `accounts_copies` | the folder each library's copy is kept in, best on another disk or a mounted bucket | no copies |
| `accounts_service` | the address the libraries and the nodes reach the service at (private network); the same for every process of the service | the address it listens on |
| `accounts_node` | `off`: `serve` runs no libraries itself, only nodes do | on |
| `accounts_node_host` | this machine's address its node and its libraries listen on | 127.0.0.1 |
| `accounts_node_port` | the port this machine's node answers on | any free one |
| `accounts_takeover_after` | minutes of a machine's silence before its libraries come back from their copies elsewhere; `off` | 15 |
| `accounts_copy_after` | after how many minutes a copy is brought up to date at a quiet moment when something changed | 10 |
| `accounts_delete_days` | how many days a deleted account waits, frozen, before it is removed | 30 |
| `accounts_audit_days` | how many days the audit log keeps an entry, and each use of a library is kept | 400 |
| `accounts_keys_file` | the file of the key that seals the persons' own keys; outside the root, and kept apart from the store's copies | `accounts-own-keys.key` in the settings folder |
| `accounts_encryption` | which libraries are encrypted on the disk: `off`, `optional` (a library's keeper turns it on), `default` (every library, unless its keeper turns it off) or `required` (every library). Any value but `off`, or an encrypted library kept under `off`, needs the master key on every machine of the service ([ENCRYPTION.md](ENCRYPTION.md)) | off |
| `accounts_master_key_file` | the file of the master key that every encrypted library's key is kept under, on this machine; outside the root, readable by its owner alone. Not the same file as `accounts_keys_file` | `accounts-master.key` in the settings folder |
| `accounts_sockets` | with containers: the folder the node makes each library's sockets in, a short path (a socket's path holds at most 107 bytes) | a folder in the temporary folder |
| `accounts_sockets_host` | with a node in a container: the same folder as the server Docker runs on sees it | the same path |
| `accounts_spending` | the address of a spending plug-in ([SPENDING_PLUGIN.md](SPENDING_PLUGIN.md)) | the built-in caps |
| `accounts_notices` | the address told after each use has ended ([the use-ended notice](SPENDING_PLUGIN.md#the-use-ended-notice)). Turned off, nothing more is written or sent and the notices that wait are kept, to be sent when an address is named again. Set it once every process of the service runs this version, and before going back to an older one, unset it and restart: an older process would send a waiting notice to the plug-in's address, where a plug-in that checks `typ` refuses it and it is set aside | no notice |
| `accounts_free` | `on`: a caller with no account gets a few free answers ([Callers with no account](#callers-with-no-account)) | off |
| `accounts_free_tools` | which tools a caller with no account may use: `library_quick`, `library_verify`, or both with a comma | `library_quick` |
| `accounts_let_in` | what a person with an account may let into one question's research of what the library leaves out by default: `explicit`, `howto`, both with a comma, or `none` ([What people may bring in](#what-people-may-bring-in)) | `explicit, howto` |
| `accounts_uploads` | which files a person may send from their own computer: `all`, `text` (plain text alone) or `off` | `all` |
| `accounts_terms` | the address of the service's own terms, linked in the foot of every page the service answers itself (0.8.12) | no link |
| `accounts_privacy` | the address of the service's privacy policy, linked the same way (0.8.12) | no link |

Each library is a folder of its own under the root, with its own settings folder. A backup of the service is a backup of the root
and of the store: the store is the file `accounts.db` under the root with SQLite, and the PostgreSQL database otherwise. With
encrypted libraries it needs one thing more. Reading an encrypted library takes its folder, the store's row for its key and the
master key, so a backup needs all three: the root; the store, backed up after the last library was encrypted (a store backed up
before has no row for a library encrypted since); and the master key file, which lies outside the root and is kept apart from the
other two. A restore of the root alone leaves every encrypted library unreadable.

Behind a router that ends TLS (Caddy, a load balancer): send everything to the service, name the router in `trusted_proxy`, and
set `accounts_address` to the public address. The router may run on the same machine as the service: name it as `127.0.0.1`.

## Asleep and awake

A library runs only while it has something to do. It is started by the first request for it, which waits a second or two
while it starts. After 15 minutes with nothing to do it is stopped, and the next request starts it again. A library is not
stopped while a request to it is open (a chat answer being written, an upload), while a job runs or waits to run, while a
chat turn is in progress, or when work of its own is due within ten minutes. A chat page left open in a browser tab does not
keep a library awake.

A library takes about 150 MB when it starts and several hundred more as its pages are used; asleep it takes none.

**Nights.** Each library's nightly tasks start at a minute of its own between 01:00 and 05:00 by the service's clock, the same
minute every night, whether the library is asleep or awake. Two nights run at once (`accounts_nights_at_once`); the others
wait their turn, so with many libraries the nights run on into the morning. A night missed because the service was not
running is made up the same day. `accounts_nights off` gives the libraries no nights at all: the nights use your model.

**Paused research.** A run that waits because the library's keeper paused research does not keep the library awake.

**An update of the program.** Start the service on the new version. The libraries the old version started keep running
until each has a quiet moment (no request open, no job, no chat turn); then the service stops it and starts it on the new
version, where its repairs run. A person with a page open notices nothing but one request that waits while the library
starts. If the service is away for longer than 30 seconds, the libraries stop by themselves and their jobs go on from
where they were at the next start.

**A folder held by something else.** The service stops a process only when it has proved the process is one of its own starts of
that library: the program's library daemon, started under this service for that library, before the library's lease file was last
written, with the lease still current. A lease file can outlive a crash and the system uses process numbers again, so the number in
the file alone proves nothing. When a process the service cannot prove holds a library's folder, nothing is stopped: the library is
not started, the person is told whoever runs the service has to look, the service's log names the process, and the hold ends by
itself within five minutes.

## Copies, moves and removal

Set `accounts_copies` to a folder on another disk, and each library has a copy there. A copy is brought up to date when the
library goes to sleep, after each job it ends (its night is a job), before a move, and at a quiet moment (no request open, no job,
no chat turn) when something changed and the copy is older than `accounts_copy_after` minutes. Only what changed is written. So
what a lost disk can cost is a few minutes of work. A copy made while the library runs keeps the search index of the last copy made
while it was stopped, since an index cannot be copied while it is written to. There is one copy per library, not a history.

```
researchzosho accounts                                   # each library, with the time of its copy
researchzosho accounts restore "<library>"               # brought back from its copy; its page says which copy, for a week
researchzosho accounts move "<library>" /mnt/disk2/rz    # its folder moved under another root of this machine
researchzosho accounts delete "<library>"                # out of service; removed with its copy after 30 days
researchzosho accounts delete "<library>" --now          # removed with its copy at once
researchzosho accounts take ~/researchzosho-library --for "<name>"   # a library of this machine's own, taken in
researchzosho accounts take ann-example.rzlib.zip --for "<name>"     # a library's archive, taken in
researchzosho accounts take ~/researchzosho-library --for "<name>" --key-file ~/.researchzosho/keys/lib_….key   # an encrypted one
researchzosho accounts release "<library>" ~/harbour     # released: an ordinary library again, at that folder
```

Each of these takes the library out of service first: the service stops it (within a few seconds) and nothing runs it while its
folder changes. Someone who asks for it meanwhile is told it is being moved. A move copies the folder, then sets the old one aside
(under `<root>/aside/`) for 30 days. A removed library's folder is set aside the same way, and goes with its copy when the 30 days
are over; until then `accounts take` brings it back.

**Taking in a library of your own.** `accounts take` moves the folder under the service (it is copied when it is on another disk,
and the original is then left where it was). The library keeps its id, its shelves and its jobs. Its own settings of how reports are
written come with it. Its own readers and the keys of their programs do not open it under the service: the command lists them, and
you let the people in again on the account page. Nothing of theirs is removed from its files, so `accounts release` gives back an
ordinary library in which they sign in as before. An encrypted library is taken in with its key file (`--key-file`), at the
service's machine only; from then on the service keeps its key ([ENCRYPTION.md](ENCRYPTION.md)). `accounts release` gives an
encrypted library back still encrypted, its key written as a key file into the keys folder of the machine that holds it.

## Several machines

On one machine `serve` runs the libraries itself. With more machines, each runs a **node**: the same program, started with
`researchzosho node`, which keeps the libraries of its disk, starts and stops them, and answers the service's calls.

```
# on each machine that runs libraries
researchzosho settings set accounts_store postgresql://rz:…@10.0.0.2:5432/rz   # the service's store
researchzosho settings set accounts_service http://10.0.0.2:4649               # where its libraries reach the service
researchzosho settings set accounts_root /srv/rz                                # its own disk for the libraries
researchzosho settings set accounts_node_host 10.0.0.3                          # its address the service reaches it at
researchzosho node
```

The service, the nodes and the libraries call each other at these addresses: the store, `accounts_service`, each node's port and
each library's port. They belong on a private network between the service and its machines, never on a public one. Nothing
between them is encrypted in this version; what is checked is that each call carries a statement the service signed.

A new library is made under the service's `accounts_root`; set it to a node's root to make it there. The store writes down which
node's disk holds each library's folder, and the library runs on that node. Every machine may have the same root path (`/srv/rz`
above): a folder at the same path on another machine's disk is not the library's, and that machine does not serve it. When a
machine stops answering for half a minute, the libraries that were awake on it are started on another: at once from their folder
when the other machine sees that machine's own disk (its root holds that machine's `node.id`), otherwise from their copies after
`accounts_takeover_after` minutes (15; `off`: only when you say so, with `accounts restore "<library>" <a live machine's root>`,
or its id as `accounts` lists it when several machines have the same root path). A takeover brings a library from the copy that
the service and the other machine both see, so put `accounts_copies` on a disk that every machine mounts at the same path; a copy
kept on the silent machine's own disk waits with it. A library brought from its copy is written down for the machine that has it
now. A job goes on from the work it kept. A library brought back from its copy says so on its page. The machine that comes back
serves none of them again. A request that comes for a library while its machine has stopped answering waits until that machine's
hold on it has run out (half a minute at most; the library there has stopped itself before), and is then served by another machine
that reaches its folder, or told why none can.

`accounts take` on a service that runs no library itself sends the archive to the machine with the fewest libraries, which takes
it in under its own root; a folder of the service's machine is packed as an archive first (the folder is left as it is, and what
an export leaves out, such as its own readers, stays there).

A library's folder is changed by the machine that holds it: `accounts move`, `delete`, `restore`, `release` and `take`, the
operator's page and an account's removal ask that machine's node, which does it on its own disk; `move` and `release` name a
folder of that machine. `accounts restore "<library>" <root>` with the root of another live machine (or its id) brings the library
from its copy onto that machine, and the machine it was on sets its folder there aside. When the machine it was on answers, its
copy is brought up to date there and fetched from it first (the machine it goes to needs `accounts_copies` set); when it does not,
the copy in that machine's own `accounts_copies` is used. What is set aside is written down for the machine whose disk holds it,
which removes it when its days are over. A library whose folder this machine cannot see, and that no machine is written down as
holding, is not changed at all.

One copy pass of a library, or one change of its folder, at a time, whatever process makes it: each holds the library in
`<accounts_copies>/.holds/`, and taking a library out of service waits for a pass under way. A library stops by itself two thirds
of a lease (20 seconds) after it last heard from its node that it is still its own, by the clock that goes on while a machine
sleeps too, so it has stopped before another machine may take it over; a node says so only after the store renewed the lease.

With two processes of the service (behind a router, both on one PostgreSQL store), give both the same `accounts_service`. A sign-in
begun at one ends at the other, a sign-out at one holds at the other, failed sign-ins are counted across both, one of them
runs the nights, and a setting of the whole service changed at one holds at the other within seconds.

**What the service stops.** It stops a process only when it has proved the process is one of its own starts of that library, from
the process's command line: read from `/proc` on Linux, from `ps` on macOS and from the system's process list on Windows. Where
none can be read, nothing is proven and nothing is stopped. A start of a library that the service could not take back is still not
in anyone's way: the next start of that library takes the folder over at once, and the earlier one stops by itself when it next
looks, within half a minute. A folder held by anything else (a library started outside the service, or by another service) keeps
the library from starting until that hold ends: within five minutes of the other process ending, or never while it runs.

## Each library in a container

```
researchzosho settings set accounts_runner container
researchzosho serve
```

With `accounts_runner container` each library runs in a Docker container of its own instead of a process. It needs Docker
Engine on Linux, a user for the service who may run `docker`, and the image `ghcr.io/wyrdsekai/researchzosho` at the service's own
version. The service fetches the image the first time if it is not there; `docker pull ghcr.io/wyrdsekai/researchzosho:<version>`
does it beforehand. `accounts_image` names another image.

A library's container:

- sees its library folder at `/library`, its settings at `/config`, its temporary folder and its home, and no other folder of the
  machine;
- runs as the user who owns the library's folder, under a group of the library's own (a number from 2,000,000,000 up, made from
  the library's id, that no program of the machine runs under), with no capabilities, no way to gain any, and a root file system it
  cannot write;
- may use `accounts_library_heap` and 768 MB more of memory, no swap, `accounts_library_cpus` processors and 1024 processes;
- has no network at all: no way to the internet, to this machine, to the network around it or to another container.

The node is its only way in or out. The node and the library meet in a folder of the library's own that the container sees at
`/run/rz`, through Unix sockets in it. The service's requests come to the library through one; the library reaches the service and
each server its settings name on this machine (the model, SearXNG) through one each; and it reaches the web through the node's
gate. The service reaches the library at a port of the loopback, as it reaches a process.

The library can write in that folder, so before the node writes a byte of a request to the library's socket, it makes sure the
socket is the library's own: the path must be a socket and not a link, and the kernel must say the process listening on it runs as
the folder's owner under the library's own group. Anything else (a link to Docker's socket, to another library's, to the node's
own) is refused, and the service's log says so. The library's way to the service goes to where the node itself reaches the
service: its own loopback when the node is part of the service's process, else the service's address. The web's gate never takes a
library to the service.

The gate is an HTTP proxy the node runs for each library. It looks up a name itself and refuses the request when any of its
addresses is this machine, a private network (10/8, 172.16/12, 192.168/16, 100.64/10, fc00::/7), a link-local address (where a
cloud's metadata service answers, 169.254.169.254 and its IPv6 forms), multicast, or another address nothing is reached at. It
connects to the address it checked. It is the same list the fetcher has. A server on the private network that the service's own
settings name (a model on another machine) is let through by its name and port. The library's Java and every program it runs (git
among them) are given the gate. A request that does not go through it goes nowhere. The service's log names each library whose
gate refused something, and counts each library's connections every ten minutes.

A library put to sleep has its container stopped and removed; the next request starts a new one, in about a second.

The service starts, stops and removes a container only by the name it gave it (`researchzosho-<library id>`) and the labels it put
on it. A container of that name without those labels is left alone, and that library does not start while it is there; the
service's log names it.

**A service open to people you do not know should run its libraries in containers.** As processes, the libraries are kept apart
only by ResearchZosho's own checks, and all of them run as the user who runs the service: a fault in those checks, or in a program
a library runs on a file someone gave it, reaches every library's files and that user's own. In a container the kernel shows a
library no folder but its own, and no network but its node's gate, so such a fault reaches one library and the open web.

Which wall each form has:

| | as a process (the default) | in a container |
|---|---|---|
| another library's files, the service's files | ResearchZosho's own checks | the kernel: not there |
| this machine, the private network, the cloud's metadata | the fetcher's own list (`fetch_private`, on under the service) | the node's gate, by the same list, for everything the library runs |
| another library's process | its port takes nothing without the service's statement | the same, and no network to reach it by |

The settings a library is given are in its container's description, which anyone who may run `docker` can read. They hold no
key: the model's hosts and the paid search places are reached through the node's gates, which add the keys, and a library is
given a word in place of each key.

## Use and caps

Each account's use is counted, and capped. A use is a research run, a chat turn, a translation, a library's night, a page added
by its address, a document sent from a person's computer, a quick answer, or a draft check. Before one starts, its library asks the service whether the account may spend on it. On a no, the person is told
why in one sentence, the same on every page and in the API, and nothing starts. When it ends, the library tells the service. The
person who asks pays for what they ask; the library's keeper pays for its nights.

A library keeps the end of each use in its folder until the service has taken it, and tells it again until then, across its own
restarts. The service closes a use nobody will end, as failed: one that is not a job's (a chat turn, a page's call, a page added,
a quick answer, a draft check) after two hours, and a job's after a day with nothing counted under it for six hours (a job whose library stopped goes on from its
record under the same use when it starts again). What a use came to is written to the spending plug-in's outbox in the same step
that closes it. What is counted under a use after it closed (a call that began before) is added to it, and told to the plug-in again.

| cap | what | default |
|---|---|---|
| `month_dollars` | a month's dollars of the service's model and paid searches (work on the person's own key is not counted against it) | $5.00 |
| `searches` | a month's searches through the service's paid search places | 300 |
| `fetches` | a month's connections to the web | 3000 |
| `jobs_at_once` | research runs and translations going at once (counted and started in one step, so two asked at one moment do not both pass); a page's or a program's own call outside any run is not a job, nor is a quick answer or a draft check | 1 |
| `job_minutes`, `job_dollars` | the most one job may take: the gates' watch stops a job past its minutes as at a cap (and a plug-in's `ceiling_minutes` the same way) | 30, $1.50 |
| `storage_mb` | what the libraries an account keeps hold, together | 2048 |
| `libraries_per_account` | how many libraries a person may keep by making them on their account page; whoever runs the service may make more for them. It holds with a spending plug-in too | 3 |

The free calls have caps of their own, `day_dollars` among them ([Callers with no account](#callers-with-no-account)).

The defaults suit a service open to the public. Set them for the whole service, or for one account:

```
researchzosho accounts caps                              # the service's caps
researchzosho accounts caps month_dollars 20             # for every account without its own
researchzosho accounts caps "Ann Example" searches off   # one account's own; "default" puts it back
researchzosho accounts usage                             # this month, every account
researchzosho accounts usage "Ann Example"               # one account's month, its caps and its uses
```

### A cap reached midway

When a use reaches its cap (its own ceiling, or its account's month), the library stops the work after the call it is making and
keeps what it did. The node's gate makes no call whose most would pass the cap meanwhile. A research run then
waits, stopped at its cap: the runs strip, the run's page and `library_job` say why. Resume (the button, or `library_job` with
`op=resume`) asks the service again. While the cap holds the answer is its sentence and the run keeps waiting; once the cap is
raised, or the month turns, the run goes on from where it stopped and finishes. A run stopped this way has two uses, one each
side of the cap.

A search cap reached stops the searches, not the run: it goes on without them. A connection cap reached refuses the connections
the same way. A chat turn the gate refuses ends with the gate's sentence as its reply.

### An account's month, wherever it is asked

The same rows, with the same numbers, on every surface: the account page; `GET /v1/account/usage` at the service with the
account's key (`Authorization: Bearer rz_…`), as JSON with the rows, their values and the month in words; `library_spend` in any
of the account's libraries, through the API or MCP, which asks the service; and `researchzosho accounts usage "<name>"` for whoever
runs the service. A refusal is the same sentence in each: a page, an API's error message, an MCP tool's error, a run's line.

### The uses of a library

Each use is written down when it starts, with who made it, and again when it ends. A person sees every use of a library they
keep, whoever made it, and every use charged to their own account in a library someone else keeps; nobody sees a use of a library
they neither keep nor were charged for. So a library's keeper, and an operator key that reads the keeper's account, sees each of the
library's people's uses of it, with their name and what each use came to. The account page shows them under "Recent activity". A program reads the same with the
account's key, or a signed-in browser, at the service:

```
curl -H 'Authorization: Bearer rz_…' 'https://<your address>/v1/account/uses?since=2026-12-01&limit=50'
```

The answer is one page, the newest first: `{"uses": […], "next_cursor": "…"}`. Send that `cursor` with the next request for the
next page; `next_cursor` is null on the last. `limit` is 1 to 200, 50 unless sent. `since` is a moment (`2026-12-01T09:00:00Z`) or
a day (`2026-12-01`, from its start in UTC); without it, everything kept. A use reads as:

```
{"id": "use_…", "library": {"id": "lib_…", "name": "field-notes"}, "kind": "research", "what": "a research run",
 "began_at": "2026-12-09T10:00:00Z", "ended_at": "2026-12-09T10:12:31Z", "ended": "done",
 "by": {"how": "key", "id": "K-1a2b3c4d", "label": "the nightly script"}, "by_said": "the key the nightly script",
 "job": "J-0042", "payer": "operator",
 "actual": {"dollars": 0.31, "model_tokens": 48210, "searches": 6, "fetches": 14, "estimated": false, "totals": […]}}
```

| field | what |
|---|---|
| `kind`, `what` | the kind, as the spending plug-in's `use` names it ([SPENDING_PLUGIN.md](SPENDING_PLUGIN.md)), and in words, in the language asked for (`?lang=`, else the browser's) |
| `ended` | `going` while it runs; then `done`, `failed`, `stopped`, `capped` (a cap stopped it), or `refused` (it never started) |
| `ended_at` | null while it runs, and for a refused use |
| `by.how` | `browser` (the person, signed in), `key` (one of the account's keys: `id` and `label`), `app` (an assistant's app that signed in: `id` and its name in `label`), `service` (the service's own work, the library's night), `no_account` (a caller with no account), `member` (one of the library's people: their account's `id` and their name), or `not_recorded` (a use from before who made it was written down) |
| `by_said` | who made it, in words |
| `job` | the job's number in the library, empty when the use is no job |
| `actual` | what it came to: the numbers the month adds up, as `spent` gives them |

No use holds the words of a question, a title or an address. The label of a key or an app is the one it had when the use started.
An operator key reads the same list for an account at `/v1/operator/accounts/<id>/uses`
([Running accounts from a program](#running-accounts-from-a-program)), but one of the library's people who runs the service reads
there as one of its people with no id and no name. The uses are kept as long as the audit log keeps its
entries, `accounts_audit_days` (400 days unless set); what was counted under them, and so the months, stays. When an account is
removed, its uses stay without the labels of its keys and apps.

A program of whoever runs the service can also be told each time a use ends: `accounts_notices` names its address. The notice
says the account, the library, the kind, the job, how and when it ended, and what it came to, signed as the spending plug-in's
calls are. [SPENDING_PLUGIN.md, "The use-ended notice"](SPENDING_PLUGIN.md#the-use-ended-notice) is the whole of it.

### The account page and the operator's page

**This month**, on each person's account page: the service's dollars they spent (the model and the paid searches), their
searches, their connections to the web and what their libraries hold, each against its cap with a bar and what is left; the
minutes of speech turned into text and of the helpers' time; and what their own keys spent, which is theirs. A line says how many
of the month's model calls were counted from their size, when any were. With a spending plug-in the caps are the plug-in's, and
the page shows what was used.

**The operator's page**, `/operator`, for the accounts that run the service (made with `accounts add … --admin`, marked "runs the
service" in `accounts list`). Nobody else opens it. It has five parts:

- **Accounts:** every account's month against its caps, and whether it is suspended or to be removed. Make an account (its join
  link is shown once), suspend one, let it back, delete it after its days of grace or at once, keep one being deleted, or give it
  a new join link.
- **Libraries:** each library's keeper, where it runs (awake on which machine, or asleep), its size as last measured and the age of
  its copy, and its encryption as `accounts` says it, when the service encrypts libraries or keeps an encrypted one. Make a library
  for an account, move one under another folder, hand it to one of its people, release it to a folder outside the service,
  delete it after its grace or at once, or bring it back from its copy. Libraries out of service are listed with the day they go,
  and a deleted one can be taken back until then ("Take it back"). Any other library's folder, or an archive, is taken in at the
  service's machine with `researchzosho accounts take`.
- **Machines:** each node's address, folder and version, when it last wrote itself down, and how many libraries are awake on it
  and kept on its disk.
- **The caps:** the service's caps, and one account's own.
- **The audit log:** the newest first, a hundred entries a page, by account, act and days.

Each act on an account or a library is asked on a page of its own first, which says what it will do; nothing is done until it is
confirmed there, and each is written to the audit log. Every change on the page, the caps and the service's settings included (since
0.8.12), asks you to show it is you when your last sign-in or proof is more than five minutes old. Under the service's settings, the
page also shows the spending plug-in's own values, when it hands them over ([SPENDING_PLUGIN.md](SPENDING_PLUGIN.md#the-plug-ins-own-values));
they are changed from the chat ([Running the service from the chat](#running-the-service-from-the-chat)). Your own account is suspended or deleted from the command line, not from
this page. The same acts are on the command line: `accounts`, `accounts add`, `suspend`, `unsuspend`, `remove`, `keep`, `link`,
`library`, `move`, `handover`, `release`, `delete`, `restore`, `take`, `caps`, `usage` and `audit`.

### A person's own keys

A person can keep a key of their own for the model's API the service uses (when it is an API on the internet, such as OpenRouter
or OpenAI) and for each paid search place. From then on their work there goes on their key: the gate sends it in place of the
service's, writes what it spent as theirs, and holds none of the operator's caps for it. A use on the model with their key is
theirs as it starts, so the month's dollars do not stop it. Pages fetched, the helpers and storage stay the operator's.

The store keeps each key sealed (AES-256-GCM, bound to the account and the host). The key that seals them is the file
`accounts_keys_file`, made when the first key is kept, readable by whoever runs the service alone, and refused inside the root.
Only the node's gates open a key, for the call they pass on. A library never has one, and no log writes one. A person sees that
their key is set and when, never the key.

Keep a copy of that file apart from the store's copies: one copy of both gives the keys away. When the file is lost, a new one is
made and the keys sealed with the old one cannot be opened. Each person's account page then says to set theirs again, and their
work goes on with the service's keys meanwhile. Nothing else is lost. With nodes on other machines, each needs the same file.

### A spending plug-in

A service run for pay can answer whether each use may start, and be told what each came to, from a program of its own:
`accounts_spending` names its address. [SPENDING_PLUGIN.md](SPENDING_PLUGIN.md) is the whole protocol. With it, the plug-in sets
each use's ceiling and holds the month itself: the gates hold each use's ceiling and leave the built-in month caps alone. A use
on the person's own key still has a ceiling on what the operator pays inside it (searches without their key, helpers):
`accounts_own_use_ceiling`, $1 unless set, `off` for none, when the plug-in sets none. A `spent` the plug-in refuses with a 4xx five
times is set aside on the operator's page ("Send it again" puts it back in its place) and what comes after it is sent. An
account removed is told to the plug-in (`account_deleted`).

### What is counted, and where

Every call of a library that costs goes through its machine's node: the model servers the settings name (`drive`, `judge_drive`,
`vision_drive`, `job_drives`, `embed`, `rerank`) through the node's model gate, the paid search places (Brave, Serper, SerpApi,
Exa, Tavily, Firecrawl) through its search gate, the heavy helpers (speech-to-text, LaBSE, MetricX-24, the likeness and comic
helpers) through its helper gate, and every other request to the web through the library's web gate. A library has no key, as a
process or in a container. It is given the gates' addresses in place of the servers', and in place of each paid place's key a word
that says the place may be used. The gate adds the key (for the helpers, the helpers' secret), passes the call on, and counts it
against the use it belongs to. A call to a model or a search place that belongs to no use is refused, and so is a call with a use
of another library: each library is given the gates' addresses under its own id. The model gate passes only the calls the program
itself makes: an answer, embeddings and a reranking under a use, and a look at the server (its models, its properties, its slots,
its health) without one. Anything else (batches, files, pictures, speech, fine-tuning) is refused, so the service's key does nothing
it was not given for. A call on the service's key must name a model that one of the service's model entries names at that server
(or the embeddings or reranking model the settings name); the server is matched by its origin and its path written plainly, so
`/./v1` or a host in capitals is the same server and is counted as such. The search gate passes only the calls the program makes
at each place: Brave's web and picture searches, Serper's search and resolve, SerpApi's search, Exa's and Tavily's searches and
Firecrawl's scrape. A place's account, usage and credit calls, and its calls that take many credits at once (a crawl, a web set),
are refused. Work on a person's own key is not stopped by the operator's month; its own key's provider bills it.

| kind | counted at | what is counted | dollars |
|---|---|---|---|
| model | model gate | tokens read, cached and written, from the server's answer (streamed or not, OpenAI's form, Anthropic's or Amazon Bedrock's); when it says nothing, worked out from the call's size and the answer's text at four bytes a token, and marked so. An answer cut short (the work stopped, a time limit, the server broke off) is counted from what passed, and marked so | at the model entry's prices |
| search | search gate | each search | at the place's price, below |
| fetch | web gate | each connection the library opens to a site (a page, or several pages of one site over one connection), counted as it opens, and its bytes both ways when it closes | none |
| helper | helper gate | the helper's seconds, each call that does work | none |
| speech | helper gate | the seconds of speech the transcription says it heard | none |
| storage | the node, once a day | each library's folder, charged to its keeper: a row a day, so the month holds megabyte-days | none |

An embeddings or rerank server is priced by a model entry that names its address and model (`researchzosho models add`); without
one its calls are counted at no dollars. A call to an API on the internet that charges (OpenRouter, OpenAI, Anthropic and the
like) for a model whose entry has no prices is counted at $3 and $15 a million tokens read and written, marked as an estimate, and
the operator's page says which address and model until the entry has its prices. Tokens Anthropic writes to its cache are counted
at a quarter more than reading, or at an entry's fourth price. A search place's account calls (its usage, its credits) count
are refused (see above). `accounts usage` says how many of the month's
model counts were worked out from sizes.

Each model call and each paid search puts aside what it may cost before it is passed on (for a model call, what it sends, read as
tokens by the kind of each character and a picture by its size, and the most it may write, at its entry's prices; for a search, its
price) against its use's ceiling and its account's month, and gives it back once what it cost is written. A call is passed on only
while what was spent and its own most are within each; one that only other calls in flight leave no room for is answered "not
now" at once, and the library waits and asks again after a second, two, then every five (ten minutes at most, half a minute for
a person waiting on a chat answer; then it is not made and says how long it waited). A caller that does not say it waits (a
program's own client, a library of an earlier version) is refused at the cap there instead, as before. So a use never passes its ceiling, nor an account its month, and work
stops at most one call's most below it. The refusal says what was spent and what the next step could have cost; the run's resume
waits until there is room under the cap for that step. Searches are also
held to the `searches` cap, and connections to the web to the `fetches` cap: past it the web gate refuses them, and no new
research run or page added by its address starts. While the libraries an account keeps hold as much as `storage_mb` lets them, as last measured,
nothing more is added to them, whoever asks: no page by its address, document, research run, translation or picture. Reading and
chat go on.

A request to the web carries the use it is part of. One that carries none, the library's own (a check for a newer version, its
help pages), is its keeper's, written as background: counted with its bytes, and not against the fetches cap. In the process
form the library's web gate is a port of this machine's loopback, and the library's own rule for what it fetches holds as well. A helper's call
that carries no use is its keeper's too. A server the service's settings name (a search server or a helpers machine on the private
network) is the service's own, and is not counted as a fetch.

The other keys in the service's settings (the data sources': Census, PubMed, YouTube and the rest) are not handed to a library at
all; a library under the service reads those sources without a key where it can. A model setting that is neither an address nor
Amazon Bedrock is left out of what a library is given.

### What a search costs

Each search is counted at its place's price, `search_price.<place>` in dollars (`researchzosho settings set search_price.brave
0.004`). Unset, it is the place's published price, read from each place's own page on 17 November 2026:

| place | page | what it said | price a search |
|---|---|---|---|
| Brave | brave.com/search/api | Search plan: $5 per 1,000 requests ($5 of free credits every month) | $0.005 |
| Serper | serper.dev | Starter: $50 for 50k credits, 50,000 queries ($1.00/1k) | $0.001 |
| SerpApi | serpapi.com/pricing | Starter: $25 a month, 1,000 searches | $0.025 |
| Exa | exa.ai/pricing | `auto` search: $7 per 1k requests, up to 10 results | $0.007 |
| Tavily | tavily.com/pricing, docs.tavily.com (API credits) | pay as you go $0.008 a credit; a basic search 1 credit, an advanced one 2 | $0.008 |
| Firecrawl | firecrawl.dev/pricing | Hobby: $19 a month, 5,000 credits; a page 1 credit, a search 2 credits per 10 results | $0.0038 |

Exa's answer says what each search cost, and that is what is counted. A Tavily advanced search and a Firecrawl search count two
credits. The prices are the smallest paid plan's where a place sells plans; a service on a larger plan pays less a search, and sets
its own. Brave's free credits are not taken off.

### Amazon Bedrock

A service that runs on AWS can give its libraries a model in its own AWS account: `drive` set to `bedrock:<region>` and `model` to
a Bedrock model id or inference profile id, as for one library ([BEDROCK.md](BEDROCK.md#for-a-service-with-accounts)). Each library
is given the node's gate for Bedrock in that region, and sends its calls there unsigned. The node signs each call with the
service's own AWS identity and sends it on. A library holds no AWS credentials, and nothing in a library's settings changes where
the node sends a call.

The node finds the service's AWS identity where AWS's own tools look: the AWS environment variables, then a container service's
credentials address (the task role), then the `aws` command if it is installed, then the machine's own role. Temporary credentials
are renewed before they run out. `bedrock.profile` names a profile of the `aws` command, and `bedrock.endpoint` sends the signed
calls to another address, such as a VPC endpoint.

A Bedrock call is counted like any other model call: the tokens Converse's answer says it read and wrote, or the counts
InvokeModel's answer gives for embeddings, at the model entry's prices (`researchzosho models set default --prices 3/15`, from the
model's page on AWS). With no prices it is counted at the estimate above and the operator's page says so. Bedrock has no limit at
the gate unless its entry sets `calls`. Embeddings work the same way: `embed` set to `bedrock:<region>`, and `embed.model` to a
Bedrock embedding model (Titan Text Embeddings V2 when unset).

When AWS refuses the service's identity (no permission, credentials it does not accept, a model the account may not use), the
person is told "The service's model could not be used just now. Whoever runs the service can see why in the service's log." The
service's log has AWS's answer and what usually puts it right. A request AWS finds wrong, such as a model id it does not know in
the region, is told as "The service's model did not take this request as it was asked." When Bedrock is busy, the library waits and asks again. Nothing of AWS's answer
reaches a library: no account number and no role name.

### Two lanes at each model server of one's own

At a model server of one's own (this machine or the private network), the gate gives the server as many calls at once as it says it
answers: llama.cpp says so on its props page, also through llama-swap, and a server that says nothing is given 4. A model entry
can set its own (`researchzosho settings set entry.default.calls 8`). An API on the internet (OpenAI, Anthropic, OpenRouter and the
like) has no limit at the gate unless its entry sets `calls`: the provider takes the load, and a chat turn there does not wait for
another account's run.

Of a server's slots, one is kept for a person who waits (a chat turn, a question asked on a page): `entry.<name>.kept`, 1 unless
set, 0 for none; never all of them. Runs, translations and nights share the rest, and none of theirs starts while a person's call
waits for a slot. One account's work holds at most three slots, and the accounts waiting take turns. The count is kept in the
store, so every node of the service keeps it together.

What a kept slot costs, measured on a server of two slots at two seconds a call, with one account's three research runs going and
another account's chat turn timed eight times:

| | the chat turn | the runs' calls a minute |
|---|---|---|
| one slot kept (the default) | 2.05 to 2.10 s (the call itself) | 29.6 |
| none kept (`entry.default.kept 0`) | 2.59 to 3.18 s | 49.5 |
| no lanes | 2.93 to 3.01 s | 50.0 |

The kept slot keeps a person's wait at their own call's time, and halves what the runs get from a server of two slots, whether
anyone is chatting or not. With none kept, the runs get the whole server and a person's call goes next, after the one call ahead
of it ends: their wait is at most one call's time, however many of the runs' calls wait. Without lanes it is behind every call
that waits. With slow calls (a long answer from a local model takes a minute) each of those waits is that much longer.

A month is the calendar month by this machine's clock. The service keeps what was spent in its store, one row each, and adds it to
the account's month in the same write: a cap is checked against the month. If the service cannot answer whether an account may
spend, nothing starts.

## What people may bring in

Unless you say otherwise, a library under the service is as open as the program on a person's own computer: its keeper may let in, for
one question, what the library leaves out by default, and may send any file the library reads. Three things are yours to decide for the
whole service (since 0.8.12). Whoever meets one of them is told so in a sentence, and that ResearchZosho on their own computer leaves
the choice to them, for free.

**What may be let in.** `accounts_let_in` names what a person may let into one question's research: `explicit` (pornography, and gore),
`howto` (step-by-step instructions for a weapon, an explosive, an illegal drug or an exploit), both with a comma between, or `none`.

```
researchzosho settings set accounts_let_in none
```

A category you close is let in by nobody: a run asked for with it is refused, whether a person, a program or an assistant asks; the
Research page has no box for it; and nobody is asked whether to let it in. What a person adds themselves is then checked for it as a
run's pages are: a page by its address (which also meets the list of sites the library does not fetch), a picture (one at an
address, one they send, one inside a document they send), and a text they paste or send as a file. One that the check finds is not kept, and neither is one that no model could check. Sexual content
involving a child is left out everywhere, as it always is.

**Which files may be sent.** `accounts_uploads` is `all`, `text` or `off`.

```
researchzosho settings set accounts_uploads text
```

Under `text` a person sends files of plain text alone: `.txt` and `.md`, and the lists and transcripts that are written as text
(`.csv`, `.tsv`, `.bib`, `.ris`, `.vtt`, `.srt`). A file is told by what it holds as well as by its name: a PDF named `notes.txt` is
not taken. Under `off` no file is taken. Text typed or pasted in is no file, and is taken under each: a question, a draft, a
transcript, a list. A picture sent with a call is a file.

**Sources of their own.** A person with an account connects no source of their own to the service: no other MCP server and no
database. The service's sources are what you have set up. Their assistants and programs use the library through the service as before.

Both settings are the whole service's: one change holds on every machine. A library goes by them from its next start, which is
after it was last used for as long as `accounts_sleep_after` says, so a change is not felt in a library that is in use at that moment.

## Limits of this version

- Between the service, its nodes and its libraries nothing is encrypted: their addresses belong on a private network.
- Free calls need the service and every node on a version that has them. A node of an earlier version reads a free call as a
  reader of its empty library, and answers it nothing.
- As processes (the default), the libraries of different accounts run as one user of the operating system, and what keeps an
  account out of another's library is ResearchZosho's own checks. Run them that way for people you would let onto the computer;
  for anyone else, run them in containers.
- Every library is at the service's one address, so a browser treats them all as one site. A page of one library that could run
  a script of its own (a fault in how a page shows what a library holds) could act in the name of whoever opens it, everywhere on
  the service: open their other libraries, change who may read them. The four acts that would hurt most ask the person to show it
  is them again when their last sign-in or proof is more than five minutes old: making a key for a program, keeping a key of their
  own, deleting a library, and deleting the account. A key is made on the account page only, never through a library's page. A
  name of its own for each library (a subdomain) is for a later version.
- Several accounts run on Linux only (with processes or with Docker). On macOS and Windows, `serve` with accounts on and
  `researchzosho node` stop at once with "Several accounts run on Linux only in this release." The one-library program is not
  changed by this and runs on Linux, macOS and Windows.
- A person's own keys are for the service's model API and its paid search places. A person cannot bring a model of their own,
  and a server of the operator's own (on this machine or the private network) takes no person's key.
- A fetch is a connection: several pages of one site fetched over one connection count once.
- Speech and the helpers' time are counted, not priced or capped. An embeddings or rerank server is priced only when a model entry
  names it.
- The free data sources' keys (Census, PubMed, YouTube and the rest) are not handed to a library under the service.
- YouTube's video route goes through its own proxy on this machine, not the web gate, and is not counted.
- The storage cap holds against the last measure, taken once a day: a library can grow past it within that day.
- A run stopped at its cap resumes when a person asks; it does not resume by itself when the month turns.
- The person who keeps a library sets its language and report settings with `settings` (the API or MCP); the Settings and Keep
  pages of a library under the service are not for them yet. People and keys are on the account page.
- Passkeys and one-time codes are for a single library's own sign-in, not for the account service.
- The setup runs one process of the service. More than one, behind one router, are set up by hand: each machine's file names the
  same `accounts_store` and `accounts_service`, and holds its own keys. The whole service's settings come from the store
  ([Changing the service's settings](#changing-the-services-settings)).
- The setup's files are for Linux with Docker Engine. The second machine is set up by copying its files there and starting it;
  the setup does not reach another machine.
