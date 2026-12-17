# What ResearchZosho sends on its own, and the install count

ResearchZosho keeps your library on your own disk. This page says what the program sends on its own to the project's
site, researchzosho.org, and to GitHub, and what the project keeps of it.

This is the notice the program shows, word for word:

> ResearchZosho checks researchzosho.org for a newer version once a day (sooner only to try again after a check that
> failed), and when you run researchzosho update. The check sends the version you run and your system (such as Linux
> on x64). When the site does not answer, and once a week, GitHub is asked for the latest release as well. When
> ResearchZosho is installed, when it updates, and once a month after that, the check to researchzosho.org also sends
> a random id made for this install, at most once a day. The site notes the country the request came from and keeps it
> with the id. It does not keep your IP address: the web server's log holds a shortened address, enough for the
> country, for 14 days. We count installs in use by version, system and country to know which versions and systems to
> keep supporting, how fast a fix reaches people, and which languages and countries' sources to work on. Nothing from
> your library is sent. To turn the count off: researchzosho settings set install_count off (or set DO_NOT_TRACK=1).

## What is sent, and when

**The check for a newer version.** ResearchZosho asks researchzosho.org whether a newer version exists. This is the whole
request, over HTTPS:

```
GET /v1/latest?v=0.8.8&os=linux&arch=x64 HTTP/1.1
Host: researchzosho.org
User-Agent: ResearchZosho/0.8.8
```

`v` is the version you run, `os` your system (linux, macos, windows or other) and `arch` its processor (x64, arm64 or
other). The request carries nothing else: no cookie, no name, no language.

It is asked:

- once a day: by the service (on its nightly round, behind its pages, or on its own when no night came), by the MCP
  server an agent host starts, or at the end of `researchzosho status` or a command typed at a terminal (two seconds at
  most) when the day's check has not been made yet;
- each time you run `researchzosho update`, or a program runs it for you;
- once when an update has put another version in place (`researchzosho update now`, the automatic update, or
  `researchzosho update back`), from the version that now runs, to carry the id when it may go that day;
- after a check that nobody answered well, again after an hour, then two, four and eight hours, then once a day, until
  one is answered.

**GitHub.** When the site gives no answer the program can read, and once a week besides, the program asks GitHub for the
latest release of ResearchZosho. This is the whole request:

```
GET /repos/Wyrdsekai/researchzosho/releases/latest HTTP/1.1
Host: api.github.com
User-Agent: ResearchZosho/0.8.8
Accept: application/vnd.github+json
```

GitHub gets the version you run, in the user agent. It does not get your system, and never the id.

**The project's message.** From 0.8.11, right after researchzosho.org has answered the day's check, or a check you asked
for with `researchzosho update`, the program asks the site once for a short message from the project. This is the whole
request:

```
GET /v1/notice HTTP/1.1
Host: researchzosho.org
User-Agent: ResearchZosho
```

It carries nothing about you or the install: no version, no system, no id, no cookie, no language. The user agent is the
same word from every install. The site keeps no log of it. With updates off it is not asked.

**The id.** On three occasions the check to researchzosho.org also carries a random id made for this install, and why:

```
GET /v1/latest?v=0.8.8&os=linux&arch=x64&id=<32 letters and digits>&why=install HTTP/1.1
```

- `install`: the first check after ResearchZosho is installed;
- `update`: when ResearchZosho moves to another version: sent by the update as soon as that version is in place, or
  with the first check after it;
- `month`: the first check once 30 days have passed since the site last received the id.

The id is sent from the first check after ResearchZosho is installed, whether or not anyone has read the notice yet: the
purpose is to count the installs in use, those used only through an agent host too. The notice is there to tell you.
The installers print it at their end; the program writes it once on the terminal, at the first command you type there,
and shows it once at the top of its pages to the person who keeps the library (signed in), until they put it away; the
container image says it in its documents and in the lines it writes when it starts. To keep the first id from going,
turn the count off before the first check, as "How to turn it off" below says.

An id is tried at most once a day. When the site does not receive it (it is down, say), it goes with a later check, a day
after it was tried.

