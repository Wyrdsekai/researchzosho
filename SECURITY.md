# Security

## Reporting

If you find a security problem in ResearchZosho, write to security@researchzosho.org. Say what you
found and how to see it. You will get a reply, and a fix or an explanation, before anything is made
public.

## What a release is, and how to check one

A release is one file, `researchzosho-X.Y.Z.tar.gz`, published on GitHub with a `SHA256SUMS` file
beside it. The one-line installers download both from the same release. They refuse to install
anything the checksums do not match.

After a release is published, the project's own GitHub workflow signs the tarball with Sigstore. It
uploads `researchzosho-X.Y.Z.tar.gz.sigstore.json` beside the tarball. The signature means "the
ResearchZosho release workflow, at this tag, approved these exact bytes". It does not say the workflow
built them. The artifact is built and tried on real machines first, and the signature says so.

To check a download yourself, with the GitHub CLI (2.49 or newer):

```
gh attestation verify researchzosho-X.Y.Z.tar.gz --repo Wyrdsekai/researchzosho \
  --predicate-type https://researchzosho.org/attestation/release/v1
```

Without `--predicate-type` the command looks for build provenance. This project does not produce
that. The command then prints its failure only to a terminal. Always pass the flag.

ResearchZosho updates itself unless you turn it off (`researchzosho update auto off`). It downloads the same two files
from the same release and refuses a tarball the checksums do not match, as the installers do. It installs the new
version beside the one that runs, runs it once to see that it starts before anything points at it, and after a
service's restart goes back to the version before when the new one does not answer. It takes nothing from anywhere
but the release on GitHub.

The project can put a short message before the people who use ResearchZosho: that a fix needs an update, say. It is a small
file on the site, `https://researchzosho.org/v1/notice`, read once a day after the check for a newer version, by a request
that carries nothing about the install ([PRIVACY.md](docs/PRIVACY.md)). It is text and nothing else: nothing in it is run, opened
or followed, a link in it may only point at researchzosho.org, and its words are shown as text: markup as it is written, a
control or invisible character as its code. It is signed with the project's Ed25519 key, whose public half is in the program, over the
message's exact bytes and the program's name. Without a good signature it is not shown, so someone who took over the website
could take a message down, and could put no words before you or your assistant. It is checked when it is read and again each
time it is shown, it is shown at most 90 days, and only to the person who keeps the library: never to someone let in, never
to an assistant that uses another person's key, never in a library under an account service.

## A library encrypted on its disk

A library can be kept encrypted on its disk. It is for a copy of the library's folder that leaves your hands without its keys: a
disk you carry, a copy elsewhere, the folder synced on its own. It is not for a backup or a sync of your whole home folder, which
holds the keys in `~/.researchzosho/keys` beside the library; not for a program that runs as you while the library is in use; and,
under an account service, not against whoever runs it, who holds the master key. The settings file with the keys of paid services
stays unencrypted, and so does the space the plain files took on the disk. Without its keys the library cannot be read again.
[ENCRYPTION.md](docs/ENCRYPTION.md) says what is encrypted, what stays visible or plain, what it notices, and how to turn it on.

## What leaves your machine

Your library is a folder on your disk. Nothing is sent anywhere to be stored. This section says what the program, and the
programs it starts for you, send out, and to whom.

### A model on your own machine

Measured on 2026-11-20 with version 0.8.0 on Linux and a Qwen model: in two 25-minute sessions of research and chat, one of
them a research run over a private document, the model server sent no packet to any address outside the machine and looked
up no name.

A model file is numbers, with one exception: its chat template, a small text the model server follows to lay a conversation
out for the model. `model install` pins every file it fetches to a revision of its repository and by its size and checksum, and the template of each pinned file is read
before a release (`scripts/chat-templates.py` prints them). A template can shape the text the model is given; the server
gives it no way to open a file or an address.

Installing a model fetches its file from Hugging Face and the model server from GitHub's registry.

From version 0.8.1 this does not rest on the measurement alone. On Linux, where the model server and the embeddings server
run in containers, `researchzosho model install` sets both up with no way out to the network. Their containers are on a
Docker network that has no route to anything but your machine, with no port of your machine published and without the right
to write raw packets; the library reaches them at their own addresses on that network. So nothing a model file, a chat
template or a fault in the model server does can send anything off your machine. The install tries this before it
finishes: the model has to answer through it, and a request to an outside address, which reaches its target from an
ordinary container, has to fail to connect from inside. When that does not hold on a machine (a firewall, another
container runtime, no free address range), the install sets the server up the earlier way and says so.

`researchzosho model status` says which way your model server is set up, and why. One set up by an earlier version stays as
it is until you run `researchzosho model install` again. `researchzosho settings set model_network open`, then `model
install`, chooses the earlier way on purpose, for a model server that has to reach a network.

