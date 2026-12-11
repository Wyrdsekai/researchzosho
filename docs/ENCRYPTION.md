# Encrypting a library on its disk

ResearchZosho can keep a library encrypted on its disk. Its files and their names are then stored in a form nobody can read
without the library's keys. The program reads and writes them as before. What changes for you: the library has no vault, and its
files can no longer be read or edited by hand in a file manager or an editor; they are read through the program. It is off unless
you turn it on.

Read this page before you turn it on. An encrypted library whose keys are lost cannot be read again, by you or by anyone.

## What it protects, and what it does not

It protects a copy of the library's folder that does not also hold the keys: the library on a disk you carry, a copy on another
disk, the library's folder synced to the cloud on its own, the program's own backups made after you turned it on. Whoever has such
a copy cannot read the content of the library's files, the names of its files and folders, or where a link inside it points (a link
is a name that points to another file or folder), except for the few files listed below as not encrypted.

The keys lie in the program's settings folder, `~/.researchzosho`, in your home folder, and so does the library unless you put it
elsewhere (`~/researchzosho-library` by default). So it does not protect:

- **a backup or a sync of your whole home folder** (Time Machine, Windows File History, Backblaze, a home folder synced to OneDrive
  or iCloud). It holds the keys with the library, and whoever reads it reads the library. Keep `~/.researchzosho/keys` out of such a
  backup or sync and keep your own copy of the keys elsewhere, or put the library where that backup is and the keys are not;
- this computer's whole disk, unless the disk itself is encrypted (FileVault, BitLocker, LUKS);
- old versions that a sync service or a backup program kept from before you turned it on (Dropbox, OneDrive and iCloud keep old
  versions and deleted files; Time Machine and File History keep earlier snapshots). They stay plain there.

Nor does it protect against a program that runs as you on this computer while the library is in use: it can ask the library, or
read the key from the program's memory. Under an account service, it does not keep a library from whoever runs the service, who
holds the master key that opens every library's key.

## Before you turn it on

- **The keys.** Turning it on makes two key files in the folder `keys` of the settings folder: `~/.researchzosho/keys` on Linux and
  macOS, `%USERPROFILE%\.researchzosho\keys` on Windows. `lib_….key` opens the library; `home.key` opens your own content in the
  settings folder. Copy that folder to a place away from this computer, such as a USB stick or a password manager. **Without these
  files nothing in the library can be read again.** There is no other way back.
- **A copy you bring back** must be yours alone again: other users of the computer may neither read nor change the folder or the
  files. Until then the program refuses every key in it and says what to type: on Linux and macOS
  `chmod 700 ~/.researchzosho/keys` and `chmod 600` for each file, on Windows an `icacls` command.
- **Deleting the settings folder deletes the keys**, for example when you remove the program by hand or delete `~/.researchzosho`
  to start over. Do not, while a library is encrypted, unless you have the copy.
- **Your home folder's backup** holds the keys with the library (above).
- **While the work runs nothing can use the library.** Before it begins, the program says about how long it takes, from the number
  of files and their size.
- **What stops it**, each said with what to do: a link that points out of the library, a name that is too long, a file that cannot
  be read, something that is not a file, a folder or a link, not enough room on the disk, a research run that is going.