Each request comes from your computer's address on the internet, as every request does. A proxy that opens your HTTPS
(some companies run one) sees the request as it is written here, the id included.

## Why

We count installs in use by version, system and country to know which versions and systems to keep supporting, how fast
a fix reaches people, and which languages and countries' sources to work on.

## What is never sent

Nothing from your library: no question, report, document, setting, account or name. The id is random. It is made from
nothing about you, your machine or your library.

A library under an account service never asks for the latest version and never sends an id: the service asks, with its
one id. A node of an account service asks nothing either. A copy of ResearchZosho run from its source code never asks.
With `researchzosho settings set update off`, nothing is asked unless you run `researchzosho update`, and the project's
message is never asked.

## What is kept, and for how long

- The web server writes these requests, and no other request of the site but the installers' fetches below, to a log of
  their own: the request with what it carries, the time, and a shortened address: the first three numbers of an IPv4
  address, or the first 48 bits of an IPv6 one. That is enough for the country and not for a household. The full
  address, the port and the request's headers are never written. The log is deleted after 14 days.
- Every hour the log is read into the count. For each id the count keeps one row: the id, the version, the system, the
  country, the month the id was first seen, the month it was last seen, and why it was last sent. The country is looked up
  in a copy of DB-IP's free database (IP to Country Lite) on the site's own server, so no address is sent anywhere to be
  looked up. The count keeps no address and no time of day.
- A row is removed once 12 whole months have passed after the month it was last seen. A row already made stays until then,
  also after you turn the count off: the site cannot tell which row was yours.
- Every request, with an id or without, is also counted in totals per day: how many, by version, by system and by
  country. From the rows of the ids come totals per month and per year: how many installs were seen, how many were new,
  how many were not seen again. These totals are kept. They hold no id, no address and no time of day.
- The site also counts how often the installer (`/install`, `/install.ps1`) is fetched each day by curl, Wget or
  PowerShell, without keeping who: the log keeps no address for these, and the count only a number per day.

The ResearchZosho project keeps the count, on the server of researchzosho.org.

## One install, one id

The id lives in the file `install-id` of ResearchZosho's settings folder: `~/.researchzosho` on Linux and macOS,
`%USERPROFILE%\.researchzosho` on Windows, `/config/home` in the container image. A container run without its `/config`
volume starts each time with an empty one, so each new container counts as a new install. A copied settings folder or a
cloned machine carries the id with it: the machines then count as one install.

## How to turn it off

Before the first check, so that no id is ever made or sent:

- put `DO_NOT_TRACK=1` in the environment of the install command: `curl -fsSL https://researchzosho.org/install |
  DO_NOT_TRACK=1 sh`, or on Windows `$env:DO_NOT_TRACK = '1'` before `irm https://researchzosho.org/install.ps1 | iex`.
  The installer turns the count off with the program it has just installed;
- or run `researchzosho settings set install_count off` before any other ResearchZosho command;
- for the MCP server an agent host starts, put `DO_NOT_TRACK=1` in that server's environment in the host's settings;
- for the container image, start it with `-e DO_NOT_TRACK=1`.

At any time:

- `researchzosho settings set install_count off`: no id is made or sent by any process of this install. An id made
  before is left alone and not used. The daily check goes on, without an id. The command works right after the
  installer, before there is a library.
- Or set `DO_NOT_TRACK=1` in the environment. Once any ResearchZosho command or service of this install has seen it, the
  whole install keeps to it, the service too, until `researchzosho settings set install_count on`.
  `researchzosho service install` passes it on to the service.
- `researchzosho settings set update off` stops the check for a newer version, except when you run
  `researchzosho update` yourself. ResearchZosho then does not tell you when a new version is out, and does not
  update itself.
- `researchzosho status` says whether the count is on, why, and when the id was last sent.

Deleting the file `install-id` does not stop the count: a new id is made and sent, as a new install's, at a later check.
To stop it, use the setting.

## Where it is in the code

The program's side is `Version.java` and `InstallCount.java`. The site's side, which makes the count from the log, is
`scripts/site/count-installs`, with its tests.

Country data: [IP Geolocation by DB-IP](https://db-ip.com).