What this leaves: the containers still reach your machine itself, so a program on your machine that listens on every
address and passes things on (a proxy, a name server) would be a way out. The library is not one: a request that comes
from the network of a model server with no way out, recorded by a model install on your machine (ResearchZosho's or
CodeZaiku's), is refused at every door (the pages, the API, MCP, the account service and the helpers), whatever the
reader list says. A library you opened beyond this machine and left open to everyone is open to everyone else who can
reach it, as before. On macOS and Windows the model server is an ordinary program, not a container, and nothing keeps
it from the network.

From version 0.8.3 each program keeps its files in its own folder: ResearchZosho in `~/.researchzosho`, CodeZaiku in
`~/.codezaiku`. Neither writes into the other's. ResearchZosho may use CodeZaiku's model server by its address
(`http://127.0.0.1:8211`) and changes nothing of it. Before 0.8.3, a ResearchZosho installed on a machine that already had
`~/.codezaiku` kept its files there. It read every line of CodeZaiku's settings file as its own and could change one, and
it added its embeddings server to CodeZaiku's model server. Such an install moves to its own folder by itself, once, at its
next start (LIBRARIAN_HOWTOUSE.md, "Its own folder"). The move copies the settings ResearchZosho read into its own file
(readable only by you) and does not change CodeZaiku's settings file. It prints no setting's value.

A model cannot send anything itself. What it writes can make the library act: a search, a page opened. That is what the
parts below are about.

### The embeddings server

On an NVIDIA card the embeddings server is Hugging Face's Text Embeddings Inference, in a container. From version 0.8.1
`researchzosho model install` and `researchzosho embed start` fetch its model themselves, six files that are each checked
against a recorded checksum, and give the server their folder, read-only. Started that way it asks nobody for anything: its
answers are the same numbers, and it sent no packet to any outside address. Set up by `model install` on Linux it also has
no way out, like the model server (above).

Before 0.8.1 the server was started by its model's name, and each time it started it made one connection to
`huggingface.co` and asked for its model's configuration files by name. That request carries the model's name and your
machine's address, and no text of your library: none has reached the server before it has started. After that it sent
nothing. A server set up by an earlier version goes on doing this until you run `researchzosho model install` again; one
that `embed start` made under an earlier version, until its container is made again. On AMD and Intel cards the embeddings
server is llama.cpp, which sent nothing at all.

From version 0.8.3, the container that `researchzosho embed start` runs by itself, without `model install`, has no way
out either on Linux. It is on ResearchZosho's network with no way out (`researchzosho-model-shut`), at a fixed address
there. No port of your machine is published, the container cannot write raw packets, and the library's `embed` setting
points at that address. `embed start` tests it the way `model install` does: an ordinary container reaches an outside
address, the server answers at its own address, and the same outside address does not connect from inside. When that
does not hold, or when `model_network` is `open`, it publishes the port as before and says so. A request from that
network to the library is refused, as one from the model server's is. A container made by an earlier version stays as
it is: `researchzosho embed status` says it publishes a port and can reach the network, and `researchzosho embed start
--again` makes it again. On macOS and Windows the container publishes a port of your machine as before.

### The search service

The search service (SearXNG, in a container on your machine) sends the words of each search to the search engines that are
switched on, from your machine's address. With the settings this version writes those are Seznam (Czech Republic), Naver
(South Korea), Yahoo (United States) and Wikipedia. When it starts it fetches a list of tracking parameters from
`rules1.clearurls.xyz`, which it uses to clean the links in results, and looks up the servers of a radio directory. After
that it sends nothing until the first search.

In its requests to Wikipedia, Wikidata and OpenStreetMap the search service names this project's site, researchzosho.org, as
its contact, and no person: the current SearXNG does not load those engines without one.

The program fetches the search service's image once. `researchzosho search status` says when that image is more than 90 days
old, and `researchzosho search update` fetches the current one: the engines change, and an old image's readers of them stop
getting answers.

Engines based in the places your library avoids (below) are not loaded at all, so no search reaches them, and neither does
a shortcut typed into a search. The words of a search are sent as words: a search cannot choose its engine.

To put an engine back, edit `~/.researchzosho/searxng/settings.yml`: take the engine's line out of the list under
`remove:`, add it under `engines:` with `disabled: false`, then run `researchzosho search stop` and `researchzosho search
start`. A settings file you have edited is yours, whether you changed a line, added one or only took one out: the file
carries a check of its own text in a comment at its top, and once the text no longer answers to it the program does not
write the file again. It uses that engine's results like any other's; `researchzosho search status` says which engines of
an avoided place the file loads.

With a key for a search service set (Brave, Serper, SerpApi, Exa, Tavily), searches go to that service first, and the
search service on your machine is the fallback. `researchzosho search status` says the order.

The career search sends out the words it searches for and nothing else about the person: the titles of the role and the
field they want, their place, and the names of the employers it looks at, to the search service and to the registers and
hiring systems it reads. Their name, their working life and what they wrote stay in the library. With an Exa key set, a
career search also asks Exa up to `career_exa` times (4 unless set; the nightly watch never does), each time with a
description made from one title and the place ("Security Engineer job posting in Columbus, Ohio", and for a person who takes
on site or remote also "Security Engineer job posting, fully remote, open to candidates in United States"), the hosts of the hiring
systems the library reads, a date thirty days back, and how many postings it wants (25). A page Exa names is a page from outside like any
other: one on the site list or your refused list is dropped, and an employer joins the list only when its own board, read
by the library, still lists the posting.

### The library itself

These are the hosts the library's own process connected to in the two sessions measured on 2026-11-20, and why.

| host | what for |
|---|---|
| `web.archive.org` | the Internet Archive's copy of a page that did not open |
| `api.crossref.org`, `api.openalex.org` | the search for papers, and the check of each cited DOI |
| `doi.org` | a DOI resolved to its publisher's page |
| `en.wikipedia.org` | the built-in fallback search, or a page a run opened |
| `api.github.com`, `raw.githubusercontent.com` | the program's own documentation, fetched once per version; with updates on, the newest release's number |
| `researchzosho.org` | from 0.8.8, the newest release's number, asked first: once a day, and at each `researchzosho update` (GitHub when it does not answer, and once a week); on three occasions, at most once a day, with the install's random id ([PRIVACY.md](docs/PRIVACY.md)); from 0.8.11, right after that, the project's signed message, with nothing about the install |
| `nsfw.oisd.nl` | the public list of adult-content sites the page check uses, fetched at most once a day |
| the sites of the pages a run opened | 27 hosts in the two sessions, each named by a search result |

The other places the library can ask are the services its search places are written for (PubMed, Open Library, the Library
of Congress and the like), each with the words of the search and nothing else of your library.

The career search reads openings from the hiring systems' own public services and job pages, each with an employer's name in
the address (Workday, and the portals hospitals and universities use, list an employer's openings only by search, so they
are sent the titles you want as the search's words): `boards-api.greenhouse.io`, `api.lever.co` and `api.eu.lever.co`,
`api.ashbyhq.com`, `apply.workable.com`, `*.recruitee.com`, `*.jobs.personio.de` and `.com`, `*.myworkdayjobs.com`,
`jobs.smartrecruiters.com` and `careers.smartrecruiters.com`, `*.teamtailor.com` (or the employer's own domain its career
site moved to), `api.rippling.com`, `recruiting.paylocity.com`, `*.pinpointhq.com`, `*.bamboohr.com` and `*.applytojob.com`.
Each site's robots rules are kept and it gets at most one request a second.

The library refuses to fetch addresses on your own machine, link-local addresses and the addresses of its own services,
whoever asks. `RESEARCHZOSHO_FETCH_PRIVATE=deny` makes it refuse your whole private network too.

The list from `nsfw.oisd.nl` (`https://nsfw.oisd.nl/domainswild2`, about 8 MB) goes into the ResearchZosho folder
(`~/.researchzosho/site-list/`), not into a library. Nothing is sent with the request but the program's name. When a
download fails, the list already on disk goes on being used; until the first download arrives, a smaller list that ships
with the program is used. `RESEARCHZOSHO_SITE_LIST=off` stops the download.

### What a model can make the library ask

While the library carries out something a model asked for, a request is sent only when it is one of these:

- **an address that was given**: one you wrote, or one that a search, a page or a tool returned. The request is made in the
  spelling and with the scheme it was given in, whichever way the model wrote it: a slash after it, `www.` before the host
  added or left off, a letter as an escape, `http` for `https` all become the given address again. An address with its scheme's own port written out (`:443` after
  `https`, `:80` after `http`) is the same address as the one without it; any other port is another program's door, and a
  page given at one port does not open another. An address you wrote without `http://` counts too: a name
  (`example.org/page`), and a machine by its numbers, alone or with a port or a path (`192.168.1.1`, `192.168.1.20:8096/web`).
  Numbers are taken as an address only from your own words, never from a page's. You named no scheme for them, so they are
  asked by `https`, or by plain `http` when the model writes it so, which is what a router or a media server at home answers;
- **a service this program is written for, or one of yours**: the model's words go there as the words of a search, never as
  an address. Your machine itself and a machine named in your settings count as yours at any port, when the model's words
  do not name them: the model server, the search service and the helpers answer there;
- **where a server sends a request on**. A request for a given address holds nothing of the model's, so its server may send
  it anywhere, as a link on its page would: to `www`, to `https`, to a new address, to another site. A request to a
  service may hold the model's words, so it is followed only to another such service, within the same site, or to a
  given address. A DOI is followed to its publisher when the DOI was given.

A page's address handed to a service that reads pages for the library (a web archive's saved copy, a search service's page
reader) has to be a given address too.