- **What changes after:** no vault (turning it on removes the vault's files the library wrote, after saying so); the files are read
  only through the program; names are exact, also on a Mac and on Windows ([Limits](#limits)); a version of the program older than
  the one that brought encryption takes the library for an empty one.
- **Another computer.** While the work runs, the program keeps out its other programs on this computer, and nothing on another
  computer. Do not turn encryption on or off while another computer uses the same folder (a shared or synced folder).

## Your own library

### Turning it on

```
researchzosho settings set encryption on
```

This is the first step. The Settings page's "Turn encryption on", and asking the chat to turn encryption on, give the same first
step. It makes the two key files when they are not there yet, says where they are, and changes nothing else. It says how many files
the work takes, about how long, what stays unencrypted and what stands in the way.

Then copy the keys folder, and give the second step:

- at a terminal, the command asks "Have you copied the folder …? Type yes to encrypt the library now:";
- on the Settings page, tick "I have copied the folder … to a place away from this computer" and press "Encrypt the library now";
- in the chat, the library asks its own question. Answer yes to it, alone.

When no service of the program is running, the command does the work itself and says how far it has come. When the service you
installed with `researchzosho service install` is running, it is started again and does the work at its start, before it opens the
library. The command follows it, and says how far it has come, until the work has ended or until nothing new was said for five
minutes; then it says to look at `researchzosho status` or the Settings page. A `researchzosho serve` you started yourself is not
started again for you: stop it and start it again, and it does the work at its start. In a container, that means starting the
container again ([CLOUD.md](CLOUD.md)).

**Who can take the second step.** The second step, and turning encryption off, are taken only from you: at a terminal where you type
yes, on the Settings page in your own browser, or in the chat as the library's own question. With the pages' sign-in off, the
browser on this computer is taken for you. They are not offered to an agent's tools, to a request with an API key or a token, to a
reader or writer you let into the library, or to a web page of another site. A command whose input is not a terminal gives the
first step only. Over MCP and the API, `encryption on` gives the first step only, and `encryption off` is refused. A program that
runs under your user account can type yes as you do; the program cannot tell it from you.

### While the work runs

The service's pages, its API and its MCP answer every request with how far the work has come. Only a request from this computer
gets the counts; anyone else is told that the library is being encrypted or opened.

The `researchzosho mcp` that an AI assistant starts, and a `researchzosho chat` in a terminal, step aside by themselves. They finish
what they are doing, answer each new request with how far the work has come, and open the library again when it has ended. Any
other command of the program that still uses the library keeps the work from beginning. The program waits up to a minute, then
names it ("the command researchzosho add (process 5678)") and changes nothing. Close it: the work begins the next time the service
starts with nothing else using the library, or when you give the command again. Until it begins, you can take it back: at a
terminal with `researchzosho settings set encryption off`, with "Take it back" on the Settings page, or in the chat.

If the computer stops or the program is killed in the middle, nothing is lost. The work goes on from where it stopped the next time
it is started: at the service's start, or when you give the command again. Until it has ended, the library cannot be used.

A file that another program has open is tried again for a moment. If it stays open, the work stops and names the file: close that
program and give the command again. This happens mostly on Windows, where a program holds the file it shows.

Each file and folder keeps its time and its mode; on Windows, its read-only, hidden and system marks. A file or folder marked
read-only is converted like any other.

### Turning it off

```
researchzosho settings set encryption off
```

Or "Turn encryption off" and then "Open the library now" on the Settings page, or the chat. It needs no keys copied, and is taken
only from you, as above. It says how many files it will write back and about how long it takes, and at a terminal asks "Type yes to
open the library now:". Then it writes every file back unencrypted. The keys stay in the keys folder: the backups made while the
library was encrypted need them.

### A new library, `status`, and older versions

A library made while encryption is on is encrypted from its start, with a new key file in the keys folder. `researchzosho init`
and `researchzosho take` (a library's archive, [LIBRARY_ARCHIVE.md](LIBRARY_ARCHIVE.md)) name it. Copy it beside the others.

`researchzosho status` says whether the library is encrypted and where its keys are, how far a conversion has come, that the keys
are made and wait for you to confirm, or that the work waits until nothing else uses the library, and why it stopped when it did.

A version of the program older than the one that brought encryption does not know an encrypted library and takes it for an empty
one. Open it only with this version or a newer one. `researchzosho update back` to such a version is refused while any library this
install encrypted, at the second step or from its start, is encrypted or being converted: turn encryption off first.

To open the library on another computer, put its key file in that computer's keys folder.

## What is encrypted, and what is not

Encrypted: the library's folder, with the content of its files and the names of its files and folders, the search index included.
With it, your own content kept in the settings folder: the product recalls checked against what you own, your reading preferences,
the cards of your books, the works of the authors you rate well, the name spellings you added, and the frames, captions, small
pictures and storyboards kept from videos (the folders `recalls`, `prefs`, `dna`, `shelf`, `spellings`, `video/frames`,
`video/captions`, `video/thumbs` and `video/storyboards`).

The library writes each file in parts of 4 KB, each with its own check. Someone with the disk can still see:

- every file's exact size;
- how many files and folders there are, and which file is in which folder;
- how long each name is, and where the same name is used twice;
- when each file was made, changed and last read;
- that an entry is a link, and how many folders up or down it points. A link written with a full path keeps the library folder's
  own path in the clear;
- by comparing two copies of the disk taken at different times, which parts of a file were written in between, and how often a
  file is written;
- the file `researchzosho-encrypted` at the top of each encrypted folder, which says the folder is encrypted and names its library
  and its key by their ids (never the key itself).

Not encrypted at all. The program names the first five when you turn it on, as they apply to your library:

- the settings file (`~/.researchzosho/config`), which holds your settings and the keys of paid services you set;
- the spending caps database, `catalog/spend-caps.db` in the library;
- the program's own log, in `~/.researchzosho/logs`. Words of your questions it kept before stay in it; from now on it keeps none,
  unless `log_words` is set to `keep`. You can delete it;
- the backups made before you turned it on. Anyone who can read their folder can read them. The next backups are encrypted and
  replace them one by one; delete the old ones sooner if you want;
- the space the plain files took. Each file is written again encrypted and its plain copy removed. A disk marks that space free but
  does not wipe it, so the plain bytes may stay readable with special tools until the space is used again. Encrypting the whole
  disk covers that too;
- the rest of the settings folder. What of yours is there: sound, video, caption tracks and storyboards while they are worked on
  (`video/tmp`; a caption track lies there from its download until the program moves it into `video/captions`, and a storyboard
  from its download until its pictures are kept in `video/storyboards` or while one of them is opened, each a moment); the last
  refusal YouTube gave, which can name the video it was for (`video/refused.txt`); the record
  collections you added (`record-sources.json`); the phones you paired (`phones.json`); the state of sharing the library
  (`share.json`); this month's count of searches and pages through paid services (`search-tally.json`); and the folders of the
  libraries this install encrypted (`encrypted-libraries`). The rest is the program's own: its model server and helpers, copies of
  its help pages and of lists it downloads, its locks and the state of its updates;
- the files you add from your computer. The library keeps what it takes from them, encrypted; the files stay where they were. So do
  a folder you linked with `--link`, your Calibre library and the databases you connected.

## What it notices

In short: a file or a name that someone changed is noticed when it is read. The library then says the file was changed instead of
giving wrong content. In detail, it notices when someone without the key:

- changes any byte of a file's content, of its header (the start of the file, which says how to read the rest) or of a name. A
  program that read that part before keeps answering the bytes it read, which are the library's own, for as long as it holds them
  in memory;
- moves a part of a file to another place in it or into another file, or swaps the headers of two files;
- swaps a file with the small file that holds a long name, or the other way round;
- cuts a file in the middle of one of its parts;
- puts in a file the library did not write and that is not empty. It is left out of what the library lists;
- gives the library the wrong key.

In short: a whole file put back to an earlier copy of itself, removed, renamed or moved, is not noticed. In detail, it does not
notice when someone with the disk:

- puts a whole file back to an older copy of itself, or one part back to an older version of that part;
- cuts a file exactly at the end of one of its parts. It then reads as a shorter file;
- removes a file or a folder, or puts back one that was removed;
- swaps the names of two files, moves a file into another folder, or copies a file of the library to another name in it;
- empties a file, its header too, or puts an empty file or folder under a name the library uses;
- points a link at other names of the library, or at a place outside it;
- puts back the old parts of a file that was written again whole, while a program that had it open from before still reads it;
- changes the times.

## How it is done

Each file's content is encrypted with AES-256-GCM, under a key of its own derived from the library's key with HKDF over
HMAC-SHA-512, and each 4 KB part carries its own check. Each name is encrypted so that the same name always comes out the same (a
method called SIV: the first 16 bytes of an HMAC-SHA-512 of the name, then AES-256-CTR), which is how the library finds its files
again.

Every key starts as 32 random bytes (256 bits), and every key the program uses is derived from those. No step of the encryption
uses a public key, the kind of key a quantum computer threatens. Against a 256-bit key the best known quantum method still leaves
as much work as trying every 128-bit key, which is out of reach.

## Under an account service

Each encrypted library has a key of its own. The service keeps it in the account store, locked under the service's master key.
Reading such a library takes three things together: its folder, the store's row for its key, and the master key. A backup of the
service needs all three ([ACCOUNTS.md](ACCOUNTS.md#where-things-are-kept)).

### The master key

```
researchzosho accounts master-key                    # what it keeps; changes nothing
researchzosho accounts master-key new                # makes it
researchzosho accounts master-key rotate --begin     # a new one, made beside it
researchzosho accounts master-key rotate             # the rotation's next step
```

`new` writes `accounts-master.key` in the settings folder, or where `accounts_master_key_file` says, readable by its owner alone.
It must lie outside `accounts_root`, where a copy of the libraries would carry it. The master key is never in the store and never
handed to a library. Every machine that runs the service's libraries needs a copy, at the place its own `accounts_master_key_file`
names. Keep one more copy away from these machines, where only you can read it.

**Losing it loses every encrypted library.** A new master key opens none of them. While `accounts_encryption` is anything but
`off`, or the store keeps any library's key, the service and its machines do not start without it.

A rotation brings in a new master key while the service runs. `rotate --begin` makes it beside the old one, with `.new` added to
the name. Put a copy of the new master key away from the machines now, beside the copy of the old one, and keep the old copy too
until the rotation has ended. Copy the `.new` file to every machine of the service, then run `rotate`. It refuses while a machine
that answered in the last 15 minutes does not have it, and names that machine. Then it locks every library's key again under the
new one and renames the files, the old one with `.old`. Run `rotate` on each other machine too. No library's files are touched. Once
no copy of the store made before the rotation is needed, destroy the old master key and every copy of it.

### accounts_encryption

```
researchzosho settings set accounts_encryption required    # off (unset), optional, default or required
```

Make the master key first: a library cannot be made encrypted without it. `settings set` refuses a value that is none of the four.
Written by hand in the settings file or the environment, such a value stops `researchzosho accounts` and the service's start, with
a sentence that names the four. It is never taken for `off`.

| `accounts_encryption` | a new library | a plain library made before | its keeper turns it on | its keeper turns it off |
|---|---|---|---|---|
| `off` (unset) | plain | stays plain | refused | opened |
| `optional` | plain | stays plain | encrypted | opened |
| `default` | encrypted from its start | encrypted, unless its keeper turned it off | encrypted | opened |
| `required` | encrypted from its start | encrypted | it is on already | refused |

Under every value an encrypted library stays encrypted unless its keeper turns it off: a library is never opened again but on its
keeper's word. Under `required` a keeper's earlier "off" is cleared, so a later return to `default` or `optional` opens nothing,
and the keeper's page says so.

### When a library is converted

"Encrypted" and "opened" in the table happen once nobody has used the library for ten minutes, whatever `accounts_sleep_after`
says. The machine whose disk holds the library does the work, one library at a time, and not while work of the library is due
within ten minutes. A machine with no copy of the current master key encrypts nothing.

Meanwhile the library is out of service. A browser is sent to the account page with "The library … is being encrypted (12 of 480
files). Ask again in a minute." A program is answered 503, `unavailable`, with the same sentence. A move, a hand-over, a removal,
a copy, a backup or an archive of the library is not made meanwhile; asked for, it is told why.

A conversion that stops before it changes anything, on something a person must put right (a link out of the library, a name too
long, not enough room on the disk), leaves the library as it was, and served. Where its state is shown it says why, and when it is
tried again: by itself a day after it stopped, or at the node's next look after its keeper turns encryption on or off again.

A conversion that stops after it began (a file that cannot be read, a folder that keeps changing, an error of the disk) leaves the
library out of service. Where its state is shown it says why, and that it is tried again within a minute; it goes on from where it
stopped once the cause is put right.

### The keeper's switch

The person who keeps a library turns encryption on, as the service allows, on their account page, in the library's chat, or with
`library_settings` and a key of their own. They are told: "Your library will be encrypted once nobody has used it for ten minutes.
It takes …; nothing else changes for you: the service keeps its key." There is no second step.

They turn it off on their account page only. Anywhere else it is refused: "Encryption is turned off by the library's keeper on their
account page of this service, not by an agent's tool or an API key. Nothing was changed."

### What whoever runs the service sees

`researchzosho accounts` ends each library's line with its state: `encrypted`, `not encrypted`, or what comes next for it, such as
`not encrypted yet: encrypted once nobody has used it for ten minutes`, `encrypted: opened once nobody has used it for ten
minutes` or `being encrypted: 12 of 480 files`; when a conversion stopped, why, and when it is tried again. The operator's page says
the same. `researchzosho serve` says how many libraries are encrypted and where the master key is. In the operator API each library
of an account carries `encryption`: `encrypted` (also while it waits to be opened), `plain`, `pending` (to be encrypted) or
`converting`, and, while there is one, a `conversion` with how far it has come, and `stopped` and `next_try` when it stopped.

### Taking a library in, letting it go

```
researchzosho accounts take ~/researchzosho-library --for "<name>" --key-file ~/.researchzosho/keys/lib_….key
```

An encrypted library of a person's own is taken in at the service's machine, with its key file. From then on the service keeps its
key, locked under the master key. The key file and the folder, or any copy of it, are still all it takes to read the library: keep
the file where only you can read it, or destroy it once the library is in the service's keeping. A service under `off` takes no
encrypted library in, and neither does a service whose libraries run only on its other machines. Over the web only a library this
service set aside is taken back, and no key file is taken.

`accounts release` gives an encrypted library back as an ordinary library that stays encrypted. Its key is written as a key file
into the keys folder of the machine that holds it, and the service's copy is deleted from the store.

### What "destroyed" means

At a library's final removal (its account removed, `accounts delete --now`, or the end of the 30 days a deleted library is kept
aside), its key's row is deleted from the store first, then its folder, its copy and what was set aside for it. The key is then
gone from the live store and the live files.

That does not reach:

- a copy of the store made before the removal. It still holds the library's key, locked under the master key: with the master key
  and any copy of the folder, the library reads again;
- the key in the memory of a process that had the library open, until it restarts;
- the archives taken home, which are plain, and the logs, the caps database and the library's settings file, which are not
  encrypted;
- with SQLite, old blocks that the file system or a snapshot may keep. The row is overwritten where it lay and the store's log is
  cut; when another program is reading the store at that moment, the log keeps the old bytes until the service's next sweep, and
  `accounts master-key` says so meanwhile;
- with PostgreSQL, the deleted row, which stays in the database's own files until VACUUM, and in its write-ahead log, archives,
  base backups and replicas as long as those are kept. That is out of the program's reach.

Whoever must promise erasure rotates the master key after the removal and destroys every copy of the old one. Then no copy of the
store made before opens any library's key.

## Limits

- **Names** may be up to 255 bytes in UTF-8, the most Linux takes. macOS and Windows count 255 characters, so a longer name in fewer
  characters (a long Japanese title) fits a plain folder there and not an encrypted library. A name with broken characters is
  refused too.
- **Names are exact.** On a Mac and on Windows a plain folder takes `Notes.md` and `notes.md` for one file, and an accented letter
  written in two ways for one letter. In an encrypted library they are two files, on every system. The program's own names are not
  affected; a file you put in the library by hand must be asked for by its exact name. When such a library is opened to plain on a
  Mac or on Windows, the second of two such names is kept with " (2)" added, and the program says so first. On Windows both files
  are kept and listed, but where the program compares the two paths it takes them for one: keep such pairs out of a library you use
  on Windows.
- **Links.** An encrypted library does not follow a link that points out of it. Turning encryption on stops while the library holds
  one, and names it: move what it points to into the library, or remove the link.
- **Windows names.** Names with `:`, `?`, `*` and the like, written on Linux or a Mac, are left out of listings on Windows and left
  as they are, for the computer that wrote them. A library that holds names a plain folder on Windows cannot hold (these, or a
  device name such as `CON`) cannot be opened to plain on Windows: the program says so before it changes anything.
- **Backups** are made as the files lie on the disk: an encrypted library's backup is encrypted and needs its key. A plain backup
  made before stays plain.
- **Archives.** A library's archive, `<name>.rzlib.zip`, is always plain ([LIBRARY_ARCHIVE.md](LIBRARY_ARCHIVE.md)).
- **Hard links** (one file under two names) each become a file of their own when the library is encrypted. The program says how
  many it found before it begins, except on Windows, where it cannot tell.
- **A power cut.** If the power fails while a file is being written, on a disk that can leave a write of 4 KB half done, the part
  being written can be lost, with up to 4 KB of what was there before. The library says the file was changed when it reads it. A
  plain file would have kept the earlier words. No command cuts such a file back: put that file back from a backup.
- **A disk without a journal** (a USB stick or card formatted FAT or exFAT). The program says so before it begins: if the power
  is cut while the work runs, the file being worked on can be lost. Keep a backup of the library until the work has ended.
- **Windows.** The program forces each copy's bytes to the disk before it gives the copy its name, and removes the original only
  after that. Windows gives a program no way to force a folder, so the program relies on NTFS, which writes the changes to its
  folders in the order they are made. No power cut was made to show this on Windows.
- **Several accounts** run on Linux only in this release.
