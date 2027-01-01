# Changelog

## 0.8.12

What's new: manage models and analyze local codebases from chat, rescue open-access copies of paywalled papers, follow live feeds and scholarly metadata filters, stronger research reliability, and account-service operator controls.

### New

- **Manage models from chat.** On a personal library, you can switch hosted models or servers, look up available models, and download and install local models directly in chat.
- **Deep codebase analysis with CodeZaiku.** When CodeZaiku is installed on your machine, ResearchZosho can ask it to inspect a codebase, explore HTML reports, audit UIs, or hand off specifications. Every paid analysis shows the spending cap (default $5) and asks for your confirmation first.
- **Open-access paywall rescue.** When a journal blocks a fetch or returns only a subscription preview, ResearchZosho looks up a legal open-access copy through OpenAlex, Unpaywall, Europe PMC, and optional CORE, and notes which manuscript version was read.
- **Living serial channels.** Saved searches can follow RSS and Atom feeds (`rss`), arXiv categories (`arxiv`), GitHub releases (`github`), and Hacker News topics (`hn`) directly without API keys.
- **Scholarly metadata filters.** Captured pages record DOI, venue, and retraction status, and you can filter searches by them across the web app, terminal, API, and AI assistants.
- **Stronger citation checks and deeper runs.** Claims with numbers no longer auto-pass without matching the full claim, PDF tables are preserved more cleanly, workers guard against stalled loops and re-read cached page slices without re-fetching, and long runs compact context cleanly.
- **Optional model fallback chains.** Configure backup models to try if your main model server is unavailable (off by default).
- **Leaner tool discovery for AI assistants.** Overflow tools can be loaded on demand so assistants keep their main tool list focused.
- **Operator controls for account services.** Whoever runs an account service can manage it from chat (confirming each change on the service's own page), decide what files and content accounts may bring in, and link to the service's terms and privacy policy.

### Bug fixes

- The revision pass after checks no longer dropped proposed fixes when a model omitted the sentence number.
- Process bullets under "How each point was checked" were no longer flagged as unsupported source claims.
- URLs quoted in cite-check notes no longer produced duplicate entries with trailing colons in "Sources cited".
- Keys and connected apps belonging to a released library were no longer shown as active.
- Files uploaded from a browser no longer carried folder paths in their entry names, and library pages can no longer be framed inside another site.
- Date-sensitive tests no longer failed when the calendar year rolled over.

## 0.8.11

What's new: ResearchZosho now updates itself, and the nightly review of your findings works again.

### New

- **ResearchZosho updates itself.** Until now it only told you that a new version was out. Now it installs new versions by itself, within a day. Your library and your settings stay as they are, and research that is running continues after the restart.
- If a new version does not start, ResearchZosho goes back to the one before by itself.
- This works however you use it: as a service, only through an AI assistant, or from the terminal. Turning off the nightly work does not turn off updates.
- If your AI assistant starts ResearchZosho through npm, an older version installed on the same computer is updated as well.
- When there is something to update, ResearchZosho now tells you where you look: at the top of every page, the chat too, on the phone page, in the terminal, and through your AI assistant. Before, it said so only in small print at the foot of some pages.
- The ResearchZosho project can now send you a short message, such as a reminder to update. It is signed, so no one else can send it, and only the person who keeps the library sees it.
- To turn it off: `researchzosho update auto off`. If you had already chosen a setting for updates, it stays as you set it.
- If you run ResearchZosho for several people on more than one server: a setting you change on one server now applies to all of them. After the first start, change these settings with `researchzosho settings set` or on the operator's page, not in the settings file.

### Bug fixes

- The nightly review of new findings failed in some libraries, mostly those with texts in several languages, so new findings were not accepted or disputed. The reports it missed are reviewed the next night.
- Searching for a long text, such as a whole paragraph, could end in an error.
- The daily check for a new version was skipped on some nights, and was almost never made when ResearchZosho was used only through an AI assistant.
- On several servers, a job that had finished could show as still running.
- On Windows, if the folder you started ResearchZosho from contained a file named like a system program, such as `java.exe` or `powershell.exe`, that file was run instead of the real program.

## 0.8.10

What's new: when you look for a home to buy or rent, you can now see which prices are confirmed and which you should check yourself.

### New

- **Home search shows what is confirmed.** Some homes come from a real listing. Others were only mentioned in a web search result, where the price may be old or wrong. These are now marked, so you know to check them first.
- For more homes with confirmed prices in the United States, add a RentCast key on the Settings page. RentCast is a listings service, free for 50 lookups a month.

### Bug fixes

- Home search did not work from the terminal.
- A home's correct price could be replaced by a wrong one from a web search result.

## 0.8.9

What's new: more complete research reports, repeat research that builds on your earlier reports, better control of sensitive content, and bug fixes.

### New

- **Fuller reports.** When a run finds more than its model can read at once, the report is written in parts, so more of what was found gets in. `researchzosho settings set writeup_parts off` turns this off.
- **Ask again to learn more.** Ask the same question again and the new report also uses the research from the last two times, and names those reports. `researchzosho settings set writeup_earlier off` turns this off.
- **Sensitive content stays in its own run.** If you allow content the library normally leaves out, only that run uses it. Its report, claims, pages and pictures are no longer passed on to later runs, the chat, other programs, exports or shared pages.
- You can still open such a report yourself. `researchzosho reports --held` lists them, and `/read` shows one in the chat without the chat's model seeing it.
- For programs that use the API: `library_get` and `library_read` take `allow` to read what such a run filed, and so do the Java and Python clients.

### Bug fixes

- Sensitive content you allowed for one run was passed on to later runs, the chat and other programs.
- A run with a time limit could leave too little time to write its report.
- On computers with AMD graphics built into the processor, such as the Ryzen AI MAX, `researchzosho model install` said no model fits.

## 0.8.8

What's new: your library can be encrypted on its disk, a program can run an account service's accounts, Amazon Bedrock under an account service, a check for new versions on researchzosho.org that also counts installs, and bug fixes.

### New

- **Encrypt your library on its disk.** `researchzosho settings set encryption on`, or the Settings page, or the chat. The first step makes the keys and says where they are; the second, once you have copied that folder, encrypts the library where it is. Turning it off opens it again. Read [ENCRYPTION.md](docs/ENCRYPTION.md) first: without the keys an encrypted library cannot be read again.
- With the library, your own content in the settings folder is encrypted too: recalls, preferences, your shelf, and the pictures and captions kept from videos.
- The second step and turning it off are taken only from you: at a terminal, on the Settings page in your own browser, or in the chat. An AI assistant's tools and API keys cannot take them.
- Encrypting or opening a library can be stopped at any moment and finishes the next time.
- Encryption works on Linux, macOS and Windows.
- **Encryption under an account service.** `accounts_encryption` is `off`, `optional`, `default` or `required`. The person who keeps a library turns it on from their account page, the chat or their assistant, and off on their account page. `researchzosho accounts master-key` makes and rotates the service's master key.
- **Operator keys.** A program can make and run an account service's accounts over HTTP.
- **Amazon Bedrock under an account service.** The service's libraries can use Bedrock models through the service.
- **One run per key.** A program that starts a research run can give a key of its own; asking again with that key within seven days gives the same run. The same key with another question is refused.
- **`log_words`** says whether the program's log keeps the words of questions. Under an account service it keeps none unless you set it.
- The person who keeps a library can read who used it, and a program can be told when a use ends.
- **A check on researchzosho.org.** ResearchZosho asks its own site once a day whether a newer version is out, and GitHub when the site does not answer.
- **Counting installs.** When it is installed, when it updates and once a month, that check carries a random id, so the project can count installs by version, system and country. `researchzosho settings set install_count off` or `DO_NOT_TRACK=1` turns it off. [PRIVACY.md](docs/PRIVACY.md) says what is sent and kept.
- Over the web, whoever runs a service takes back only a library the service set aside. Any other folder is taken in with `researchzosho accounts take` at the service's machine.
- For programs that use the API: a run stopped at a spending cap reads `capped`, and the `spent` notice carries three more fields.

### Bug fixes

- Turning updates off (`update off`) did not stop the check behind the pages and `status`.
- A copy run from its source code asked GitHub for the latest version.
- Each library under an account service asked GitHub once a day; now only the service asks.
- A service that restarted again and again asked at each start, and an offline machine asked every hour.
- `researchzosho accounts remove` at the command line did not tell the spending plug-in.
- A research run started twice at the same moment with one key could start two runs.

## 0.8.7

What's new: AI assistants like Claude and ChatGPT can use your library, a free try of the quick answer without an account, you can remove a picture, and bug fixes.

### New

- **For AI assistants.** Give your assistant the address `/mcp` and it can use your library: ask for a quick answer, check a draft, start a research run and read the report. Every tool says whether it only reads or changes something.
- **Research in the background.** An assistant that supports background tasks starts a research run, carries on with other work, and gets the report when it is done.
- **A skill and a plugin** tell an assistant when to use the library's tools.
- **Sign-in for an assistant's app.** With an account service, you approve the assistant's app in your browser and can remove it on your account page.
- **A free try.** A service with accounts can give callers with no account a few free quick answers a day (`researchzosho settings set accounts_free on`).
- The quick answer and the draft check are in the Java and Python clients.
- A quick answer or a draft check stops when the program that asked for it stops waiting, and the stop button and Ctrl-C stop one too.
- **Remove a picture.** `researchzosho remove <picture>` takes a kept picture out of the library. One that a report or a conversation still shows is replaced by an "Image removed" picture, in the picture collections too, and the library does not keep it again.
- A report's PDF and Word file include its pictures.

### Bug fixes

- A report could show a picture that had nothing to do with it, and looked for pictures of words that are not names. The model now chooses which names and which parts of a report get a picture.
- A report compared pictures of places and products as if they were portraits of one person.
- The picture under a chat reply could be of the wrong thing ("a portrait of New Zealand").
- `researchzosho model install --gpu <number>` sized the model by the first graphics card, not the one named.
- On a processor with fast and slow cores, a model was also given the slow cores and wrote less than half as fast.
- On macOS and Windows, `model install` said "Done" without checking that the model loads, and a model that could not load gave no real reason.
- `researchzosho status` said pages were checked by the guard model on your helpers machine when that machine was off.
- An embeddings server that had gone to sleep was shown as OFF and was not woken by a request.
- A status check of the helpers machine started its helpers, so they never went to sleep.
- An account service behind a router on its own machine refused every use.
- A quick answer or a draft check was refused while a research run was going, and under an account service said it cost $0.00.
- On a model with its own "off" setting for thinking, quick answers and page checks failed.
- The check of a report's sources judged a line that was only a link.
- Deleting a conversation left some of its words in a log.

## 0.8.6

What's new: a quick answer from the web with every statement checked, a check of your own draft against the pages it cites, a small guard model that makes page checks faster on your own model, a model install that picks what fits your graphics card, and bug fixes.

### New

- **A quick answer.** `researchzosho quick "<question>"` answers from the web in about a minute. Every statement is checked against the page it cites and shown with the passage that supports it; what could not be confirmed is listed apart. In the chat, tick "Quick answer", or type `/quick`. One more tap starts a full research run on the same question.
- **Check a draft.** `researchzosho verify <file>` reads what you wrote against the pages it cites and says which statements hold. In the chat, paste or attach the draft and press "Check this draft", or type `/check`.
- Both work on the web, on the phone and in the terminal, and for agents as the tools `library_quick` and `library_verify`. They take up to 90 seconds on a model of your own and 50 on a hosted one; `--seconds` changes that for one call.
- Quick answers, the draft check and the check of a report's sources work in Japanese, Chinese, Korean and Thai.
- **A guard model for faster page checks on your own model.** A small model reads each fetched page first. When it finds nothing wrong, the main model is asked one question about the page instead of three. `researchzosho model install` adds it when the graphics card has room. With a hosted model, `researchzosho model install --guard` sets up the guard alone. `researchzosho settings set page_guard_drive off` turns it off.
- The page check can run on a model server of its own (`page_check_drive`, `page_check_model`).
- On a hosted model, the check of a report's sources reads eight sentences at once.
- On a model of your own, a research run's readers keep what the model has already read, so it reads the same pages again far less often.

### Bug fixes

- `researchzosho model install` could set up a model too large for the graphics card: the 27B on a 24 GB card, and other models on cards of 2 to 8 GB. Now it picks a model and settings measured to fit the card's free memory (a 24 GB card gets the 27B for two requests at once). On the smallest cards it leaves out the embeddings server to make room for a better model, and the library searches by words.
- An install whose model did not start still said "Done", and gave no reason. Now it says the model could not be set up, says why, and leaves nothing running.
- `researchzosho model install` printed raw download progress, and on Linux `model uninstall` left a login setting switched on that the install had turned on.
- On Windows, `researchzosho model uninstall` given right after the model had been used failed and printed only a folder's path. It now waits for the model's program to let go of its files.
- The check of a report's sources skipped a sentence when its citation number came after the full stop. In some reports most cited sentences were never checked.
- The check of a report's sources asked about lines that were only a link, and misjudged a sentence that names its source after the claim ("…, as the museum's page records [3].").
- Chat: a request for work that named a model for it was answered with the list of your models, and no work started.
- Chat: an ordinary request could be taken as a glossary rule for translations. A rule is now made only when your words say it is one.
- Phone: on a phone's screen the web chat's typing box covered the conversation, and the keyboard came back up over every answer.
- Phone: a pairing link opened at an http:// address was used up and paired nothing, without saying why. Now it says to open the https:// address, and the link still works there.
- Under an account service, the end of a job could be reported up to a minute late when two jobs ended close together.
- A library folder deleted right after its service stopped could come back, holding only a search folder.

## 0.8.5

What's new: better search, a list of your past reports, research that survives a model outage, spending caps that hold, and a more accurate job search.

### New

- **Your past reports in one place.** `researchzosho reports` lists every report you have made, newest first. Add a few words to see only the reports about that subject. The same list is on the new Reports page, and in the chat with `/reports`.
- **Ask the chat for your reports.** "Which reports do I have about heat pumps?" now gives you those reports and nothing else. When the chat quotes a report, it says which section the quote is from.
- **Search understands word forms.** "ferries" also finds "ferry", and "Garcia" also finds "García". This works in English, German, French, Spanish, Italian, Portuguese and Russian. Results with the word exactly as you typed it come first.
- **Search for an exact phrase** by putting it in quotes.
- **Search across languages.** A question typed in one language can find a report written in another. The result says when it did that.
- **Typos.** If you misspell a word and your other words make clear what you meant, the library searches for the right word and tells you. If it is not sure, it asks "Did you mean …?"
- **Other spellings of a name.** Search for a name with a capital letter, such as "Meyer", and the library also tells you if it holds "Meier" or "Mayer", in a separate list.
- **Research no longer fails when the model goes away.** If the computer that runs the model stops answering, a research run or a translation waits, and carries on when the model is back.
- **Resume a run.** A run that failed, or that you stopped, can be continued from where it stopped, for 30 days. Press Resume, or type `researchzosho jobs <id> --resume`. Nothing is done or paid for twice.
- **This update looks after itself.** After updating, the library reorganises its search by itself, in a few minutes, while you keep using it. `researchzosho status` shows how far it is.
- **The cost is said before a paid run starts.** The library tells you what the run is expected to cost and what is left this month under each spending cap. With OpenRouter it also tells you what OpenRouter says is left on your key. If the run may need more than is left, or less is left than one step can cost, it says so before it starts.
- **A run stopped by a cap says why.** It names the cap, what was spent, what the next step could have cost, and the one step to go on. It keeps its work, and Resume waits until that cap has room.
- Leak protection: when a service's address sends the library on to another address, your key for that service is not sent along.
- **Job search shows your openings sooner.** The background research on employers in your field no longer holds up the list.

### Bug fixes

- A monthly spending cap could be passed when a run made several requests to the model at once: with a cap of $0.03, up to $0.18 was spent. Now each request sets aside the most it could cost before it starts, so a run stops just under the cap and keeps its work.
- A model's monthly cap was only checked when a run started. Chat, translations and the nightly work were never held to it. Now every request is.
- A run started from your phone that reached the phone's cap was stopped and its work was lost. Now it keeps its work and can be resumed from the phone.
- Runs that were stopped, failed, or filed no report were left out of your spending figures. Now what they spent is recorded, and a run that was stopped and resumed counts as one run.
- When your model provider's account ran out of credit in the middle of a run, the run failed. Now it stops, keeps its work, and carries on after you top up.
- Spending in the last or first hours of a month could be counted in the wrong month, or in none, depending on your time zone. The month now follows your own clock.
- Search showed results that held only some of your words as if they matched. They are now listed separately.
- Chat: when the model was not answering, you got a technical error message. Now it says so plainly and asks you to try again.
- Comic translation sometimes failed when the comic helper runs on another computer. The helper wrongly answered that it was still busy with the page before. It now waits a moment for that page to finish, and carries on.
- Job search showed remote jobs in other countries when you had not said where you want to work remotely. It now assumes your own country, and tells you how to change that.
- Job search hid remote jobs that named only a city, even when the city was in your country.
- Job search: when the town you named exists in more than one country (there are several Valencias), the search picked the biggest one without asking and counted the towns around that one as nearby. Now it asks which one you mean, once, at the top of your results. Until you answer, it looks for the town by its name only. The search never stops to wait for the answer, and if you answer wrong you can change it the same way.
- Job search showed some hybrid jobs (partly in an office) as remote.
- Job search left out Senior and Staff jobs, and other levels, that you had never ruled out.
- Job search used your paid search key for the first search only. After that it switched to the free search engine and told you to get a key you already had.
- Job search showed the same job several times when an employer listed it more than once. It is now one row.
- Job search showed comments from a monthly hiring discussion as if each were one job.
- Job search could wait ten minutes for a map service. It now waits one minute at most and carries on.
- Job search showed some employers under the wrong name: the legal name of an office abroad, or an internal code.
- Job search dropped an employer when the first job found there had closed, even though it had other open jobs.
- Job search left out some employers that had a job that fits you, when its list was already full of employers found the same way. They only appeared when you searched again. They are now always on the list. The first search can take a minute or two longer, and with an Exa key it makes all the Exa searches it is allowed (`career_exa`) instead of stopping early.
- Job search: several messages were wrong or confusing, such as a company card said to be "running" when it was only waiting, two different counts of the jobs read, and titles listed twice. They are corrected.

## 0.8.4

What's new: a job search that looks for the job you want and shows it first, costs far fewer paid searches and reads more hiring sites; Exa as one more way to find jobs; and bug fixes for keys, the model install and a slow status.

### New

- Job search: with an Exa key, a search also asks Exa for postings like the one you want, up to three times a search (`career_exa`; 0 turns it off). Only the job title and your place are sent. The summary says how many jobs came from Exa.
- Job search reads seven more hiring sites: SmartRecruiters, Teamtailor, Rippling, Paylocity, Pinpoint, BambooHR and JazzHR.
- Job search shows jobs in groups: first the ones whose title is one you search for; then ones with another title the library takes for the same work, with a note on how to remove that title; then near misses.
- Job search: if you have not decided where you want to work, jobs in or near the place on your record come first, and the summary says the rest are from elsewhere.
- Job search remembers what it learns about each employer: its careers page for a month, its website and size for three. `career board <employer>` shows it and takes your correction.
- Job search ends by saying how many web searches it made, through which search engine, and how many were paid. One search pays for at most 47, or 50 with Exa.
- Job search says which employer it is reading. A search takes about ten to fifteen minutes, and about eight more the first time each month, when it also researches your field.
- `researchzosho settings set <name> --file <path>` reads a key from a file, so the key does not appear on the command line or in your shell's history. `models key`, `records key`, `connect` and `peer add` take `--file <path>` too.
- `researchzosho phone cap --default none` sets what a new phone may spend on paid models: an amount, 0 for none, or none for no limit. Phones already paired keep theirs.
- Leak protection: the library never reads its own folder (`~/.researchzosho`, where your settings and keys are) or CodeZaiku's, whoever asks. Adding your home folder reads it without them.
- Leak protection: a file, a page, a note or a claim that holds one of the keys the library keeps is not kept, and the answer names the setting, never the key.
- The status and Help say when search by meaning is asleep: the library stops its search model after a few idle minutes, and the next search starts it again.

### Bug fixes

- Job search showed many jobs of other kinds: a security engineer was shown every kind of engineer, and a nurse was shown dietitians. It searched for single words such as "Engineer" and let through any job with one of them in its title. It now searches for the whole titles you want and shows a job only when its title matches one.
- Job search could rule out the very titles you asked for (a UX designer's search ruled out titles with UX, UI and Product) and show nothing. It no longer does, and a search that lets almost nothing through says so and shows what it counted as a fit.
- Job search with a paid search key used up to 114 paid searches, most of them looking up each employer's careers page, website and size, and paid for them all again at the next search. It now asks the free search engine for those, asks nothing twice, and pays for at most 20 of them.
- Job search: the search for the titles you want came last and sometimes never ran. Part of the list is now kept for it, and the summary says when a source was not searched and why.
- Job search: a person who named no country could be held to remote jobs "in the US". The country now comes only from you or from your place, and "remote" is recognised in nine languages.
- Job search: Workday jobs listed in several cities showed no place, so they were shown to people anywhere, and some SmartRecruiters jobs showed "Contract" as the place. Both now show their places.
- Job search: a hiring site's own practice board was listed as an employer, and a job that had been taken down still counted as open when the employer had another with the same title. Both are fixed.
- Job search: when a hiring site said it was busy, the employer was dropped and looked for elsewhere. The site is now skipped while it is busy, and its jobs are checked at the next search.
- Job search: a job was dropped as taken down when the hiring site had only refused the request. Now only the site's own "gone" answer drops a job.
- Job search: some employers were named by a short form from the web address ("Kcura", "Att"). They are now named as their postings name them.
- The Career page said nothing leaves the library. The job titles, your place and the employers' names do go to the search engine, and the page now says so.
- The library's status took five to ten seconds once a minute while its search model was asleep or down, so other programs could report a running library as not running. It now answers at once, and so does Help.
- `settings set exa_key --file key.txt` saved the words "--file key.txt" as the key and said the key was set. Now the key is read from the file, and a word starting with two dashes is never saved as a value.
- `settings` showed the last three characters of every key, so a very short key was shown whole. Now the end is shown only for a key of 12 characters or more.
- A new settings file could be read by other people on the same computer. A new one can now be read only by you.
- `researchzosho model install` failed for the default model since 2026-11-11, when its file was replaced where it is downloaded from. Each model file is now downloaded at the version it was tested at.
- A model download that stopped half-way could be taken for the finished file. A download is now checked first and put in place only when it is whole.
- On a computer with no internet, every page started a check for a new version. It now waits an hour after a check fails.

## 0.8.3

What's new: `/go` in the chat, your phone, leak protection for the search model, and bug fixes for reports and for running beside CodeZaiku.

### New

- Chat: `/go` and a request does it without the yes/no question: `/go research why the ferry closed`. So does "just go" or "no confirmation needed" as the first or last sentence. It holds for that one message, and the reply says what was done and how to undo it.
- A setting, sharing, a model, a source or a file of your computer goes ahead only when your message names it. Anything the model wants after it has read a page is still asked.
- Your phone (for a library you run for yourself, not with multiple accounts): `researchzosho phone on` gives your phone a small page of its own. Ask, start research, add a photo or a link, see what is running and what finished, read reports. Only that page can be reached from outside; the rest of the library stays on your network.
- `researchzosho phone pair` shows a QR code; scan it with the phone's camera. The phone stays paired until `researchzosho phone remove`.
- From the phone the library does not change settings, sharing, models, keys, sources or readers, and removes nothing.
- Each phone may spend $10 a month on paid models unless you set another amount with `researchzosho phone cap`. Models on your own machines are free.
- Leak protection (Linux): `researchzosho embed start` sets the search model up so that nothing can leave your machine through it, as `model install` has done for the model since 0.8.1. `embed status` says how yours is set up; `embed start --again` sets up an older one the new way.
- Leak protection: the model's container cannot ask your library anything.
- `researchzosho models` says when a host you named is owned from a place on the avoid list (api.moonshot.ai).

### Bug fixes

- Installed beside CodeZaiku, ResearchZosho kept its files in CodeZaiku's folder and could overwrite its settings. It now has its own folder, `~/.researchzosho`, and moves there by itself at its next start. `researchzosho home move --dry-run` shows what would move; `--back` undoes it.
- Sharing CodeZaiku's model server: `model status` gave wrong advice, ResearchZosho changed CodeZaiku's model settings at every start, and `model uninstall` deleted CodeZaiku's files. All three are fixed.
- Reports: a figure written the way its source writes it (386 258) or rounded (~386,000) was marked as missing from the sources. It no longer is, and a figure the check cannot settle stays as written.
- Reports: a figure was marked as missing from the sources when the page its sentence cited had not been kept, even though another page of the same research stated it, and the report could be rewritten without it. The check now looks in every page the research read.
- Reports: a decade such as "the 1850s" was read as 1,850 seconds and marked as missing from the sources.
- A model that thinks before it answers: a check whose answer was cut short was taken for the model declining, and the rest of the report's citations went unchecked.
- A model that keeps thinking on short checks was asked each of them twice. It is now asked once, with room to think.
- Chat: under a "declined" statement, the figures and references the model gave were not checked.
- Chat: the model could change the language you read reports in without asking. It now asks first, like every other setting.
- Chat: testing a model (which costs money on a paid model), refreshing your shelf and filing a dossier's dated events ran without asking. They now ask first.
- Chat: the model saw only 11 of the library's 161 settings and could not look one up, so it could not change a setting it did not see. It can now find one by its name or a few words.
- A research run or a translation started from the web app, the API or MCP over HTTP waited up to 10 seconds before it started. It now starts at once.
- Search: when the search model did not answer, a search went by words without saying so.
- `share off` removed everything served on its Tailscale port. It now removes only the share address, and `share` says so when another program already uses that port.

## 0.8.2

What's new: fixes for the helpers machine and for search, faster tests.

### Fixed

- Helpers machine: LaBSE and the embeddings server start again when asked for after resting. `researchzosho helpers` says when one is resting.
- Search: after the search model has rested, a search says it went by words and starts the model; the next search is by meaning again.

### Tests

- The tests no longer touch Docker, the network or a library running on the machine, and take about a quarter less time.

## 0.8.1

What's new: stronger leak protection, a country avoid list for hosted models, a model server cut off from the network, chat for small models.

### Leak protection

- The library opens only web addresses you gave it or that a search or a page returned. A model or a web page cannot make it send your notes anywhere else.
- The web app's pages load nothing from other sites.
- A link from another site cannot sign you out, switch the language or start a translation.
- A model cannot pick the search engine through its search words.
- [SECURITY.md](SECURITY.md) lists what leaves your machine and what never does.

### Hosted models

- OpenRouter requests skip providers based in, or owned from, the countries on the avoid list. The default list is in [SECURITY.md](SECURITY.md); the settings `avoid_places` and `avoid_by_owner` change it.
- `researchzosho models` shows how each model is served.

### Model server (Linux)

- `researchzosho model install` sets the model server up with no way out to the network. Run it again to change an existing install; `researchzosho model status` shows which you have.
- The search model no longer contacts Hugging Face when it starts.

### Search

- Yandex and the search engines based in the countries on the avoid list are no longer used. A settings file you edited is left as it is.
- `researchzosho search update` gets the current search program.

### Chat

- Name a paper, a repository or a Wikipedia article and it opens: "read arXiv 2401.12345".
- Small models (16k window) can chat.
- Each turn sends about 15% less to the model.
- `~` in a file path means your home folder; a short code such as F-0001 opens its entry.

### Fixed

- A web address typed without "www" now opens when the model adds it.
- Home records: a lookup by street address works again.
- Research runs can read the library's own claims and reports.
- A vault note you edited is no longer overwritten by an update.
- Reading lists: an address with a bracket is no longer cut short.
- Links on a page no longer include the colon or full stop after them.
- Japanese full-text search works.
- Pictures: keep, describe and judge get the right pictures.
- Everything new is translated into all nine languages.

## 0.8.0

What's new: multiple accounts, picture collections, stronger prompt injection protection, shorter model unload times, chat fixed for gpt-oss-20b.

### Multiple accounts (new)

- One install can host libraries for many people, each with their own sign-in, libraries, keys and spending limits. Off by default; Linux only for now. See [ACCOUNTS.md](docs/ACCOUNTS.md).

### Prompt injection protection

- A page or document the library reads can no longer tell it what to do.
- The chat asks before it starts research, saves something or changes a setting: "Do it? (yes, no, or tell me more)".
- The library opens only web addresses you gave it or that it found, so a page cannot send your notes elsewhere.
- Findings that rest on a single source are marked as such.

### Models

- Models unload when idle: the chat model after 10 minutes (was 20), the search model after 5 (was never). Both times can be changed in the settings.
- Models load ahead when work starts.
- The chat works again with gpt-oss-20b and has more room on smaller graphics cards.

### Picture collections (new)

- Ask for pictures with rules, e.g. "20 horizontal 4K wallpapers of …, no more than 15 minutes". The chat shows what it understood and starts on your yes.
- Real size and shape are checked, copies count once, and only matching pictures are kept, up to your number.
- A character means the character, not the actor out of the role. "No AI" counts only pictures with a dated record.
- Results show as thumbnails in the chat and in a gallery on the Pictures page; the terminal chat prints their addresses.

### Also

- `researchzosho take` opens a library downloaded from a shared ResearchZosho service.

### Fixed

- Signing in through Google or another sign-in service finishes only in the browser where it started.
- Findings are saved with the right source.
- Page checks work with models that think before they answer.
- Gemini costs include its thinking.
- Windows: the service now starts promptly after a shutdown.
- Java 21: the library now answers promptly.
- Chat: bold and code now display properly.
- The "new conversation" note no longer appears inside the first answer.

## 0.7.8

What's new: a fix to what a person with write access to your library can reach.

### Fixed

- Someone you gave write access to a library could read files on the library's machine that are outside the library: by naming a file where a web address is asked for, by a form made to look like an upload, or through a link inside a repository. A person with write access now reaches the library and nothing else on that machine. Only the owner surveys a file or a folder there, and a person with write access names a repository by its http or https address.

If you have given anyone write access to a library, update (`researchzosho update now`).

## 0.7.7

What's new: a fix for the machine that runs your heavy helpers.

### Fixed

- After an update, that machine could keep running the old release, so the comic helper added in 0.7.6 did not work there. Updating, or running `researchzosho helpers install`, now restarts the helpers when they need it.

If your helpers machine is on 0.7.6, update it to 0.7.7 (`researchzosho update now` there).

## 0.7.6

What's new: comics can be translated by a library whose heavy helpers run on another machine; fixes for helpers machines and for a job that could run twice.

### Fixed

- After an update to 0.7.5, a machine that runs the heavy helpers for another machine's library could stop scoring translations: MetricX-24 there was "not loaded". That machine kept an older copy of MetricX-24's script, which did not understand the setting that keeps it off the processor. A helpers machine now updates its helpers' scripts every time it starts them.
- Comics can now be translated by a library whose heavy helpers run on another machine. `researchzosho helpers install` there, or `researchzosho helpers install --on <user@host>` from the library's machine, sets up the tool that reads and letters comic pages on that machine with the others (about 1.1 GB to download, 2.3 GB on disk), and nothing has to be installed for comics on the library's machine. Before, a library set to run no heavy helpers itself could not translate comics at all.
- `researchzosho helpers install --on <user@host>` first updates a helpers machine on 0.7.5 or earlier to this release, the first one that can serve comics and keep MetricX-24 off its processor.
- A `researchzosho translate` command waiting for its job could run that job a second time while the service, restarted in the middle of it, resumed it: the document was translated twice (charged twice on a paid model) and written twice. A waiting command now runs a job itself only when no service is working on the library; otherwise it waits for the service and says so.

If a helpers machine of yours shows MetricX-24 as not loaded after the update to 0.7.5, update it to 0.7.6 (`researchzosho update now` there) and the helpers start as they should.

## 0.7.5

What's new: translate manga and comics, with the translation set into the speech balloons; tell a translation how it should sound; see who translated and checked a job and what it cost.

### Added

- Manga and comics. `researchzosho translate volume.cbz --to English` translates a comic and puts the translation into its speech balloons: manga, manhwa, manhua, webtoons, comic books and graphic novels. It takes a CBZ, a CBR, a ZIP, a folder of page images, or a PDF with `--comic on`. It works from and into Japanese, Chinese, Korean, English, German, French, Spanish, Italian, Portuguese, Russian and other languages written in the Latin, Cyrillic or Greek alphabet. Arabic, Hebrew, Thai, Vietnamese and the scripts of India are not supported yet. The first time, it asks before downloading the tools that read the pages (about 1.1 GB; 2.3 GB on disk). It works from the Translate page, the chat and the API as well.
- It finds which language a comic is in by looking at a few pages, and tells you before it starts; `--from Korean` says it yourself. A manga translated into another language still reads from right to left: say so with `--reads right-to-left`.
- Chinese and Japanese are set in columns where the original was in columns. A webtoon's long strip is translated and comes back as one picture.
- Printed lettering is read best. Lettering in a handwriting style, and old hand-lettered comics, come out with more mistakes; the note beside the translation lists the balloons it was unsure of.
- Tell a translation how it should sound, in your own words: `--direction "this is a comedy, so keep it light"`, the box on the Translate page, or in the chat ("translate this file into English as if you were Shakespeare"). The note lists the jokes and puns it could not carry over.
- A translation job says which model translated it, which model checked it, and for a paid model what it was expected to cost and what it cost.
- Adding an OpenRouter model (`researchzosho models add <name> openrouter <model>`) fills in its prices for you.
- A helpers machine can be told never to fall back to its processor, which can slow the whole machine down: `researchzosho helpers install --no-cpu-fallback`.

### Changed

- The Translate page takes files up to 512 MB (it was 64 MB).
- The Translate page lets you say which language the file is written in.
- `researchzosho spend` counts everything that costs money, chat included, and shows the total for each kind of work.
- A container install keeps its settings when the container is made again.

### Fixed

- The Translate page's "Translate the file" button did nothing on a machine where a translation scorer was not installed.
- A paid model with no prices was reported as costing $0.00, and a spending limit on it did nothing without saying so.
- A date such as 10月 translated as "October", or a number such as 8千 written as 8,000, was flagged as a mistake.
- Two copies of the program pointed at the same library could get in each other's way. The second one now stops and says which one is using the library.
- `RESEARCHZOSHO_SCORERS=off` now turns scoring off completely.
- On macOS and Windows a warning about "Lucene" no longer appears under every command.

## 0.7.4

What's new: the heavy helpers can run on another machine, set up there with one command; the service stops and starts from the command line; and a job stops within seconds, also in the middle of a step.

### Added

- `researchzosho helpers install --on <user@host>` sets the heavy helpers up on another machine of yours over ssh: MetricX-24, LaBSE and the likeness helper, served with speech-to-text and the embeddings server when those run there. It installs ResearchZosho there when it is missing, asks once with the sizes, starts a service on port 8217, and sets this library to use it. Setup offers it on a small machine whose model is served from another one.
- `researchzosho helpers install` does the same on the machine you run it on. `helpers uninstall` removes the service and leaves the models.
- A library finds the helpers server on the machine that serves its model by itself. A hosted service is never asked. `settings set helpers <address>` names another machine, and `settings set helpers off` stops the look.
- The helpers go on the card of the model server beside them. `--gpu <index>` names another card and `--cpu` keeps them off the cards. On a machine with several cards and nothing to go by, `helpers install` asks.
- `--separate` gives a library its own set of helpers on its own card, beside the set already on the machine: `helpers install --on <user@host> --separate`. Without it a second library joins the first set, and moving that set to another card asks first, since every library it serves moves with it.
- `settings set local_helpers off` makes a machine run none of them itself. Setup asks about it on a machine with no graphics card, or one with less than 6 GB.
- `researchzosho helpers` says where each helper runs and whether it answers. A translation's plan says where each scorer runs, and its note names the address.
- `researchzosho service stop` and `service start`. `service stop` names each running job and says it resumes at the next start; `--stop-jobs` stops them for good.
- `researchzosho jobs <J-id> --stop` stops a job of any kind.

### Changed

- `researchzosho refresh` keeps the index when the embeddings server moves to another address and gives the same vectors. It used to index every entry again without saying so.
- A machine that gave no connection is not waited for again for half a minute. A laptop away from the server it names waits about three seconds once, where every search waited sixteen.
- `service status` starts with one line that says whether the service is installed and running.

### Fixed

- A stop asked while a translation was in the middle of a step took effect only after the step, and MetricX-24 on a processor kept scoring for minutes. The job now ends within seconds.
- A job asked to stop was resumed at the next start when the service ended first.
- A translation said "about 90% done" at the start of its scoring.
- `refresh` built the index again with no vectors when the embeddings server's address had changed and the new server did not answer.

## 0.7.3

What's new: the interface and the chat in ten languages, PDFs are read as a person reads them, a translation checks its names against each other, conversations can be deleted, and a translation's notes stay out of the document unless you ask for them.

### Added

- Eight more interface languages: Chinese, Korean, German, French, Spanish, Portuguese, Italian and Russian. A model translated them; no native speaker has read them.
- The chat answers in your language and understands what you type in any of the ten.
- Adding or translating a PDF says which pages read by their text and which are pictures of pages; those are read by the model that sees.
- A translation compares how it wrote each name and term the document repeats. Where more than three in four paragraphs agree, the others are revised to match; a person's name written in more than one way is settled by the part most paragraphs share, usually the family name; and at the reviewed and thorough tiers the reader chooses among the forms the translation already writes. A name carries its original in parentheses where it first appears. The note says how each was settled and lists what was left to you.
- `researchzosho translate scores` shows the record the checks' thresholds come from; `researchzosho translate scores withdraw J-…` takes a job's paragraphs off it.
- Delete a conversation: Delete… on the Chat page, `/delete` in the chat, or `researchzosho chat --delete <id> --yes`. The reports, runs and files it started stay.
- `--notes end` or the setting `translate_notes` numbers what a checked translation's checks still doubt at the end of the document.

### Changed

- A checked translation's document holds the translation alone; the doubts are in the note beside it.
- The note beside a translation says what the program checked, with counts.
- A translation does not start on a PDF it cannot read, and one whose reading or first checks went wrong adds nothing to the record.
- The plan's cost for a hosted reader counts what the reviewed and thorough tiers really send and what the reader writes; it was several times too low.
- A reviewed translation sets aside a reader's line that is no error (its correction is the words it flags, it says the translation is right, or it repeats a name the program already flags), and the note says how many.
- A picture is read only by a model that passed `researchzosho models test` or is named by the vision settings.
- `researchzosho translate scores accept` is gone: a pair's first checked translation of twenty paragraphs or more sets its thresholds.
- The help, dossier, map, podcasts, books and sign-in pages are translated.

### Fixed

- A PDF set vertically (Japanese, Chinese), right to left (Arabic, Hebrew) or in columns came out as scrambled fragments and was translated into invented text.
- A Japanese, Chinese or Korean document translated into English had nearly every paragraph flagged as too long and revised for nothing. Length is now judged by the language pair.
- A checked translation flagged more good paragraphs by score each time it ran, because the record its thresholds come from took only the paragraphs nothing had flagged. Every paragraph now goes on it with its first scores; what earlier versions put there is kept and no longer measured from.
- A document in German, French or another language written in Latin letters was taken for English and refused as "already in English". The program now works out a document's language from its text; when it is not sure, the plan says what it took, and you can name it: `--from German`, or "from German" in the chat.
- A Word file lost its footnotes, endnotes and comments; an EPUB on the shelves lost its notes.
- The spend record filed a translation's written tokens under the cached ones; the amounts were right.
- An uploaded file whose name is not in Latin letters got a garbled name.
- A translated or exported file whose name is not in Latin letters could not be downloaded: the library answered "Illegal character found in header".
- A Japanese chat got a translation request's replies in English.
- Answering "no thanks" before a long translation started it anyway.
- Where ResearchZosho and CodeZaiku share a model folder, an unloaded model stayed in the graphics card's memory.
- The Firecrawl credit check uses the v2 API; v1 shuts down on 10 December 2026.

## 0.7.2

What's new: jobs survive a restart or an update, and an update installs beside the running version and restarts at once.

### Added

- Every job saves its work as it goes, in the library's `catalog/jobs/work` folder. A job that was running when the service stopped resumes where it was, and nothing already searched, fetched, read or translated is done again. A career, home or video search starts over.
- The job's line says where it resumed and why it stopped, in `researchzosho jobs`, on the Runs page and in `library_job`.
- `researchzosho update back` returns to the previous version.

### Changed

- An update installs into `versions/<version>` in the install folder and restarts the service at once, also with `RESEARCHZOSHO_UPDATE=auto`. The running program's files are not touched, and the previous version is kept.
- `researchzosho service restart` no longer asks when a run is going.

### Fixed

- A job interrupted by a restart started over, and a second restart failed it. It now resumes, and is failed only after three interruptions with nothing new saved between them.

## 0.7.1

What's new: fixes for translating long documents. A checked translation no longer stalls while it is scored, revising one is faster, and the job line shows how far the scoring has got.

### Fixed

- A checked translation of a long document no longer stalls in scoring: the MetricX-24 scorer's replies are now read while the units are sent to it. A scorer that stops answering is given up on after a wait, and the translation goes on without it and says so in its note.
- MetricX-24 is started once for a translation instead of once for every revised unit, so revising a long document is faster: a revised unit no longer waits for the model to load.
- The job line shows how many units have been scored while the scoring runs, and stopping the job takes effect during the scoring.

## 0.7.0

What's new: the chat is the first page; a home search in the United States and Japan; prior-art search; the library discerns from your ask the best methods to get the answer, whether it is a job search, a purchase, a how-to, a book or a podcast to choose, a patent search, a legal question, a family history or a video you remember; a report checked against your question before it is filed; reports and pages in your language; document translation; pictures found, judged and placed in reports; a PDF, Word or Markdown download of any report.

### Added

- Looking for a home. Say where, buy or rent, your budget, rooms and how far. The library finds what fits, reads the public records, flood risk, schools and transit for the best few, and says where each fact came from. United States and Japan.
- The library discerns from your ask the best methods to get the answer. For a job search it reads the employers' own boards; for a purchase it compares the candidates and their prices; for learning a craft it lays out a path and a reading list; for a book or a podcast it chooses from what you have liked; for a patent search it reads the claims; for a legal question it reads the law itself; for a family history it builds the lives and a timeline; for a video you remember it works from what you recall. The report takes the shape that answer needs. When a name could mean several things, the library asks which.
- Prior art. Ask whether something has been patented. The library lists the applications and grants in the patent class for the years you name, reads their abstracts and the claims of the ones that fit, and names the closest claim for each feature of your idea. Claims the European office does not hold are read from Google Patents, and the report says which came from where.
- A report is read against your question before it is filed. One that answers another question is set aside, with the workers' findings filed in its place; one whose checks did not all pass waits for you. `researchzosho inbox` lists what waits and `researchzosho accept` takes one.
- Finding a moment in a video you have watched, by what was said, by words on screen, or by describing the picture. Looking for a video you cannot name, from what you remember of it.
- Reports in your language. Set the language reports are written in, read any report in another language with one click, or say "read this in Japanese" in the chat. The pages and the chat follow your language too.
- A dossier opens with the major things, and its timeline with the milestones.
- Running on a server for several people: sign in with an account you already have, keys for programs, and several libraries on one server.
- A page listing every outside service the library can use: what it adds, whether it is free, where to get a key, this month's use, and a monthly limit for each paid service.
- More places to search: PubMed and PubMed Central, Semantic Scholar, and with your key Exa or Tavily, or a search service of your own.
- Saving a report or a dossier as a PDF, a Word file or its Markdown from the links at the top of its page. The file has what the page has, with its sources as links.
- Choosing a report's form: short or long, a reading list, an outline, or APA, MLA, Chicago or IEEE citations, in the chat or on the Research page.
- Research can read through other programs that offer an MCP server, such as your notes app or code host, added with `researchzosho mcp add` or on the Keep page. It only reads through them unless you allow more, and each server can have a monthly cap.
- Translating a document: a text, Markdown, PDF, Word or EPUB file into another language, in the same format or another, at four levels of care from quick to thorough, with the time each would take said first. A glossary of your terms is kept across documents. The two scorers the checked level uses, LaBSE and MetricX-24, set themselves up when they are missing; RESEARCHZOSHO_SCORERS=off leaves them out.
- Adding many files at once: several files, a folder, or a zip or tar archive, on the Add page, in the chat, at the command line and over the protocol.
- Saying a run's limits in the chat: "don't exceed 30 minutes", "in at most 20 turns", "from the shelves only", "use no paid services", "use the big model".
- Pictures. "Find me some pictures of the Antikythera mechanism" in the chat, or `researchzosho images find`, finds candidates through Brave with your key and the library's own SearXNG; a model that sees pictures judges them against what you asked, and "keep them" puts them on the shelves with their page. A research run looks for pictures of what the question names and of what each section describes, a diagram for a mechanism, a map for a place, a portrait for a person, before the workers start, and places the ones judged right under their sections, cited among the references. A picture can be the ask: attach one and say "find more pictures of this person" or "find places like this", or run `researchzosho images like`. Pictures inside an EPUB, PDF or Word file you add are kept with the document, and the Pictures page lists everything kept. `researchzosho models test <name>` says whether a model sees pictures.
- A likeness helper. `researchzosho images likeness install` sets up CLIP for pictures and OpenCV's SFace for faces, about 2 GB, on the CPU, under the MIT and Apache-2.0 licences. It measures each candidate against the reference before the model judges, and the verdict says the number. RESEARCHZOSHO_LIKENESS=off leaves it out.
- A report's diagrams are drawn. A flowchart the report writes as Mermaid text is drawn on its page with "Show as text" under it, in the page's light or dark look; the PDF and Word files keep the text. The drawing uses a copy of Mermaid the library serves itself, so it needs no internet.
- A picture placed in a report is shown at reading size with its title under it; a click opens the whole file.

### Changed

- The chat is the first page. Ask there and start research there; answers appear as they are written, with a stop button. Attach files with the button, by dragging them onto the page or by pasting a picture, up to ten in a message.
- A conversation quiet for a day is not continued: the next message opens a new one and says so, and the earlier one stays on the list. A New conversation button sits beside the box. The model sees a conversation's last 12 turns and a short summary of what came before.
- The library learns how long its write-up takes on your model and sizes the time it keeps for it from its own last twenty runs, so the research is not cut short by a guess made for a slower model.
- Past lists every report with one line saying where it stands, with rows for your books, podcasts and videos. Updates shows what changed since your last visit.
- Light colours by default, dark when your computer is.
- A dossier's page shows how it was made, folded away at the bottom.
- The career search reads hospitals' and universities' own job boards.
- When two models are set, the heavy decisions go to the larger one, and each is spoken to in words meant for its size.
- Everything can be reached every way: the command line, the chat, the pages, the protocol and MCP. The protocol document lists every tool and route, and a test keeps it true. The models tool's `key` field is now a word: kept, missing or not needed.

### Fixed

- A run no longer waits out its whole time limit on a model server that froze or restarted.
- A small model was always spoken to in the words meant for a large one.
- A picture sent to the model could wedge the server; it has a time limit now.
- A page carrying a lot of data inside one tag no longer crashes the reader.
- Every home in one building counted as one listing.
- Two things the chat's model could be offered, telling the library about someone and reading a dossier, never ran.
- The terminal chat refused /sources, /patents and /video, and the web chat had no /runs or /share.
- A plain question the shelves could answer came back as a report waiting for you. The pages the writer named from memory are listed apart now, and the report is accepted.
- Questions in the chat about the models, which one is the default and why a run used one, are answered by the library from its own list, and "make deepseek the default" changes it and says what it was before. A failed run's notice carries the error and the entry it ran on.
- The runs section of the chat emptied itself after a new conversation was opened.

## 0.6.9

What's new: Fixes: a research report could come out on the wrong subject, two safety problems on the library's pages, and the nightly update.

### Fixed

- A research report could be written on another question's subject. When two libraries used one model server at the
  same time, one could be handed the other's answers. If more than one library uses your model server, update each.
- A page on another website could send a form to your library in your name.
- Through the shared door, one visitor's sign-in details could reach the next visitor's request.
- A library that listens on this computer only now answers only to this computer's own name.
- The library updates itself at night. It asked while its own housekeeping was still running, so it never found a
  quiet moment; it waits for the housekeeping to end now.

## 0.6.8

What's new: Fast fix: the Career page is in the menu now.

### Fixed

- Career page in the menu from the start.
- `researchzosho add` says the right thing after saving a page.

## 0.6.7

What's new: the library can help you look for work. It reads your resume, asks what you want, finds the employers of your place and reads their job openings. It also reads discussion threads on Reddit and the Stack Exchange sites, takes files from the browser, shows every place it reads on one Sources page, and can use Google's results and read hard pages through services you pay for, with a count of what a month cost.

### Added

- Looking for work. Hand the library your resume or your LinkedIn file, on the Career page or at the command
  line. It writes a reading of your working life, asks you its questions one at a time, and keeps what you want
  topic by topic; what you tell it in your own words is read at once for what it decides. The button at the top of your page starts the search: the library lists the employers of your
  place, reads their openings from their own hiring pages, keeps the ones that fit what you decided, and has the
  model read the nearest against what you want, saying what fits and what does not. The openings page shows the
  ones that match the role and the place first; the near misses and the rest stay closed until you open them. You
  like or pass on each, keep or drop employers, and with the watch on the library looks again every night. Where you work now is left out of the search, unless you
  name it yourself. A search can vary what you decided for that run only, "without the pets
  field, and New Hampshire as well", in the box beside the button, in the chat or at the command line; what you
  decided stands, and that search's page judges its openings by its own cut. More than one person can be
  kept; the Career page lists them. A person's page opens with the search box and their past searches, and every
  section below folds open on a click. `researchzosho career`, `/career` in the chat, Career in the menu.

- Where the employers come from. The field you decided to work in, say pets or animals, names the employers the
  search looks for, beside your role and your place: the library's own research names the employers in that field
  near you, as it answers any question, and each is checked by its hiring page. The search also starts from what is
  on record, not from a web search: the company
  registers of France, the United Kingdom and Japan; the lists of hospitals, nursing homes, schools and
  universities in the United States, England, France and Brazil; the filings of money raised and the start-up
  directories; and, for the kinds of employer no register lists, such as restaurants, hotels, law offices and
  shops, the OpenStreetMap map made by volunteers. Before it reads anything, the library works out how jobs like
  yours are filled in your place, posted openly, through a trade's board, through people, or by appointment, and
  reads only what fits that. A hospital or a school with no site of its own is read through the organisation it
  belongs to and the hiring portals such places use. A place you decide as a city means the towns near it too.
  None of this needs a key.

- Sources. Every place the library reads, registers, directories, job boards, saved searches and followed
  podcasts, is on one Sources page: what each found and for whom, and whether it is still read. Add a place of
  your own by its address and the next search reads it first; take one off and nothing reads it again.
  `researchzosho sources`, `/sources` in the chat.

- Files from the browser. The Add page takes a document from your own computer, a PDF, a Word file, a
  presentation, an EPUB, a saved web page or a plain text file, or a page by its address, and shelves it; the file
  itself stays yours. The Career page's forms take a resume or a LinkedIn file the same way. Before, a file went in
  only at the command line on the machine that runs the library; a whole folder still does.

- Discussion threads, read in full. A research run, and `researchzosho forums`, read what people say on a
  subreddit or on any Stack Exchange site, such as The Workplace or Software Engineering: the best threads for
  some words, and one thread with its answers and comments. Reddit is read through the Arctic Shift archive, a
  copy kept by a volunteer, because Reddit's own pages may not be read by a program and its feeds close in
  November 2026. Threads are what people say, not facts: a claim that rests only on one is filed as a draft, to be
  confirmed elsewhere.

- Google's results, if you pay for a key. With a key from Serper or SerpApi, every web search asks Google first,
  before Brave and the free engines. Each search is paid for after the free allowance; the guide says what each
  service charges. Google now gives only its top three links at once, and through Serper the library asks for the
  rest with a free second call.

- Hard pages, through Firecrawl. With a Firecrawl key, a page the library could not read, one drawn by scripts or
  behind a bot wall, is read through Firecrawl's browser instead: at most twenty pages a run, paid per page after
  the free credits.

- What a month of searching cost. The library counts every search and every page it read through a service, by
  month and by service, with the credits the paid ones charged. `researchzosho search status` says the tally.

## 0.6.6

What's new: a dossier on any person or organisation, built from everything the library holds on them, and readable in another language; four new fields, law, patents, person and organisation; the library suggests what to do next; a question can be put to several models at once and their answers compared; and research runs use every model server you give them.

### Added

- Dossiers. Ask about a person or an organisation and the library builds a dossier: one page with everything it
  holds on them. What they do. A timeline. The decisions their own people took, each dated, with the reason they
  gave. What they said, in their own words, with the date and the place. Photographs and video, with where each
  came from. For an organisation: who has power over it and how it decides, who its customers and rivals are,
  where its money comes from, how many people work there. For a person: who shaped them and whom they shaped. A
  pattern of life the library counts from the record: how much there is for each year, and the places named.
  Every claim says what kind of source it rests on: a public record, the subject's own site, the press, a page you
  gave the library, or something you told it. Open one with `researchzosho dossier "Name"`, or from Dossiers in
  the menu. Each person named in a dossier leads to their own, or to the run that would start it.
- Analysis, kept apart from the facts. A dossier's report ends by saying what the facts add up to, what they
  suggest but do not show, and what to expect by when. Each guess carries a likelihood in words and a number,
  such as "likely (65%)". Forecasts go on a ledger. Once a date has passed, you mark the forecast as happened or
  not, and the library keeps score of how often its forecasts come true against the likelihoods it gave.
- A dossier in another language. `researchzosho dossier "Name" --in en` gives you the same page in English,
  `--in ja` in Japanese; the page has a Read in link. The model translates the words and leaves the citations,
  the claim numbers and the dates exactly as they were. Names and terms that come up often are settled once, so
  they read the same all the way through. The claims themselves stay in the language of their source.
- The story of a subject. `researchzosho story "Name"` writes a narrative from the claims, a decade a chapter,
  every sentence pointing to the claim it rests on.
- Tell the library what you know. `researchzosho tell "Name" "…"` files it in your words, with the date, marked
  as told by you. The questions it raises join the open questions.
- Four new fields. Law searches the courts' and governments' own records in the United States and Japan, and
  dates every claim by where and when the law stood. Patents searches the patent offices and reads a patent by
  its number. Person and organisation are the two behind the dossiers. Thirty collections join for them, among
  them company filings, charity returns, political donations, lobbying records, research grants, scholarly
  papers, Japan's Diet record and Japan's company registers.
- Suggestions. `researchzosho suggest` tells you what to do next: a forecast whose date has passed, a story that
  is behind the shelves, a question of yours that a new claim answers, a report that just landed, a dossier that
  has gone stale. Mark each one taken, later or dismissed; the library keeps score of its suggestions too.
- Several models on one question. `research ask … --seek <group>` runs the same question separately on any
  models you name, each on its own copy of the shelves, and `seeks merge` writes one report: what they agree on,
  where they contradict each other, what only one of them found. Nothing reaches the shelves until you merge.
- Every model server you have. List them in the `job.drives` setting and research runs spread across them; a
  server with more room takes more of the runs.
- Other programs can ask the library. While it is shared, it carries a card at `/.well-known/agent-card.json`, so
  a program that speaks the Agent2Agent protocol can ask it a question or file a run.
- A search engine with a small monthly allowance is asked at most eight times in one run, and the report says so.
- Japanese is read the way English is: names, places, and the subject of a question. A place is a prefecture, a
  ward or a city; a surname that happens to end in 市 is not one.

### Fixed

- A claim carries the date it was true, read from the report, not the day it was filed. Two claims that give
  different numbers at different dates are a succession, not a dispute.
- Two dossiers no longer count a status word in capitals (NOT, ACTIVE), a register's label (Legal Name) or a
  source's own name (Wikimedia Commons) as a name they share, and an amount of money is not a linked subject.

## 0.6.5

What's new: the model on this machine runs on AMD and Intel graphics too, and a bug fix.

### Added

- `researchzosho model install` works on a Linux machine with an AMD graphics chip (a Radeon, a Ryzen AI or an Instinct) or an
  Intel one, not only an NVIDIA card. The embeddings server comes up beside the model on the same chip.
- `researchzosho embed start` works on those chips too.

### Fixed

- A machine with a stand-in `nvidia-smi` that only prints a message was taken for an NVIDIA machine.

## 0.6.4

### Fixed

- Bug fix: research runs stopped early when the model server was Ollama and the model was one that thinks before it answers,
  such as gpt-oss, gemma4 or qwen3. Ollama ignores the setting that turns thinking off, so the library's page check got no
  answer, and after three pages the run gave up. The page check now works with these models.

## 0.6.3

### Fixed

- `researchzosho models auto` shows what best judgement would pick and why. It printed the table of local models instead.
- `researchzosho settings set auto off` turns best judgement off, as the guide says, and `auto.wait_minutes`, `auto.max_dollars` and
  `auto.local_only` are settings too. The settings list did not know them and refused.

## 0.6.2

You can now keep several models, on your own computer or from a service, and either pick one for each
question or let the library choose. Each report says what it cost. The guide, LIBRARIAN_HOWTOUSE.md, has
the details; MODELS.md says which models did best in our tests.

### New

- **Several models, by name.** `researchzosho models add <name> …` keeps a model with its address, its prices and, if
  you like, a monthly spending limit. `ask … --model <name>` runs one question on it; the web form and the chat offer
  the same choice.
- **Let the library choose.** `--model auto` picks the model for the job and says why: the cheapest one that is good
  enough and, when you are waiting, quick enough. A free model on your own computer wins whenever it qualifies. Once
  two models are saved, this is what happens when you name none.
- **What a run cost.** Each report says which model researched it and what that cost. `researchzosho spend` adds it up
  by month. A run that would go past a model's monthly limit does not start.
- **Which model, measured.** MODELS.md lists the models we tried, local ones first, with what each got right, how long
  it took and what it cost, at the prices of 16 October 2026.
- **Claude and OpenAI, directly.** Type `anthropic` or `openai` in setup with your key. Each is talked to the way it
  works best, which makes a Claude run less than half its old price.
- **Other services.** OpenRouter, Gemini, Nebius, Hugging Face and DeepSeek work with a key. The library waits when a
  service says it is busy, and is not thrown by a model that thinks before it answers.
- **Dated sources.** A page with no date gets one from its own text, and when two sources are editions of one document
  the newer one is used.

### Fixed

- Research on your own computer no longer re-reads most of its prompt every turn, so a run is quicker.
- A research worker can no longer run on for forty minutes writing a single note.
- With Claude as the model, the check that reads each cited sentence against its source works again; it had been
  answering "cannot tell" to nearly everything.

## 0.6.1

With this release you sign in with a name and a password, you can reach the library from outside your
home for free, and a question about a craft, a sport or a hobby comes back with the kit as well as the
how. Each change below is in full in the guide, LIBRARIAN_HOWTOUSE.md.

### New

- **Sign in with a name and a password.** No more tokens to paste. Make your own account with
  `researchzosho account set`; the library also asks for it when you turn sign-in on or share the
  library. On the library's own computer your browser needs no sign-in. From any other phone or
  computer, your name and password get you in.
- **Inviting someone is one link.** `researchzosho reader invite "Ann" read` prints a link. Ann opens
  it within seven days, chooses her password, and from then on signs in with her name and it. Someone
  with no link can ask from the sign-in page, choosing a password as they ask; you say yes or no from
  the Inbox.
- **Passkeys and one-time codes.** On the Account page, add a passkey: your fingerprint, your face or a
  security key signs you in, with nothing to type. Or add a one-time code from an authenticator app, as a
  second step after your password; the page shows a QR code to scan. A passkey needs an https address,
  which `share` gives, or the library's own computer.
- **Readers at a glance.** The Settings page and `researchzosho reader list` show who may read or write
  and how each person signs in. A forgotten password is one new link away: `reader link "Ann"`. Or type
  a password for them: `reader password "Ann"`. Programs keep using tokens. After ten wrong passwords at a
  name, the next tries wait ten minutes.
- **Reach the library from outside your home.** `researchzosho share` makes it reachable within half a
  minute, free, with no port opened at home: the library dials out to an encrypted relay. The first time
  it uses a Cloudflare quick tunnel, whose address changes when the service restarts. `share --tailscale`
  gives an address that lasts; it installs Tailscale for you, asking before each step. `share --tailnet`
  keeps the library to your own devices, where you are signed in as you arrive. `share status` shows the
  address and `share off` stops it. In the chat, say `/share`. Anyone with the link sees only the sign-in
  page.
- **The command line from another computer.** `researchzosho connect <address> <token>` points the
  commands on that computer at your shared library, and `researchzosho mcp` there lets Claude Code or
  Codex use it. `connect off` goes back to the computer's own library.
- **Crafts, hobbies, sports, martial arts and trades.** Ask how to do or make something, and the answer
  comes with the kit: every material and tool, what it is for, what stands in for it, and where to get it.
  For a sport or a martial art, the gear in the order you need it, what must fit you, where to learn, and
  what the law says in your country. For a community you want to join, such as the SCA, a reenactment
  society or a HEMA club: how to join, what its rules ask of your equipment, how members make their own,
  and where they buy. The library knows about four thousand kinds of doing, with their Japanese names.
- **Research runs follow the model server.** How many runs go at once, and how many readers each uses,
  are read from the server: a llama.cpp server says how many calls it answers at once, and the library
  takes one run per three of those, with up to three readers a run. The service and the installer say
  what they chose; `job.workers` and `research.workers` set your own numbers.
- **YouTube reads cost less.** A video's details and captions come in one request, and the captions are
  kept, so asking about the same video again asks YouTube for nothing. A channel's whole list of videos
  can be read at once, or only the videos whose titles match words you give. `researchzosho video status`
  says what is kept.

### Fixed

- **What you type in the chat stays.** A reply or a refresh no longer clears the box. A reload brings
  unsent text back.
- **Better "books like this" lists.** Subjects are compared as whole phrases. The index and notes at the
  back of a book are no longer read as part of it. Books of the same kind come first, and at most two
  books by one author appear, with the rest under the author's name. Each row says where and when the
  book is set; that changes the order only if you give it a weight in your preferences.
- **Works with vLLM and other model servers.** Calls to a vLLM or uvicorn server used to fail with an
  empty error. They work now, and a research report written against vLLM comes back whole.
- **A setting changed at the wrong moment no longer blanks the others.** For an instant after any setting was written, another part
  of the library reading the settings could see none at all. On a slow machine this made the sharing relay stop and start again
  by itself. Settings are now swapped in whole, and the config file is replaced in one step.
- **The Inbox lists claims oldest first, always.** On a Mac, two claims recorded a moment apart could
  come out in the wrong order.
- **The test suite leaves your running model alone.** It no longer talks to whatever model answers at
  the computer's usual address.

## 0.6.0

With this release the library makes recommendations, as part of its research. Ask for a book, a podcast episode
or something to buy, and it is researched the way any other question is: from library catalogues, shops and your
own shelf, with a record you can check for everything it names. Each change below is in full in the guide,
LIBRARIAN_HOWTOUSE.md.

### New

- **Book recommendations.** Ask for a book to read first on a subject, what a book covers, or what to read next.
  The recommendations come from library catalogues, so every book is real and has a link to its record. It looks past the bestseller lists and
  says what each book covers and who it is for. In the chat it asks a question or two first, such as your level and
  what you have read.
- **Your own shelf.** Set `calibre` to your Calibre library, and `researchzosho myshelf` shows what you go for:
  subjects, the authors you come back to, decades, languages. `myshelf have <title>` says whether you already have a
  book, and recommendations leave out what you have. Your library is read, never changed, and books that arrived in one bulk import count as holdings, not taste.
- **A card for every book.** Overnight the library reads the books on your shelf and writes a card for each: how long
  it is, how much is dialogue, how hard it reads, and what the model found in it, mood, pace, themes, who it is for.
  The cards describe the books, not you. `researchzosho myshelf dna "<title>"` shows one. Twenty minutes a night,
  unless you set `dna_minutes`.
- **"Like this one".** `researchzosho myshelf like "<title>"` recommends books on your shelf like one you name, by
  what the texts say rather than who wrote them. Each row says in what way it is alike. Books by the same author go in a side
  list, and one well-known title is always in, so you can say whether you want more or fewer of those.
- **Your preferences.** `researchzosho prefs` shows what you want more and less of, and where each line came from.
  `prefs draft` writes a first version from your shelf. `prefs set prefer.mood gentle` adds a line of your own. "Like
  this one" and browsing follow it.
- **Reactions.** `researchzosho react like "<title>"`, or dislike, seen, own. A disliked book leaves later lists, a
  seen or owned one is marked, and your preferences learn from what you liked.
- **Browsing.** `researchzosho myshelf browse` recommends a spread of your books, each as different from the last as
  possible, for when you will know it when you see it. React to any, and the next list moves.
- **Sharing the cards.** `researchzosho dna pack export <file>` writes the cards out with nothing of you in them, and
  `dna pack import <file>` reads a pack in. Sharing is off unless you turn `dna_share` on.
- **Podcasts get cards too.** An episode whose transcript the library holds gets a card like a book's. `researchzosho
  podcast like <words>` recommends episodes like one.
- **What you own.** `researchzosho owned import <file>` reads your purchase records: the zip Amazon sends when you ask
  for your data, a mailbox of order confirmations, a bank or card statement, a Google Takeout or an Apple data
  download. `owned find <words>` looks something up: what, when, where, how much. Nothing needs this; with it,
  research and the chat know what you already have.
- **Recalls.** Every night the library checks the product-safety feeds (US, EU, UK and more) against what you own. A
  notice that may concern something of yours waits in the inbox, saying how it matched. The setting `recalls off`
  turns it off.
- **Shopping.** Ask what to buy, with your need and your budget, and the recommendations come from what shops list
  right now in your country: the price, the datasheet, recall notices, repairability and what owners say. It judges fit against
  your need, not popularity, and keeps to six rows. Sites whose terms forbid machine reading are linked, never read.
  The shops work through your own free keys; without them it says so and uses the open sources.
- **Marketplaces.** For something used, vintage, handmade or out of print, the run asks eBay (with your free eBay
  keys) and gives you ready search links for Mercari, ヤフオク!, ラクマ, 日本の古本屋 and AbeBooks, which no program may read.
- **Your market.** Setup asks which country you buy in. Shopping uses that country's shops, currency and recall
  notices.
- **The menu.** It moved to a column on the left, in groups: the library, the work, what is yours, each field. It
  folds to a rail of symbols, or opens over the page on a phone. The pages are dark by default, with a switch at the
  bottom of the menu.
- **Chat on every page.** The chat sits beside every page on a wide window and behind a Chat button on a narrow one.
  It is the same conversation as the Chat page and the terminal. Drag its edge to make it wider.

### Fixed

- The Settings page works again. 0.5.5 added it, but the service did not serve it.
- A browser signed in with a token the library no longer accepts is signed out cleanly, with a note saying so, instead
  of seeing "Not allowed" on every page.
- A model server that is still loading its model is waited for, up to about a minute, instead of being refused with
  "no model answers" on the first question after a quiet spell.
- The chat page fits the window. The conversation scrolls in its own box and opens at the latest reply, with the box
  to type in under it.
- The test suite no longer touches the developer's own config file.

## 0.5.5

### New

- When a page a run needs has disappeared, it now reads the archived copy instead. If a page is gone, does not answer, or
  shows a sign-in wall in place of its text, the run fetches the copy that the Wayback Machine or archive.today saved and cites
  that copy along with the date it was saved. There is nothing to set up.
- Runs can also use the web archives directly. They can read a page as it looked on a particular date, follow how a page
  changed over the years, list the pages the archives still hold for a website that no longer exists, and search the Internet
  Archive's scanned books, television news and films. For Wikipedia, a run can read an article's earlier versions, which helps
  when the question is about what was known at the time.
- Runs can search digitised historical newspapers in the United States, France, the Netherlands and New Zealand by their full
  text. Australia's Trove works too once you add a key.
- For Japanese research, runs can search the full text of the National Diet Library's digitised books whose copyright has
  expired, and pull out the passages around the words they are looking for. Because that text was read by a machine from scans,
  the report says so wherever it quotes it.
- Code that has disappeared from the web can still be found, through Software Heritage's archive of repositories and Debian's
  archive of every version of its packages.
- Besides YouTube, runs now search Niconico, Nebula, PeerTube, Odysee, Dailymotion and the Internet Archive's films.
- Podcasts are now a source. A run can find shows and episodes, read what was said in an episode along with the time it was
  said, and find the episodes a particular person appeared on. If the show publishes a transcript, the run uses it; if not, the
  library transcribes the audio itself. When a question is about a podcast, an episode or a host, the run goes to the episodes
  themselves before it goes to articles about the person, and every claim about what was said is cited by episode and time.
- You can follow a show with `researchzosho podcast follow <feed>`. New episodes then arrive on the arrival table and are
  transcribed overnight, so the whole show gradually becomes searchable.
- The Podcast Index can be kept on your machine. `researchzosho podcast index download` fetches the directory's weekly file,
  about 1.8 GB, and runs can then search and browse its 4.7 million shows by word, category and language without touching the
  API. A free Podcast Index key of your own adds search by person; the guide explains how to get one.
- All settings are now in one place. `researchzosho settings`, the Settings page of the web app, and the chat can each show and
  change every setting the library has, and a key is only ever shown as set or not set. Transcription can also run on another
  machine, for instance one with a GPU, by pointing `RESEARCHZOSHO_WHISPER` at it.

## 0.5.4

### New

- Reports fix their own flagged sentences. After the checks, the writer gets back each sentence that was marked, with
  the reason and the sources, and rewrites it. A rewrite goes in only if it passes the same check; the rest stay
  marked. "Revision after the checks" under the text lists what changed.
- A number that no source from the run contains is marked right after its sentence, like an unsupported citation.
  Plain numbers of four digits or more count too, except years.
- `library_get` with `format: "claims"` returns a report's claims as records: text, source, confidence, state, and
  what the checks made of each.
- A research run filed by a program starts without waiting. The reading of the question before filing takes at most
  45 seconds; if the model is too busy, the question is filed anyway and read just before the run starts. A question
  that then reads as being about self-harm is held: `researchzosho jobs <J-id> --yes` starts it, `--no` drops it, and a
  program answers with `library_job` and `op: "allow"` or `"decline"` after asking the person.
- The same question sent again by a program while the first run is still going returns that run, marked
  `already_filed: true`. An `idempotency_key` marks a request as the same whatever its words.
- New options on a run: `title` names the report; `delta_of: "I-…"` asks what is new since an earlier report;
  `priority: true` (`--priority`) puts a full run ahead of the others waiting.
- `max_chars` on `library_ask` limits how much entry text comes back. `researchzosho export --brief` writes the answer
  alone, without the checks, the evidence and the worker notes.
- Everyone who can read the library sees every run in `jobs` and `library_job`. A program used to see only its own.

### Fixed

- Japanese and Chinese searches now reach Brave Search. The library sent language codes Brave does not accept, so those
  searches fell through to SearXNG or the built-in fallback.
- `researchzosho search status` says when the library points at a SearXNG that does not answer while one runs on this
  machine, and names the fix: `researchzosho search start`. A report also says when its searches went to the built-in
  fallback.
- A request to the llama.cpp server no longer fails or hangs when sent a few seconds after the previous reply. The server
  closes idle connections after 5 seconds and the client was reusing them for much longer. It now drops them after
  3 seconds and retries once on a new connection if the old one was dead.
- Terminal commands no longer print log lines from the model client. When the model server does not answer, the command
  says so once and names the commands to check and set it.

## 0.5.3

### New

- YouTube research. A research run can search YouTube for channels and videos, check whether a channel still posts, read what a
  video says with the time of each line, and cite the moment a claim comes from. It needs the video helper,
  `researchzosho video install` (Docker and Python 3; no YouTube account or API key).
- Channels like this one: `researchzosho youtube like <channel>` finds channels that make the same kind of videos, small ones
  included.
- YouTube from the terminal: `researchzosho youtube search|channels|uploads|video|like`.
- `researchzosho status` says whether search by meaning is working.

### Added

- Video helper: `researchzosho video install|start|stop|status|test`. Reads YouTube without an API key, with yt-dlp, through a
  Cloudflare WARP tunnel (gluetun, a WireGuard device registered at install, no account) and a proof-of-origin token provider, both
  containers that restart with the machine. wgcf and Deno (MIT) are downloaded into the library's state folder; yt-dlp runs in its
  own Python environment. One request every 12 seconds, held across processes through a locked file in the helper's folder. The
  helper refuses to run without the tunnel and reports YouTube's refusals in words. This is against YouTube's terms of service and
  breaks when YouTube changes its pages. Only text and data are kept, never media.
- Research tools, available when the helper is installed: `video_search` (videos or channels, with pages), `channel_uploads`
  (latest uploads with dates, from the channel's feed), `video_details` (details, chapters, caption languages and, on request, the
  transcript as timed lines in windows — from the captions, else from the library's own transcription with faster-whisper in a
  third container; the audio is deleted afterwards), and `channels_like` (below). Subscriber and view counts are shown with their
  date and never used for ranking. YouTube's text is fenced.
- The `youtube` field, shaped like `software`. Rules: a channel is judged by what it makes and whether it still posts; channels are
  searched as well as videos, in the subject's languages; a claim about what is shown or said cites the moment
  (`watch?v=…&t=312s`); who is on screen comes from a name shown or said, never from a face. Relations: uploaded by, shows,
  explains, appears in, practitioner of, channel about. `--youtube` selects the field; its words also select it. Without the helper
  the field still applies: its rules then name web search instead of the video tools, the run's log says so, and `research ask`
  tells the person how to add them.
- Moment citations are checked. `video_details` stores the details and the full transcript in the raw tier under the video's
  address. A cited `&t=Ns` is checked against the transcript within 90 seconds of that moment and settles without a model call when
  the words are there. URLs in a sentence no longer count toward its numbers.
- `channels_like`, and `researchzosho youtube like <channel>`: channels that make what a given channel makes. The model writes six
  search phrasings from the channel's description and newest titles (never its name); each runs as a channel search (two pages) and
  a video search; results are ranked by how many phrasings found them, then by text similarity. Subscribers are shown, not ranked
  on. Measured on a held-out list of 21 channels of one kind, with each as the seed: top-20 recall of the other 20 averages 2.8
  (every seed finds at least one; 11 of 21 find three or more). A first version with mechanical phrasings found 0.2. About 2.5
  minutes a run.
- `researchzosho youtube search|channels|uploads|video [--transcript]|like`: the same lookups for a person at the terminal.
  `docs/YOUTUBE.md` documents the field; `researchzosho setup` mentions `video install`.

### Fixed

- The sign-in page's two commands for making a token are the ones the program takes: `researchzosho reader allow <did> write "<name>"`,
  then `researchzosho reader token <did>`. It showed `reader add <did> "<name>" write`, which did not exist. `reader add` and either
  order of name and level are now accepted. The messages under `reader` name the command as it is spelled (`researchzosho reader …`,
  not `librarian patron …`) and the usage lists every subcommand. A test runs the page's commands word for word.
- The limit on requests sent to a model server at once (its `total_slots`) now also takes hold behind llama-swap when the model was
  not loaded at the service's start. The server was asked once and "no page yet" was remembered as "says nothing" for the life of the
  process; a seven-hour research run then had about 39 requests in flight on a four-slot server. A server with no page yet is asked
  again a minute later. The log says when the limit takes hold.
- `researchzosho status` reports whether search by meaning is on (`on`, `not answering`, `off`), and the service's status carries
  the same under `search_by_meaning`. An embeddings server that is configured but not answering used to degrade every search to
  words only without any notice. Probed at most once a minute.
- The desk's "holds nothing" works for long questions. A long question shares three common words with something on any shelf, so
  the old floor (half the question's terms, capped at three) never said "holds nothing". Long entries (captured pages and their
  chunks, investigations, articles) must now also carry 0.4 of the question's idf-weighted terms; findings keep the old rule.
  Measured on the live shelf (303 of its own questions, 10 off-topic long questions): before, 108/303 found and 10/10 junk
  answered; after, 123/303 and 0/10. Settings: `RESEARCHZOSHO_DESK_COVER` (0 disables), `RESEARCHZOSHO_DESK_COVER_KINDS`.
  `researchzosho bench` prints the junk arm beside the recall.
- A push's "open threads" list contains only threads that share two or more words with the question (one for a one- or two-word
  question), most shared first, at most 8 lines or 1,200 characters. Before, any thread containing any four-letter word of the
  question was listed; one push carried 84,748 characters of threads.

## 0.5.2

### Fixed

- MCP tool fields with a fixed set of values (`sources`, `mode`, `op`, `confidence`, `reach` and the rest, 25 in all) declare them
  as an enum in the schema; before, the values were only named in the description, and a model could write a free-text value and get
  a refusal instead of a run.
- `researchzosho service install` run again with another `--host` or `--port` wrote the new definition but left the running service
  on the old settings until reboot. Linux and Windows now restart the service onto the new settings (macOS already did). If a
  research run is in progress it asks first, since a restart restarts the run; `--yes` skips the question.
- A research run stopped before it started, or a stop sent to a run that had already ended, left an empty `.lock` file in
  `catalog/jobs/active`. The service removes lock files of jobs that are no longer active, including ones left by earlier versions.

## 0.5.1

This release fixes removing a report, which could delete claims you had added yourself, and filing under subjects, which asked the model about every claim in the library after each run. It adds `model use` to switch models while the service runs, `service restart`, a way to start a subject list, gives the help for a question about harming oneself in the person's language, keeps family claims out of subjects, and keeps what the library searched for and a check it makes of the model server out of your terminal and its log.

### Added

- `researchzosho model use <address> [<model>]` switches the library to another model server while it runs. It checks that the server answers and the model replies before it changes anything, and the service takes the new model for its next research run and its next question, with no restart. A run going at that moment finishes on the model it started with.
- `researchzosho service restart` restarts the service on Linux, macOS and Windows. When a research run is going it says so and asks first, because a restart starts that run over; `--yes` skips the question.
- A program can send the person's language and country with a question, as `locale` (`es-MX`, `ja-JP`). When the question reads as a person asking about harming themselves, where to find help then comes in English, Spanish or Japanese, with that country's services first, and also as data the program can show its own way: the `confirm` error carries `language` and `helplines`, each service with its countries, name, how to reach it, hours, whether it is free, and its page. The help now also lists Spain (024) and Argentina (Centro de Asistencia al Suicida), and says that 988 in the United States answers in Spanish.
- `researchzosho catalog seed` starts a subject list from the claims themselves. It asks which subjects fit each claim once, adds the subjects two or more claims were given (`--min N` for more), then files the claims under them.

### Changed

- Family claims are no longer filed under subjects. They are organised by person and relation, so the model is not asked about them.

### Fixed

- After every research run, and again every night, the library asked the model which subjects fit every claim that had none, one question each. With an empty subject list that was every claim in the library, about an hour each time, and nothing was filed, because the model can only propose a subject the list does not have. Now a run files only its own claims, the nightly housekeeping takes the rest 200 at a time, and a claim that came back with proposals only is not asked about again until the claim or the subject list changes.
- Removing a report also deleted claims that were in the library before the run and that the run had only confirmed, such as a claim you added yourself or one read in from a file, because the report lists every claim it confirmed. Now only claims a run made go with its report, and only when no other report cites them. The preview names the claims that stay because they were in the library before the run.
- The service log recorded the text of a web search whenever the library steered a research run away from repeating itself. It now notes only that the search was steered.
- The first time a command used the model, the library asked the model server how many requests it takes at once, and printed what it found in your terminal: "the model server … serves 4 requests at once", or, while a proxy was still starting its model, a warning that the server "gave no answer within 2 seconds, so the request was given up". Neither was about your request, which went ahead as usual. Both now stay out of the terminal.

## 0.5.0

This release adds family history: you give the library what your family already knows, and it builds a tree, checks it, and searches newspapers, archives and scanned books for each person. It also finds software projects on GitHub and the package indexes, leaves some kinds of material out of research by default, and can use the models in your own AWS account.

### Added

**Family history**

`docs/FAMILY_HISTORY.md` walks through all of this, step by step. You do not need a family-tree file to start.

- Genealogy mode. Ask for it with `research ask "…" --genealogy`, the box "Family history (genealogy mode)" on the Research page, or a yes in the chat. The run ties a record to a person only when more than the name agrees, keeps names and dates as the source wrote them, and writes down the searches that found nothing. At a terminal or in the chat, a question that looks like family history is asked "Use genealogy mode for this question? (y/N)". Enter sends it as ordinary research.
- A family run searches record collections by name: US newspapers, the Internet Archive's scanned books, the National Diet Library, Japan Search, Gallica, Delpher, Wikidata, WikiTree and others. With a free key it also searches Europeana, CiNii Research, the European Patent Office and Google Patents. It searches Geni once you sign in with `researchzosho records login geni`. `researchzosho records` lists them, `records test <source> <name>` tries one, and `records key` saves a key. A collection of your own goes in `~/.researchzosho/record-sources.json`.
- `researchzosho genealogy read <folder>` reads what your family has: notes, lists of web addresses, a tree file, pictures of documents and books. It reads the notes first, because they say who is who, and reads a book only where it names the family. Each relation becomes a draft claim that keeps the sentence it came from. A file is read once, so you can add to the folder and give the same command again. `genealogy read` also takes one file or a web page, and `genealogy tell "<what you know>"` takes what you type.
- Your notes say who wrote a book ("Kimie Hale - my father's cousin - wrote community.pdf", "community.pdf is Kimie Hale's memoir") and who translated it, and "I" in the book is its writer. When nothing says who wrote a book, the library asks its first pages once. A web page is the source of what it says, and no person in its facts is the page itself. A parent and a child are filed the way the text's own words say it, whatever way round the model read them.
- Words that speak of somebody else give nobody a parent or a name: a parent word owned by or naming a third person, a likeness ("like a father"), a step to no relative ("my mother's friend") or a party the words never write files no parent; two names under 妻： file no brother and sister; a name in a sentence about somebody else, or another spelling that is another person of the text, is not the person's. In the family's view, a parent and a sibling claim between the same two from one source are set aside as "the source is read two ways", and a parent claim between two people written as husband and wife is set aside: one of the two is wrong, and the summary says so under Not settled. A changed note beside a link replaces the facts the old note gave.
- A parent claim whose own words say adoptive, a step-parent, a parent-in-law, a godparent or a foster parent is read as that relation in the family's view, and the person's page says so. A book's index line "Hale, Ann (mother)" files that person as the writer's mother when the writer is known.
- Relation words count as whole words with their modifiers: "my mother's grandfather" files no parent (it is filed as "relative of", with its words); a stepfather, a father-in-law, a godfather, an adoptive or a foster parent file their own relations, never a birth parent; "her father's younger brother" files no brother of a third person.
- A name the words give to a relative ("her husband Tom Hart", 妻ハル) is not kept as a name of the person; the relation is filed instead where the words say whose relative it is. A read keeps every date a source gives, even one an older claim contradicts: the family's view weighs them.
- In the family's view, a parent claim that the birth years or its own words make the wrong way round, and a sex claim whose words are about somebody else, are set aside. They stay in your library, and `genealogy check` and the person's page say why.
- Dates stay as the source wrote them, such as "about 1850", and an era date gets its year beside it: 明治40年 (1907). Old and new character forms (髙橋 and 高橋) and the romanised spellings of a name count as one name.
- `genealogy tree <person>` draws the family into `family-tree.svg`, and the `/tree` page shows the same. Each line is a claim: green is accepted, grey is a draft and red dots are disputed. A dashed line is an adoption, and a thin dotted line rests on a clue only, such as a family account.
- `genealogy check` finds what cannot be true, such as a death before a birth or a third birth parent. It also lists names that may be one person, and a name that may be two people. It changes nothing. `genealogy tidy` joins a person who is in twice when you say yes, `genealogy split` moves claims to a second person of the same name, and `genealogy different` writes down that two people are not one.
- `genealogy life <person>` shows a life in order of date, marks the years nothing is known about, and says whether each line rests on a record, a publication or a clue. `--with <other>` puts two lives side by side. `genealogy related "<name>" "<name>"` says how two people are related. Disputing a fact counts at once: the check, the life and the research questions stop using it.
- `genealogy research` writes questions for each person from what the library knows, lists the people with the least known first, and asks whom to research now. Nothing starts by itself. `genealogy research "<name>"` researches the people you name. The living are researched too, from what public sources say of their work and public life, and their names go to search services as queries. `--skip-living` keeps to those who have died. The report opens with an answer to each question, and a Life section lists what each person did, with citations.
- Before searching for a person, the library looks the name up on the web, sorts the results into the different people who share it, and asks you which one is your relative. `genealogy who` and the Who is who page (`/who`) ask the same.
- The library keeps a research log of every search for a person, and the next run for that person is shown it. `genealogy log "<name>"` shows it, with addresses that open a search on FamilySearch, Ancestry, MyHeritage and other sites the library cannot search itself.
- Names over a life. A person can carry several names, each with how it came (at birth, by marriage, by adoption, as 婿養子, as heir) and the years it was used. A family, a house or a 家 is an entry of its own, with its heads and members. `genealogy names <person>`, `genealogy family [<family>]` and the `/person` and `/family` pages show them. A search looks for each part of a life under the name the person carried then. A title or an honorific with a name (Mr. Hart, Viscount Hart, 遠藤さん, 子爵 遠藤健二), a book index's "Hart, Tom", Jr. and the number of a hereditary name (初代) are ways of writing a name, not names of their own. A family name alone in Latin letters, with a title or without, is never kept as another name of anybody, so a source's "Hart" is not read as one person because of it, and `genealogy tidy` offers to take off one that an earlier read kept. A person filed under one word, such as a courtesy name, is headed by a full name of theirs.
- The library asks you what only the family can answer, such as whether two entries are one person or how a name changed. `genealogy who` and the Decisions page (`/decide`) ask these, and each answer says what it will do. At a terminal, `genealogy read` asks them beside the reading, without stopping it, and asks the ones still open again at the end. Who is who is asked first, and a question another would settle, such as which of two fathers is the birth father, comes after it. A word of a romanised Japanese name written alone is offered as that person, because such a name is written in either order and the library does not guess which word is the family name. `genealogy who --answered` lists your answers with the command that takes each back.
- `genealogy summary` says what your sources settle about your close family: each person under how they are related to you, nearest first, and each line with where it comes from, in words you know, such as your notes, Geni, a book's title or a Wikipedia page. After the people it lists who is easy to mix up, where your notes and a source disagree (with your answer when you gave one), and what is not settled, such as two birth dates or a grandparent no source names. `--all` adds everyone the library places in your family, and `--out` writes the summary to a file. The Family summary page (`/summary`) shows the same, each name a link to the person's page.
- `genealogy reset` takes out what was read from your folder, so you can read it in again. What you accepted, disputed or told the library stays, and a copy is saved first. `--all` also takes out what came from Geni and web pages and prints the commands that read them again. `--from` with the name of a list of web addresses takes out what the list's pages and Geni profiles gave. A reset that was stopped before it had finished is finished by the next `genealogy` command.
- Geni: `researchzosho records login geni` signs you in for a day, and `genealogy read <profile address> --steps 30` reads a person and walks on through their relatives.
- GEDCOM: `genealogy import <file.ged>` reads much more of a tree file from Geni, Ancestry, MyHeritage or a desktop program, older character sets included, and keeps two people of one name apart. `--dry` shows what it would do. `genealogy export <person>` writes every name and family back out.
- `genealogy transcript <picture>` shows what the model read in a scan, and `--accept` or `--edit` confirms or corrects it. `genealogy source <file or address>` lists every fact that rests on one source. `genealogy hold <person> <number> --until "<what it waits for>"` keeps a question out of the searches while you wait for a record you asked for. In the chat, `/family tell`, `read`, `tree` and `check` work as the commands do.
- Names from other languages are compared, joined and searched in the ways records write them in Latin letters: Japanese, Chinese, Korean, Russian, Greek, German and the Nordic languages. The rules are plain text files, and your own in `~/.researchzosho/spellings/` add to them.
- A question about a name can be answered "It was never a name of …". The name goes, the facts that gave it are disputed, and `genealogy who --reopen` gives them back.

**Finding software projects**

- A new field, `software`, for questions about projects, libraries and tools. The run searches GitHub by best match and by most recent push, so small and new projects turn up. It also searches Hugging Face, npm and crates.io. It judges a project by its last push, licence and its own README and code, and answers with a table.
- GitHub search works without a key, at 10 searches a minute. `researchzosho records key github-repos <token>` raises that to 30 and turns on code search. The token needs no scopes.
- `researchzosho survey --from <report id>` clones the first five repositories a report names and reads each one. `--top N` takes more. After a software run, "clone them" in the chat does the same, one project at a time. A run about a cloned repository can read its code and cite the file and the line.

**Content safety**

`docs/LIBRARIAN_HOWTOUSE.md` explains each check.

- Research leaves out pornography, gore, and step-by-step instructions for making weapons, explosives or illegal drugs or for running exploit code. Writing about these subjects is researched as usual. Sexual content involving a child is always left out.
- Web search asks Brave and SearXNG for moderate safe search. A list of pornography, shock and gore sites, downloaded at most once a day, takes those sites out of the results, and the library never fetches a page from them. A site you trust (`researchzosho sources trust <site>`) is never left out by the list.
- Every page a run fetches is checked by your own model before it is read or saved. The report's Left out section lists each page left out by its address.
- To let the material in for one question, answer yes when `research ask` or the chat asks, tick the box on the Research page, or add `--allow explicit` or `--allow howto`. The yes counts for that run only.
- A question that reads as you asking about harming yourself first shows where to find help: helplines for several countries and findahelpline.com. Then it asks whether to research the question. Enter or no starts nothing.
- When the model declines a task, ResearchZosho says so and does not try to get around it. A run the model declines ends as declined and files nothing. A run it declines in part has a Declined section that says what was declined.

**Amazon Bedrock**

- `researchzosho bedrock use <model>` makes a model in your own AWS account the library's model: Claude, Llama, Nova, Qwen, Mistral and the others Bedrock hosts. `bedrock models` lists what your account offers in a region, and `bedrock test <model>` tries one. `--embed` also uses a Bedrock embedding model.
- It uses your own AWS sign-in through the AWS command line and saves nothing of it. When AWS refuses, the message says what AWS answered and the usual cause. `docs/BEDROCK.md` has the steps, and the policy for whoever manages the account.

**Models**

- `researchzosho model install` sets up Qwen3.6-35B-A3B on a Linux or Windows machine with 4 GB free on the graphics card and 32 GB of RAM. It keeps most of the model in RAM, so a machine that cannot hold the 27B gets a 35B-class model instead of a 9B. `docs/MODELS.md` has the speeds.
- After an update, the library tells you in one line when a different model now suits your machine. Nothing is switched by itself. `researchzosho model switch` changes to it, and `model prune` removes model files no longer in use.
- `model install` also downloads the file that lets the model read pictures, for the models that have one. Run it again to get it.
- `researchzosho model install` first looks for a model server that another program already runs on this machine: Wyrdsekai's on port 8200, llama.cpp, vLLM, Ollama or LM Studio. When it serves one of the measured models, the library uses it and downloads nothing, so the model is in memory once for every program. `model install --own` installs the library's own model instead.
- A research run sends the model server no more requests at a time than the server takes at once, which llama.cpp reports. On a server shared with other programs, their requests are answered between the library's.

**Reports, claims and searches**

- Pictures are documents. `researchzosho add register.jpg` reads a picture when your model reads images, and `add <folder> --pictures` takes a folder's pictures. A PDF of scanned pages is read page by page.
- `accept`, `dispute` and `retire` take a claim's short code, such as `F-0012`. `dispute` then lists the other facts that rest on the same source.
- `graph merge <a> <b> --because "<why>"` keeps the reason, and `graph unmerge <a>` takes the merge back.
- A search that found nothing is kept as a dated line, apart from the claims, and the next search on that subject is shown it. `researchzosho looked` lists them, and `looked add <subject> --where <site> --what <words>` writes down a search you made by hand.
- A report lists the findings its answer did not use, in a section "Found and not in the answer above". Its page has a "Go deeper" section with a button for each question the report left open.
- `questions park <n> --why "<reason>"` keeps the reason with a parked question.
- For programs: `library_research` and the tools that file runs take `field` and `allow`, and the Java and Python clients take `field`. `library_who` answers the who-is-who questions. A step the model declined answers with the new error `declined` (JSON-RPC -32006), and a question about harming yourself with the new error `confirm` (-32007), both HTTP 422. `library_job` and `GET /v1/jobs` can show a job in the new state `offered`: a run the chat filed that waits for the person's answer to its (y/N) questions.

### Changed

- Who can see a library is decided by who may read it (`researchzosho reader`). Anyone who may read it sees everything, the living in a family too. `graph kind --private` now changes nothing and says so, and `genealogy export` writes everyone in full.
- Every field is on by default. `researchzosho profile disable <name>` turns one off. `genealogy` joins a run only when you ask for genealogy mode. `research ask --field <name>` asks for a field.
- A 0.4.6 library in which you ran `profile enable genealogy` loses the family relations that command wrote into `catalog/graph/predicates.md`, so its ordinary claims are no longer read as family relations.
- Your refused sources are left out of every page fetch, not only of search results.
- A page you add yourself is checked for sexual content involving a child before it is saved.
- A review no longer files a claim again when it has the same subject, relation and object as a claim you disputed or retired. Your decision holds.
- A relation written as a sentence is read as the relation it names: "is a fork of" is `fork-of`. A passive such as "was cited" keeps its own words.
- `graph merge` prints what it did in sentences. A script that read "merged a → b" needs the new line.
- A saved web page keeps only the page's own content, without menus and footers.

### Fixed

- The citation check called a quotation made up when it had an apostrophe, a quote mark or an ampersand in it. It now reads those characters correctly, also in pages saved before.
- Stopping a research run did nothing while it waited for the model. A stop now ends a run within seconds.
- A research run whose model server went away for a minute or two, while it restarted or loaded its model, ended the sub-questions it was working on. It now waits for the server and goes on when it answers, within the run's time limit.
- A streamed answer from the model, or a site that stopped sending, could hold a run for hours. Both now have a time limit. A run with no progress for 15 minutes shows "no progress since" in `researchzosho jobs`.
- On a model with a 16k window, the report could be cut off because the request was a few tokens too long. The request is now measured in full, and sent once more with less in it when the server refuses it.
- The Chat page opened the owner's latest conversation for anyone who could read the library. A reader now has conversations of their own.
- A config path that named a folder instead of a file ended every command in a Java error. The command now says so in one sentence and goes on without the file.
- `genealogy reset --from <file>` kept the other names that file had given a person another source also speaks of, so a name an older reading misfiled stayed after the file was read again. It now goes with the file, and comes back only if the new reading gives it.
- Two updates at once could replace each other's files, for example when CodeZaiku and another program both updated ResearchZosho. One update now runs at a time, and the other changes nothing and says so. `researchzosho update --json` and `update now --json` answer a program that keeps ResearchZosho up to date, and `update now` ends with 0 when the install is current, 75 when another update is running, 3 when it cannot update itself and 1 when it failed.
- `GET /v1/jobs/{id}` answered anyone, even when the library was closed to them. It now asks for read access, as `library_job` does. Reading a resource over MCP now checks the caller too.
- A webhook never received a change of state, such as a claim accepted. It does now. A webhook whose reader has lost access is no longer sent changes.
- `graph alias` no longer turns a person into a plain concept when no claim mentions the person yet.
- An other name that has a comma in it, such as an index entry "Hart, Tom", is kept whole. It used to be read back as two names.
- `scholar_search` says when neither Crossref nor OpenAlex answered, instead of showing an empty result.
- A note on a site cited for the first time said nothing else on the web referred to it when the search about the site had failed. It now says the search could not be made.
- `update now` works on Windows. It used to fail because the running program held its own files. A 0.4.x install on Windows cannot update itself: install 0.5.0 with the one-line installer.
- On Windows, a service installed from a terminal where Java was found only on that terminal's PATH now starts at the next logon, and when Java cannot be found the log says so. On Linux and macOS, such a service now uses the Java it was installed with when systemd or launchd finds none.

Upgrade with `researchzosho update now`.

## 0.4.6

This release fixes `researchzosho setup` choosing a model that cannot chat, and the read-only check for SQL Server.

### Fixed

- `setup`: when a model server has more than one model, setup asked "Which model?" with the first name in the server's list as the default. Servers list their models in alphabetical order, so on a server with an embedding model the default was `embed`. Pressing Enter kept it, and the library could not answer a question. Setup now says what the choice is, shows the models numbered, marks the ones that look like embedding or ranking models, and offers the model already in your settings as the default, or else the first chat model.
- `setup`: a model that does not answer the hello test is not kept while another model is left to try. Setup says why and asks again. A server with one model asks nothing, and a server that lists none asks for the model's name.
- A model server address with `/v1` on the end, such as `https://api.openai.com/v1`, now works, in setup and in the settings. Setup's own example is such an address, and requests went to `/v1/v1/…`.
- SQL Server runs a second statement with no semicolon in front of it, for example `SELECT 1 SHUTDOWN`. The read-only check allowed this, because it only refused a second statement after a semicolon. With an admin login, such a statement could stop the server, kill a session or write a backup file. The check now refuses SQL Server's statement words anywhere in a query: SHUTDOWN, KILL, BACKUP, RESTORE, DBCC, RECONFIGURE, WAITFOR, USE, SET, DECLARE, BEGIN, COMMIT and others, and the locking hints UPDLOCK, XLOCK and TABLOCKX. A column with one of those names still works when you write it as `[use]` or `"use"`. `OPENQUERY` and `OPENXML` are refused too. A login that can only read was never able to run these statements. The other database kinds need a semicolon between statements and were not affected.

## 0.4.5

This release lets the library read your databases. You add a connection, and research runs and the chat can query it, read-only. It also makes the downloads smaller.

### Added

- `researchzosho db add <name> <address>` gives the library read-only access to a database. SQLite, PostgreSQL and MySQL or MariaDB work out of the box. SQL Server, MongoDB and DuckDB are downloaded when you ask: `researchzosho db driver install <kind>`. Each download is checked against a fixed checksum. DuckDB also reads a folder of CSV, Parquet or JSON files as tables.
- `db list`, `db schema <name>`, `db query <name> "<sql>"` and `db remove <name>`. For MongoDB, `db query <name> --collection <c>` with `--filter` or `--pipeline`.
- Access is read-only in four ways. Use a database user that can only read. The connection is opened read-only. Every statement is checked: one statement, and it must start with SELECT, WITH, SHOW, EXPLAIN or DESCRIBE. Nothing is ever committed. For MongoDB, only `find` and reading pipeline stages are allowed. DuckDB's access to other files is turned off once your data is loaded.
- The address and password are kept in `~/.researchzosho/databases.json`, not in the library. The password is never shown and never sent to the model. If you leave the password out of the address, you are asked for it.
- `--hide email,customers.ssn` hides the values of those columns in every schema and every result.
- A query returns at most 500 rows, 100 by default. Each result is saved as a page, so a report can cite it and the citation check can read a claim against the rows.
- Research runs and the chat get two tools when a database exists: one for the schema, one for a query. Only the library owner's questions get them. Over MCP and HTTP it is `library_db`.
- `researchzosho survey db:<name>` reads a database's schema, saves one draft claim on what it records, and lists research questions the data could answer.
- If your model is hosted elsewhere, `db add` and `db list` warn that rows will be sent there.

### Changed

- The downloads are smaller. Each tarball keeps only the SQLite native code its platform needs. The plain tarball went from 29.5 MB to 22 MB and each platform tarball lost about 10 MB, with the two new database drivers included.

### Fixed

- Reading a Calibre `metadata.db` now works on Windows. It failed there since 0.4.1 because the file address was built in a form SQLite does not accept for a drive path such as `C:\`.
- The Runs page and `researchzosho jobs` no longer fail when a run finishes at the moment the list of running jobs is read.

## 0.4.4

This release makes the chat follow the research runs it starts, so you no longer have to ask how a run is going. It will also properly select a file referenced by the questioner. It will also update earlier library versions to the latest version.

### Added

- The chat follows every research run it starts. The terminal chat prints a line when a run moves to a new stage, for example "Reading, 3 of 8 parts done · 12 min elapsed · about 40% done". When the run is done it prints one notice with the report's id. Say "show it" to read the answer. `/runs` shows the followed runs at any time. If you close the chat, the notice is there when you resume the conversation.
- The web Chat page shows the same line for each followed run, with a progress bar, above the input box. It refreshes in place, so what you are typing stays. A finished run links to its report.
- The Runs page, each run's own page, and "Running now" on the home page show the stage in plain words, the time elapsed, and about how far along the run is. `researchzosho jobs <id>` prints the same.
- A question can name a file or a Calibre library on the machine where the library runs. The library reads it in before the run starts, because a research run cannot open files or run commands. A Calibre library or its `metadata.db` becomes a list, so the run can look up what you own. Any other document is added. Paths with spaces work. Only the library owner's questions do this.
- `researchzosho repair` fixes what an earlier version saved wrongly, such as a database or a PDF saved as unreadable text. If the original file is still on disk, it is read again and the unreadable copy is removed. The service runs this by itself once after each update.
- The percent is the larger of two numbers. One comes from the stage the run is in. The other comes from the clock: against the run's time limit when it has one, otherwise against how long research runs usually take in this library. It never reads 100 until the run is done. The terminal chat also prints the line every five minutes, so a long stage is not silent.
- The terminal chat has a line editor. The up and down arrows go through what you typed before, in this and earlier sessions. Ctrl-R searches it. Ctrl-C clears the line. Ctrl-D leaves. Run notices appear above the prompt and do not disturb what you are typing. The history is kept in the library under `catalog/chat/history`. When input is a pipe, the chat reads plain lines as before.

### Fixed

- A research run no longer fails when a citation in square brackets sits inside a parenthetical citation, as in "(Field 1866, and see [3])". That lost a finished report at the last step.
- If the citation check itself fails, the report is kept and says that its citations are unchecked. The run no longer fails.
- A research run's page reader refuses a saved page that is unreadable binary and says so, instead of reading it page by page.
- Reading a file in again replaces an older saved copy of it that is unreadable.

## 0.4.3

This release rewrites the text on the web pages and in the command line in plain words. It changes no commands and no flags.

### Changed

- The web pages and the command line use plain words. "Shelves" is now "the library", "patron" is "user", "write-up" is "report", "the housekeeping" is "nightly maintenance", "sharpen" is "refine", and the reading levels are Simple, Familiar and Original. Command names and flags did not change. The first line of `researchzosho jobs` now starts with `research runs:` instead of `jobs:`.

### Fixed

- The command line's help text showed the descriptions of `absorb` and `add <folder>` under `bridges`. They are back under their own commands.

## 0.4.2

This release adds three things. A `holdings` command that looks up whether a title is in one of your shelved lists, such as your Calibre library. Support for lists of any length, with `--match` and `--sample` to pick which items get research questions. And a `remove` command that deletes a report, its claims, or a single claim. It also fixes the reading of a Calibre `metadata.db` file and gives the beginner and familiar rewrites the same sections as the original report.

### Added

- `researchzosho remove <I-…|F-…>` deletes a report and its claims. `--report-only` deletes the report only. `--claims-only` deletes the claims only. You can also give one claim id. It prints the plan and asks first. A claim another report also cites is kept. Pages fetched from the web are kept. Each removal is written to the changes log. The browser has the same on each report and claim page. Over MCP and HTTP the tool is `library_remove`.
- `researchzosho holdings <words>` searches every shelved list, including a Calibre library. Every word must appear in an entry. The chat uses it to answer "do I own this". Research runs have it as a tool, so recommendations are checked against your shelf.
- `items` stores the whole list, however long. One call looks at, files or runs at most 200 items. `--match <text>` keeps items whose line contains the text. `--sample <n>` takes n of them at random.

### Fixed

- The beginner and familiar rewrites of a report keep the report's section headings, in order. They rewrite the text under each heading. They leave out the question, the conflicts, the sources, the checks and the references. Older cached rewrites are written again on the next request. The same applies on the pages and in `researchzosho explain`.
- A Calibre `metadata.db` is read as its books. This applies when you give the file on its own, to `items`, to `add`, or when a research run reads it. It used to be read as text and came back as fragments. Any other SQLite file is read as its tables and row counts.

## 0.4.1

This release adds the `survey` command. Give it a code repository, a paper, a web page or a GitHub issues page. It reads it, files one draft claim about what it is, and lists research questions you can pick from. It also lets `items` read a Calibre library folder, and shows the version number in the page header.

### Added

- `researchzosho items` takes a Calibre library folder. Each book is one item. Its authors, year, series and tags are the note. It reads `metadata.db` read-only. If the database cannot be read, it reads the `metadata.opf` files instead. In a CSV, a column named `title` is used without `--column`.
- `researchzosho survey <thing>` reads a code repository, a paper, a website or an issue tracker. A repository is a folder, or a git url that it clones with git. A paper is a PDF, a document file, a DOI or an arXiv page. An issue tracker is a GitHub issues page or an export file. It files one draft claim on what the thing is, what it claims and what it rests on. It prints numbered research directions. `--pick 1,3` runs those. `--do "…"` runs your own question. The kind is detected; `--kind` overrides it. The same works in the chat and as `library_survey` over MCP and HTTP. `researchzosho repo` is the same command for a repository.
- The pages show the version in the header next to the library's name, and in the footer. A service running from a source checkout shows its number with "(source tree)" instead of "dev".

## 0.4.0

This release adds the `bridges` command. It finds two subjects in your library that share a concept but that no source connects, and writes a research question about them. It also adds a nightly `concepts` step, a `distance` command, and the embeddings server to `model install`.

### Added

- `researchzosho bridges` looks for two areas of your catalog that could be connected but never have been. It finds pairs of subjects that share specific terms while no source on the shelves names both. It ranks the pairs and has the model write each top pair as a question. The questions go on the open questions as type `bridge`. `bridges accept <question>` starts the research run that tests one. `dismiss` drops it. `measure` shows how many proposals you kept. Settings per area: `--reach low|medium|high`, `--strict|--loose`, `--toward`, `--away`, `--since`, `--sources`, and how many proposals a night. The housekeeping runs one pass a night. In the chat, ask "what could connect X to something far from it".
- Bridges has two ways to find a pair. `--via terms` matches words that both areas' claims are about. `--via graph` walks the library's map from one area to the other through the concepts between them. So "fish oil lowers blood viscosity" and "Raynaud's involves blood viscosity" meet at "blood viscosity" even when the two sides use different words. Nodes with the same meaning, by embedding, count as one. The default is both. Each proposal says which way found it.
- With `--sources library,web`, bridges looks outside the library for a pair the shelves do not join. The map's closest concepts across the two areas are tried first and shown to the model. The model adds what else could bear on both. Each candidate is kept only when a search finds a source about it and about that area on both sides, from a journal, a reference work or the thing itself. The proposal carries the middle and both sources. Without `web` nothing leaves the library. A pair can be proposed again through a different middle on a later night. A middle searched for a pair is not searched again for a week. When several middles are backed, the one whose two sources read most alike is proposed first.
- `researchzosho bridges distance <area> <other>` prints how far apart two areas are: hops on the map, shared terms, paths, how many sources name both, and the closest concepts on each side with their cosine.
- The housekeeping has a `concepts` step. For each claim it asks the model what the claim rests on (temperature, viscosity, friction, a method). It adds those to the map as "mentions" edges. Triples say what a claim asserts. Concepts are where two distant areas can meet. `researchzosho concepts` runs the step now. `researchzosho triples` does the same for the triples step.
- `researchzosho model install` now sets up the embeddings server next to the model, at the same address. On Linux with an NVIDIA card it runs Text Embeddings Inference. On a Mac or Windows it runs llama.cpp with the Qwen3-Embedding-0.6B file. It never idles out, and the model never evicts it. `model status` shows it. Uninstall restores your old embed setting.
- If you installed the model server with an earlier release, the daemon adds the embeddings server the next time it starts. `researchzosho update now` restarts the daemon, so the update does this for you. Linux downloads nothing. A Mac or Windows fetches the 0.6 GB embedding file.

### Fixed

- The housekeeping scheduler no longer spins. An hour outside 0 to 23 was an error it retried without pausing. That wrote gigabytes to `catalog/crews.log` until the disk filled. Now an hour is folded into range (24 is midnight), any failure waits five minutes, and `--crew-hour` above 23 is refused.
- A claim the cataloguer cannot match to a subject is filed with the rest of its run, with a note saying so. It used to get no subject at all. A claim with no subject is in no area, so the map, a search scoped to a subject and bridges never saw it.
- The reviewer is given the write-up's own section headings and takes at least one claim from each. It used to take its claims from the first sections and skip the rest of the run's work.
- The embeddings server used to be a container that nothing owned. Stop it once and search went back to words only, with no message. Now llama-swap owns it and restarts it on the next request.

## 0.3.0

This release adds eight commands that start research from something you already have: a file or folder, a chat transcript, a list, a draft, a reading list, a file of questions, bookmarks, or meeting notes. The chat's tool descriptions are shorter, so smaller models can use it.

### Added

- You can point the library at a file, a folder or a URL from the chat: "read in /mnt/archive/papers". A mounted network drive counts as a folder. For a folder the Librarian counts first: files by type, size, what keeping the text would take, and free disk. Then it asks whether to keep the text or read the files in place.
- `--link` on `researchzosho add` reads files where they are instead of keeping their text. The entry holds the path, a hash and the size, nothing else. When the drive is not mounted, the entry says so. It reads again when the drive is back. A changed file is noticed by its hash at the next rescan, and the claims that rest on it are marked for review.
- `--survey` on `researchzosho add <folder>` prints the count and the sizes and shelves nothing.
- `library_add` is the same for programs. It takes `path` or `url`, `collection`, `mode` (`keep`, `link`, `survey`) and `register`. Paths are accepted from the terminal and the library's own pages only. A URL is accepted from any patron with write access. The route on the daemon is `/v1/add`.
- A linked file whose drive was away during an index rebuild is found by its title until the next rescan reads its text in.
- `researchzosho absorb <file|url>` and the `library_absorb` tool take a conversation you had with another assistant as a starting point. It reads ChatGPT and Claude exports, `[{role, content}]` lists and `User:`/`Assistant:` transcripts. The transcript is shelved in the collection `conversations`. Your questions join the open questions. The assistant's claims come back as a list to check. Nothing becomes a finding. `--verify` (or `verify: true`) files one research run that checks the claims against sources. In the chat, say "absorb this thread".
- `researchzosho items <file|url>` and the `library_items` tool take a list of things as a starting point: books, tools, or an inventory of line items. The list is one item per line, a markdown table or a CSV. The list is shelved in the collection `lists`. Each item is checked against the shelves. Each becomes a question through a lens: `--lens "{item}: …"`, or the default, which asks what it is, who made it and what it is for. `--as frontier` files the questions for the housekeeping. `--as runs` sends them out as research runs with a lane per item. `--as none` only shows what is held.
- Five more starting points, each a file you already have. `check` takes your own draft: its claims to check, its citations fetched, its questions filed. `reading` takes BibTeX, RIS, CSV or lines of DOIs and URLs, fetched onto the shelves as a collection. `questions file` puts a file of questions onto the open questions in order. `bookmarks` takes a browser export and puts the pages onto the shelves. `meeting` takes a transcript: decisions kept, questions raised filed, claims to check with who said them. Each has a `library_*` tool and a `/v1/*` route and works from the chat. A page that cannot be read becomes a source request.
- `--watch` on `reading` and `bookmarks` registers the list. The housekeeping then re-reads its pages each night and keeps a new copy when one changes.

### Changed

- The chat describes its tools to the model in a sentence or two each, instead of reusing the MCP server's paragraphs. It leaves out the patron field it fills in itself. The tool list the model reads on every turn went from about 7,500 tokens to about 3,900. More of the window is left for the conversation and the entries it opens. Programs on the MCP server still get the full descriptions.

### Fixed

- Array arguments in the tool schemas (`sources`, `sub_questions`, `ids`, `collections`) now say what their items are. gpt-oss's chat template in llama.cpp reads that field. When it was missing, every request failed with "Function is not a bool value". So the chat, and any MCP client that renders the schemas through that template, did not work on gpt-oss at all.
- The chat admits a made-up reference. A small model sometimes cites an entry id that no look-up returned. The reply now ends with "The reference … is not an entry I looked up; I should not have cited it". The turn counts it as unbacked in the ledger.

## 0.2.0

This release adds the chat. Run `researchzosho chat` or open the Chat page to ask the library questions, follow up, start research runs, and read what they found.

### Added

- `researchzosho chat` starts a conversation with the Librarian. Ask what the library holds. Ask follow-ups. Say "find out …" to start a research run. Ask later how it went. Go through the inbox. It only answers from what the library's tools return, and it tells you when the library has nothing.
- Every reply cites the entries it used, like `[F-0012-a]`, so you can open them. If the Librarian names a figure or a source that none of its look-ups returned, it says so under the reply and calls it a guess.
- After an answer it offers one related thing: a nearby finding, an open question, or a claim that disagrees.
- Conversations are saved under `catalog/chat/`. `researchzosho chat` continues the last one. `--new` starts fresh. `--sessions` lists them. `--resume <id>` reopens one. Inside a conversation: `/new`, `/sessions`, `/resume <id>`, `/help`, `/quit`.
- The same conversation is on the pages at `/chat`.
- It uses the model you already have, with thinking turned off so it answers in words. Set `RESEARCHZOSHO_JUDGE_DRIVE` to use a hosted model for the conversation while a local one does the reading.

### Fixed

- HTTP clients are shared instead of built per call. Each client owns a thread or two. A client per drive probe, per chat turn on the page and per model-server check leaked threads until a small machine ran out of them.
- The model server's context window was wrong behind llama-swap, which is what `model install` sets up. The proxy answers `/props` with "no model id" because that request does not name a model. So we assumed a window of 8192 and cleared context four times too early. We now read the window from `/upstream/<model>/props`. `RESEARCHZOSHO_CTX` still overrides it if you need to.

## 0.1.11

### Fixed

- Setup's "say hello" check works with reasoning models. It used to give the model only 12 tokens to reply. A model that thinks before it answers used them all on thinking and sent back an empty reply. Setup then told you the address was wrong. Now the check allows 400 tokens. A reply that thought but ran out of room counts as a hello. If a server really does answer with nothing, setup says the address is fine and points you at the model name instead.

## 0.1.10

### Fixed

- The nightly "enrich" step no longer runs forever. It writes a short retrieval note for every chunk of every saved page. It had no limit, so on a large library it could keep the model busy all morning. It now does at most 20 files a night (`RESEARCHZOSHO_ENRICH_PER_NIGHT`) and continues the next night. Stopping a housekeeping job with `researchzosho research stop <J-…>` now stops it at the next chunk.

## 0.1.9

This release is about the cite-check and the instruments around it. Until now the checker could only tie a citation to a reference when the writer cited a URL. On a typical write-up it read about a fifth of the citations and skipped the rest. The writer now cites by number, and the checker reads nearly everything. Every run leaves a ledger row and a trace, so the effect of a change can be measured.

### Added

- `researchzosho jobs [<J-…>]` lists every run: queued and running first, then the most recently finished. With a job id it prints that run's state, progress, any wait it is in, and the investigation its write-up went to. Since 0.1.2 the CLI has printed "researchzosho jobs J-… shows how it goes" after every `research ask`, and the guide documented the same verb. The verb did not exist until now.
- `researchzosho stats [<n>]` prints the run ledger. When a research run is filed, one row is appended to `catalog/runs.jsonl`: turns used, rounds, whether the critic was satisfied on the first pass, whether a ceiling cut the run short, the cite-check counts, sources noted, fetches (total and distinct), token usage and wall time. `stats` shows the last rows and the totals over them.
- Every run now writes a trace to `catalog/traces/<job>.jsonl`, one JSON line per model call. Each line has the exact request messages, the tools offered, the shape of the reply, the server's reported token usage and the latency. The runner's own events are there too, such as a compaction: what was fitted to the context window and how much was cut. The newest fifty traces are kept. `RESEARCHZOSHO_TRACE=off` disables it.
- Every write-up ends with a "Checks" section when there is anything to report. It lists numbers with a unit, licence names and CVE identifiers that appear in the answer but in none of the run's notes or cited sources. It lists quotations of five or more words that appear in no captured source. It lists any cited paper that Crossref lists as retracted, with the retraction notice. Nothing in the prose is rewritten. Read the section before the prose.
- `docs/MODELS.md` and researchzosho.org/models carry the measured model list by VRAM, the models that were measured and are not recommended, what a model server needs to provide, and how to point the library at a hosted API. The `models` verb now says VRAM rather than "card memory".

### Changed

- The writer is given the reference list before it starts, numbered as the references will be printed. It is asked to cite by number (`[3]`, or `[3][7]` for several) directly after the clause a source supports. The cite-check resolves bracketed numbers anywhere in a sentence. It also resolves an arXiv identifier or a DOI inside a parenthetical to the reference that carries it.
- The cite-check runs a mechanical pass before it asks the model. A clause whose numbers all appear in the cited source, or that shares an eight-word run with it, is accepted without a model call. Before a clause is marked "not supported", the judge reads the source a second time and has to quote the passage that supports the clause. The quote is checked verbatim against the source. A clause the source turns out to hold is not marked. A "not supported" verdict on a clause whose numbers and words are in the source is set aside and counted as a false negative. All of these counts appear in the ledger.
- The critic is given computed coverage figures before it reads the evidence: notes and distinct sources per sub-question, and distinct sources and hosts overall. A sub-question that produced no source at all is sent round again without asking the model. The critic's default is now "sufficient" unless a gap is specific, critical to the question and reachable with one further search. Gaps come back typed (critical, contextual, detail, extension) and marked central or not. They are researched in that order.
- If the question asks for a particular form of answer (a table, a language, a length, an ordering, a comparison), that request is separated from the question at intake and passed to the writer. The writer is also told to write to the question and nothing beside it.
- A page fetched by one reader is served to any other reader in the same run from the library's captured copy. It is not fetched again. The ledger counts these.
- Independence counting changed in three ways. First, a source that cites another is no longer treated as a copy of it. That rule was applied through union-find and so chained, and a survey that linked twenty papers turned them all into "the same text as [1]". Copies of one text still count once. A source that cites another is annotated "(cites [n]; not an independent voice for what it says)" and does not add to the count. Second, two spellings of one address are now one locator. Third, two texts with the same opening paragraphs, such as a wire story under two headlines, are one source, but only when their bodies also overlap. Pages that only share a site's navigation are not merged. The review's one-source rule and the `independent_sources` field count in the same way.
- A reference that a worker fetched but never noted or cited is annotated as such in the reference list.
- When an older tool observation is cleared from a worker's context to make room, the placeholder names the call it answered. Observations are cleared whole, not truncated.
- An arXiv identifier now stamps its posting month on notes and references (`2606.09498` is June 2026). The writer is told how to date arXiv papers from the id.
- Progress for a run with no turn ceiling says so instead of showing a ceiling of zero. It shows the time left when a minute ceiling is set.

### Fixed

- The "[cites a source that was not read this run]" mark is applied only to a URL the writer introduced itself, one that no worker noted or fetched. A noted source with no capture on disk is skipped, not marked.
- The reference list, and lines of the form `[1] url | [2] url`, are no longer treated as citing sentences.
- A parenthetical made of an acronym and a year, such as "(SIGIR 2025)", no longer maps to a reference. It names a venue, not a work.
- In the Checks section: text between two scare-quoted words is not treated as a quotation. A numeric range shares its unit across both ends and for every unit ("30–120 seconds" states both numbers). A licence name must be supported by a note that names the same product. The numbers, licence and CVE checks compare a sentence against the notes and the sources that sentence cites, not against the full text of every source in the run.

### Measured

The same five research questions were run on a local Qwen3.8-27B before and after. Cited sentences the check could read went from 52 across the five write-ups to 456. Of those 456, 338 were supported by their source (230 of them settled mechanically, 18 by the second read), 55 were not and are marked, and 63 could not be decided from the excerpt. 81 of 387 page fetches were served from a copy already in the run. Before the independence change, one write-up marked 32 of its 38 references as the same text. The worst case afterwards is 13, on a write-up whose references are mostly GitHub pages.

## 0.1.8

Fixed
- The drive probe named no model. A drive behind a router that routes by model name (llama-swap, as `model install` sets it up; Ollama) answered 404 to the probe and read as "does not answer". Research runs sat queued as "waiting for the model" forever, the nightly crews never ran, and `library_research` refused with "No model drive answers". Every real call names the model, so it would have worked. The probe now names the configured model. When none is set it uses `local-model`, the alias the install writes. Seen on a real node on 2026-09-12. The fix means 0.1.7's own model install is usable by its own runs.
- A drive that accepts the connection but has not finished loading its model now reads as starting on the boot line, not as absent. That covers a 503, or a body that outlasts the probe's 20 seconds on a cold start.
- The MCP server introduced itself as 0.1.2 whatever the release. It now says the release's version.
- `researchzosho model check` (which the release build runs) read a rate-limited host (HTTP 429) as a missing file. It now asks again, twice, twenty seconds apart. Then it reports the row as not checked rather than gone.

## 0.1.7

Added
- `researchzosho model install` serves the model on this machine, on demand, on Linux, macOS and Windows. It picks the measured model for the machine's memory and downloads it once. It puts llama.cpp behind a small proxy (llama-swap) as a service that starts with your session on port 8211, and sets the drive to it. The model comes up when a run needs it and goes away after 20 idle minutes, so the memory is free in between and nothing has to be up all the time. On Linux the server is llama.cpp's CUDA container (Docker with the NVIDIA runtime). On macOS it is the Metal build, sized by unified memory, as a launchd agent. On Windows it is the Vulkan build, which runs on any card, as a logon task. Every download is checked against a recorded sha256 (the model files as Hugging Face lists them, the proxy's published checksums, the pinned llama.cpp build) and refused on a mismatch. `researchzosho model check` reads every row and pinned build, and the release build runs it. Uninstall refuses while the other product's settings still point at the proxy (`--force` overrides). Setup offers it when it finds no model server. `model status`, `model stop` and `model uninstall` go with it. `--share` lets other machines use this one. A proxy already on 8211 is used without change.
- A run whose model server is not answering says so: "waiting for the model" on its record, in `library_job`, and on the Runs page, with the address and the retry cadence. A model server that sleeps between uses (llama-swap, Ollama) reads as starting, not stuck.
- The guide has a section on letting the model server sleep. The library never needed it up all the time. A proxy on the GPU machine that starts the server on demand and stops it when idle keeps the card free in between. Every program points at the proxy, so moving the model to another machine is one address change.

## 0.1.6

Fixed
- On a long run the write-up's author saw only the first sub-investigations' notes. The evidence was cut from the tail to fit the model's context. On a five-lane run through a 32k slot, the fourth and fifth reports never reached the writer, and the answer called those lanes untested while they held 17 sources. Now every report keeps its head and shares the room. The writer sees a coverage line per sub-investigation first. A sentence that claims nothing was found on a lane that noted three or more sources is listed in a "Coverage check" section of the write-up and on the log.
- A second round of research got no reading time. The first round could run to the deadline's edge, and the critic's questions were then searched once and never fetched. With a deadline, the first round now stops at three fifths of the time. A second round is refused, and its questions recorded as open, when fewer than four minutes a worker remain. Each second-round worker starts by fetching the pages the first round named and could not read.
- The cite-check read a whole sentence against the source its last citation named. A sentence of the shape "(a) … (source); (b) no evidence was found …; (c) …" was marked unsupported for claims it never attributed to that source. It now reads the clause a citation closes, and marks that clause after its citation. Sentence boundaries no longer break on the dots inside a cited URL or after "et al.".
- Setup minted a new identity for a program every time it ran. A library set up three times listed three "(Claude Code)" writers for one person. The identity is now one per machine, person and program, and setup rewrites the same line.
- A PDF the built-in reader garbled is read with poppler's `pdftotext` when the machine has it (`apt install poppler-utils`, `brew install poppler`). The built-in reader stays the fallback. `RESEARCHZOSHO_PDFTOTEXT=off` keeps to the built-in one.

Added
- `library_get` takes `section`, `offset` and `max_chars`. `section` is a heading, or `answer` for the write-up without the harness's own sections, or `workers`, `references` or `evidence`. Every entry reports `chars`. So a program can read a 150,000-character investigation a section at a time instead of as one blob. An investigation now also carries `sections[]` (heading and size), `sources[]` as rows (number, locator, title or edition, published date, whether its text is on the shelves, the language of the notes taken from it, which reference it duplicates), `claims[]` (its findings with their bodies) and `open_questions[]`.
- A running job's record and the Runs page carry `progress`: the phase (planning, workers, critic, synthesis, cite-check, filing), the round, workers finished of the round, and turns used of the ceiling. A client knows when to poll again.
- `npx -y @wyrdsekai/researchzosho-mcp` starts the MCP server from any client that runs npm packages. The launcher finds an installed ResearchZosho, or fetches the release of the same version, checks it against the release's checksums and unpacks it under `~/.researchzosho/launcher`. `researchzosho mcp` on a machine with no library makes one instead of refusing. The library is listed in the MCP Registry as `io.github.Wyrdsekai/researchzosho`.
- Builds with their own Java runtime, one per platform (Linux and macOS on x64 and arm64, Windows x64): `researchzosho-<version>-<platform>.tar.gz`, about 60 MB, nothing to install first. The install one-liners take one when the machine has no Java 21 (`RESEARCHZOSHO_RUNTIME=1` asks for it). The npm launcher does the same. `update now` on such an install stays on its own kind.
- A container image, `ghcr.io/wyrdsekai/researchzosho:<version>`, with the library and the settings on volumes and the pages on 4649. `docker-compose.yml` runs it beside an embedder. Its `mcp` argument is the same server over stdio.
- `researchzosho models` prints the measured model choice for this machine's card (24 GB and up, 16, 8, 4, 2), with the command that serves it. `--all` prints every row. Setup prints the row for the card when it finds no model server.

Changed
- The pages say what they are: ResearchZosho in the header and the title, then the library's name.

Note
- A library set up before 0.1.5 has `default: read` in `catalog/patrons.md`. The setup of the day wrote it; nobody chose it. A program without a token could read but not file runs. `researchzosho reader default write` opens it, as a fresh library is.

## 0.1.5

Changed
- Programs are open as shipped, like the pages. A caller not on the access list can read, ask, file runs and submit claims. Before, an unlisted program could only read, so a Claude Code registered by hand was refused when it filed a run. `researchzosho reader default read` or `deny` restricts. `reader allow <did> write <name>` lets a named program through.

Added
- The library has a name of its own. Setup asks for it. `researchzosho name <a name>` changes it. It is the `name:` line of `catalog/library.md`. The pages and `library_name` show it. Until set, the folder's name is used, as before.

Fixed
- The Runs page and the home page said "Nothing is running" while a run filed by a program (Claude Code, the chat) was going. The browser saw only runs filed from the browser. It sees every run now.
- With `web signin on`, a browser that had not signed in could still send questions when the default level allowed writing. It now reads at most until it signs in.

## 0.1.4

Fixed
- `researchzosho update now` failed with "HTTP 302". A GitHub release asset is served through a redirect, and the downloader did not follow it. The update check was unaffected. On 0.1.2 and 0.1.3, update with the install one-liner instead.

## 0.1.3

Fixed
- A worker's "Sources:" line followed by prose no longer turns every later sentence with a year into a reference row. 36 of one write-up's 90 references were junk.
- The claim extraction fits the record to the drive's context window with room for the reply. On an 8k-token slot the prompt used to fill all but a few dozen tokens, and the extraction came back empty.
- A claim extraction cut off mid-reply keeps its whole candidates instead of yielding nothing. When the reply cannot be read at all, the review logs the reason and the reply's first words (`review` lines in `catalog/crews.log`; the settle line counts them).

## 0.1.2

Added
- Web: an Inbox page. Select claims with checkboxes, then Accept, Retire, or Dispute (with a reason).
- Web: the Open questions page. Select questions with checkboxes, then send them as research runs or drop them. Change a kept search's interval in place.
- CLI: `researchzosho tonight` prints what the next housekeeping run will do. The Runs page shows the same.
- CLI: `shelf remove <name>`, `shelf every <name> <days>`, `questions list|add|drop`.
- MCP/HTTP: `library_serials` (list, add, every, remove). `library_frontier` gets `op=drop`.
- Vault: a `Housekeeping.md` note listing kept searches and open questions, with the paths of the two source files.
- `library_status` returns `version`. `researchzosho status` and the page footer report when a newer release exists.
- Open questions are a queue with types (report, asked, person, dispute, check), order, and a parked state. CLI: `questions next|later|park|unpark`, `questions budget <n>`, `questions tonight <n>`. Web: filter by type and by queued or parked; Run next, Later, Park, Drop on selected. MCP/HTTP: `library_frontier` ops next, later, park, unpark; list returns type, parked, position, tonight.
- The explorer bundles related open questions (same report, or overlapping terms) into one run, up to 8 per run. The per-night count is read at run time. `explorer.tonight` overrides it for one night. `RESEARCHZOSHO_EXPLORER_TYPES` selects the types it takes; `check` is never taken. `RESEARCHZOSHO_EXPLORER_MINUTES` caps a run.
- `researchzosho update [now | auto on|off]` installs the latest release in place (checksum-verified) and restarts the service. `RESEARCHZOSHO_UPDATE=auto` lets the service do it after the housekeeping when idle.
- Open questions can be filtered eight ways on the page, the CLI (`questions list --report|--fate|--who|--subject|--language|--grep|--by-report|--hints`), and `library_frontier` (`report`, `fate`, `who`, `subject`, `language`, `q`, `show`, `hints`). The filters are: the report that left them (grouped, one checkbox per group), what became of that report, the perspective asked from, subject, language, words, questions that read alike (folded), and claims that may already answer them. The list returns `report`, `report_title`, `report_fate`, `perspective`, `subjects`, `language`, `similar`, `answered`.
- `researchzosho questions tidy` and `library_frontier op=tidy` remove duplicate question lines. The page offers the same when it finds any.
- `researchzosho embed start|stop|status|test` runs an embeddings server through Docker (Text Embeddings Inference, Qwen3-Embedding-0.6B). It uses the GPU image for the machine's NVIDIA card. `--cpu` uses the CPU image, which is slow. With it, search works by meaning. Setup offers it when Docker and an NVIDIA card are present and the model server does not embed.
- `researchzosho refresh` re-indexes what changed or was removed on disk in seconds. `rebuild` says that it re-embeds everything. The nightly refresh now drops entries whose files were removed.
- The inbox can be filtered nine ways on the page, the CLI (`inbox --report|--subject|--kind|--tier|--confidence|--writer|--state|--language|--grep|--by-report`), and over MCP/HTTP. The filters are: the report the claim came from (grouped, one checkbox per group), why it waits, kind, source tier, confidence, writer, subject, language, words.
- MCP/HTTP: `library_inbox` (list with the filters; accept, dispute with `why`, retire by `ids`, `id`, or `report`). Before this, a program could not accept, dispute, or retire a claim.
- CLI: `accept --report I-…` and `retire --report I-…` decide every waiting claim of one report.
- The Open questions page links each report's group to its claims in the Inbox. The Inbox links each report's group to its open questions.
- A kept search can be parked: it is kept and shown, but never run until unparked. "Park" and "Back in the rotation" on the page, `shelf park|unpark <name>`, `library_serials` ops park and unpark, `| parked` on the line in `catalog/shelves.md`.
- Runs page: "Pause the runner" and "Resume" (the pause the command line already had), and "Stop" beside each queued or running run. `researchzosho research stop <J-…>`; `library_job` ops stop, pause, resume. A stopped run's state is `stopped`, not `failed`. A running run ends at its next turn. A stop during the after-steps (review, subjects, triples, retractions, summaries) ends them at the next step, and the nightly housekeeping does the rest.

Changed
- The questions a report leaves open are filed parked. Nothing runs on them until a person unparks them. `RESEARCHZOSHO_REPORT_QUESTIONS=queued` restores the old behaviour.

Fixed
- `researchzosho service install` finds the launcher beside its own program. It works from a shell whose PATH does not have it yet (a fresh macOS install).
- A report's open questions were filed twice (once by the run, once by the review), so the list showed each of them two times.
- Open questions that had been explored or dropped were still listed as open (on the Open questions page and in `library_ask` open threads).
- Search result lines use `:` instead of `—`. The Windows console could not print the dash.

## 0.1.1

Added
- Setup asks for a web search backend: a Brave Search API key first, then SearXNG (existing, or started with Docker), else the built-in fallback.
- CLI: `researchzosho search status|start|stop|test|papers`. `search start` runs SearXNG in Docker with a settings file that enables JSON output and a tested engine set.
- Built-in fallback search: Wikipedia plus Crossref and OpenAlex. No key or install needed. `RESEARCHZOSHO_FALLBACK_SEARCH=off` disables it.
- `scholar_search` tool in every research run (Crossref and OpenAlex, results by DOI).
- Reports get a "Web search" section when the fallback was used or no backend answered.

Changed
- Guide renamed from `LIBRARIAN_DRIVING.md` to `LIBRARIAN_HOWTOUSE.md`.

## 0.1.0

First release.

- Research runs: question in, report out, with an evidence table and a source list. Multi-language sources.
- Source checks: cited sentences checked against sources; single-source claims stay drafts; retracted papers flagged; ban or trust sites.
- Review: accept, dispute, or retire claims. `researchzosho ask` shows what the library holds.
- Add your own documents (PDF, web page, folder).
- Map of people, places, works, and subjects.
- Explain: rewrite an entry at beginner, familiar, or as-written level from library content only.
- Web pages: search, ask, read, map, send a question, download reports as Markdown or PDF. Sign-in off by default.
- Vault export for Obsidian or SoloMD.
- Nightly housekeeping: kept searches, open questions, re-checks, preprint and retraction checks, backup.
- MCP (stdio and HTTP), HTTP API, Python client (PyPI `researchzosho`), Java client (Maven `org.researchzosho:client`). Setup connects Claude Code, Codex, and Gemini CLI.