You can name a thing without its address. The library builds the address itself for a preprint by its arXiv number, a work by
its DOI, a repository by its owner and name on GitHub, a Wikipedia article by its title, and the front page or `robots.txt` of
a site you gave a page of. The name or the number has to stand in your words or in something a search or a page returned.

Anything else is refused before it is sent, and the refusal is written into the run's trace or the chat's record with the
tool, the host and the rule. Two tools have to ask hosts they find while they run, and are held to rules of their own: the
records lookup asks the data portals of a street's county, with a street and a city that you gave or that a page stated,
never ones the model made up, and a state that is a real one and does not contradict the one you gave (the city and the
state may be written with a comma between them or without, and a city's short form with its full stop: St.Louis,
Washington D.C.); the job board lookup
reads an employer's own careers page, with no word of the model's.

What this leaves:

- The words of a search are the model's to choose, and they go to the search engines.
- A model chooses which of the given addresses is opened. To somebody who could watch those sites, each choice among sixteen
  addresses says four bits, as each choice among N says log2 N.
- The site of a page that is opened learns your machine's address and the time, as with any browser.
- The records lookup sends the street you asked about to the data portals it finds for that place. When you name no state,
  the model names it, out of the fifty.
- An address built from a name or a number goes out with the name as the model spelled it: its capitals and the marks
  between its words. It goes to arXiv, the DOI resolver, GitHub or Wikipedia, and nowhere else.

### A go-ahead in the chat

The chat asks before it does what its model starts or writes (a research run, a note, a setting, the sharing), because
the model may be acting on a page or a document it read rather than on you. A go-ahead skips that question for one
message. Only your own typed words make one: `/go` and a request, or a sentence that says so ("just go", "execute now",
"no confirmation needed", and the like in each of the chat's languages) as the first or the last sentence of the message.
The program reads it from what you typed at the terminal or in the box of the Chat page, before the sentences about
attached files are added. It never reads one from the conversation, a page, a document, a file's name or title, the
model's words, a button of the page, or a message a program sends to the Chat page with a key or a token. A sentence in
quotation marks, on a line starting with `>` or in a fenced block does not count. MCP, `/v1` and the command line have no
go-ahead and need none: they are not asked in the first place.

It has three limits:

- **One message.** It covers what the model does in answering that message. No setting makes a standing one, and a
  go-ahead in an earlier message gives nothing.
- **What your message names.** A setting, the language you read reports in, the sharing, a model entry or a key, a
  source or a saved search, something dropped or forgotten, and a file or a folder of this machine go ahead only when your
  own message names them: the value a setting is set to, and for on, off, a number or a choice several settings share
  the setting's name too (a choice only one setting has, such as APA, names that setting in any language); the
  language; the way of sharing and every address it lets in; the entry's name or model, the key itself and its host; the
  source's address; what is dropped; the file's path or name. A name or a number counts as a word of its own, also when it
  is written straight against Japanese, Chinese or Korean, and never as a part of a longer one. A page read earlier in
  the conversation stays in it, and could otherwise ask for a change that rides a later go-ahead. Letting in what the
  library leaves out, a run's named choice and pausing the runner are always asked.
- **Before anything is read.** Once a search, an entry of the shelves, a page or any other tool's answer has come into
  the turn, what the model asks for next is asked, go-ahead or not. Four reads do not count, because they return only what
  you or the program wrote: the settings, the model entries, the library's state and its help. With files attached, only
  reading those files in goes ahead, since their names and titles are the documents' words.

The line under the reply says what was done without asking and how to undo it. What this leaves: the program cannot
tell a pasted block from typing. When what the go-ahead would keep holds the very sentence that said go (an e-mail
pasted to be saved as a note, ending "Just go."), the program takes it for part of the paste and asks. A paste whose own
first or last sentence is such a phrase, and which is not itself what would be kept, still reads as yours; the three
limits hold for it as for any go-ahead.

### The pages of the web app

A page of the web app loads nothing from anywhere but the library itself. Its scripts are the library's own files. A picture
found on the web is fetched by the library and passed on, so your browser asks no other site for it; it is passed on to the
reader whose own page showed it, and to no other reader of the same library; a page the library writes with no reader
asking shows its pictures to nobody. Writing a page looks no name up: whether an
address in a model's words leads to this machine is read off the address as written. A tag that got into a
page could not run and could not call out: the page's policy allows no script and no handler written into a page, and no
picture, form or request to any other address. No page is shown inside another site's page: the policy says so, and
`X-Frame-Options: DENY` says it for a browser that does not read that part of it (every page since 0.8.12; until then only the
pages of an account service's own).

A link a model wrote in a report shows the host it leads to. A link a model wrote that leads back into the library is a
link only to something the library holds for reading: an entry, a run's page, a kept picture, an exported file. An address
of a page that starts work or sends words out stays plain words, however it is written. A picture a model wrote is drawn
only when it is a picture the library keeps. Nothing changes because an address was opened: signing out, keeping a language and starting a translation are
buttons of the library's own pages, and the same request from another site is refused.

A report or a note written out as Markdown for another program (an export, the vault) holds no picture of the web and no tag
that could load one, in code samples too: there a picture's mark loses its `!` and a tag with an attribute is written with
`&lt;`.

### The phone door

`researchzosho phone on` puts a small page behind the machine's Tailscale, on port 8443 of its address: on your tailnet,
or public through Funnel with `--public`. Behind it is a third listener of the library on this machine's loopback (port
4652), which only the relay points at. It answers the phone page, its script, its icons and its web-app manifest (which
names the program, not the library, since anyone may read it), and the calls that page makes:
pairing, the conversation, a message, the answer being written, stop, a new conversation, the runs, "I have looked", the
reports, one report, and a kept picture. `/m/h/<code>`, the address of a home-screen icon made by an earlier version, only sends
the browser on to `/m` and reads nothing. Any other address, and any other method, gets a plain
`404 Not found.` The web app, the sign-in page, settings, keys, readers, models, MCP, the `/v1` calls and the static files do
not exist there. A test asks the door for every route the library has, taken from the code, in every method, with and without
a pairing and in the usual disguises (`//settings`, `/m/../settings`, encoded dots and slashes, a backslash, a NUL), and asks
the library's own port the same, which answers them. The web app stays on the library's own port, for this machine and its
network. A library under an account service has no phone door.

**Pairing.** `researchzosho phone pair` shows a QR code in the terminal (and the Settings page shows one on this machine). It is
a link with a code of 128 random bits, good once and for 10 minutes. Opening the link pairs nothing: the page's Pair button
does, so a link preview or the camera's preview spends nothing. The library keeps only the code's SHA-256. A wrong, used or
expired code gets the same sentence. One sender may try 10 wrong codes in 10 minutes, and all senders together 50, after
which pairing waits for everyone until the window passes. The paired browser gets a cookie of 256 random bits:
`__Host-rz_phone`, `Secure`, `HttpOnly`, `SameSite=Strict`, for 400 days and set again at every open. The library keeps its
SHA-256 in `~/.researchzosho/phones.json` (mode 0600), with the phone's name, when it was paired and last used, and its monthly
cap. One pairing is one browser; a second browser is paired with a new code. A pairing lasts until you remove it: a restart of the service, of the relay or of the machine, an update, and `phone off`
followed by `phone on` leave it as it is. It ends when you remove the phone (`researchzosho phone remove <name>`, or Remove on
the Settings page: its next request is not paired), when the phone's browser data is cleared, or when the address changes:
the machine renamed on the tailnet, the tailnet's DNS name changed, the machine moved to another tailnet, or your own relay's
hostname changed. Then pair it again and remove the old one. Switching between the tailnet and public keeps the address.

**What a paired phone may do** is decided by the program, call by call, never by the model. Through its chat a phone may ask,
read, start research with any of a run's options (which saved model, the depth, the time, shelves or web), have a report read
in another language, save a link, a note, a claim or the picture its message carried, find and keep pictures, and stop a run
that phone started. It may not change a setting, the sharing, a model entry or a key, a source, a saved search or the readers;
it removes nothing and decides nothing on the inbox or the open questions; it opens no file or folder of this machine by its
path, queries none of your databases, reads none of your purchase records, exports nothing to a file, and does not reach the
fields' own tools or your other MCP servers. Those are refused in one sentence ("From the phone the library does not change
its settings, sharing, models, keys, sources or readers, and removes nothing: do that on the library's own network"),
whatever the message says and with or without a go-ahead. The phone's turn is shown only the tools it may use; each call is
checked before the address rule, the library's question and the go-ahead; and the library checks again where every call is
carried out, a yes to a waiting question included. Every command but `/go` and a request gets the same sentence, and so does
"make X the default". A phone's conversations are its own, so it cannot answer a question that waits in one of the desktop's.

A run started from the phone queries no database of yours and uses none of your other MCP servers: its report is read on a
phone, which a stranger may hold.

**Spending.** Each phone has its own monthly cap on paid models, $10 unless you set another: `researchzosho phone cap <name>
<dollars>`, `0` for no paid model, `none` for no limit. `researchzosho phone cap --default <dollars>` sets what a phone paired
from then on gets when its pairing names no cap; the phones already paired keep theirs. The default is kept with the phones
in `phones.json`, not among the settings, so no page, chat or program can change it: only the command on this machine.
Every run and every chat turn of that phone counts. A model on this machine or another machine of your network costs
nothing and is never counted or refused. The cap is checked when a run is
filed, when it starts, and every two seconds while it runs, since a run counts its tokens as it goes. At the cap the run is
stopped as your own stop stops it, and its record and the phone say why. It can pass the cap by the calls it had under way at
that moment. A paid model whose prices the library does not know cannot be counted, so the phone does not use it unless its cap
is "no limit". A model entry's own cap still holds. The paid search places are not dollars the library can count per phone:
a phone's run uses one only within the monthly limit you set for it, and leaves out one with no limit set.

**Requests from elsewhere.** A call that changes something must come from the phone page's own script. The browser has to say
it is same-origin (or send an Origin that is this door's own address, port included), and the page's own header has to be
there. A form cannot send that header, and a script of another site could send it only after a preflight that the door never
answers. Share's address on port 443 is the same site and another origin, so its pages cannot use the phone's cookie on the
door. Each door ignores the other's cookie, and no cookie is written to a log. Every answer carries the web app's page
policy with `frame-ancestors 'none'`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer` and, but for the script and the
icon, `Cache-Control: no-store`.

**Floods.** The door runs on threads of its own. At most 256 exchanges are open at once: past that, a connection is closed at
once. The work takes one of 8 places, after a wait of at most 3 seconds in a line of at most 32; past either, the answer is
"busy". A sender without a pairing may make 60 requests a minute. A phone sends one message at a time and at most 60 an hour.
A body comes whole within 5 seconds, a message's pictures at 32 KB a second after the first 15 seconds, or the connection
closes; a body larger than the door takes is closed without an answer. The library and its own port share none of this.
Tailscale's proxy reads a request's headers whole before it passes the request on, so slow headers never reach the door. The
sender is the address Tailscale's proxy gives in `X-Forwarded-For` (it replaces whatever the sender wrote there). Behind your
own relay it is the header that relay documents (`CF-Connecting-IP` for a Cloudflare tunnel, or the one you name with
`--sender`). Behind a relay that gives none, every sender counts as one.

**What stays open.** A phone in a stranger's hand, unlocked, until you remove it. A flood reaches the relay and your line
before the door; `researchzosho phone off` ends the address. Slow bodies can fill the door's 256 places until they end; the
library and its own port go on. Behind your own Cloudflare tunnel, Cloudflare sees the addresses it carries, the pairing link's
code among them (good once, for 10 minutes). Cookies do not keep to a port, so every service of the machine's Tailscale
address gets the phone's cookie: share's door ignores it; keep other programs off that address, or pair through your own relay.
A stopped or failed run of any other kind writes nothing of its cost on the spending ledger today; a phone's run does.

### A hosted model

When you set a hosted model, everything the library asks the model goes to that host. `researchzosho models` says for each
model where that is.
Your API key is sent to that server's host and nowhere else.

Through OpenRouter a model is served by one of several providers, and OpenRouter picks. Every request the library sends
tells it which providers to leave out: those based or running in a place your library avoids, by OpenRouter's own list of
providers, and those owned by a company based in such a place, by a dated table that ships with the program and names a
public source for each. Checked against OpenRouter on 2026-11-20 with a model whose cheapest provider was in China:

| the request said | answer |
|---|---|
| only Baidu | served by Baidu |
| only Baidu, and leave Baidu out | refused: no provider left |
| leave the listed providers out (five requests) | served each time by a provider that is not on the list |

When every provider of a model is left out, nothing is sent, and the chat or the run says so with the setting that allows
them. `researchzosho settings set avoid_by_owner off` lets the providers that are left out for their owner alone serve;
`researchzosho settings set avoid_places none` lets every provider serve.

Hugging Face's router picks a provider too, and a request to it cannot say which places to leave out. `models add` says so
when you add such a model, and how to keep it to one provider.

A host you name by its address is used as you named it. When it is run from a place your library avoids, `models add` and
the list of models say so. They say so too when it is run by a company registered elsewhere and owned by a company based in
such a place, while `avoid_by_owner` is on: Moonshot's `api.moonshot.ai`, where the host words `moonshot` and `kimi` point,
is run by Moonshot AI PTE. LTD. in Singapore, and the company gives its address in Beijing (both on its own pages, read
2026-11-25).

### Amazon Bedrock under an account service

On a service with several accounts, a library's calls to Amazon Bedrock are signed by its node with the service's own AWS
identity ([BEDROCK.md](docs/BEDROCK.md#for-a-service-with-accounts)). A library holds no AWS credentials. No AWS variable reaches a
library's process, and a library under a service reads no AWS identity, whatever its settings say. A library's web gate refuses
the addresses where a container service and a cloud machine hand out credentials. The node signs only a call the program makes: Converse
for a model one of the service's chat entries names, or InvokeModel for the embedding model its settings name, in a region its
settings name, and made only of what the program itself writes (no document read from S3, no guardrail, no service tier, no fields
of a model's own). It sends it only to AWS's address for that region or to the service's `bedrock.endpoint`. Nothing a library sends changes where a signed call goes. The
credentials are kept in the node's memory and are not written to a file or a log. AWS's refusals go to the service's log, and a
library gets only the service's own sentence.

### The library's own keys

The settings file holds your API keys, and what the library keeps can be quoted into a hosted model's prompt. Two rules keep
the keys out of what it keeps.

**By place.** No file inside the program's own folders is read for the library or for a model: ResearchZosho's
(`~/.researchzosho`: the settings, `phones.json`, the tokens, the model folder, the logs), CodeZaiku's `~/.codezaiku` and the
old `~/.codeplane`. This holds for every way a path comes in: adding a file or a folder (kept, linked, surveyed, an archive),
the chat's tools on your yes or with `/go`, MCP and `/v1`, the Read in page, a document to translate, a picture to describe,
the career field's files, purchase records, preferences, packs and family files. A path counts by where it really leads, so a
link into one of the folders is refused too. A folder that holds one of them, such as your home folder, is read without it,
and the answer says what was left out. A file you post from the browser and the library's own files are not affected.

**By value.** Before any text is kept as a document (a file, each file of an archive, a page from the web, a note, a claim),
the library looks in it for an exact copy of a secret it keeps: the settings of the secret kind, the keys kept for hosts and
MCP servers, the token of a library this machine connects to, the password in a database's or a setting's address, and the
helpers' secret. A document that holds one is not kept, a linked file that comes to hold one is not read again, and the
answer names the setting, never the value. A value shorter than 16 characters is not looked for, since ordinary text can hold
one by chance; no key of a service the program uses is that short. Only an exact copy is found: the library does not look for
things that look like keys, so someone else's key, or a key written in another form, is kept as any text is. Reader tokens,
account keys, sessions and the phones' secrets are kept only as hashes and cannot be looked for.

Not checked: documents kept before this version, what you type into the chat (the conversation keeps it, and the chat's model
reads it), and the reports a run writes.

**Giving a key.** `researchzosho settings set <name> --file <path>` reads a key from a file you name, so that it does not stand
on the command line, in the shell's history or in the list of programs running; `models key`, `records key`, `connect` and
`peer add` take `--file <path>` in the key's place too. The file is read once, by the command you typed. Its one line goes into
the setting and nowhere else, and the command says the setting is set and which file it read, never the key. A file with more
than one line of text is refused, as are an empty file and a missing one, and nothing in it is shown. A file inside the
program's own folders may be named here, since it is your own command on your own computer. The chat, the web app, the phone,
MCP and the API read no file: a value written as `--file …` is refused there. `settings` and `settings set` show a key as set,
with its last three characters when it is at least 12 characters long. The settings file the program makes is readable only by
you; a settings file that was already there keeps its permissions.

### An assistant signed in to an account service

On a service with several accounts, an assistant's own app can sign in by itself ([ACCOUNTS.md](docs/ACCOUNTS.md), "Signing in from
an assistant"). What its sign-in can and cannot do:

- It opens one library, the one its person chose, and reads it or reads and writes it as they chose. It never does more than its
  person may do at that moment: taken out of the library, their connection to it ends; their account suspended, it is refused.
  It never lets anyone into the library or out of it, and never makes or revokes a key: those are the person's own, on their
  account page. Changing the password ends every connection.
- It works only at the address it was approved for, `/mcp` or `/rpc`. At a `/v1` route, on a page, at the other address, or at
  another service, it opens nothing.
- It cannot be used with no person's yes. The person approves it on the service's own page, in their own browser, after signing
  in or showing it is them in the last five minutes. That page cannot be shown inside another site's page, and a form sent to it
  from another site, a second time, or from a browser that is not signed in is refused.
- The page names the site the app sends the person back to, which the app cannot choose for itself: it must be one the app gave
  beforehand. A request that names any other address is answered with a page and never sent there.
- The one-time code the app gets is good for a minute, once, for that app, that address and the secret the app began with. Used a
  second time, what the first use made is ended. A renewal is good once: shown again, it ends the whole connection, since it was
  copied.
- A sign-in that is no good, has run out or was ended is answered 401 and never treated as a caller with no account.
- The service keeps only hashes of what an app holds, and none of it reaches a log, the audit log, or a library: a library is
  told who is asking in the service's own signed statement, as for a key.
- To read an app's published description, the service checks every address the description's host name has, before it asks:
  each must be on the open internet, never this machine, a private network or the cloud's metadata address. It asks over https, at
  port 443 only, follows no redirect, reads at most 5 KB in 5 seconds, and the server must show a certificate for that very name.
  What this leaves: the program's web client looks the name up again when it connects, and if the name's addresses change between
  the check and the connection, the service may open a connection to the new address. It can never read an answer from there,
  since no server there holds a certificate for that name. Each description the service has not got counts against the asking
  address's limit on new apps.

Not covered: what the assistant does with the library's answers once it has them, and the assistant's own security.

### An operator key

An operator key lets a program make and run accounts on a service with several accounts ([ACCOUNTS.md](docs/ACCOUNTS.md), "Running
accounts from a program"). At a library's own address it is refused, and it cannot see or touch the accounts that run the service.
But it can take out, whole, any library an ordinary account keeps, with its reports, and it can make a key that opens such a
library. So a leaked operator key is as good as reading every ordinary account's library; it can also make accounts, suspend or
remove them with their libraries, and change their caps. If one leaks, revoke it at once (`researchzosho accounts operator-key
revoke <id>`) and read what it did in the audit log, where every change it made carries its label. Revoking it does not revoke the
account keys it made: find them in the audit log's `key_made` entries under its label and revoke each (with another operator key,
or on the person's account page), or suspend those accounts. A mail address it gives an account is taken as the operator's own
word, as one typed at the command line is: someone who signs in through the identity provider with that address lands in that
account. Keep the key out of code and logs, and send it only over https.

### Running the service from the chat

Whoever runs an account service can run it from the chat of a library they keep ([ACCOUNTS.md](docs/ACCOUNTS.md#running-the-service-from-the-chat)).
A library reads strangers' pages all day, so it never holds the power to change the service:

- A library's process can only ask the service to prepare a change. The service answers that route only from its own machine or a
  node, and only under a statement it signed for the person's own post to the chat, in a browser, in a library they keep with nobody
  else let in, while their account runs the service. No key's, app's or page load's statement says so, and the service checks all of it
  again in its store when the library asks. A statement is good for a minute, and one message prepares at most four changes.
- A change is carried out only on the service's own form, which the person's browser posts with their sign-in cookie. That cookie
  cannot be read by a page's script, and the service takes it off every request it passes to a library, so no library has it. The form
  is carried out only when it comes from the service's own site as a page sends it (a request a script makes in the background is
  refused, by what the browser says of it), for the account that asked, within ten minutes, once, after the person showed it is them in
  the last five minutes, and while the value is still the one the card showed.
- The tool is on the chat's table only in a message the person typed, with no file. A change is prepared only before anything read
  came into the turn, and a number in its new value must stand in the person's own words.

- The page that asks for the password is the service's own, and says the change as the service keeps it, not as the library drew it.
- The accounts' names, which their people chose, reach the model inside the fence every stranger's text is in, and nothing is prepared
  after them in the same turn. Mail addresses are not given to it.

What this leaves:

- The card is drawn by the library. A library's process taken over by a fault could write something else on it than what the service
  prepared. When the last proof is older than five minutes, the service's page says what it really is before the password is given;
  within the five minutes, the operator's page says it after (the value, and the audit log).
- A page read earlier in the same conversation can talk the model into preparing a card the person did not ask for, with a value that
  holds no number. It changes nothing until the person confirms it, and it says what it changes.
- Every library is at the service's one address ([ACCOUNTS.md, Limits of this version](docs/ACCOUNTS.md#limits-of-this-version)). A
  library's process taken over by a fault, serving a script in a page of its own, could act in the person's browser: within five
  minutes of their last proof it could post a card's Confirm. A current browser lets it do that only by opening the service's page
  itself, in the tab or in a window, never in the background. The operator's page has the same limit.

### What the logs keep of what people ask

The setting `log_words` says whether the logs keep a person's words: the words of a question, a report's title, the address of a
page. `keep` is how the program always wrote its logs. `none` keeps none of them. Unset, it is `keep` in a library of your own,
whose logs only you read, and `none` in every library under an account service, whose logs are read by whoever runs the service
([ACCOUNTS.md](docs/ACCOUNTS.md)). In a library of your own that is encrypted, the program's own log, a plain file in the settings
folder, keeps none of them unless the setting says `keep`; the logs inside the library are encrypted with it and keep them.

With `none`:

- The circulation log (`catalog/circulation.log`) keeps the time, what was done, the number of the run or report the line
  begins with, and, on the lines of the library's tools, who asked. It keeps no question, no words searched for, no title, no file
  name and no address.
- The research log (`catalog/crews.log`) keeps the time, the step, how long it took, and the number of the run or report the line
  begins with. It keeps none of a run's sub-questions, searches, summaries or notes.
- The program's own log, which is a library's `serve.log` under a service and the service's and its nodes' logs, keeps no address
  of a page or a file and no host a request was refused for. The debugging output of explanations
  (`RESEARCHZOSHO_EXPLAIN_DEBUG`) is not written.
- The spending ledger (`catalog/spend.jsonl`) and the log of what the library sent to the programs that subscribed to its changes
  (`catalog/webhooks.log`) name a report or a finding by its number (`I-0040`), not by its id, which carries words of its title.

What `none` does not change:

- The library's own records keep the person's words, because they are the person's library: the run's record, its trace, the
  list of runs, the reports, the catalogue and its search index (`.index`), the open questions, the change feed
  (`catalog/changes.log`, which `library_changes` reads back and which names reports by their ids), and the library's record of the
  searches it made (`catalog/searches.jsonl`).
- Three working records of the library keep whole ids, which carry words of a report's or a finding's title, because the library
  reads them back by those ids: `catalog/heat.log`, the reports and findings an answer or a search handed to someone, which raises
  them in later searches; `catalog/report-standing.tsv`, which reports wait for the keeper's eye and why, which the review and the
  inbox read; and `catalog/inventory.log`, the nightly check of each finding with the model's reason, which the next check and the
  library's pages read.
- The account service's store never held them: the audit log, the uses and the spending hold accounts, libraries, kinds of work,
  models, amounts and the number of a run.
- A model server's error answer is written to the log as it came, its first 200 characters.
- What a model server or a search service keeps in its own logs.
- Lines written before the setting changed.

A key a program sends with a research run (`Idempotency-Key`, `idempotency_key`) is kept with the run and nowhere else; its record
in `catalog/jobs/keys` is named by a hash and holds the run's number, a time and a hash of the ask's words.

### The uses kept on a service with several accounts

For each use of a library (a research run, a chat turn, a quick answer, a page added), a service with several accounts keeps when
it began and ended, its kind, the library, the job's number, what it came to and how it ended; and who made it: how
the caller came (a browser, a key, an app, the service, a caller with no account) and, for a key or an app, its id and its label
as it was then. It keeps no words of a question, no title and no address. The library's keeper sees every use of it, by whoever
made it: each of its people's uses, with their name and what each came to. A person let into a library sees their own uses of it.
An operator key sees the same list as the account's person, so it too sees each member's uses of a library that account keeps; one
of those people who runs the service is shown to it with no id and no name.
The uses are kept as long as the audit log keeps its entries (`accounts_audit_days`, 400 days unless set); a removed account's uses
lose the labels of its keys and apps. With `accounts_notices` set, the service tells a program of its operator's when each use has
ended: the account's id and ref, the library's id, the kind, the job's number, how and when it ended and what it came to, signed
with the service's key. That program then holds those records, and is the operator's to keep safe.

### The places your library avoids

Unless you say otherwise: China with Hong Kong and Macau, Cuba, Iran, North Korea, Russia and Venezuela. These are the
countries of concern of the United States Department of Justice's rule on access to sensitive personal data (28 CFR 202.601,
in effect since 2025-04-08; 28 CFR 202.208 defines China with Hong Kong and Macau). The list has a stated basis so that it is
not one picked by hand; it is yours to change:

```
researchzosho settings set avoid_places "CN, HK, MO"     # other places
researchzosho settings set avoid_places none             # no place
```

The one setting covers both the providers of hosted models and the search engines. In the chat a model can ask to change
it; nothing changes before you say yes, and the question says in plain words what a yes would let in.

### Other MCP servers

What the library sends to an MCP server you add goes to that server. The library reads what the server answers; whether it
may open the addresses in those answers is your switch for each server (`researchzosho mcp links <name> on`). It is on for
the search engines' servers the library knows by name, and off for a server of your own until you switch it on, because a
server that computes on what it is sent could hand a model any address.
