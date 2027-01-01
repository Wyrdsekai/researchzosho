package org.researchzosho.librarian;

import org.researchzosho.files.Conversion;
import org.researchzosho.files.KeyFile;
import org.researchzosho.files.Layer;
import org.researchzosho.files.KeyProblem;
import org.researchzosho.files.Keys;
import org.researchzosho.files.LibraryKey;
import org.researchzosho.files.RootRecord;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.Matcher;
import java.time.LocalDate;

import org.researchzosho.drive.OpenRouterProviders;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.drive.Judge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.StreamSupport;
import org.researchzosho.Config;
import org.researchzosho.Version;
import org.researchzosho.mcp.McpServer;
import org.researchzosho.records.RecordSources;
import org.researchzosho.records.RecordSource;
import org.researchzosho.tools.ForumSearchTool;
import org.researchzosho.tools.Forums;
import org.researchzosho.tools.PodcastIndexLocal;
import org.researchzosho.tools.Podcasts;
import org.researchzosho.tools.PodcastSearchTool;
import org.researchzosho.tools.DocText;
import org.researchzosho.tools.ContentPolicy;
import org.researchzosho.tools.Fetch;
import org.researchzosho.tools.PageCheck;
import org.researchzosho.tools.ScholarSearch;
import org.researchzosho.tools.VideoSearchTool;
import org.researchzosho.tools.ChannelUploadsTool;
import org.researchzosho.tools.VideoDetailsTool;
import org.researchzosho.tools.ChannelsLikeTool;
import org.researchzosho.tools.Firecrawl;
import org.researchzosho.tools.SearchTally;
import org.researchzosho.tools.WebSearchTool;
import org.researchzosho.tools.WebFetchTool;
import org.researchzosho.tools.ExaSearchTool;
import org.researchzosho.tools.TavilySearchTool;
import org.researchzosho.tools.CustomSearchTool;
import org.researchzosho.drive.Declined;
/**
 * {@code researchzosho <verb>} — the Librarian's own command surface, in its own class:
 * the bounded-module seam a separate repo would cut along.
 */
public final class LibrarianCli {

    private LibrarianCli() { }

    static final String USAGE = usage();

    /**
     * The help, with what the fields add written in from the fields themselves ({@link Profile#example}): the core's text names none of
     * them.
     */
    private static String usage() {
        List<String> all = new ArrayList<>(), modules = new ArrayList<>();
        String example = "";
        for (Profile p : Profiles.all()) {
            all.add(p.name());
            if (p.joinsOnlyWhenAsked()) modules.add(p.name());
            if (example.isEmpty() && !p.example().isBlank()) example = p.example();
        }
        StringBuilder flags = new StringBuilder(), said = new StringBuilder();
        for (String m : modules) { flags.append("--").append(m).append(" | "); said.append(" --").append(m).append(" researches it in ").append(m).append(" mode."); }
        return USAGE_TEXT.replace("{FIELD_FLAGS}", flags.toString()).replace("{FIELD_MODES}", said.toString())
                .replace("{FIELDS}", String.join(", ", all) + ". All on until you disable one" + (modules.isEmpty() ? "" : "; " + String.join(", ", modules) + (modules.size() == 1 ? " acts" : " act") + " only when you ask for it"))
                .replace("{PROFILE_EXAMPLE}", example.isEmpty() ? "" : ", e.g. `" + example + "`");
    }

    private static final String USAGE_TEXT = """
            usage: researchzosho <verb>   (zosho <verb> · codezaiku librarian <verb> are the same command)
              setup [--yes]                set up the library: its folder, the model, the service, Claude Code, a first document
              version                      the installed version
              init                         create the library. Research runs can then save their results here
              status                       counts, drafts, stale reviews, problems; whether the library is encrypted, and where its keys are
              name [<name…>]               show or set the library's name (the folder's name until you set one)
              refresh                      re-index the files that changed or were removed (takes seconds)
              repair                       fix what an earlier version saved wrongly, such as a database or PDF saved as unreadable text. The service does this by itself once after each update
              rebuild                      rebuild the whole search index and INDEX.md from the files (slow: every entry is read again)
              ask <question…>              what the library holds on a question, with sources
              search <words…> [--reports|--claims|--pages]   search the shelves: the reports that match first, then the claims and the saved pages, each hit with its id, title and the passage that matched; --reports, --claims or --pages keeps to one kind (get opens one)
              reports [words…] [--since <day>] [--before <day>] [--subject <slug>]   every report, newest first; with words the ones that hold them, best match first, each with the passage under its section. A day: 2026-11-20, 2026-11, "7 days"
              get <id> [--find <words…>] [--allow explicit,howto]   one entry whole, by its id (F-…, I-…, A-…, or a saved page's file name); --find shows the passages of it that hold the words, each under its section; --allow, for a library on another machine, reads what a run let in, as research ask --allow does: only on the person's yes
              read <address or id> [--in <language>] [--allow explicit,howto]   a saved page as text; --in reads a report in that language, translated by the model and kept; --allow as get takes it
              established <claim…>         whether the shelves establish a claim: the verdict from the entries' own states, and the entries
              changes [--since <cursor>] [--limit N]   what changed on the shelves, oldest first, with the cursor to continue from
              submit "<claim…>" --source <url> [--source …] [--why <words>]   a claim of your own, filed as a draft with its sources; it waits in the inbox
              help <words…>                look the words up in the program's own documentation (the chat's /help does the same)
              chat [--new | --resume <id>]  talk to the Librarian: ask, follow up, start a research run, read what it found, decide the inbox. /help inside
              chat --sessions | --delete <id> [--yes]   the conversations, newest first; one deleted for good, said first, done with --yes
              add <file|url> [title]       add your own document (PDF/DOCX/PPTX/ODT/EPUB/HTML/text)
              add <folder> [--collection N] [--register] [--link] [--survey] [--pictures]
                                           add every document under a folder, as a collection. --link reads the files where they are (nothing is copied). --survey only counts them
              absorb <transcript|export|url> [--verify]
                                           a conversation you had with another assistant. It is saved to the library. Your questions become open questions. Its claims are listed for checking
              survey <repo|paper|url|issues> [--kind k] [--pick 1,3] [--do "…"]
                                           read a code repository, a paper, a website or an issue tracker. Saves one draft claim on what it is and lists research directions. --pick runs them, --do runs your own question
              repo analyze|map|impact|spec|products|ui-audit <target> […]
                                           CodeZaiku codebase analysis (with interactive HTML Explorer), $0 map/impact, rebuild spec bundle, cross-repo products topology, or $0 headless Chromium UI audit
              items <list|csv|url|calibre-library> [--lens "…"] [--as frontier|runs|none] [--match T]… [--sample N]
                                           a list of things (books, tools, an inventory, a Calibre library or its metadata.db). The list is saved whole, each item is checked against the library, and a question is made for each selected item
              holdings <words…>            search the lists you saved. Every word must appear in an entry
              db add <name> <address> [--hide col,table.col]   give the library read-only access to a database
              db list · schema <name> · query <name> "<sql>" [--limit N] · remove <name> · drivers · driver install <kind>
                                           your databases: SQLite, PostgreSQL, MySQL or MariaDB in the box. SQL Server, MongoDB and DuckDB (also CSV and Parquet files) are fetched on request
              survey --from <report id> [--top 5] [--do "…"]   the repositories a report names, the first N cloned into the library and read; --do files a research question about each
              remove <I-…|F-…|picture id> [--report-only | --claims-only] [--yes]
                                           delete a report and its claims, only the report, only the claims, one claim, or one kept picture. retire keeps a claim but stops using it
              check <draft> [--verify]     your own draft or notes. Lists the claims to check, fetches its citations, saves its questions as open questions
              reading <bib|ris|csv|list> [--watch]
                                           a reading list. Every DOI and url is fetched into the library as a collection
              questions file <file> [--as frontier|runs]
                                           add a whole file of questions to the open questions, in order
              bookmarks <export|urls> [--folder F] [--watch]
                                           a browser's bookmarks, saved into the library. --watch re-reads them every night
              meeting <vtt|transcript> [--verify]
                                           a meeting transcript. Keeps the decisions, saves the questions raised as open questions, lists the claims to check
              triples [<n>]                add a subject, relation and object to claims that lack one, using the model. A nightly maintenance step, run by hand
              concepts [<n>]               note the concepts each claim depends on. The map links each claim to them, and bridges uses those links
              bridges [<area>] [--dry] [--via terms|graph|both] [--reach low|medium|high] [--strict|--loose] [--toward a] [--away w]
                                           find two subjects that share terms or concepts but that no source connects, and write a research question about them.
                                           list | accept <q> | dismiss <q> | settings [<area>] | measure | distance <area> <other>
              add <folder> [--collection N] [--register]   add every document under the folder, as a named collection
              add <file> --for <url>       supply a document a research run could not fetch (a paywall, for example). See `requests`
              collection list|add <name> <folder>|rescan     the registered folders (nightly maintenance rescans them)
              requests                     the documents a research run could not fetch and asks you for
              vault [--out <dir>]          the library as a folder an editor opens (Obsidian, SoloMD): notes and links, kept up to date
              directory publish <dir-url> --token <t> --url <my-url> · find <dir-url> <query…> · list
                                           a directory is a list of libraries. Publish yours there, or search one for libraries to ask
              peer list · add <name> <url> <token | --file path> [--group a,b] · remove <name> · ask <name|group|all> <question…>
                                           other libraries this one may ask. Their answers stay labelled as theirs and are never merged in
              research ask "<question…>" [--goal <name>] [--model <name>] [--seek <group>] [--allow explicit,howto] [--depth] [--quick|--priority] [--shelves|--web] [--max-turns N] [--max-minutes N] [--no-paid] [--length short|medium|long|<words>] [--citations numbered|apa|mla|chicago|ieee] [--shape report|reading-list|outline] [{FIELD_FLAGS}--field <name>]
                                           send a question. The service picks it up within seconds. --length, --citations and --shape: the report's length, how its sources are written, and a reading list or an outline in place of a report.{FIELD_MODES}
              research                     how research runs share the model: workers, pause, window. Today's turns by user, and what is running
              research workers <n> · pause · resume · stop <J-…> · window <HH:MM-HH:MM|off>    change them now. A running question follows at its next step. stop ends one research run there
              jobs [<J-…>] [--kind <kind>] [--after <J-…>]   the runs, queued and running first, then the last finished with the id of each one's report; --kind keeps to one kind (research, translation…), --after goes on to older ones. One id: its state, progress, wait, and where its report went
              jobs <J-…> --choose <n|name> · --yes | --no   answer a run that waits: for one of its named choices, or whether to research it at all
              jobs <J-…> --withdraw-scores   a translation's units off the record its checks' thresholds and length band are measured from
              jobs <J-…> --stop             stop a job of any kind: a queued one never starts, a running one ends within seconds, also in the middle of
                                           a step, and stays stopped through a restart of the service
              jobs <J-…> --resume           take up again a run that failed or was stopped, where it stopped, from the work it kept
                                           (kept 30 days); a kind that keeps no work begins again with the same ask
              seeks [list | read <group> [<J-…>] | merge <group> | drop <group>]
                                           the same question researched several times apart (research ask … --seek <group>): the seeks, one's report, the merge, the end
              stats [<n>]                  the research runs side by side: turns, rounds, citation checks, sources, fetches. The last n rows (default 20) and the totals
              bib <id…>                    BibTeX for everything a claim or report cites (DOI / arXiv / PubMed looked up)
              perspectives <question…>     who studies this and what each would ask. Sub-questions for a research run
              web [status | signin on|off]  the web pages: open to everyone by default. signin on asks for a sign-in (name and password) before a question can be sent
              account [set [--name N --password P] | reset | status]
              keys [list | new "<label>" [--read|--write] | revoke <id or prefix>]   keys for your programs: made once in full, kept hashed
                                           your own account, to sign in from any phone or computer: set makes or changes it (asks for the name and
                                           password); reset takes away the password, passkeys, one-time code and every signed-in browser
              connect <address> <token | --file path> · connect off · connect
                                           point these commands at a library elsewhere (the address `share` printed there, the token a reader got):
                                           ask, search, reports, get, read, established, research, quick, verify, jobs, status, changes, subjects, questions,
                                           map, perspectives, inbox and mcp go there; the folder's verbs say to run them on the library's computer
              share [status | off | --public | --cloudflare [--mail <address…>] | --door N]
                                           reach the library from outside your home, behind a relay it dials out to: Tailscale on your tailnet
                                           (reachable now; --tailscale for an address that lasts, --tailnet for your tailnet only), or a Cloudflare quick tunnel. Free; nothing is installed for you
              phone [status | on [--public] | on --own-relay --address URL | off | pair [name] [--cap $|none] | list | cap <name> <$|none> | cap --default [$|none] | remove <name>]
                                           the library from your phone: a small page with Ask, Runs and Read on port 8443 of this machine's Tailscale
                                           address (your tailnet, or public with --public) and nothing else of the library; a phone gets in by the QR code pair shows
              records [list | test <source> <query…> | key <source> <key | --file path> | login <source>]
                                           the collections of records a research run searches by name: newspapers, patents, scanned books, archive catalogues. test searches one now
              patents [pool <classes…> --from <year> --to <year> --feature "<words>" … | abstracts [key] | claims [key | numbers…]]
                                           prior art from the patent office's own records: every patent of a classification in a span of years,
                                           their abstracts read for the invention's features, and the claims of those that pass
              sources [list [--off] | add <address> [--for words] [--field f] | remove <id> | restore <id> | show <id> | trust <host> [why] | refuse <host> [why] | forget <host>]
                                           your own rules for sources. Trusted ones count as primary sources. Banned ones are dropped from searches and reviews
              settle [<I-…>…]              take a report's claims, file them under subjects and add them to the map, now. All waiting reports when none is named
              export <id> [--pdf|--docx|--md] [--brief] [--beginner|--familiar] [--out FILE]
                                           an entry, or its Simple or Familiar version, as a Markdown, PDF or Word file
              report export <I-…> --pdf|--docx [--out FILE] [--in <language>]
                                           a report as a PDF or a Word file, as its page shows it: the answer, the checks, the claims, the sources as links
              translate <file> --to <language> [--as md|txt|pdf|docx|epub] [--quality checked|quick|reviewed|thorough] [--notes end|off] [--out FILE] [--no-wait]
                                           your own document (txt, md, pdf, docx, epub) in another language, written beside it in the same format or another; both go onto the shelves.
                                           quick is one pass; checked, the default, adds the program's checks, the scores and a revision; reviewed and thorough a second reading.
                                           The note beside it lists what the checks still doubt; --notes end numbers those passages and lists them at the end of the document too. The time is said first
              glossary [list | add "<term>" <language> "<rendering>" | remove "<term>" <language>]   the renderings every translation uses
              images find <words…> [--count N] [--keep] [--judge "<criteria>"] [--collection <name>]
                                           pictures for the words from Brave (with a key) and the library's SearXNG, each with its page; --keep puts them on the
                                           shelves (shown at /images/<file>); --judge asks the model that sees pictures whether each shows the criteria
              images describe <picture> [<question…>]   the seeing model's words about a picture (a web address, a path, a kept picture, a shelf entry)
              images judge "<criteria>" <picture>…   yes, no or unsure for each picture, with one sentence why
              sharpen <question…>          refine a rough question into a better one: the question to run, what it assumed, what you already have. Runs nothing
              quick "<question…>" [--sources N] [--model <name>] [--json]
                                           a quick answer from the web in seconds: up to three searches, up to five pages read (--sources, at most 8), and every
                                           statement checked against the page it cites; only the statements that stood are given. Nothing is kept in the library
              verify <file | -> [--model <name>] [--json]
                                           check a draft of your own against the pages it cites ([n] with a source list at its end, an address in round
                                           brackets, a markdown link): each statement with whether its page says it. Nothing is searched or kept
              settings [list | set <name> <value> | set <name> --file <path> | unset <name> | read-in <language>]   every setting, with its value; a key is shown only as set or not;
                                           set --file reads the value from a file of one line, so a key never stands on the command line; read-in: the language you read reports in
              services [check]                 the outside services the library can use with a key: what each adds, free or paid with the allowance, where a key comes from, this month's use; check asks each whether its key is accepted and what is left
              podcast search <words> | follow <feed> [--every N] | unfollow <feed|name> | list   shows by words; follow one: its new episodes arrive and are transcribed at night
              podcast dna [--minutes N] | like <words>   the transcripts held read for their DNA now; the episodes like one, the same show set aside
              podcast index [download|status|remove]   the Podcast Index as a file on this machine (1.8 GB, weekly): shows by word, category and language without the API
              owned [import <file> [--from amazon|mail|bank|google|apple] [--currency USD] | find <words> [--year Y] [--shop S] | list | recalls [check|dismiss <id>] | forget <file>]   what you own, from your own records; recall notices that may concern it
              myshelf [profile | have <title> [--by <author>] | liked <words> [--stars N] | refresh [--minutes N] | dna [<title> [--by <author>]] [--minutes N] | like <title> [--by <author>] [--limit N] | browse [--limit N] [--seed N]]
                                           your own shelf (the calibre setting): the books you added yourself, as a profile; whether a book is already here; your books on a subject; the catalogues of your authors read now; a book's DNA, or the shelf read for it now; the books on your shelf like one, by their DNA; a spread of your labelled books to browse
              dna [status | records [--minutes N] | pack export <file> [--kind book|podcast] [--as <name>] | pack import <file> | pack refresh [--kind book|podcast]]
                                           the DNA store beyond the shelf: the counts and the sharing state; the catalogue's record joined to your books' documents now; a pack of the labelled documents written, read in, or fetched from researchzosho.org when one is published
              prefs [show | draft | set <name> <value…> | unset <name> [<value>] | export <file> | import <file> | learn]
                                           your preferences file: what you want more and less of, each line with where it came from; drafted from your shelf, changed by you, learned from your reactions
              react <like|dislike|seen|own> <title…> [--by <author>] [--about <title>]   write a reaction to a book down; --about names the book whose "like" list it was on
              search [status|start|stop|test <query>|papers <query>]   which web search service answers. SearXNG through Docker. Papers by DOI
              video [status|install|start|stop|test <query>]   the keyless YouTube route: a WARP tunnel and a token provider through Docker, yt-dlp in the library's own environment
              video saw <what you remember…> · look <address> [what to look for…] [--sparse] · picture <what you remember seeing…> [--kinds person,thing,place,text] [--here]
              video candidates <the thing, once per language, comma-separated…> [--remembered "…"] [--before Y] [--after Y] [--minutes a-b] · sift <what you remember…> [--from <key>]
                                           a video you saw: the moment in the videos read, a look at one, a picture looked for through the frames, the candidates for one you cannot name, and the sift over them
              youtube [search|channels <words…>|uploads <channel>|video <address> [--transcript]|like <channel>]   YouTube for a person: search, a channel's uploads, a video with its transcript, channels like one
              models [--all]               the models a run may use, by name, then which model fits this machine's graphics card
              models add <name> <address or word> <model> [--prices in/out/cache] [--cap dollars]   a named model: deepseek via openrouter, fable via anthropic
              models key <host or word> <key | --file path>   keep a host's key; models remove <name>; models test <name>
              spend                        what research runs cost this month and in all, by host and by named model
              bedrock models|test <model>|use <model> [--region r] [--profile p] [--embed]
                                           the models of your own AWS account (Amazon Bedrock) as this library's model. Sign in to AWS first
              model install|status|use <address> [<model>]|switch [<name>]|prune|stop|uninstall
                                           the model on this machine, on demand: it starts when a research run needs it and stops after 20 idle
                                           minutes (install [--file <gguf>] [--gpu <index>] [--idle-minutes N] [--share])
              embed [status|start [port] [--cpu] [--again]|stop|test]   the embeddings server (search by meaning): what is configured. Text Embeddings Inference through Docker
              explain <id> [--beginner|--familiar|--written] [--fresh]
                                           an entry explained at a reading level (Simple, Familiar or Original). From the library only, checked
              explain "<term>" [--in <id>] [--now|--full]
                                           a term as it is used in an entry. When the library does not explain it, a quick look or full research
              map <name|id> [--depth N]    the map around a person, place, work or concept. The links are claims
              dossiers                     every person or organisation the shelves hold a dossier on, the latest run first
              dossier <name> [--claims | --watch | --in <language>] [--pdf | --docx] [--out FILE]   everything the library holds on one of them, as one document; --in en reads it in English, --in ja in Japanese; --pdf or --docx saves it as a file; --watch keeps a search on them every seven days; story <name> writes their story
              tell <name> "<what you know>"   what you know of them, filed in your words and dated; the questions it raises join the open questions
              forecasts [<name>]           the dated forecasts the reports made, each with its likelihood and outcome; forecast <P-…> happened|did-not|void scores one
              suggest [taken|dismissed|later <S-…>]   what the library suggests you do next, from the shelves' own events, now first; a mark teaches it
              graph merge <a> <b> [--because <why>] · unmerge <a> [<b>] [--because <why>] · alias <node> <name…> · kind <node> <kind> · link <node> <Qid> · proposals
                                           merge joins two names into one node and writes down why; unmerge takes a merge back, and the claims are about the first name again
              profile list · enable <name> · disable <name>       fields on top of the core: {FIELDS}
              <profile> <verb…>            a profile's own verbs{PROFILE_EXAMPLE}
              review [drive]               review draft reports with the model
              inbox [--report I-…] [--subject s] [--kind k] [--tier t] [--confidence c] [--writer w] [--state draft|stale] [--language x] [--grep words] [--by-report]   what is waiting for you: drafts and stale reviews
              looked [<words>] | looked move <claim id…> | looked add <person> --where <site> --what <words>   what earlier searches looked for and did not find, each with its date and where it looked; move puts an old "nothing was found" claim there and retires the claim; add writes down a search you made yourself
              accept <id…>|--all|--report I-… · dispute <id> <why> · retire <id…>|--report I-…   your decisions on claims
              catalog [drive] [--accept-all]   file claims under the known subjects. Propose new subjects
              catalog seed [--min N]       start the subject list from the claims: the subjects N or more claims (default 2) were given
              shelf add <name> <query> [days] · list · every <name> <days> · park|unpark <name> · remove <name>   the saved searches nightly maintenance runs again
              career                       where things stand for you: the reading, what you want, the search
              career provide <file or words> | reading | read | interview | wants | want | evidence | list | shape [<words>]
                                           for a person looking for work: your working life read from a resume or a LinkedIn file, and what you want next
              home                        looking for a home: where the search stands
              home start <name> | tell <words> | want <topic> <state> <words> | keep-out <words> | search | listings | like|pass <id> | card <id> | add <listing>
                                           for a person looking for a home to buy or rent: what you decided, the listings from the sources the library can read, a card per home
              forums <site> <words…> [--in r/name] [--days N] [--limit N] · forums <site> read <id or address>
                                           discussion threads read in full, best first: a subreddit (site r/name, through the Arctic Shift archive) or a Stack Exchange site (workplace, softwareengineering, stackoverflow, …)
              serials                      check the saved searches for new sources. List overdue reviews
              tonight                      what nightly maintenance will do at its next run: searches due, questions it will research
              update [now | back | auto on|off]   compare the installed release with the latest. Install it beside the running one and restart. Run the one before again. Let the service do it after nightly maintenance
              questions [list [--type t] [--parked|--all] [--report I-…] [--fate f] [--who text] [--subject s] [--language x] [--grep words] [--by-report] [--hints] | add <q…> | file <file> | next|later|park|unpark|drop <n> [park: --why <reason>] | tidy | budget <n> | tonight <n>]   the queue the nightly research draws from. A report's leftover questions wait parked
              bench [k]                    how often search misses on the library's own test queries
              subjects                     the subject list with counts and the subjects that appear together
              subjects proposed            the proposed subjects, numbered
              subjects accept <n|slug>…    accept proposed subjects (then `settle` files the claims under them). `all` takes every one
              subjects drop <n|slug>…      throw proposals away. `all` clears the list
              abstract [drive] [subject…]  write or rewrite the summary of each subject
              enrich [drive] [N]           add model-written context to saved pages (N files, 0=all)
              reader [list|invite "<name>" [read|write]|link "<name>"|password "<name>"|allow <did> <deny|read|write> [name…]|deny <did>|remove <did>|default <level>|token <did>|webhook …]
                                    invite: one link, opened within seven days, with which a person chooses their password; link: a new one (a forgotten
                                    password); password: one you type for them
              reader requests · approve <R-id> [read|write] · deny <R-id> [why]     access requests, and your answer
                                           who may read and write (deny|read|write); `token` makes a bearer token for a program (`patron` is the same verb)
              serve [--host H] [--port P] [--crew-hour H|--no-crews]
                                           the service: the protocol over HTTP (default 127.0.0.1:4649), research
                                           runs, and nightly maintenance (default 03:00 local)
              access · access invite "<name>" [read|write] · access remove "<name>" · access keys · access key new "<label>" [--read|--write] ·
                       access key revoke <id>
                                           connected to a library under an account service (connect <address> <key>): the people of
                                           the library and your own keys for it
              take <archive> [folder]      a library an account service packed to take home (.rzlib.zip), opened as a library of your own
              accounts · accounts add "<name>" [--mail <address>] [--admin] · link "<name>" · remove "<name>" · library "<name>" "<title>" ·
                       member "<library>" "<name>" read|write|remove · key "<name>" [--read|--write] [--library <library>] "<label>"
                                           several accounts on one service, each with a library of its own (off unless the setting accounts is on:
                                           researchzosho settings set accounts on; serve is then the account service)
              crews [--weekly] [--monthly]  run nightly maintenance once, now (source re-checks · nightly research · review · inventory · summaries · enrich · heat ·
                                           [weekly: duplicates · orphans] · refresh|rebuild · backup)
              raw prune                    delete the saved pages the weekly orphans report listed (catalog/orphans.md)
              service install|uninstall|restart [--yes]|status [--exec <launcher>] [--host H] [--port P] [--crew-hour H]
                                           run the service in the background: systemd (Linux), LaunchAgent (macOS), logon task (Windows)
              service stop [--stop-jobs] · service start · service status
                                           stop the service (or a serve running in a terminal, by its pid record) and start it again; each says
                                           how it stands after. A running job resumes at the next start; --stop-jobs stops it for good
              home move [--dry-run|--back]  an install that kept its files in CodeZaiku's folder (~/.codezaiku) moves them to its own,
                                           ~/.researchzosho; it does this by itself at its next start. --dry-run says what it would move;
                                           --back puts them where they were
              helpers install [--on <user@host>] [--gpu <index> | --cpu] [--beside-port N] [--separate | --move] [--no-cpu-fallback] [--only metricx,labse,…] [--yes]
                                           the heavy helpers (MetricX-24, LaBSE, the likeness helper, speech-to-text, embeddings) set up and served
                                           from the machine with the card, as a user service on port 8217 with a secret; --on does it over ssh from
                                           here and sets this library to use them. A library whose model is served from that machine finds them by itself
              helpers [status] · helpers secret · helpers port [--gpu N | --cpu | --beside-port N] · helpers uninstall [--gpu N | --cpu] · helpers serve [--bind ADDR] [--port 8217] [--secret-file FILE] [--gpu N | --cpu]
                                           where each runs for this library; the kept secret; a set's port; the services removed (the models stay); --separate
                                           adds a set of its own per card, on the next port from 8218; the server in a
                                           terminal. settings set helpers <address|off> names a machine or stops the look; local_helpers off runs none here
              mcp                          MCP over stdio with ONLY the library tools (for Claude Code and other hosts)
              mcp add <name> -- <command…> | add <name> <https address> [--header-key <setting>] | add exa | add tavily · list · tools <name> · call <name> <tool> [json]
              mcp remove <name> · allow|forbid <name> <tool> · readers <name> on|off · cap <name> <calls>|off
                                           other MCP servers whose tools research may use as sources (the keeper's): research calls the tools that read, never the ones that change things
              probe <query…>               why ask answered as it did: each search method's raw scores and the cutoff
            """;

    /** `researchzosho reader …` (`patron` is the older spelling, still accepted) — the readers list in catalog/patrons.md, and this library's identity. */
    static int patron(LibraryStore store, String[] args) throws IOException {
        String op = args.length > 2 ? args[2] : "list";
        switch (op) {
            case "list" -> {
                var id = store.identity();
                System.out.println("library " + id.id() + " — " + id.name() + " (contract " + LibraryProtocol.CONTRACT + ")");
                Accounts.Account owner = Accounts.owner(store);
                System.out.println("you: " + (owner == null ? "no account yet (researchzosho account set makes one)" : "\"" + owner.name() + "\" — signs in with " + owner.ways()));
                var pol = Patrons.load(store);
                System.out.println("default: " + pol.dflt() + "   (anonymous and unlisted users)");
                for (var e : pol.listed()) {
                    Accounts.Account acc = Accounts.byDid(store, e.did());
                    String ways = acc == null ? (e.tokenHash() == null ? "nothing yet (researchzosho reader link or reader password)" : "a token (a program)") : acc.ways();
                    System.out.println("- " + e.did() + " — " + (e.name().isEmpty() ? "(unnamed)" : e.name()) + " — " + e.level() + " — signs in with " + ways);
                }
                if (pol.listed().isEmpty()) System.out.println("(no users listed — " + Patrons.file(store) + ")");
            }
            case "allow", "add" -> {
                // `allow <did> write "Me"` and `add <did> "Me" write` are the same command: the level is the one word that names one, the rest is the name
                if (args.length < 5) { System.err.println("usage: researchzosho reader allow <did> <deny|read|write> [name…]   for example: researchzosho reader allow did:key:me write \"Me\""); return 2; }
                Patrons.Level lvl = null;
                List<String> name = new ArrayList<>();
                for (int i = 4; i < args.length; i++) {
                    Patrons.Level l = Patrons.levelOf(args[i]);
                    if (l != null && lvl == null) lvl = l; else name.add(args[i]);
                }
                if (lvl == null) { System.err.println("Say what " + args[3] + " may do: deny, read or write. For example: researchzosho reader allow " + args[3] + " write \"a name\""); return 2; }
                Patrons.set(store, args[3], String.join(" ", name), lvl);
                System.out.println(args[3] + (name.isEmpty() ? "" : " (" + String.join(" ", name) + ")") + (lvl == Patrons.Level.deny ? " is denied." : " may " + lvl + ". To make their token: researchzosho reader token " + args[3]));
            }
            case "remove" -> {
                if (args.length < 4) { System.err.println("usage: researchzosho reader remove <did>"); return 2; }
                Patrons.remove(store, args[3]);
                Accounts.remove(store, args[3]);
                System.out.println(args[3] + " removed (falls back to default)");
            }
            case "invite" -> {
                // one step for a person: the id, the token and a link that signs them in once
                Patrons.Level lvl = Patrons.Level.read; List<String> name = new ArrayList<>();
                for (int i = 3; i < args.length; i++) { Patrons.Level l = Patrons.levelOf(args[i]); if (l != null && l != Patrons.Level.deny && i > 3) lvl = l; else name.add(args[i]); }
                String n = String.join(" ", name).strip();
                if (n.isEmpty()) { System.err.println("usage: researchzosho reader invite \"<name>\" [read|write]   for example: " + Patrons.INVITE_HOWTO); return 2; }
                Invites.Invite inv = Invites.make(store, n, lvl);
                System.out.println(n + " may " + lvl + ". Send them this link; it works once, for " + Invites.DAYS + " days:");
                System.out.println("  " + inv.link());
                System.out.println("When they open it they choose a password, and from then on sign in with their name and it. Their id is " + inv.did() + "; a program of theirs gets a token with: researchzosho reader token " + inv.did());
            }
            case "link" -> {
                // a new link for a listed reader: a forgotten password, or a reader from before accounts
                String who = args.length > 3 ? String.join(" ", Arrays.asList(args).subList(3, args.length)).strip() : "";
                Patrons.Entry e = readerNamed(store, who);
                if (e == null) { System.err.println(who.isEmpty() ? "usage: researchzosho reader link \"<name or did>\"" : who + " is not on the readers list (researchzosho reader list shows it)."); return 2; }
                String link = SignIn.renewLink(store, e.did());
                System.out.println((e.name().isEmpty() ? e.did() : e.name()) + "'s old password, passkeys and sign-ins are gone. Send them this link; it works once, for " + Invites.DAYS + " days, and lets them choose a new password:");
                System.out.println("  " + link);
            }
            case "password" -> {
                String who = args.length > 3 ? args[3] : "";
                Patrons.Entry e = readerNamed(store, who);
                if (e == null) { System.err.println(who.isEmpty() ? "usage: researchzosho reader password \"<name or did>\" [<password>]" : who + " is not on the readers list (researchzosho reader list shows it)."); return 2; }
                String pw = args.length > 4 ? args[4] : null;
                if (pw == null) {
                    if (!Interaction.interactive()) { System.err.println("Give the password as the last word, or run this at a terminal to type it unseen."); return 2; }
                    pw = Interaction.readSecret("A password for " + (e.name().isEmpty() ? e.did() : e.name()) + ":");
                }
                if (Accounts.byDid(store, e.did()) == null) Accounts.create(store, e.did(), e.name().isEmpty() ? e.did() : e.name(), pw);
                else Accounts.setPassword(store, e.did(), pw);
                System.out.println((e.name().isEmpty() ? e.did() : e.name()) + " signs in with that password now, as \"" + Accounts.byDid(store, e.did()).name() + "\".");
            }
            case "token" -> {
                if (args.length < 4) { System.err.println("usage: researchzosho reader token <did>"); return 2; }
                String token = Patrons.issueToken(store, args[3]);
                System.out.println("bearer token for " + args[3] + " (shown once; only its hash is kept):");
                System.out.println(token);
            }
            case "default" -> {
                if (args.length < 4) { System.err.println("usage: researchzosho reader default <deny|read|write>"); return 2; }
                try { Patrons.setDefault(store, Patrons.Level.valueOf(args[3])); } catch (IllegalArgumentException e) { System.err.println("level must be deny, read or write"); return 2; }
                System.out.println("default → " + args[3]);
            }
            case "requests" -> {
                var all = AccessRequests.list(store);
                long pending = all.stream().filter(r -> r.state().equals("pending")).count();
                if (all.isEmpty()) { System.out.println("no access requests"); return 0; }
                for (var r : all) System.out.println(r.id() + "  " + r.date() + "  [" + r.state() + "]  " + r.did() + (r.name().isEmpty() ? "" : " (" + r.name() + ")") + (r.note().isEmpty() ? "" : "  — " + r.note()) + (r.reason().isEmpty() ? "" : "  reason: " + r.reason()));
                System.out.println(pending + " waiting  ·  reader approve <id> [read|write]  ·  reader deny <id> [why]");
            }
            case "approve" -> {
                if (args.length < 4) { System.err.println("usage: researchzosho reader approve <R-id> [read|write]"); return 2; }
                Patrons.Level lvl = Patrons.Level.read;
                if (args.length > 4) { try { lvl = Patrons.Level.valueOf(args[4]); } catch (IllegalArgumentException e) { System.err.println("level must be read or write"); return 2; } }
                var r = AccessRequests.approve(store, args[3], lvl);
                System.out.println("approved " + r.id() + ": " + r.did() + " may " + lvl + ". They collect their token with the claim secret they were given.");
            }
            case "deny" -> {
                if (args.length >= 4 && args[3].startsWith("R-")) {
                    var r = AccessRequests.deny(store, args[3], args.length > 4 ? String.join(" ", Arrays.asList(args).subList(4, args.length)) : "");
                    System.out.println("denied " + r.id() + " (" + r.did() + ")");
                    return 0;
                }
                if (args.length < 4) { System.err.println("usage: researchzosho reader deny <did>   or   reader deny <R-id> [why]"); return 2; }
                Patrons.set(store, args[3], null, Patrons.Level.deny);
                System.out.println(args[3] + " → deny");
            }
            case "webhook", "webhooks" -> {
                String sub = args.length > 3 ? args[3] : "list";
                switch (sub) {
                    case "list" -> { for (var h : Webhooks.list(store)) System.out.println(h.did() + "  " + h.url() + "  " + (h.kinds().isEmpty() ? "all" : String.join(",", h.kinds()))); }
                    case "add" -> {
                        if (args.length < 6) { System.err.println("usage: researchzosho reader webhook add <did> <url> [--secret <s>] [--events a,b]"); return 2; }
                        String secret = ""; List<String> kinds = new ArrayList<>();
                        for (int i = 6; i < args.length; i++) {
                            if (args[i].equals("--secret")) secret = flagValue(args, i++);
                            else if (args[i].equals("--events")) kinds = List.of(flagValue(args, i++).split(","));
                        }
                        if (secret.isEmpty()) { byte[] b = new byte[24]; new SecureRandom().nextBytes(b); secret = Base64.getUrlEncoder().withoutPadding().encodeToString(b); }
                        Webhooks.add(store, args[4], args[5], secret, kinds);
                        System.out.println("webhook for " + args[4] + " → " + args[5] + "\n  secret: " + secret + "   (posts carry X-ResearchZosho-Signature: sha256=hmac-sha256(secret, body))");
                    }
                    case "remove" -> {
                        if (args.length < 6) { System.err.println("usage: researchzosho reader webhook remove <did> <url>"); return 2; }
                        System.out.println(Webhooks.remove(store, args[4], args[5]) ? "removed" : "no such webhook");
                    }
                    default -> { System.err.println("usage: researchzosho reader webhook list | add <did> <url> [--secret s] [--events a,b] | remove <did> <url>"); return 2; }
                }
            }
            default -> { System.err.println("usage: researchzosho reader list | invite \"<name>\" [read|write] | link \"<name>\" | password \"<name>\" [<password>] | allow <did> <deny|read|write> [name…] | remove <did> | default <deny|read|write> | token <did> | requests | approve <R-id> [read|write] | deny <did>|<R-id> [why] | webhook …"); return 2; }
        }
        return 0;
    }

    /** The listed reader a name or a did names (the name as the person signs in with it), or null. */
    static Patrons.Entry readerNamed(LibraryStore store, String who) throws IOException {
        if (who == null || who.isBlank()) return null;
        Patrons.Entry e = Patrons.byDid(store, who);
        if (e != null) return e;
        String login = Accounts.login(who);
        for (Patrons.Entry x : Patrons.load(store).listed()) if (Accounts.login(x.name()).equals(login)) return x;
        return null;
    }

    /** graph merge and graph unmerge. */
    private static int mergeOrUnmerge(LibraryStore store, String[] args) throws Exception {
        List<String> names = new ArrayList<>(); String because = "";
        for (int i = 3; i < args.length; i++) { if (args[i].equals("--because") && i + 1 < args.length) because = args[++i]; else names.add(args[i]); }
        if (args[2].equals("merge")) {
            if (names.size() != 2) { System.err.println("usage: researchzosho graph merge \"<name>\" \"<the name it is joined to>\" [--because \"<why they are one>\"]\n  The first name becomes another name of the second, and every claim about the first is about the second."); return 2; }
            Graph.Merged m = Graph.merge(store, names.get(0), names.get(1), "person", because);
            System.out.println(names.get(0) + " is now another name of " + names.get(1) + ". " + claimsSaid(m.claims(), "about " + names.get(0), "now about " + names.get(1))
                    + "\nTo take this back: researchzosho graph unmerge \"" + names.get(0) + "\"");
        } else {
            if (names.isEmpty() || names.size() > 2) { System.err.println("usage: researchzosho graph unmerge \"<the name that was joined>\" [\"<the name it was joined to>\"] [--because \"<why they are two>\"]\n  Takes back a merge: the name is its own node again, with its own claims."); return 2; }
            try {
                Graph.Merged m = Graph.unmerge(store, names.get(0), names.size() > 1 ? names.get(1) : "", "person", because);
                System.out.println(names.get(0) + " is its own node again. " + claimsSaid(m.claims(), "written about " + names.get(0), "about " + names.get(0) + " again")
                        + "\nTo join them again: researchzosho graph merge \"" + names.get(0) + "\" \"" + m.to() + "\"");
            } catch (IllegalArgumentException e) { System.err.println(e.getMessage()); return 1; }
        }
        return 0;
    }

    static int graph(LibraryStore store, String[] args) throws Exception {
        if (args.length < 3) { System.err.println("usage: researchzosho graph merge <a> <b> [--because <why>] | unmerge <a> [<b>] [--because <why>] | alias <node> <name…> | kind <node> <kind> | link <node> <Qid> | proposals"); return 2; }
        switch (args[2]) {
            case "merge", "unmerge" -> {
                return mergeOrUnmerge(store, args);
            }
            case "alias" -> {
                if (args.length < 5) { System.err.println("usage: researchzosho graph alias <node> <name…>"); return 2; }
                Graph.alias(store, args[3], Arrays.asList(args).subList(4, args.length));
                System.out.println("aliased");
            }
            case "kind" -> {
                if (args.length < 5) { System.err.println("usage: researchzosho graph kind <node> <kind>"); return 2; }
                String kept = Graph.setKind(store, args[3], args[4]);
                System.out.println("The library now files " + args[3] + " under the kind \"" + kept + "\".");
                // the per-person flags of 0.4 and the builds before 0.5.0
                if (Arrays.asList(args).subList(5, args.length).stream().anyMatch(a -> a.equals("--private") || a.equals("--public") || a.equals("--by-dates")))
                    System.out.println("The library no longer hides people one by one, so --private, --public and --by-dates change nothing. Whoever may read your library sees everything in it; the command researchzosho reader decides who may read it.");
            }
            case "link" -> {
                if (args.length < 5) { System.err.println("usage: researchzosho graph link <node> <Qid>"); return 2; }
                Graph.link(store, args[3], args[4]);
                System.out.println("linked");
            }
            case "proposals" -> {
                System.out.println(Graph.propose(store));
                Path p = Graph.dir(store).resolve("proposals.md");
                if (Files.exists(p)) System.out.print(Files.readString(p));
            }
            default -> { System.err.println("unknown graph verb " + args[2]); return 2; }
        }
        return 0;
    }

    /** "The 3 claims about A are now about B: F-0001, F-0002, F-0005." */
    static String claimsSaid(List<String> claims, String were, String now) {
        if (claims.isEmpty()) return "No claim is " + were + ".";
        List<String> codes = claims.stream().map(c -> c.replaceFirst("^(F-\\d+).*", "$1")).toList();
        return (claims.size() == 1 ? "The claim " + were + " is " : "The " + claims.size() + " claims " + were + " are ") + now + ": " + String.join(", ", codes.stream().limit(20).toList()) + (codes.size() > 20 ? " and " + (codes.size() - 20) + " more" : "") + ".";
    }

    static int profile(LibraryStore store, String[] args) throws Exception {
        String op = args.length > 2 ? args[2] : "list";
        switch (op) {
            case "list" -> {
                var on = Profiles.enabled(store);
                for (Profile p : Profiles.all()) System.out.println((on.contains(p.name()) ? "[on]  " : "[off] ") + p.name() + " — " + p.description()
                        + (p.joinsOnlyWhenAsked() && on.contains(p.name()) ? ". Used only when you ask for it: researchzosho research ask \"…\" --" + p.name() + ", its own commands below, or a yes when the library asks" : "")
                        + (p.usage().isEmpty() ? "" : "\n              " + p.usage()));
            }
            case "enable" -> { if (args.length < 4) { System.err.println("usage: researchzosho profile enable <name>"); return 2; } Profiles.enable(store, args[3]); System.out.println("enabled " + args[3]); }
            case "disable" -> { if (args.length < 4) { System.err.println("usage: researchzosho profile disable <name>"); return 2; } Profiles.disable(store, args[3]); System.out.println("disabled " + args[3]); }
            case "runs" -> { return runs(store, args); }
            default -> { System.err.println("usage: researchzosho profile list|enable <name>|disable <name>|runs [list|add <report> <field>|forget <report> <field>|upgrade]"); return 2; }
        }
        return 0;
    }

    /**
     * {@code profile runs}: the research runs a field was asked for, which make their reports and claims that field's work. {@code add} and
     * {@code forget} correct the list; {@code upgrade} records the runs from before runs were recorded, once.
     */
    static int runs(LibraryStore store, String[] args) throws Exception {
        String op = args.length > 3 ? args[3] : "list";
        switch (op) {
            case "list" -> {
                List<Fields.Row> rows = Fields.rows(store);
                if (rows.isEmpty()) System.out.println("No research run was asked for in a field's mode yet. When you send a question with the name of a field after it (research ask \"…\" --field <name>), the run is listed here with its report.");
                for (Fields.Row r : rows) System.out.println("  " + r.investigation() + (r.job().isEmpty() ? "" : " (" + r.job() + ")") + "  " + r.field() + " mode, " + howChosen(r.how()) + (r.date().isEmpty() ? "" : ", " + r.date()));
            }
            case "add", "forget" -> {
                if (args.length < 6) { System.err.println("usage: researchzosho profile runs " + op + " <report id> <field>\n  add makes a report's run the field's, so its claims are read as the field's work; forget takes that back"); return 2; }
                Profile p = Profiles.named(args[5]);
                if (p == null) { System.err.println("There is no field called " + args[5] + ". The fields are: " + String.join(", ", Profiles.all().stream().map(Profile::name).toList())); return 2; }
                if (store.investigation(args[4]) == null) { System.err.println("No report has the id " + args[4] + ". researchzosho search finds a report by its words."); return 2; }
                if (op.equals("add")) Fields.record(store, args[4], "", p.name(), "by-hand"); else Fields.forget(store, args[4], p.name());
                System.out.println(op.equals("add") ? "The run that filed " + args[4] + " is now recorded as a " + p.name() + " run: its claims are read as " + p.name() + "'s work."
                        : "The run that filed " + args[4] + " is no longer recorded as a " + p.name() + " run: its claims are read as ordinary claims.");
            }
            case "upgrade" -> {
                Fields.Migrated m = Fields.migrate(store);
                if (m == null) { System.out.println("This library was upgraded already. What it found is written in " + Fields.marker(store) + "."); return 0; }
                System.out.println("Recorded " + (m.fromLog() + m.byCommand() + m.fromQuestions()) + " earlier research run(s) as runs of a field: " + m.fromLog() + " because the research log says the field's rules joined the run, "
                        + m.byCommand() + " because the field's own command filed it, and " + m.fromQuestions() + " because it researched an open question the field's own command filed.");
                for (String n : m.notes()) System.out.println(n);
            }
            default -> { System.err.println("usage: researchzosho profile runs [list|add <report> <field>|forget <report> <field>|upgrade]"); return 2; }
        }
        return 0;
    }

    private static String howChosen(String how) {
        return switch (how) {
            case "cli-flag" -> "asked for on the command line";
            case "cli-yes" -> "a yes at the command line";
            case "web-box" -> "the box on the research page";
            case "mcp-field" -> "a program named the field";
            case "chat-yes" -> "a yes in the chat";
            case "explorer-line" -> "a question the field filed, researched at night";
            case "backfill-log" -> "found in the research log when this library was upgraded";
            case "backfill-command" -> "filed by the field's own command, found when this library was upgraded";
            case "backfill-question" -> "researched an open question the field's own command filed, found when this library was upgraded";
            case "backfill-rule" -> "put into the field's mode by an earlier build, and run in it";
            case "by-hand" -> "added by hand";
            default -> "by the field's own command";
        };
    }

    /** The value after a flag, or an IllegalArgumentException that names the flag (never "librarian: null"). */
    /** A report's or a dossier's file written where the person said, or in this folder, and what it is, in sentences. */
    static int saved(Export.Made m, Path out) throws IOException {
        if (out == null) out = Path.of(m.file().name());
        else if (Files.isDirectory(out)) out = out.resolve(m.file().name());
        Files.write(out, m.file().bytes());
        boolean pdf = m.file().name().endsWith(".pdf");
        long kb = Math.max(1, (m.file().bytes().length + 1023) / 1024);
        System.out.println("Saved the " + m.kind() + (m.translated() ? " in " + ReadIn.name(m.readIn()) : "") + " as a " + (pdf ? "PDF" : "Word") + " file: " + out.toAbsolutePath() + " (" + kb + " KB).");
        System.out.println(pdf ? "Open it with any PDF reader. The links in it open the sources." : "It opens in Word, LibreOffice, Pages or Google Docs. The links in it open the sources.");
        if (!m.note().isEmpty()) System.out.println(m.note());
        if (m.unshown() > 0) System.out.println("Some characters could not be shown, because no font on this computer has them. The first page of the file says which ones, and what helps.");
        return 0;
    }

    static String flagValue(String[] args, int i) {
        if (i + 1 >= args.length || args[i + 1].startsWith("--")) throw new IllegalArgumentException(args[i] + " needs a value");
        return args[i + 1];
    }

    static int flagInt(String[] args, int i) {
        String v = flagValue(args, i);
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { throw new IllegalArgumentException(args[i] + " needs a number, not " + v); }
    }

    /** `librarian serve` — the daemon; blocks until killed. */
    /** researchzosho keys: the keeper's own keys for programs, at the keyboard. */
    static int keys(LibraryStore store, String[] args) throws IOException {
        String op = args.length > 2 ? args[2] : "list";
        switch (op) {
            case "list" -> {
                List<ApiKeys.Key> keys = ApiKeys.list(store, Accounts.OWNER);
                if (keys.isEmpty()) { System.out.println("You have no keys. Make one with: researchzosho keys new \"<what it is for>\" [--read|--write]"); return 0; }
                for (ApiKeys.Key k : keys) System.out.println(k.id() + "  " + k.prefix() + "…  " + (k.reads() ? "reads       " : "reads+writes") + "  made " + k.made() + "  " + (k.used().isEmpty() ? "never used" : "last used " + k.used()) + "  " + k.label());
                System.out.println("A program sends its key as: Authorization: Bearer <key>. Revoke one with: researchzosho keys revoke <id or prefix>");
                return 0;
            }
            case "new" -> {
                Patrons.Level level = Patrons.Level.read; List<String> words = new ArrayList<>();
                for (int i = 3; i < args.length; i++) { if (args[i].equals("--write")) level = Patrons.Level.write; else if (args[i].equals("--read")) level = Patrons.Level.read; else words.add(args[i]); }
                ApiKeys.Minted m;
                try { m = ApiKeys.mint(store, Accounts.OWNER, String.join(" ", words), level); } catch (IOException e) { System.err.println(e.getMessage()); return 1; }
                System.out.println("Your new key for " + m.key().label() + ", which " + (m.key().reads() ? "reads" : "reads and writes") + ". It is shown this once; the library keeps only its hash:");
                System.out.println(m.secret());
                return 0;
            }
            case "revoke" -> {
                if (args.length < 4) { System.err.println("usage: researchzosho keys revoke <id or prefix>   (researchzosho keys list shows them)"); return 2; }
                if (ApiKeys.revoke(store, Accounts.OWNER, args[3])) { System.out.println("The key is revoked; a program that used it is refused from now on."); return 0; }
                System.err.println("There is no key of yours named " + args[3] + ". researchzosho keys list shows them."); return 1;
            }
            default -> { System.err.println("usage: researchzosho keys [list | new \"<label>\" [--read|--write] | revoke <id or prefix>]"); return 2; }
        }
    }

    /**
     * {@code serve} for a library under an account service: the daemon alone. Nothing of the machine is looked after from here (the
     * model server, the helpers, sharing, updates are the service's), and the library answers to the service's statements only.
     * {@code serviceAt}: where the library reaches the service, when not at its own address (a library in a container, through its node).
     */
    static int serveVouched(LibraryStore store, String host, int port, String baseUrl, String model, int hour, String vouchedBy, String serviceAt, long epoch) throws Exception {
        Version.noChecksHere("a library under an account service, which checks for it");   // and never sends an id: the service has the one (0.8.8)
        if (!Files.isDirectory(store.root())) store.init();
        try { Repairs.onceFor(store, Version.number() == null ? "dev" : Version.number()); } catch (Exception e) { System.out.println("  repair skipped: " + e.getMessage()); }
        try { int put = LibraryPlaces.relocated(store); if (put > 0) System.out.println("  the folder was moved: " + put + " job record(s) put right to name it"); } catch (IOException e) { System.out.println("  the jobs' paths were not put right: " + e.getMessage()); }
        LibrarianDaemon d = LibrarianDaemon.start(store, host, port, baseUrl, model, hour, -1, new Vouching(vouchedBy, serviceAt), epoch);
        SearchByMeaning.lookInBackground();   // the library looks once at start, so its first status knows; no request waits on the look
        if (epoch > 0) d.heldAs(epoch);   // this start of the library, by the count the service's registry keeps
        Service.recordPid(store);
        var id = store.identity();
        System.out.println("The Librarian is at " + d.url() + "  (" + id.id() + " — " + id.name() + ", contract " + LibraryProtocol.CONTRACT + "), under the account service at " + vouchedBy + ".");
        System.out.println("  Every request is answered by the statement the service signed for it; the library keeps no accounts of its own.");
        if (epoch > 0) System.out.println("  This is start " + epoch + " of the library by the service's count. " + (hour < 0 ? "Its nights are the service's to start." : "Its nightly tasks run at " + String.format("%02d:00", hour) + ".")
                + " Its heap is limited to " + Runtime.getRuntime().maxMemory() / (1024 * 1024) + " MB.");
        d.join();
        String gaveUp = d.gaveUpLine();
        if (gaveUp != null) { System.err.println(gaveUp); return GAVE_UP; }
        return 0;
    }

    /** What {@code serve} ends with when another process holds the library: not a success, so a service manager sees it ended. */
    static final int GAVE_UP = 3;

    /** A library in a container: the relays to its node's sockets, kept for the life of the process. */
    static volatile Relays RELAYS;

    /**
     * A library's process under an account service takes its key ({@code serve --key}): from {@code in} ("stdin") or its node's socket in
     * {@code relays} ("socket"), before anything of the library is opened; held from then on as the key of its library and of every part of
     * its home (its person's preferences, DNA, shelf, spellings, recalls, and the videos' frames, captions, small pictures and storyboards), which the service holds for the library {@code libraryId}.
     */
    static void takeKey(String keyRoad, String libraryId, String vouchedBy, Path relays, InputStream in) throws IOException { takeKey(keyRoad, libraryId, vouchedBy, relays, in, null); }

    /** The same, for the library at {@code library} (the folder the process serves). */
    static void takeKey(String keyRoad, String libraryId, String vouchedBy, Path relays, InputStream in, Path library) throws IOException {
        if (libraryId == null || vouchedBy == null) throw new KeyProblem("A library is given its key by its account service only.");
        LibraryKey k = switch (keyRoad) {
            case "stdin" -> KeyFile.readHandOver(in);
            case "socket" -> { if (relays == null) throw new KeyProblem("A library in a container takes its key from its node's socket, and no folder of sockets was named."); yield Relays.keyFrom(relays); }
            default -> throw new KeyProblem("A library's key comes on its input or from its node's socket, not by \"" + keyRoad + "\".");
        };
        // taken only for a library its service made encrypted: its folder holds the service's record of this very key. It then makes the
        // records of that library's home parts under it, and nothing else; on a person's machine, nothing at all
        RootRecord r = library == null ? null : Keys.recordOf(library);
        if (r == null || r.holder() != RootRecord.SERVICE || !r.id().equals(libraryId) || !r.opensWith(k, Layer.LIBRARY))
            throw new KeyProblem("A library is given its key by its account service only, for a library the service made encrypted: the folder " + (library == null ? "" : "at " + library + " ") + "holds no record of this key from the service, so no key was taken and nothing was started.");
        Keys.home(k, RootRecord.SERVICE, libraryId);
    }

    static int serve(LibraryStore store, String[] args, String baseUrl, String model) throws Exception {
        String host = "127.0.0.1"; int port = LibrarianDaemon.DEFAULT_PORT; int hour = 3; Path log = null; int door = -1; String vouchedBy = null, serviceAt = null, libraryId = null, keyRoad = null; long epoch = 0; Path relays = null;
        try {
            for (int i = 2; i < args.length; i++) {
                switch (args[i]) {
                    case "--vouched-by" -> vouchedBy = flagValue(args, i++);   // the account service this library runs under (0.8.0): it starts the library with this, a person does not
                    case "--service-at" -> serviceAt = flagValue(args, i++);   // where a library in a container reaches the service it runs under: through its node
                    case "--relays" -> relays = Path.of(flagValue(args, i++));   // a library in a container with no network: its node's sockets are in this folder
                    case "--epoch" -> epoch = Long.parseLong(flagValue(args, i++));   // which start of the library this is, by the service's count
                    case "--library-id" -> libraryId = flagValue(args, i++);   // the library the service means: a folder that holds another one is not served
                    case "--key" -> keyRoad = flagValue(args, i++);   // an encrypted library: how its service hands it its key ("stdin", or "socket" in its relays folder), never the key itself
                    case "--host" -> host = flagValue(args, i++);
                    case "--port" -> port = flagInt(args, i++);
                    case "--door" -> door = flagInt(args, i++);   // the shared door, on loopback, for a relay only (researchzosho share)
                    case "--crew-hour" -> { hour = flagInt(args, i++); if (hour > 23) { System.err.println("--crew-hour takes 0 to 23 (the hour nightly maintenance runs), or a negative number to turn it off"); return 2; } }
                    case "--no-crews" -> hour = -1;
                    case "--log" -> log = HomeMove.relocated(Path.of(flagValue(args, i++)));   // a unit written before the move still names the old folder
                    default -> { System.err.println("unknown option " + args[i]); return 2; }
                }
            }
        } catch (IllegalArgumentException e) {
            System.err.println("usage: researchzosho serve [--host H] [--port N] [--door N] [--crew-hour H|--no-crews] [--log FILE] — " + e.getMessage()); return 2;
        }
        if (keyRoad != null) {   // its key, read before anything of the library is opened, and held as the key of its home's parts too (stage 3)
            try { takeKey(keyRoad, libraryId, vouchedBy, relays, System.in, store.root()); }
            catch (IOException e) { System.err.println(e.getMessage()); return 2; }
        }
        DriveClient.service = true;   // this process's lines go to the service's log, not to a person's terminal
        if (log != null) {
            // the service's own log: rotated at 20MB on start (and nightly), appended otherwise
            Files.createDirectories(log.getParent());
            Service.rotate(log, 20L * 1024 * 1024);
            var ps = new PrintStream(Files.newOutputStream(log, StandardOpenOption.CREATE, StandardOpenOption.APPEND), true, StandardCharsets.UTF_8);
            System.setOut(ps); System.setErr(ps);
        } else if (Logs.wantsStdout(false)) Logs.toStdout();   // no terminal (a container, a cloud runner), or the setting says so: the log on stdout
        if (libraryId != null && Files.isRegularFile(store.libraryFile()) && !store.identity().id().equals(libraryId)) {
            System.err.println("The folder " + store.root() + " holds the library " + store.identity().id() + ", not " + libraryId + ", so it is not served.");
            return 2;
        }
        if (vouchedBy != null && relays != null) RELAYS = Relays.inside(relays, Config.get(Relays.SPEC), host, port);   // its ways out and its way in, before anything asks
        if (vouchedBy != null) return serveVouched(store, host, port, baseUrl, model, hour, vouchedBy, serviceAt, epoch);
        store = ConvertingDoor.atServeStart(store, host, port);   // a conversion the person asked for (or one a stop left half done): before the library is opened, behind a door that says how far it has come
        // a model server of this machine's own, installed by an earlier release: bring it up to this one (the embeddings server beside the model)
        try { String up = ModelServer.upgrade(System.out); if (up.startsWith("!")) System.out.println("  model server not upgraded: " + up.substring(1)); } catch (Exception ignored) { }
        // LaBSE's and the embeddings server's containers stop when nothing used them for their idle time (round C2)
        try { ModelsAwake.watchContainers(); } catch (RuntimeException ignored) { }
        // and one an earlier release saved with a stop command that stops nothing: put right, once
        try { String fixed = ModelServer.repairStop(); if (!fixed.isEmpty()) System.out.println(fixed.startsWith("!") ? "  model server not repaired: " + fixed.substring(1) : "  model server repaired: " + fixed + "."); } catch (Exception ignored) { }
        // the new version's table of models, read against this machine as it is today: said, never acted on
        try { String sm = ModelServer.suggestionNotice(); if (!sm.isEmpty()) System.out.println("  " + sm); } catch (Exception ignored) { }
        // what an update owes the library: things an earlier version saved wrongly are fixed by this one, once per version
        try { Repairs.Outcome fixed = Repairs.onceFor(store, Version.number() == null ? "dev" : Version.number()); if (fixed != null && !fixed.repaired().isEmpty()) { System.out.println("  repaired after the update: " + fixed.summary()); for (String r : fixed.repaired()) System.out.println("    " + r); } } catch (Exception e) { System.out.println("  repair skipped: " + e.getMessage()); }
        LibrarianDaemon d = LibrarianDaemon.start(store, host, port, baseUrl, model, hour, door);
        SearchByMeaning.lookInBackground();   // the library looks once at start, so its first status knows; no request waits on the look
        Service.recordPid(store);
        // a release that scores translations sets its scorers up itself after an update: in the background, where they are missing and the disk has the room
        // the helpers installed from the build follow the release: a changed script is copied over and said in one line (0.7.0)
        try { String rl = LikenessHelper.refresh(); if (!rl.isEmpty()) System.out.println("  likeness helper: " + rl); String rm = TranslationScores.refreshMetricxScript(); if (!rm.isEmpty()) System.out.println("  translation scorers: " + rm); String rc = ComicHelper.refresh(); if (!rc.isEmpty()) System.out.println("  comic helper: " + rc); } catch (RuntimeException ignored) { }   // the comic helper only follows the release here: it is set up on a person's yes, never by the service
        ComicTranslation.sweepWork();   // the folders that comic runs killed by force left in the temporary folder: removed where no process holds their lock
        try { String sc = TranslationScores.setupInBackground("the daemon started and found them missing"); if (!sc.isEmpty()) { System.out.println("  translation scorers: " + sc); Crews.log(store, "upgrade", "translation scorers: " + sc, 0); } } catch (Exception ignored) { }   // the service's record in the state dir, or inside this library when another daemon holds that
        try { String lk = LikenessHelper.setupInBackground("the daemon started and found it missing"); if (!lk.isEmpty()) System.out.println("  likeness helper: " + lk); } catch (RuntimeException ignored) { }
        var id = store.identity();
        System.out.println("The Librarian is at " + d.url() + "  (" + id.id() + " — " + id.name() + ", contract " + LibraryProtocol.CONTRACT + ")");
        System.out.println("  drive " + baseUrl + Crews.driveLine(baseUrl));
        System.out.println("  research runs: " + d.describeWorkers());
        System.out.println(hour < 0 ? "  nightly maintenance: off" : "  nightly maintenance: daily at " + String.format("%02d:00", hour) + " local (catalog/crews.log)");
        System.out.println("  tokens: researchzosho reader token <did>");
        for (String m : Readiness.missing(store, host, port, baseUrl, Crews.driveAnswers(baseUrl))) System.out.println("  missing: " + m);   // each setting not made, in a sentence, before anyone finds out the hard way
        if (d.doorPort() >= 0) System.out.println("  shared door: http://127.0.0.1:" + d.doorPort() + "  (for a relay only; a relay's identity headers are trusted here and nowhere else)");
        Share.supervise(store, d).start();   // opens the door and runs the tunnel while `share` is on; nothing while it is off
        System.out.println("  " + Share.statusLine());
        System.out.println("  " + PhoneCli.statusLine());
        InstallCount.atServiceStart(System.out);   // the install count, a line; in the container image the notice itself, once (0.8.8)
        // a service: its pages start the day's check in the background, at most once a day (0.8.8); and it makes the check on its own, so one
        // whose nights are off, or whose machine is off at night, and whose pages nobody opens, still makes it (2026-12-16)
        // the update's own turn after each check it makes (2026-12-16): with nights off, or a night that did not come, a release is still taken
        LibraryStore served = store;
        Version.checksOnItsOwn(hour < 0 ? 0 : Updater.NIGHT_GRACE_MS, latest -> Updater.maybeAuto(served, latest));
        Updater.answering();   // it answers: an update that restarted it sees the new version come back
        d.join();
        String gaveUp = d.gaveUpLine();   // another process holds the library: said in one line, and an end that is not a success
        if (gaveUp != null) { System.err.println(gaveUp); return GAVE_UP; }
        return 0;
    }

    /** Runs the verb; returns the process exit code. */
    public static int run(String[] args, String baseUrl, String model) {
        Chrome.fromEnvironmentNow();   // the terminal speaks the language of its environment: the library's setting, else LANG
        // what this process is, said before it first opens the library: a single person's process writes it into its holder's entry with its use
        // lock, once. Said at the verb's own start below, it came after the vault's look just here had opened the library, so every real
        // process's entry said nothing and a conversion named each of them "another process of this program" (2026-12-11)
        UseLock.who(args.length > 1 ? args[1] : "");
        // whatever the verb changed, the vault (when the person has one) follows before the prompt comes back
        long before = 0; LibraryStore watched = null;
        try { watched = LibraryStore.open(); if (Vault.exists(watched)) before = Vault.newest(watched); } catch (Exception ignored) { }
        // a command that asks the model itself (the chat in a terminal, sharpen, perspectives…): while it runs, its calls go on the library's
        // ledger and are held to the library's caps as the service's are (0.8.5); serve sets its own. What was set before comes back after it
        boolean serves = args.length > 1 && args[1].equals("serve");
        LibraryStore outsideWas = SpendPurse.outside(), heldWas = Holds.library;
        if (!serves && watched != null) { SpendPurse.outsideWork(watched); Holds.serve(watched); }
        int rc;
        try { rc = dispatch(args, baseUrl, model); }
        finally { if (!serves && watched != null) { if (outsideWas != null) SpendPurse.outsideWork(outsideWas); else SpendPurse.outsideWorkEnds(watched); Holds.library = heldWas; } }
        boolean given = watched != null && NotHolder.why(watched.root()) != null;   // another process holds the library: nothing more is written into it
        if (watched != null && before != 0 && !given && !(args.length > 1 && args[1].equals("vault"))) { try { Vault.followUp(watched, before); } catch (Exception ignored) { } }
        return rc;
    }

    /**
     * Whether the verb needs a library that exists. `service status` and `service uninstall` do not: a person who deleted
     * their library can still see and remove the service.
     */
    static boolean needsLibrary(String[] args) {
        String verb = args.length > 1 ? args[1] : "";
        // updating replaces the program, not the library: a program that keeps ResearchZosho up to date asks before any library exists
        if (verb.equals("init") || verb.equals("update")) return false;
        // serving the heavy helpers to other machines: a machine that only serves them has no library of its own
        if (args.length > 3 && args[3].equals("serve") && (verb.equals("translate") && args[2].equals("scorers") || verb.equals("images") && args[2].equals("likeness"))) return false;
        // the comic helper is the machine's, kept beside the settings: its status and its set-up come before any library (a file called comics is still a file to translate)
        if (verb.equals("translate") && args.length > 2 && args[2].equals("comics") && !Files.exists(Path.of(args[2]))) return false;
        return !verb.equals("service") || args.length > 2 && args[2].equals("install");
    }

    /** Whether the command sets or unsets one of the account service's own settings ({@code settings set accounts on}). */
    /**
     * A setting of the machine that a fresh install sets before it has a library (0.8.8): the install count, which the installers say how to
     * turn off, and the check for a newer version. Before, the command the installer named failed there with "no library", and armed the id.
     */
    static boolean machineSetting(String[] args) {
        if (args.length < 4 || !(args[2].equals("set") || args[2].equals("unset"))) return false;
        Settings.Setting s = Settings.named(args[3]);
        return s != null && (s.key().equals(InstallCount.SETTING) || s.key().equals("RESEARCHZOSHO_UPDATE"));
    }

    private static boolean accountsSetting(String[] args) {
        if (args.length < 4 || !(args[2].equals("set") || args[2].equals("unset"))) return false;
        Settings.Setting s = Settings.named(args[3]);
        return s != null && s.key().startsWith(AccountService.SETTING);
    }

    static int dispatch(String[] args, String baseUrl, String model) {
        if (args.length < 2) { System.err.print(USAGE); return 2; }
        String verb = args[1];
        if (verb.equals("--version") || verb.equals("version") || verb.equals("-V")) { System.out.println("researchzosho " + Version.string()); return 0; }
        // the command line from elsewhere: connected to a library on another computer, the verbs with a protocol call go over the wire
        // and the folder's verbs refuse; the library setting is an address then, so nothing below must open it as a folder
        try {
            if (verb.equals("connect")) return Remote.connect(args, System.out, System.err);
            if (verb.equals("take")) return LibraryArchive.take(args, System.out, System.err);   // a library an account service packed, opened as one's own (0.8.0)
            if (Remote.connected()) return Remote.run(args, System.out, System.err);
            // several accounts (0.8.0): the accounts command, and with the setting on, serve is the account service in place of one library's
            // daemon. A library the service starts is told so by a flag (--vouched-by), never by the setting, and goes on below as a library.
            if (verb.equals("accounts")) { try (ServiceChoices.Held held = ServiceChoices.forCommand(args)) { return AccountsCli.run(args, System.out, System.err); } }   // by the whole service's settings (0.8.11)
            if (verb.equals("node")) return AccountsCli.node(args, System.out, System.err);   // a node of an account service (0.8.0)
            if (verb.equals("serve") && AccountService.on() && !Arrays.asList(args).contains("--vouched-by")) return AccountsCli.serve(args, baseUrl, System.out, System.err);
        } catch (IOException e) { System.err.println(e.getMessage()); return 1; }
        // with accounts on, settings, models and status read the whole service's settings from its store and write them there (0.8.11)
        try (ServiceChoices.Held held = ServiceChoices.forCommand(args)) { return dispatchHere(args, baseUrl, model, verb); }
    }

    private static int dispatchHere(String[] args, String baseUrl, String model, String verb) {
        LibraryStore store = LibraryStore.open();
        if (verb.equals("setup")) {
            boolean yes = false, service = true, claude = true; int port = LibrarianDaemon.DEFAULT_PORT;
            for (int i = 2; i < args.length; i++) {
                switch (args[i]) {
                    case "--yes", "-y" -> yes = true;
                    case "--no-service" -> service = false;
                    case "--no-claude" -> claude = false;
                    case "--port" -> port = flagInt(args, i++);
                    default -> { System.err.println("usage: researchzosho setup [--yes] [--port N] [--no-service] [--no-claude]"); return 2; }
                }
            }
            try {
                return new Setup(new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)), System.out,
                        Setup.liveProbe(), Setup.liveActs(), yes).run(port, service, claude);
            } catch (Exception e) { System.err.println("setup: " + e.getMessage()); return 1; }
        }
        try {
            if (verb.equals("model")) return ModelServer.command(args, 2, System.out);   // the machine's model server: no library needed
            if (verb.equals("helpers")) return HelpersCli.run(args, 2);   // a machine that only serves the heavy helpers has no library of its own
            // several accounts (0.8.0): a machine set up only to serve accounts has no library of its own either, and its settings are set all
            // the same, with no library made: every settings command while accounts are on, and the accounts settings themselves
            if (verb.equals("settings") && !Files.isDirectory(store.root()) && (AccountService.on() || accountsSetting(args) || machineSetting(args))) return AccountsCli.settings(args, System.out, System.err);
            // and its model entries, which are settings too: what the service's start line says to run (the Gemini check, 2026-11-18); auto reads a library
            boolean entriesOnly = verb.equals("models") && !Files.isDirectory(store.root()) && AccountService.on() && !(args.length > 2 && args[2].equalsIgnoreCase("auto"));
            if (needsLibrary(args) && !entriesOnly && !Files.isDirectory(store.root())) {
                // an MCP client starting `researchzosho mcp` on a machine with no library (npx @wyrdsekai/researchzosho-mcp,
                // 2026-09-11) never sees a refusal on stdout: the library is made, and stderr says so
                if (verb.equals("mcp")) {
                    store.init();
                    System.err.println("[researchzosho-mcp] made a new library at " + store.root() + " (there was none; `researchzosho setup` names a model and a service)");
                } else {
                    System.out.println("no library at " + store.root() + " — run `researchzosho init` to create one");
                    if (verb.equals("status") && AccountService.on() && !AppSignIn.statusLine().isEmpty()) System.out.println("  " + AppSignIn.statusLine());
                    if (verb.equals("status")) for (String line : ServiceChoices.overruled()) System.out.println("  " + line);   // what this machine says otherwise than the whole service (0.8.11)
                    if (verb.equals("status")) { System.out.println("  " + InstallCount.statusLine()); System.out.println("  updates: " + Updater.modeLine()); }   // the count is the machine's, with or without a library (0.8.8)   // a machine that serves accounts alone: whether apps sign in (2026-12-05)
                    if (verb.equals("status")) for (String line : PersonNotice.forStatus()) System.out.println("  " + line);   // a message from the project, a newer version not taken by itself (0.8.11)
                    return verb.equals("status") ? 0 : 1;
                }
            }
            finishCuts(store, verb);   // a program that may write the library finishes the removals that were cut first (2026-12-07)
            switch (verb) {
                case "models" -> {
                    // the named models a run may use (add, remove, key, test, list), then which model to run on this card: measured, with the command that serves it
                    LibraryStore of = entriesOnly ? null : store;
                    if (args.length > 2 && Set.of("add", "set", "remove", "key", "test", "list", "auto", "lookup", "use").contains(args[2].toLowerCase())) return modelsCommand(of, args);
                    int rc = modelsCommand(of, new String[]{args[0], args[1], "list"});
                    System.out.println();
                    System.out.print(Arrays.asList(args).contains("--all") ? Models.describeAll() : Models.describeThisMachine());
                    return rc;
                }
                case "name" -> {
                    // the library's name, on its pages and in every answer; the folder's name until set
                    if (args.length < 3) { var id = store.identity(); System.out.println(id.name() + "  (" + id.id() + "; researchzosho name <a name…> changes it; the folder is " + store.root() + ")"); return 0; }
                    String n = String.join(" ", Arrays.copyOfRange(args, 2, args.length)).strip();
                    store.setName(n);
                    System.out.println(n.isEmpty() ? "the library is named after its folder again: " + store.identity().name() : "the library is now called " + store.identity().name() + " (catalog/library.md carries it; the pages show it after their next load)");
                    return 0;
                }
                case "init" -> {
                    store.init();
                    System.out.println("library created at " + store.root());
                    System.out.println("Research runs now save their drafts here.");
                }
                case "status" -> { status(store); String up = Version.updateNotice(); if (!up.isEmpty() && !PersonNotice.statusSaysTheUpdate()) System.out.println("\n" + up);   // said already, with this install's own step (0.8.11)
                    String again = up.isEmpty() ? "" : Jobs.beginsAgainOnUpdate(store, Chrome.now());   // before an update is taken: what begins again after it (0.8.5)
                    if (!again.isEmpty()) System.out.println(again);
                    // what an upgrade did to the search settings, said once
                    String searchAfter = Searx.afterUpgrade(); if (!searchAfter.isEmpty()) System.out.println("\n" + searchAfter);
                    String sm = ModelServer.suggestionNotice(); if (!sm.isEmpty()) System.out.println("\n" + sm); }
                case "repair" -> {
                    Repairs.Outcome o = Repairs.run(store);
                    System.out.println(o.summary());
                    for (String r : o.repaired()) System.out.println("  repaired: " + r);
                    for (String r : o.leftAlone()) System.out.println("  left alone: " + r);
                    return 0;
                }
                case "refresh" -> {
                    // what changed on disk since the last pass, and what is gone — seconds, where a rebuild re-embeds everything
                    int n = new LibrarianIndex(store).refresh(System.out::println);   // an index built by another embeddings server: what is done about it, said before the work
                    store.regenerateIndex();
                    System.out.println("refreshed " + n + " entr" + (n == 1 ? "y" : "ies") + " (changed or removed files); catalog/INDEX.md regenerated");
                    vectorsToTheEnd(store);
                    return 0;
                }
                case "rebuild" -> {
                    String blocker = LibrarianIndex.rebuildBlocker(Embeddings.configured());
                    if (blocker != null) { System.out.println("not rebuilt: " + blocker); return 1; }
                    System.out.println("rebuilding: every entry is indexed again (20 minutes for a thousand entries). researchzosho refresh takes only what changed");
                    int migrated = store.migrateReviewHashes();
                    int n = new LibrarianIndex(store).rebuild();
                    store.regenerateIndex();
                    System.out.println("re-indexed " + n + " entries; catalog/INDEX.md regenerated"
                            + (migrated > 0 ? "; " + migrated + " review signature(s) carried over to the current hash formula" : ""));
                    vectorsToTheEnd(store);
                }
                case "add" -> { return add(store, args); }
                case "translate" -> { return TranslateCli.translate(store, args); }
                case "glossary" -> { return TranslateCli.glossary(store, args); }
                case "images", "pictures" -> { return ImagesCli.run(store, args); }
                case "absorb" -> { return absorb(store, args); }
                case "holdings" -> { return holdings(store, args); }
                case "db" -> { return db(store, args); }
                case "remove" -> { return remove(store, args); }
                case "survey", "repo" -> { return survey(store, args); }
                case "items" -> { return items(store, args); }
                case "check", "reading", "bookmarks", "meeting" -> { return launch(store, args); }
                case "bridges" -> { return bridges(store, args); }
                case "concepts" -> {
                    // the concepts crew's step by hand: each finding without a concepts note gets one from the model, up to N
                    int n = args.length > 2 && args[2].matches("\\d+") ? Integer.parseInt(args[2]) : Concepts.PER_NIGHT;
                    var o = Concepts.fill(store, Concepts.driveExtractor(new DriveClient(baseUrl, model)), n);
                    System.out.println(o.asked() + " asked, " + o.filled() + " filled. The map now links each claim's subject to its concepts");
                }
                case "triples" -> {
                    // the triples crew's step by hand: the findings without a triple get one from the model, up to N
                    int n = args.length > 2 && args[2].matches("\\d+") ? Integer.parseInt(args[2]) : Triples.PER_NIGHT;
                    var o = Triples.fill(store, Triples.driveExtractor(new DriveClient(baseUrl, model)), n);
                    System.out.println(o.asked() + " asked, " + o.filled() + " filled. The map updates at the next nightly maintenance, or now with `researchzosho graph`");
                }
                case "get", "read", "established", "changes", "submit", "reports" -> {
                    if (args[1].equals("reports") && List.of(args).contains("--held")) { heldList(store, System.out); return 0; }   // the list the person asks for (HeldBack)
                    return Remote.run(args, System.out, System.err, Remote.local(store));
                }   // the same lines as when connected to a library elsewhere, through the same protocol calls
                case "help" -> {
                    if (args.length < 3) { System.out.print(USAGE); return 0; }
                    return Remote.run(args, System.out, System.err, Remote.local(store));   // help and words: the program's own documentation, as the chat's /help and library_help answer
                }
                case "ask" -> {
                    if (args.length < 3) { System.err.println("usage: researchzosho ask <question…>   — what the library holds on it, or holds_nothing"); return 2; }
                    String q = String.join(" ", Arrays.asList(args).subList(2, args.length));
                    System.out.println(LibraryPush.answerPackage(q, 6).stripTrailing());
                    Fields.Suggestion s = Fields.tell(store, q, "cli");   // once per question: the field is there if they want it
                    if (s != null) System.out.println("\n" + s.command(q));
                }
                case "map" -> {
                    if (args.length < 3) { System.err.println("usage: researchzosho map <name|id> [--depth N] [--k N]"); return 2; }
                    int depth = 1, k = 25; List<String> focus = new ArrayList<>();
                    for (int i = 2; i < args.length; i++) {
                        if (args[i].equals("--depth")) depth = flagInt(args, i++);
                        else if (args[i].equals("--k")) k = flagInt(args, i++);
                        else focus.add(args[i]);
                    }
                    System.out.print(Graph.render(Graph.build(store).around(String.join(" ", focus), depth, k)));
                }
                case "collection" -> {
                    String op = args.length > 2 ? args[2] : "list";
                    switch (op) {
                        case "list" -> { for (var e : Corpus.registered(store).entrySet()) System.out.println(e.getKey() + " — " + e.getValue()); }
                        case "add" -> { if (args.length < 5) { System.err.println("usage: researchzosho collection add <name> <folder>"); return 2; } try { Corpus.register(store, args[3], Path.of(args[4])); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 2; } System.out.println(Corpus.rescan(store)); }
                        case "rescan" -> System.out.println(Corpus.rescan(store));
                        default -> { System.err.println("usage: researchzosho collection list | add <name> <folder> | rescan"); return 2; }
                    }
                }
                case "research" -> { return research(store, args); }
                case "quick", "verify" -> { return Remote.run(args, System.out, System.err, Remote.local(store)); }   // the same lines as when connected to a library elsewhere
                case "jobs" -> { return jobs(store, args); }
                case "chat" -> { return chat(store, args, baseUrl, model); }
                case "stats" -> { return stats(store, args); }
                case "explain" -> { return explain(store, args); }
                case "sharpen" -> {
                    if (args.length < 3) { System.err.println("usage: researchzosho sharpen <question…>"); return 2; }
                    String q = String.join(" ", Arrays.asList(args).subList(2, args.length));
                    System.err.print("  … reading what the library holds, asking who studies this, writing the question"); System.err.flush();
                    Sharpen.Sharpened s;
                    try { s = Sharpen.run(store, Explain.drive(), Researcher.webTools(), q); }
                    catch (ProtocolError e) { System.err.println(); System.err.println(e.getMessage()); return 1; }
                    System.err.print("\r" + " ".repeat(90) + "\r");
                    System.out.print(Sharpen.text(s));
                    Path out = Path.of("sharpened-question.txt");
                    Files.writeString(out, s.researchQuestion(), StandardCharsets.UTF_8);
                    System.out.println("\nthe question to run is in " + out + " — edit it if you like, then send it:");
                    System.out.println("  researchzosho research ask \"$(cat " + out + ")\"" + (s.mode().equals("depth") ? " --depth" : "") + (s.size().equals("quick") ? " --quick" : ""));
                    System.out.println("  (or paste it into the Research page, or pass it to library_research)");
                    Fields.Suggestion f = Fields.tell(store, q, "cli");
                    if (f != null) System.out.println("\n" + f.offer() + " To research it that way, add --" + f.field() + " to the command above.");
                }
                case "embed" -> {
                    // the embeddings server: what is configured, and Text Embeddings Inference through Docker by hand
                    String op = args.length > 2 ? args[2] : "status";
                    switch (op) {
                        case "status" -> {
                            String e = Config.get("RESEARCHZOSHO_EMBED");
                            boolean off = e == null || e.isBlank() || e.equalsIgnoreCase("off") || e.equalsIgnoreCase("none");
                            ModelsAwake.Rest rest = off ? null : ModelsAwake.rest(e);   // asleep or starting: asked nothing, so it stays asleep
                            String at = rest == null ? "" : ModelsAwake.HH_MM.format(Instant.ofEpochMilli(rest.at()));
                            // one a model server starts on demand and has stopped: asked what it runs, never for a vector, which would start it (2026-12-04)
                            String behind = off || rest != null ? null : ProxyWake.said(ProxyWake.seen(e, Config.get("RESEARCHZOSHO_EMBED_MODEL", "embed")));
                            System.out.println("  embeddings server: " + (off ? "none (search is by words only)"
                                    : behind != null ? e + " " + behind
                                    : rest != null && rest.asleep() ? e + " asleep: the library stopped it at " + at + " after " + rest.minutes() + (rest.minutes() == 1 ? " minute" : " minutes") + " without a search, and the next search starts it again"
                                    : rest != null && rest.starting() ? e + " starting: the library is starting it for a search"
                                    : rest != null && rest.stopped() ? e + " stopped: its container is not running, and the next search starts it"
                                    : e + " " + (Embed.answers(e) ? "answers" : "does not answer" + (rest != null && rest.failed() ? "; its last start, at " + at + ", did not bring it up: " + rest.why() : ""))));
                            String made = Embed.state();
                            System.out.println("  docker container " + Embed.CONTAINER + ": " + made + (Searx.haveDocker() ? "; image for this machine: " + Embed.tag() : " (no docker here)"));
                            if (!made.equals("absent")) System.out.println("  network: " + (Embed.address().startsWith("http://127.0.0.1:")
                                    ? "it publishes a port of this machine and can reach the network (made before 0.8.3, or with no way out not holding); researchzosho embed start --again makes it again with no way out"
                                    : "no way out: it is on " + ModelServer.NETWORK + ", a Docker network with no route to anything but this machine, at " + Embed.address()));
                            System.out.println("  researchzosho embed start [port] [--cpu] starts one with Docker (" + Embed.MODEL + "); --again makes it again; embed test measures it.");
                            return 0;
                        }
                        case "start" -> {
                            if (!Helpers.localAllowed()) { System.out.println(Helpers.localRefusedSaid("the embeddings server")); return 1; }
                            boolean cpu = Arrays.asList(args).contains("--cpu");
                            int port = Embed.DEFAULT_PORT;
                            for (int i = 3; i < args.length; i++) if (args[i].matches("\\d+")) port = Integer.parseInt(args[i]);
                            if (!cpu && Searx.haveDocker() && !Embed.gpu()) {
                                System.out.println("no GPU that Docker can use here (an NVIDIA card with its container runtime, or an AMD or Intel chip). The CPU image runs the same model on one core — measured at a tenth of a chunk a second, so a library of a thousand documents takes more than a day to index. researchzosho embed start --cpu runs it anyway; an embeddings server on another machine (RESEARCHZOSHO_EMBED) is the better answer.");
                                return 1;
                            }
                            System.out.print("starting the embeddings server through docker (the model downloads on the first start)… "); System.out.flush();
                            String r = Arrays.asList(args).contains("--again") ? Embed.again(port, cpu) : Embed.start(port, cpu);
                            if (r.startsWith("!")) { System.out.println("no: " + r.substring(1)); return 1; }
                            Config.set("RESEARCHZOSHO_EMBED", r);
                            SearchByMeaning.reprobe();
                            if (!Embed.note.isEmpty()) System.out.println(Embed.note);
                            System.out.println("it answers at " + r + " (saved as RESEARCHZOSHO_EMBED; the container restarts with the machine). Search by meaning is on; researchzosho rebuild indexes the library with it.");
                            return 0;
                        }
                        case "stop" -> { String r = Embed.stop(); System.out.println(r.startsWith("!") ? r.substring(1) : "the embeddings server stopped (researchzosho embed start brings it back)"); return r.startsWith("!") ? 1 : 0; }
                        case "test" -> {
                            var e = Embeddings.configured();
                            if ("none".equals(e.modelId())) { System.out.println("no embeddings server is configured (researchzosho embed start)"); return 1; }
                            var texts = new ArrayList<String>();
                            for (int i = 0; i < 64; i++) texts.add(("The museum states that the gears of the mechanism were cut with hand files against a dividing plate, and the tooth profiles measured by computed tomography show triangular teeth of uneven pitch, entry " + i + ". ").repeat(4));
                            e.embedAll(texts.subList(0, 4));
                            long t0 = System.currentTimeMillis(); int got = 0;
                            for (var v : e.embedAll(texts)) if (v != null && v.length > 0) got++;
                            long ms = System.currentTimeMillis() - t0;
                            if (got < 64) { System.out.println("  " + (64 - got) + " of 64 texts came back without a vector: the server at " + e.modelId().replaceFirst("^.*@", "") + " is not answering embeddings (researchzosho embed status; docker logs " + Embed.CONTAINER + ")"); return 1; }
                            System.out.printf("  64 texts of about 350 tokens embedded in %d ms: %.0f texts a second (%s)%n", ms, 64000.0 / Math.max(1, ms), e.modelId());
                            return 0;
                        }
                        default -> { System.err.println("usage: researchzosho embed [status | start [port] [--cpu] | stop | test]"); return 2; }
                    }
                }
                case "settings" -> { return settingsCommand(store, args); }
                case "services" -> {   // the outside services and their keys: the table, or the check of every key set
                    if (args.length > 2 && args[2].equals("check")) {
                        System.out.println("Asking each service with a key whether it is accepted and what is left…");
                        List<OutsideServices.Result> rs = OutsideServices.check(store);
                        for (OutsideServices.Result r : rs) System.out.println("  " + r.service() + ": " + r.said());
                        System.out.println(Pages.keysChecked(rs));
                        return 0;
                    }
                    System.out.print(OutsideServices.text(store));
                    return 0;
                }
                case "spend" -> { return spendCommand(store); }
                case "podcast" -> { return podcastCommand(store, args); }
                case "owned" -> { return ownedCommand(store, args); }
                case "myshelf" -> { return myShelfCommand(store, args); }
                case "prefs" -> { return prefsCommand(store, args); }
                case "dna" -> { return dnaCommand(store, args); }
                case "react" -> { return reactCommand(store, args); }
                case "search" -> {
                    // search <words…> searches the shelves, as when connected to a library elsewhere; the backend's own words (status, start, stop, update, test, papers, in, open) keep their meaning
                    String op = args.length > 2 ? args[2] : "status";
                    if (!Set.of("status", "start", "stop", "update", "test", "papers", "in", "open").contains(op)) return Remote.run(args, System.out, System.err, Remote.local(store));
                    switch (op) {
                        case "status" -> {
                            String sk = Config.get(WebSearchTool.SERPER_KEY), pk = Config.get(WebSearchTool.SERPAPI_KEY), fk = Config.get(Firecrawl.KEY);
                            boolean serper = sk != null && !sk.isBlank(), serpapi = pk != null && !pk.isBlank();
                            System.out.println("  Google through Serper: " + (serper ? "a key is set; used first, paid per search" : "no key (RESEARCHZOSHO_SERPER_KEY)"));
                            System.out.println("  Google through SerpApi: " + (serpapi ? "a key is set; used " + (serper ? "when Serper does not answer" : "first") + ", paid per search" : "no key (RESEARCHZOSHO_SERPAPI_KEY)"));
                            String bk = Config.get("RESEARCHZOSHO_BRAVE_KEY");
                            System.out.println("  Brave Search API: " + (bk == null || bk.isBlank() ? "no key (RESEARCHZOSHO_BRAVE_KEY)" : "a key is set; used " + (serper || serpapi ? "after the Google key" : "first")));
                            String ep = WebSearchTool.endpoint();
                            boolean epAnswers = Searx.answers(ep);
                            System.out.println("  SearXNG: " + ep + " " + (epAnswers ? "answers" : "does not answer") + "; docker container " + Searx.CONTAINER + ": " + Searx.state() + (Searx.haveDocker() ? "" : " (no docker here)"));
                            // which of three its settings file is, every time: this version's own; this program's, to be written again; the person's, left as it is
                            String settingsSaid = Searx.settingsSaid();
                            if (!settingsSaid.isEmpty()) System.out.println("  " + settingsSaid);
                            // the person's own settings file that still loads the engines of a place the library avoids: said, with the one command; never
                            // rewritten unasked. This program's own file from before is written again at the next start, as the line above says, and gets no such note
                            String stillLoads = Searx.settingsAreThePersons() ? Searx.avoidedNote() : "";
                            if (!stillLoads.isEmpty()) System.out.println("  " + stillLoads);
                            String oldImage = Searx.haveDocker() ? Searx.imageNote() : "";   // an image fetched long ago: its readers of the engines are as old
                            if (!oldImage.isEmpty()) System.out.println("  " + oldImage);
                            // the library set to a SearXNG elsewhere that no longer answers, while the one on this machine does: say where the searches went and what to do
                            String local = WebSearchTool.defaultEndpoint();   // the usual address on this machine, as the search tool has it
                            if (!epAnswers && !ep.equals(local) && Searx.answers(local))
                                System.out.println("  The SearXNG on this machine answers at " + local + ", but the library is set to " + ep + ", so web searches have gone to the built-in fallback. "
                                        + "`researchzosho search start` points the library at the one on this machine and saves that.");
                            System.out.println("  built-in fallback: " + (WebSearchTool.fallbackOn() ? "on (RESEARCHZOSHO_FALLBACK_SEARCH=off turns it off)" : "off"));
                            System.out.println("  Pages through Firecrawl: " + (fk != null && !fk.isBlank() ? "a key is set; a page a plain fetch cannot read goes through Firecrawl's browser, paid per page" : "no key (RESEARCHZOSHO_FIRECRAWL_KEY)"));
                            String first = WebSearchTool.firstPlace();
                            System.out.println("  order: " + (first.isEmpty() ? "" : (first.equals("exa") ? "Exa" : "Tavily") + " (web_first), ") + (serper ? "Google through Serper, " : "") + (serpapi ? "Google through SerpApi, " : "") + "Brave, then SearXNG, then the fallback. `researchzosho search test \"a query\"` shows which one answers.");
                            System.out.println("  Places a run can pick besides the web: " + String.join(", ", placesWords()) + ". `researchzosho search in pubmed \"a query\"` searches one of them.");
                            System.out.println("  " + SearchTally.summary());
                            return 0;
                        }
                        case "start" -> {
                            boolean fresh = Arrays.asList(args).contains("--fresh");
                            int port = Searx.DEFAULT_PORT;
                            for (int i = 3; i < args.length; i++) if (args[i].matches("\\d+")) port = Integer.parseInt(args[i]);
                            System.out.print("starting SearXNG through docker… "); System.out.flush();
                            String r = Searx.start(port, fresh);
                            if (r.startsWith("!")) { System.out.println("no: " + r.substring(1)); return 1; }
                            Config.set("RESEARCHZOSHO_SEARXNG", r);
                            System.out.println("it answers at " + r + " (saved as RESEARCHZOSHO_SEARXNG; the container restarts with the machine)");
                            if (!Searx.settingsNote.isEmpty()) System.out.println("  " + Searx.settingsNote);
                            return 0;
                        }
                        case "update" -> {
                            int port = Searx.DEFAULT_PORT;
                            try { URI at = URI.create(WebSearchTool.endpoint()); if (at.getPort() > 0) port = at.getPort(); } catch (RuntimeException e) { /* the usual port */ }
                            for (int i = 3; i < args.length; i++) if (args[i].matches("\\d+")) port = Integer.parseInt(args[i]);
                            System.out.print("fetching the current SearXNG image and making the container again… "); System.out.flush();
                            String r = Searx.update(port);
                            if (r.startsWith("!")) { System.out.println("no: " + r.substring(1)); return 1; }
                            Config.set("RESEARCHZOSHO_SEARXNG", r);
                            System.out.println("it answers at " + r + " (the image is from " + Searx.imageMade() + ")");
                            if (!Searx.settingsNote.isEmpty()) System.out.println("  " + Searx.settingsNote);
                            return 0;
                        }
                        case "stop" -> { String r = Searx.stop(); System.out.println(r.startsWith("!") ? r.substring(1) : "SearXNG stopped (researchzosho search start brings it back)"); return r.startsWith("!") ? 1 : 0; }
                        case "test" -> {
                            if (args.length < 4) { System.err.println("usage: researchzosho search test <query…>"); return 2; }
                            String q = String.join(" ", Arrays.copyOfRange(args, 3, args.length));
                            var tool = new WebSearchTool();
                            var M = new ObjectMapper();
                            int b0 = WebSearchTool.BRAVE_USED.get(), s0 = WebSearchTool.SEARXNG_USED.get(), f0 = WebSearchTool.FALLBACK_USED.get(), g0 = WebSearchTool.SERPER_USED.get(), p0 = WebSearchTool.SERPAPI_USED.get();
                            long t0 = System.currentTimeMillis();
                            String r = tool.execute(M.createObjectNode().put("query", q).put("limit", 5));
                            String which = WebSearchTool.SERPER_USED.get() > g0 ? "Google through Serper" : WebSearchTool.SERPAPI_USED.get() > p0 ? "Google through SerpApi" : WebSearchTool.BRAVE_USED.get() > b0 ? "Brave" : WebSearchTool.SEARXNG_USED.get() > s0 ? "SearXNG" : WebSearchTool.FALLBACK_USED.get() > f0 ? "the built-in fallback" : "no backend";
                            System.out.println("answered by " + which + " in " + (System.currentTimeMillis() - t0) + " ms");
                            System.out.println(r);
                            return 0;
                        }
                        case "papers" -> {
                            if (args.length < 4) { System.err.println("usage: researchzosho search papers <query…>"); return 2; }
                            String q = String.join(" ", Arrays.copyOfRange(args, 3, args.length));
                            long t0 = System.currentTimeMillis();
                            ScholarSearch.ForAPerson r = ScholarSearch.forAPerson(q, 8);
                            if (!r.answered()) { System.err.println(r.text()); return 1; }
                            System.out.println("The search took " + (System.currentTimeMillis() - t0) + " ms.");
                            System.out.println(r.text());
                            return 0;
                        }
                        case "in" -> {
                            if (args.length < 5) {
                                System.err.println("usage: researchzosho search in <place> <query…>\n  Searches one place the way a run does and prints what came back. The places are: " + String.join(", ", Places.names()) + ".");
                                return 2;
                            }
                            String where = args[3].toLowerCase(Locale.ROOT), q = String.join(" ", Arrays.copyOfRange(args, 4, args.length));
                            boolean full = where.endsWith("+full");   // pubmed+full searches inside PubMed Central's open articles
                            if (full) where = where.substring(0, where.length() - 5);
                            long t0 = System.currentTimeMillis();
                            ObjectNode a = new ObjectMapper().createObjectNode().put("where", where).put("query", q).put("limit", 8);
                            if (full) a.put("full_text", true);
                            String r = Instruments.call(Instruments.forChat(store), "search", a);
                            System.out.println("The search took " + (System.currentTimeMillis() - t0) + " ms.");
                            System.out.println(forPerson(r == null ? "" : r));
                            String spent = placeSpend(where);
                            if (!spent.isEmpty()) System.out.println(spent);
                            return r == null || r.startsWith("ERROR") ? 1 : 0;
                        }
                        case "open" -> {
                            if (args.length < 4) { System.err.println("usage: researchzosho search open <address>\n  Reads an address the way a run reads it and prints the text: a PubMed Central article as its full text with its sections."); return 2; }
                            // the person's own address: their act, as with researchzosho add, so the run's lists are not applied and a page no model could check is shown, marked so
                            String r = new WebFetchTool().policy(ContentPolicy.person(null)).execute(new ObjectMapper().createObjectNode().put("url", args[3]));
                            System.out.println(forPerson(r));
                            return r.startsWith("ERROR") ? 1 : 0;
                        }
                        default -> { System.err.println("usage: researchzosho search [status | start [port] [--fresh] | stop | test <query…> | papers <query…> | in <place> <query…> | open <address>]"); return 2; }
                    }
                }
                case "youtube" -> {
                    // the field's own commands for a person: a search, a channel's uploads, a video, channels like one
                    String op = args.length > 2 ? args[2] : "";
                    if (!Video.installed()) { System.err.println("The video helper is not installed: researchzosho video install"); return 1; }
                    var M = new ObjectMapper();
                    String rest = args.length > 3 ? String.join(" ", Arrays.copyOfRange(args, 3, args.length)) : "";
                    switch (op) {
                        case "search" -> { if (rest.isBlank()) { System.err.println("usage: researchzosho youtube search <words…>"); return 2; } System.out.println(forPerson(new VideoSearchTool().execute(M.createObjectNode().put("query", rest).put("limit", 10)))); return 0; }
                        case "channels" -> { if (rest.isBlank()) { System.err.println("usage: researchzosho youtube channels <words…>"); return 2; } System.out.println(forPerson(new VideoSearchTool().execute(M.createObjectNode().put("query", rest).put("kind", "channels").put("limit", 10)))); return 0; }
                        case "uploads" -> {
                            if (rest.isBlank()) { System.err.println("usage: researchzosho youtube uploads <channel> [--all] [--match <words…>]"); return 2; }
                            List<String> words = new ArrayList<>(Arrays.asList(rest.split(" ")));
                            boolean all = words.remove("--all");
                            String match = ""; int at = words.indexOf("--match");
                            if (at >= 0) { match = String.join(" ", words.subList(at + 1, words.size())).strip(); words = words.subList(0, at); }
                            String channel = String.join(" ", words).strip();
                            if (channel.isEmpty()) { System.err.println("usage: researchzosho youtube uploads <channel> [--all] [--match <words…>]"); return 2; }
                            ObjectNode o = M.createObjectNode().put("channel", channel);
                            if (all) o.put("all", true);
                            if (!match.isEmpty()) o.put("match", match);
                            System.out.println(forPerson(new ChannelUploadsTool().execute(o))); return 0;
                        }
                        case "video" -> { if (rest.isBlank()) { System.err.println("usage: researchzosho youtube video <address> [--transcript]"); return 2; }
                            boolean t = rest.contains("--transcript"); System.out.println(forPerson(new VideoDetailsTool().execute(M.createObjectNode().put("video", rest.replace("--transcript", "").strip()).put("transcript", t)))); return 0; }
                        case "like" -> { if (rest.isBlank()) { System.err.println("usage: researchzosho youtube like <channel>"); return 2; } System.out.println(forPerson(new ChannelsLikeTool().execute(M.createObjectNode().put("channel", rest).put("limit", 15)))); return 0; }
                        default -> { System.err.println("usage: researchzosho youtube [search <words…> | channels <words…> | uploads <channel> [--all] [--match <words…>] | video <address> [--transcript] | like <channel>]"); return 2; }
                    }
                }
                case "video" -> {
                    // the keyless YouTube route: a WARP tunnel and a token provider through Docker, yt-dlp beside them
                    String op = args.length > 2 ? args[2] : "status";
                    switch (op) {
                        case "status" -> { System.out.print(Video.status()); return 0; }
                        case "install" -> {
                            System.out.println("Setting up the video helper: wgcf and Deno (both MIT) are downloaded, a Cloudflare WARP device is registered (no account), yt-dlp is installed into " + Video.dir().resolve("venv") + ", and the two containers are started.");
                            System.out.println("YouTube is read the way a browser reads it, through the tunnel only. This is against YouTube's terms and breaks when YouTube changes its pages; the helper paces itself and says so when it is refused.");
                            System.out.print("working… "); System.out.flush();
                            String r = Video.install();
                            if (r.startsWith("!")) { System.out.println("no: " + r.substring(1)); return 1; }
                            System.out.println("done. YouTube answers through " + r + " (the containers restart with the machine). `researchzosho video test <words>` runs one search.");
                            return 0;
                        }
                        case "start" -> {
                            System.out.print("starting the tunnel and the token provider… "); System.out.flush();
                            String r = Video.start();
                            if (r.startsWith("!")) { System.out.println("no: " + r.substring(1)); return 1; }
                            System.out.println("YouTube answers through " + r);
                            return 0;
                        }
                        case "stop" -> { String r = Video.stop(); System.out.println(r.startsWith("!") ? r.substring(1) : "the video helper is stopped (researchzosho video start brings it back)"); return r.startsWith("!") ? 1 : 0; }
                        case "test" -> {
                            if (args.length < 4) { System.err.println("usage: researchzosho video test <words…>"); return 2; }
                            String q = String.join(" ", Arrays.copyOfRange(args, 3, args.length));
                            long t0 = System.currentTimeMillis();
                            String r = Video.test(q, 5);
                            if (r.startsWith("!")) { System.out.println("no: " + r.substring(1)); return 1; }
                            System.out.println("YouTube answered through the tunnel in " + (System.currentTimeMillis() - t0) + " ms:\n" + r);
                            return 0;
                        }
                        case "saw" -> {   // the moment in the videos the library has read, from what was said or seen
                            if (args.length < 4) { System.err.println("usage: researchzosho video saw <what you remember…>"); return 2; }
                            ObjectNode a = new ObjectMapper().createObjectNode(); a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
                            System.out.println(new LibraryProtocol(store).video(a.put("op", "saw").put("query", String.join(" ", Arrays.copyOfRange(args, 3, args.length)))).path("summary").asText());
                            return 0;
                        }
                        case "look" -> {   // the look at a video at any address: its frames and transcript read, and the question answered from them
                            if (args.length < 4) { System.err.println("usage: researchzosho video look <video address> [what to look for…] [--sparse]"); return 2; }
                            List<String> lookWords = new ArrayList<>(Arrays.asList(args).subList(4, args.length)); boolean sparse = lookWords.remove("--sparse");
                            ObjectNode a = new ObjectMapper().createObjectNode(); a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
                            System.out.println(new LibraryProtocol(store).video(a.put("op", "look").put("video", args[3]).put("what", String.join(" ", lookWords)).put("sparse", sparse)).path("summary").asText());
                            return 0;
                        }
                        case "sift" -> {   // the funnel over a kept pool: every candidate's thumbnail and first sheet judged by the model that reads pictures, the survivors best first
                            if (args.length < 4) { System.err.println("usage: researchzosho video sift <what you remember, one thing after another…> [--from <the pool's key>] [--limit N] [--page 2]"); return 2; }
                            List<String> words = new ArrayList<>(Arrays.asList(args).subList(3, args.length));
                            ObjectNode a = new ObjectMapper().createObjectNode(); a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
                            for (String flag : List.of("--from", "--limit", "--page")) {
                                int at = words.indexOf(flag);
                                if (at < 0 || at + 1 >= words.size()) continue;
                                String v = words.get(at + 1); words.remove(at + 1); words.remove(at);
                                switch (flag) {
                                    case "--from" -> a.put("from", v);
                                    case "--limit" -> a.put("limit", v.matches("\\d+") ? Integer.parseInt(v) : 0);
                                    default -> a.put("page", v.matches("\\d+") ? Integer.parseInt(v) : 1);
                                }
                            }
                            a.put("what", String.join(" ", words));
                            System.out.println("Sifting the candidates: each one's thumbnail, then the first storyboard sheet of those that pass, judged by the model that reads pictures. It takes a second or two a thumbnail and about ten a sheet, so two hundred candidates take up to half an hour; --limit sets how many are taken.");
                            System.out.println(new LibraryProtocol(store).video(a.put("op", "sift")).path("summary").asText());
                            return 0;
                        }
                        case "candidates" -> {   // the candidate pool for a remembered video: the thing's name per language, the program's own searches and listings, best fit first
                            if (args.length < 4) { System.err.println("usage: researchzosho video candidates <the thing made or shown, once per language, comma-separated…> [--remembered \"what happens in it; what is seen; what is heard\"] [--before 2025-11] [--after 2023-01] [--minutes 5-40] [--language ja] [--exclude id,id] [--page 2]"); return 2; }
                            List<String> words = new ArrayList<>(Arrays.asList(args).subList(3, args.length));
                            ObjectNode a = new ObjectMapper().createObjectNode(); a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
                            for (String flag : List.of("--remembered", "--before", "--after", "--minutes", "--language", "--exclude", "--page")) {
                                int at = words.indexOf(flag);
                                if (at < 0 || at + 1 >= words.size()) continue;
                                String v = words.get(at + 1); words.remove(at + 1); words.remove(at);
                                switch (flag) {
                                    case "--remembered" -> a.put("remembered", v);
                                    case "--before" -> a.put("before", v);
                                    case "--after" -> a.put("after", v);
                                    case "--language" -> a.put("language", v);
                                    case "--exclude" -> a.put("exclude", v);
                                    case "--page" -> a.put("page", v.matches("\\d+") ? Integer.parseInt(v) : 1);
                                    default -> { String[] mm = v.split("-", 2); if (mm[0].matches("\\d+")) a.put("minutes_min", Integer.parseInt(mm[0])); if (mm.length > 1 && mm[1].matches("\\d+")) a.put("minutes_max", Integer.parseInt(mm[1])); }
                                }
                            }
                            a.put("things", String.join(" ", words));
                            System.out.println("Gathering the candidates: deep searches, the pages that describe a video in the words you remember when you give them, the Data API in date order when a key is set, the other indexes, whole channels, and your watch history first. It takes ten to twenty minutes. The answer ends with the pool's key: researchzosho video sift <what you remember> --from <that key> judges each candidate's pictures next.");
                            System.out.println(new LibraryProtocol(store).video(a.put("op", "candidates")).path("summary").asText());
                            return 0;
                        }
                        case "picture" -> {   // the picture in your head, looked for through the frames: a run of the library's
                            if (args.length < 4) { System.err.println("usage: researchzosho video picture <what you remember seeing…> [--kinds person,thing,place,text]"); return 2; }
                            List<String> words = new ArrayList<>(Arrays.asList(args).subList(3, args.length));
                            ObjectNode a = new ObjectMapper().createObjectNode(); a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
                            int at = words.indexOf("--kinds"); ArrayNode kinds = a.putArray("kinds"); List<String> kindList = new ArrayList<>();
                            if (at >= 0 && at + 1 < words.size()) { for (String k : words.get(at + 1).split(",")) if (!k.isBlank()) { kinds.add(k.strip()); kindList.add(k.strip()); } words.remove(at + 1); words.remove(at); }
                            boolean here = words.remove("--here");   // --here: in this terminal, now, with the phases printed; else filed as one of the library's runs
                            if (here) {
                                System.out.println("Looking through the frames of the videos the library has read, here, in this terminal. It takes a few minutes a video.");
                                System.out.println(VideoRecall.picture(store, String.join(" ", words), kindList, line -> System.out.println("  " + line), () -> false));
                                return 0;
                            }
                            System.out.println(new LibraryProtocol(store).video(a.put("op", "picture").put("description", String.join(" ", words))).path("summary").asText());
                            return 0;
                        }
                        default -> { System.err.println("usage: researchzosho video [status | install | start | stop | test <words…> | saw <what you remember…> | look <video address> [what to look for…] [--sparse] | candidates <the thing, once per language, comma-separated…> [--before 2025-11] [--after 2023-01] [--minutes 5-40] [--exclude id,id] [--page 2] | picture <what you remember seeing…> [--kinds person,thing,place,text]"); return 2; }
                    }
                }
                case "patents" -> {
                    // prior art from the patent office's own records: the pool of a class, the reading of its abstracts, the claims
                    String usage = "usage: researchzosho patents pool <classification symbols…> [--from 2005] [--to 2015] --feature \"<a feature, with the words that would name it>\" [--feature …] [--exclude number,number] [--page 2]\n"
                            + "       researchzosho patents abstracts [the pool's key] [--limit N]\n"
                            + "       researchzosho patents claims [the pool's key | patent numbers…] [--feature …] [--limit N]";
                    String op = args.length > 2 ? args[2] : "";
                    if (!List.of("pool", "abstracts", "claims").contains(op)) { System.err.println(usage); return 2; }
                    List<String> words = new ArrayList<>(Arrays.asList(args).subList(3, args.length));
                    ObjectNode a = new ObjectMapper().createObjectNode().put("op", op); a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
                    ArrayNode features = new ObjectMapper().createArrayNode();
                    for (int at = words.indexOf("--feature"); at >= 0 && at + 1 < words.size(); at = words.indexOf("--feature")) { features.add(words.get(at + 1)); words.remove(at + 1); words.remove(at); }
                    if (!features.isEmpty()) a.set("features", features);
                    for (String flag : List.of("--from", "--to", "--exclude", "--page", "--limit")) {
                        int at = words.indexOf(flag);
                        if (at < 0 || at + 1 >= words.size()) continue;
                        String v = words.get(at + 1); words.remove(at + 1); words.remove(at);
                        switch (flag) {
                            case "--from" -> { if (op.equals("pool")) a.put("from_year", v.matches("\\d+") ? Integer.parseInt(v) : 0); else a.put("from", v); }
                            case "--to" -> a.put("to_year", v.matches("\\d+") ? Integer.parseInt(v) : 0);
                            case "--exclude" -> a.put("exclude", v);
                            case "--limit" -> a.put("limit", v.matches("\\d+") ? Integer.parseInt(v) : 0);
                            default -> a.put("page", v.matches("\\d+") ? Integer.parseInt(v) : 1);
                        }
                    }
                    switch (op) {
                        case "pool" -> {
                            if (words.isEmpty()) { System.err.println(usage); return 2; }
                            a.put("classes", String.join(",", words));
                            System.out.println("Enumerating the class from the European Patent Office's own records, page by page to the end. A class of a thousand publications takes two to five minutes. The answer ends with the pool's key: researchzosho patents abstracts <that key> reads the abstracts next.");
                        }
                        case "abstracts" -> {
                            if (!words.isEmpty() && !a.has("from")) a.put("from", words.get(0));
                            System.out.println("Reading the abstracts of the pool with the library's model, twenty to a call, about ten seconds a call. The answer lists the patent families that pass; researchzosho patents claims <the pool's key> reads their claims next.");
                        }
                        default -> {
                            if (words.size() == 1 && words.get(0).matches("(\\d{4}-\\d{2}-\\d{2}-)?[0-9a-f]{16}") && !a.has("from")) a.put("from", words.get(0));
                            else if (!words.isEmpty()) a.put("publications", String.join(",", words));
                            System.out.println("Reading the claims from the patent office's own full text, or from Google Patents' copy of the office's record where the office holds none, about twenty seconds a patent family.");
                        }
                    }
                    try { System.out.println(new LibraryProtocol(store).patents(a).path("summary").asText()); }
                    catch (ProtocolError e) { System.err.println(e.getMessage()); return 2; }
                    return 0;
                }
                case "bedrock" -> { return BedrockCli.run(args); }
                case "records" -> {
                    // the record sources: what is searched, what needs a key, and a live test of one
                    String op = args.length > 2 ? args[2] : "list";
                    if ("test".equals(op) && args.length > 4) {
                        var src = RecordSources.named(args[3]);
                        if (src == null) { System.err.println("no record source \"" + args[3] + "\". researchzosho records lists them"); return 2; }
                        if (!RecordSources.usable(src)) { System.err.println(src.name() + " needs a key: researchzosho records key " + src.id() + " <key>  (a free key from " + src.keyFrom() + ")"); return 2; }
                        String q = String.join(" ", Arrays.copyOfRange(args, 4, args.length));
                        try { System.out.println(RecordSources.render(src, q, RecordSources.search(src, q, 0, 0, 5, RecordSources.LIVE))); return 0; }
                        catch (Exception e) { System.err.println(src.name() + " did not answer: " + e.getMessage()); return 1; }
                    }
                    if ("login".equals(op) && args.length > 3) {
                        // a source whose key is a login: open the address, approve, paste the address you land on
                        var src = RecordSources.named(args[3]);
                        if (src == null || src.keyLogin().isBlank()) { System.err.println(src == null ? "no record source \"" + args[3] + "\"" : src.name() + " has no login; its key is set with: researchzosho records key " + src.id() + " <key>"); return 2; }
                        for (int i = 4; i + 1 < args.length; i++) if (args[i].equals("--app")) Config.set(src.appName(), args[i + 1].strip());
                        String app = Config.get(src.appName());
                        if (app == null || app.isBlank()) { System.err.println(src.name() + " needs an application key once: " + src.appFrom() + "\n  then: researchzosho records login " + src.id() + " --app <the application's key>"); return 2; }
                        System.out.println("1. Open this address in a browser where you are signed in to " + src.name() + ", and approve:\n\n   " + src.keyLogin().replace("{app}", URLEncoder.encode(app.strip(), StandardCharsets.UTF_8))
                                + "\n\n2. Paste the whole address of the page you land on here, and press Enter:");
                        String pasted = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
                        String token = RecordSources.tokenFrom(pasted);
                        if (token.isEmpty()) { System.err.println("that address has no access_token in it; nothing was saved"); return 1; }
                        Config.set(src.keyName(), token);
                        long hours = RecordSources.hoursFrom(pasted);
                        System.out.println("signed in" + (hours > 0 ? "; it lasts " + hours + " hour(s), then sign in again the same way" : "") + ". Try it: researchzosho records test " + src.id() + " <a name>");
                        return 0;
                    }
                    if ("key".equals(op) && args.length > 4) {
                        var src = RecordSources.named(args[3]);
                        if (src == null || src.keyName() == null || src.keyName().isBlank()) { System.err.println(src == null ? "no record source \"" + args[3] + "\"" : src.name() + " takes no key"); return 2; }
                        // each value typed, or read from a file with --file <path> (0.8.4: before, the word --file was saved as the key)
                        String keyUsage = "usage: researchzosho records key <source> <key | --file path> [<secret | --file path>]";
                        CommandValue.Given key = CommandValue.one(args, 4, "researchzosho records key");
                        if (!key.ok()) { System.err.println(key.refused() + (key.usage() ? "\n" + keyUsage + "\nNothing was changed." : "")); return key.usage() ? 2 : 1; }
                        CommandValue.Given secret = null;
                        int next = 4 + key.words();
                        if (src.exchangesAToken() && next < args.length) {
                            secret = CommandValue.one(args, next, "researchzosho records key");
                            if (!secret.ok()) { System.err.println(secret.refused() + (secret.usage() ? "\n" + keyUsage + "\nNothing was changed." : "")); return secret.usage() ? 2 : 1; }
                        }
                        Config.set(src.keyName(), key.value().strip());
                        // a source that wants a key and a secret: the secret is the second value
                        if (src.exchangesAToken()) {
                            if (secret == null) { System.out.println(src.name() + " needs two values, a key and a secret: researchzosho records key " + src.id() + " <key> <secret>. The key is saved; give the command again with both."); return 2; }
                            Config.set(src.secretName(), secret.value().strip());
                        }
                        System.out.println("saved" + (key.file().isEmpty() ? "" : "; the key was read from " + key.file()) + (secret == null || secret.file().isEmpty() ? "" : ", the secret from " + secret.file()) + ". Try it: researchzosho records test " + src.id() + " <a name>");
                        return 0;
                    }
                    if (!"list".equals(op)) { System.err.println("usage: researchzosho records [list | test <source> <query…> | key <source> <key | --file path> | login <source>]"); return 2; }
                    long ready = RecordSources.all().stream().filter(RecordSources::usable).count();
                    System.out.println("These are the collections of records that research runs can search by name, beyond a web search: newspapers, scanned books, archives, patents, family trees, code. "
                            + ready + " of " + RecordSources.all().size() + " can be searched now. Each line says what the collection holds, for which countries and years, and which kind of research uses it.\n"
                            + "  [on]   ready: a research run searches it when it fits the question.\n"
                            + "  [key]  needs a free key or a sign-in first; the line under it says where to get it and the command that saves it.\n"
                            + "To try one yourself: researchzosho records test <the name after the mark> <a name or a few words>, for example: researchzosho records test wikipedia-ja 森田勇\n");
                    for (var src : RecordSources.all()) {
                        boolean ok = RecordSources.usable(src);
                        System.out.println((ok ? "[on]  " : "[key] ") + src.id() + " — " + src.name() + (src.countries().isEmpty() ? "" : " [" + String.join(", ", src.countries()) + "]") + (src.years().isEmpty() ? "" : " " + src.years()) + (src.fields().isEmpty() ? "" : "  · " + String.join(", ", src.fields())) + (src.builtIn() ? "" : "  (yours)"));
                        System.out.println("      " + src.holds());
                        if (ok && src.hasAllowance()) System.out.println("      at most " + src.perRun() + " searches in one run: its monthly allowance is small");
                        if (ok && src.keyOptional() && Config.get(src.keyName()) == null) System.out.println("      works without a key; a free key lets it search more often: researchzosho records key " + src.id() + " <key>  (" + src.keyFrom() + ")");
                        if (!ok) System.out.println(src.keyLogin().isBlank() ? "      needs a key: researchzosho records key " + src.id() + " <key>  (a free key from " + src.keyFrom() + ")" : "      needs a sign-in: researchzosho records login " + src.id());
                    }
                    System.out.println("\nYou can add a collection of your own in the file " + RecordSources.ownFile() + ". The guide shows how, in the section \"Record sources\".");
                    return 0;
                }
                case "forums" -> {   // researchzosho forums <site> <words…> [--in r/name] [--days N] [--limit N] | forums <site> read <id or address>
                    if (args.length < 3) { System.err.println("usage: researchzosho forums <site> <words…> [--in r/name] [--days N] [--limit N]\n       researchzosho forums <site> read <id or address>\n  site: r/<name> or reddit (with --in r/<name>), or a Stack Exchange site: workplace, softwareengineering, stackoverflow, serverfault, superuser, askubuntu, …"); return 2; }
                    String site = args[2], in = "", mode = "threads", id = "";
                    int days = 730, limit = 10;
                    List<String> words = new ArrayList<>();
                    for (int i = 3; i < args.length; i++) {
                        switch (args[i]) {
                            case "--in" -> { if (i + 1 < args.length) in = args[++i]; }
                            case "--days" -> { if (i + 1 < args.length) days = Math.max(1, Integer.parseInt(args[++i])); }
                            case "--limit" -> { if (i + 1 < args.length) limit = Math.max(1, Math.min(ForumSearchTool.MOST, Integer.parseInt(args[++i]))); }
                            case "read" -> { if (words.isEmpty() && i + 1 < args.length) { mode = "read"; id = args[++i]; } else words.add(args[i]); }
                            default -> words.add(args[i]);
                        }
                    }
                    boolean reddit = Forums.isReddit(site) || !in.isEmpty();
                    if (reddit && !Forums.redditArchiveOn()) { System.out.println("Reddit is pointed at and never read on this library: the setting reddit_archive is off."); return 1; }
                    try {
                        if (mode.equals("read")) {
                            System.out.println(ForumSearchTool.readText(reddit ? Forums.redditThread(id) : Forums.stackThread(site, id), reddit));
                        } else {
                            String query = String.join(" ", words);
                            String subreddit = reddit ? (in.isEmpty() ? site : in) : "";
                            List<Forums.Topic> ts = reddit ? Forums.redditThreads(subreddit, query, days, limit) : Forums.stackThreads(site, query, limit);
                            System.out.println(ForumSearchTool.threadsText(ts, reddit ? "r/" + Forums.subredditName(subreddit) : Forums.stackSite(site) + ".stackexchange.com", query, reddit, days));
                            if (!ts.isEmpty()) System.out.println("Each thread is what one person wrote, and the votes are the crowd's reading of it. To read one in full: researchzosho forums " + site + " read " + ts.get(0).id());
                        }
                        String q = ForumSearchTool.quotaNote(reddit);
                        if (!q.isEmpty()) System.out.println(q.strip());
                        return 0;
                    } catch (IllegalArgumentException e) { System.err.println(e.getMessage() + "."); return 2;
                    } catch (Exception e) { System.err.println((reddit ? "The Arctic Shift archive" : "The Stack Exchange API") + " did not answer: " + e.getMessage()); return 1; }
                }
                case "sources" -> {
                    String op = args.length > 2 ? args[2] : "list";
                    switch (op) {
                        case "list" -> {   // the places the library mines, then the hosts trusted or refused
                            System.out.println(SourcesPage.chat(store, Patrons.Patron.PERSON, "sources list" + (Arrays.asList(args).contains("--off") ? " --off" : ""), "researchzosho sources"));
                            var rules = SourceRules.load(store);
                            if (rules.isEmpty()) { System.out.println("No host is trusted or refused yet: researchzosho sources trust <host> [why] or sources refuse <host> [why]."); return 0; }
                            System.out.println("Hosts trusted or refused:");
                            for (var r : rules.rules()) System.out.printf("  %-7s %-40s %s%n", r.kind(), r.host(), r.why());
                            System.out.println("  A trusted host counts as a primary source; a refused one is dropped from searches, and a claim resting only on it is dropped at review.");
                            return 0;
                        }
                        case "add", "remove", "restore", "show" -> { System.out.println(SourcesPage.chat(store, Patrons.Patron.PERSON, String.join(" ", Arrays.asList(args).subList(1, args.length)), "researchzosho sources")); return 0; }
                        case "trust", "refuse", "ban", "forget" -> {
                            if (op.equals("ban")) op = "refuse";   // the README says ban; the file says refuse; both work
                            if (args.length < 4) { System.err.println("usage: researchzosho sources " + op + " <host> [why]"); return 2; }
                            String why = args.length > 4 ? String.join(" ", Arrays.asList(args).subList(4, args.length)) : "";
                            try { SourceRules.set(store, op, args[3], why); } catch (IllegalArgumentException e) { System.err.println(e.getMessage()); return 2; }
                            System.out.println(op + " " + SourceRules.norm(args[3]) + (why.isEmpty() ? "" : " — " + why));
                            return 0;
                        }
                        default -> { System.err.println("usage: researchzosho sources [list [--off] | add <address> [--for words] [--field f] | remove <id> | restore <id> | show <id> | trust <host> [why] | refuse <host> [why] | forget <host>]"); return 2; }
                    }
                }
                case "export" -> {
                    String usage = "usage: researchzosho export <F-…|I-…|A-…> [--pdf|--docx|--md] [--brief] [--beginner|--familiar] [--out FILE]";
                    if (args.length < 3) { System.err.println(usage); return 2; }
                    String id = args[2]; boolean pdf = false, docx = false, brief = false; Explain.Rung rung = Explain.Rung.written; Path out = null;
                    try {
                        for (int i = 3; i < args.length; i++) {
                            switch (args[i]) {
                                case "--pdf" -> { pdf = true; docx = false; }
                                case "--docx", "--word" -> { docx = true; pdf = false; }
                                case "--md" -> { pdf = false; docx = false; }
                                case "--brief" -> brief = true;
                                case "--beginner" -> rung = Explain.Rung.beginner;
                                case "--familiar" -> rung = Explain.Rung.familiar;
                                case "--out" -> out = Path.of(flagValue(args, i++));
                                default -> { System.err.println(usage); return 2; }
                            }
                        }
                    } catch (IllegalArgumentException e) { System.err.println(usage); return 2; }
                    if ((pdf || docx) && !brief && rung == Explain.Rung.written && "investigation".equals(new LibraryProtocol(store).kindOf(id))) {   // a report as its page shows it, as the page's links save it
                        try { return saved(Export.report(store, id, docx ? Export.DOCX : Export.PDF, ""), out); }
                        catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
                    }
                    Explain.Reading reading = rung == Explain.Rung.written ? null : Explain.entry(store, Explain.drive(), id, rung, false);
                    Export.File f = pdf ? Export.pdf(store, id, reading, brief) : docx ? Export.docx(store, id, reading, brief) : Export.markdown(store, id, reading, brief);
                    if (out == null) out = Path.of(f.name());
                    Files.write(out, f.bytes());
                    System.out.println("wrote " + out + " (" + f.bytes().length + " bytes)");
                }
                case "report" -> {   // researchzosho report export <I-…> --pdf|--docx [--out FILE] [--in <language>]: a report as its page shows it
                    String usage = "usage: researchzosho report export <a report's id, I-…> --pdf|--docx [--out FILE] [--in <language>]\n"
                            + "  saves the report as a PDF or a Word file, as its page shows it: the answer, how each point was checked, the claims and the sources as links.\n"
                            + "  --in ja saves the Japanese translation the library keeps of it. Without --out the file goes in this folder, named after the report.";
                    if (args.length < 4 || !args[2].equals("export")) { System.err.println(usage); return 2; }
                    String id = Export.reportId(store, args[3]), fmt = null, in = ""; Path out = null;
                    try {
                        for (int i = 4; i < args.length; i++) {
                            switch (args[i]) {
                                case "--pdf" -> fmt = Export.PDF;
                                case "--docx", "--word" -> fmt = Export.DOCX;
                                case "--out" -> out = Path.of(flagValue(args, i++));
                                case "--in" -> in = flagValue(args, i++);
                                default -> { System.err.println(usage); return 2; }
                            }
                        }
                    } catch (IllegalArgumentException e) { System.err.println(usage); return 2; }
                    if (fmt == null) fmt = out != null && out.toString().toLowerCase(Locale.ROOT).endsWith(".docx") ? Export.DOCX : Export.PDF;
                    try { return saved(Export.report(store, id, fmt, in), out); }
                    catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
                }
                case "share" -> {
                    Share.Outcome o = Share.share(store, Arrays.asList(args).subList(2, args.length));
                    System.out.println(o.text());
                    return o.code();
                }
                case "phone" -> {   // the library from a phone: the phone door, pairing by a QR code, the paired phones (2026-11-25)
                    Share.Outcome o = PhoneCli.run(store, Arrays.asList(args).subList(2, args.length), System.out);
                    System.out.println(o.text());
                    return o.code();
                }
                case "web" -> {
                    String op = args.length > 2 ? args[2] : "status";
                    if (op.equals("signin") && args.length > 3 && (args[3].equals("on") || args[3].equals("off"))) {
                        if (args[3].equals("on") && Accounts.owner(store) == null) {
                            // the owner's own account first, or they are locked out of their own pages from any other computer
                            System.out.println("First, your own account, so you can sign in from any other phone or computer with your name and password.");
                            System.out.println(Accounts.setupOwner(store, List.of()));
                        }
                        Config.set(WebAccess.SIGNIN, args[3]);
                        System.out.println(args[3].equals("on")
                                ? "web.signin = on — a browser signs in with a name and password (or a passkey); without one it reads at the library's default level. On this computer your own browser is you (web.local = owner)."
                                : "web.signin = off — " + WebAccess.OPEN_NOTICE);
                        return 0;
                    }
                    if (op.equals("status") || op.equals("signin")) {
                        Accounts.Account owner = Accounts.owner(store);
                        System.out.println("web.signin = " + (WebAccess.signInRequired() ? "on — a browser signs in with a name and password" : "off — " + WebAccess.OPEN_NOTICE));
                        System.out.println("  your account: " + (owner == null ? "none yet (researchzosho account set)" : "\"" + owner.name() + "\", " + owner.ways()));
                        System.out.println("  pages: http://127.0.0.1:" + LibrarianDaemon.DEFAULT_PORT + "/ when the service runs on the default port");
                        return 0;
                    }
                    System.err.println("usage: researchzosho web [status | signin on|off]"); return 2;
                }
                case "keys" -> { return keys(store, args); }
                case "account" -> {
                    String op = args.length > 2 ? args[2] : "status";
                    switch (op) {
                        case "set" -> { System.out.println(Accounts.setupOwner(store, Arrays.asList(args).subList(3, args.length))); return 0; }
                        case "reset" -> {
                            if (Accounts.owner(store) == null) { System.out.println("There is no account to reset."); return 0; }
                            Accounts.reset(store, Accounts.OWNER);
                            System.out.println("Your password, passkeys and one-time code are taken away and every browser is signed out. Set a new password: researchzosho account set");
                            return 0;
                        }
                        case "status" -> {
                            Accounts.Account a = Accounts.owner(store);
                            if (a == null) { System.out.println("No account yet for the person who keeps this library. Make one: researchzosho account set   (then you sign in from any phone or computer with your name and password)"); return 0; }
                            System.out.println("You sign in as \"" + a.name() + "\" with " + a.ways() + "; " + (a.sessions().isEmpty() ? "no browser is signed in." : a.sessions().size() + (a.sessions().size() == 1 ? " browser is" : " browsers are") + " signed in."));
                            System.out.println("  Passkeys and the one-time code are added on the account page (Account, in the pages' menu). researchzosho account reset takes everything away.");
                            return 0;
                        }
                        default -> { System.err.println("usage: researchzosho account [status | set [--name <name> --password <password>] | reset]"); return 2; }
                    }
                }
                case "peer", "peers" -> { return peer(store, args); }
                case "seeks", "seek" -> { return seeks(store, args); }
                case "suggest" -> {
                    if (args.length >= 4 && List.of("taken", "dismissed", "later").contains(args[2].toLowerCase(Locale.ROOT))) {
                        Suggestions.Entry e = Suggestions.mark(store, args[3], args[2], args.length > 4 ? String.join(" ", Arrays.asList(args).subList(4, args.length)) : "");
                        if (e == null) { System.err.println("No suggestion " + args[3] + " is on the ledger. researchzosho suggest lists them."); return 2; }
                        System.out.println("Marked " + e.id() + " " + e.outcome() + ".");
                        Double brier = Suggestions.brier(Suggestions.all(store));
                        if (brier != null) System.out.println("Brier score over your marks: " + String.format(Locale.ROOT, "%.3f", brier) + " (0 is perfect, 0.25 is coin-tossing).");
                        return 0;
                    }
                    Judge judge = null;
                    try { if (Crews.driveAnswers(baseUrl)) judge = new Judge(new DriveClient(baseUrl, model)); } catch (RuntimeException ignored) { }
                    System.out.println(Suggestions.text(Suggestions.refresh(store, judge), Suggestions.all(store)));
                    return 0;
                }
                case "dossiers" -> { System.out.println(Dossiers.text(Dossiers.list(store))); return 0; }
                case "forecasts" -> {
                    String subject = args.length > 2 ? String.join(" ", Arrays.asList(args).subList(2, args.length)) : "";
                    System.out.println(Forecasts.text(subject.isBlank() ? Forecasts.all(store) : Forecasts.of(store, subject)));
                    return 0;
                }
                case "forecast" -> {
                    if (args.length < 4) { System.err.println("usage: researchzosho forecast <P-…> happened|did-not|void [a note…]   (scores a forecast once its date has passed; researchzosho forecasts lists them)"); return 2; }
                    Forecasts.Entry e;
                    try { e = Forecasts.score(store, args[2], args[3], args.length > 4 ? String.join(" ", Arrays.asList(args).subList(4, args.length)) : ""); }
                    catch (IllegalArgumentException x) { System.err.println(x.getMessage()); return 2; }
                    if (e == null) { System.err.println("No forecast " + args[2] + " is on the ledger. researchzosho forecasts lists them."); return 2; }
                    System.out.println("Scored " + e.id() + " as " + e.outcome() + ": " + e.text() + (e.percent() == null ? "" : " (the report said " + e.likelihood() + ", " + e.percent() + "%)") + ".");
                    Double brier = Forecasts.brier(Forecasts.of(store, e.subject()));
                    if (brier != null) System.out.println("Brier score over the scored forecasts on " + e.subject() + ": " + String.format(Locale.ROOT, "%.3f", brier) + " (0 is perfect, 0.25 is coin-tossing).");
                    return 0;
                }
                case "dossier" -> {
                    if (args.length < 3) { System.err.println("usage: researchzosho dossier <a person or an organisation> [--claims | --watch | --in <language>] [--pdf | --docx] [--out FILE]   (--claims files the dated events of their reports as claims; --in en reads it in English, --in ja in Japanese; --pdf or --docx saves it as a PDF or a Word file in this folder, or at --out)"); return 2; }
                    ObjectNode a = new ObjectMapper().createObjectNode();
                    a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
                    List<String> words = new ArrayList<>(Arrays.asList(args).subList(2, args.length));
                    boolean claims = words.remove("--claims"), watch = words.remove("--watch"), pdf = words.remove("--pdf"), docx = words.remove("--docx") | words.remove("--word");
                    String in = ""; int at = words.indexOf("--in"); if (at >= 0) { if (at + 1 >= words.size()) { System.err.println("--in needs a language, for example --in en or --in ja"); return 2; } in = words.get(at + 1); words.remove(at + 1); words.remove(at); }
                    Path out = null; int o = words.indexOf("--out"); if (o >= 0) { if (o + 1 >= words.size()) { System.err.println("--out needs the file to write, for example --out dossier.pdf"); return 2; } out = Path.of(words.get(o + 1)); words.remove(o + 1); words.remove(o); }
                    if (pdf || docx || out != null) {
                        String fmt = docx || (!pdf && out.toString().toLowerCase(Locale.ROOT).endsWith(".docx")) ? Export.DOCX : Export.PDF;
                        try { return saved(Export.dossier(store, String.join(" ", words), fmt, in), out); }
                        catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
                    }
                    a.put("subject", String.join(" ", words));
                    if (!in.isEmpty()) a.put("in", in);
                    if (claims) { a.put("op", "claims"); System.out.println(new LibraryProtocol(store).dossier(a).path("summary").asText()); return 0; }
                    if (watch) { a.put("op", "watch"); System.out.println(new LibraryProtocol(store).dossier(a).path("summary").asText()); return 0; }
                    System.out.println(new LibraryProtocol(store).dossier(a).path("markdown").asText());
                    return 0;
                }
                case "career" -> {
                    String usage = "researchzosho career, on its own, says where things stand for you.\nusage: researchzosho career board <an employer's name> [<its board's address> | --site <its website> | --size <how many people> | --forget] | provide <a resume, a LinkedIn file, a web address, or words> [--name <whose>] | reading | read | interview | answers | company [drop] <name> | keep-out [drop] <words> | search [--here] | companies | openings | like <id> [why] | pass <id> [why] | keep <company> | drop <company> | cut [again | <part> <words>] | town <country> | more | watch [on|off|now] | wants | want <topic> <decided|guess|open> <words> | evidence | list";
                    ObjectNode a = new ObjectMapper().createObjectNode();
                    a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
                    a.put("how", "researchzosho career");
                    boolean bare = args.length < 3 || args[2].startsWith("--");   // career on its own, or with only --name: where things stand
                    List<String> words = new ArrayList<>(bare ? (args.length > 2 ? Arrays.asList(args).subList(2, args.length) : List.of()) : Arrays.asList(args).subList(3, args.length));
                    String sub = bare ? "read" : args[2].toLowerCase(Locale.ROOT);
                    int at = words.indexOf("--name"); String whose = ""; if (at >= 0 && at + 1 < words.size()) { whose = words.get(at + 1); words.remove(at + 1); words.remove(at); }
                    boolean here = words.remove("--here");
                    String named = words.isEmpty() ? whose : String.join(" ", words);
                    LibraryProtocol lp = new LibraryProtocol(store);
                    try {
                    switch (sub) {
                        case "provide" -> {
                            if (words.isEmpty()) { System.err.println(usage); return 2; }
                            JsonNode r = lp.career(a.put("op", "provide").put("what", String.join(" ", words)).put("name", whose));
                            System.out.println(r.path("summary").asText());
                            if (r.path("added").asInt() > 0 && !r.path("kind").asText().equals("told")) System.out.println("Next, type researchzosho career reading to have the library write its reading of your working life. It takes a minute or two.");
                        }
                        case "reading" -> { System.out.println("The model is reading the facts. This takes a minute or two."); System.out.println(lp.career(a.put("op", "reading").put("seeker", named)).path("text").asText()); }
                        case "read" -> System.out.println(lp.career(a.put("op", "read").put("seeker", named)).path("text").asText());
                        case "wants" -> System.out.println(lp.career(a.put("op", "wants").put("seeker", named)).path("text").asText());
                        case "answers" -> { System.out.println("The model reads your answers again. This takes a minute or so."); System.out.println(lp.career(a.put("op", "resettle").put("seeker", named)).path("summary").asText()); System.out.println(lp.career(a.put("op", "read").put("seeker", named)).path("text").asText()); }
                        case "evidence" -> System.out.println(lp.career(a.put("op", "evidence").put("seeker", named)).path("text").asText());
                        case "want" -> {
                            int st = -1; for (int i = 1; i < words.size(); i++) if (!Career.state(words.get(i)).isEmpty()) { st = i; break; }
                            if (st < 1) { System.err.println(usage + "\nThe topics are: " + String.join(", ", Career.DIMENSIONS) + "."); return 2; }
                            a.put("op", "want").put("seeker", whose).put("dimension", String.join(" ", words.subList(0, st))).put("state", words.get(st)).put("want", String.join(" ", words.subList(st + 1, words.size())));
                            System.out.println(lp.career(a).path("summary").asText());
                        }
                        case "board" -> {   // an employer's board and openings, what the library keeps of it, and the person's word on it: the board's address, --site, --size, --forget
                            boolean forget = words.remove("--forget");
                            String site = "", size = "", address = "";
                            int si = words.indexOf("--site"); if (si >= 0) { if (si + 1 >= words.size() || words.get(si + 1).startsWith("--")) { System.err.println("--site takes the employer's website, for example --site example.com."); return 2; } site = words.get(si + 1); words.remove(si + 1); words.remove(si); }
                            int zi = words.indexOf("--size"); if (zi >= 0) { if (zi + 1 >= words.size() || !words.get(zi + 1).replace(",", "").matches("\\d{1,7}")) { System.err.println("--size takes how many people work there, for example --size 120."); return 2; } size = words.get(zi + 1).replace(",", ""); words.remove(zi + 1); words.remove(zi); }
                            for (String w : List.copyOf(words)) if (w.matches("(?i)https?://\\S+")) { address = w; words.remove(w); }
                            if (words.isEmpty() || words.stream().anyMatch(w -> w.startsWith("--"))) { System.err.println(usage + "\ncareer board <an employer's name> [<its board's or careers page's address>] [--site <its website>] [--size <how many people>] [--forget]"); return 2; }
                            a.put("op", "board").put("employer", String.join(" ", words)).put("address", address).put("site", site).put("forget", forget);
                            if (!size.isEmpty()) a.put("people", Integer.parseInt(size));
                            System.out.println(lp.career(a).path("summary").asText());
                        }
                        case "list" -> System.out.println(lp.career(a.put("op", "list")).path("summary").asText());
                        case "company", "keep-out" -> {
                            boolean drop = !words.isEmpty() && words.get(0).equals("drop");
                            List<String> w = drop ? words.subList(1, words.size()) : words;
                            if (w.isEmpty()) { System.err.println(usage); return 2; }
                            System.out.println(lp.career(a.put("op", sub.equals("company") ? "company" : "keep_out").put("seeker", whose).put("words", String.join(" ", w)).put("drop", drop)).path("summary").asText());
                        }
                        case "search", "more" -> {
                            // career search <a change for this search only>: with --name the words are the change; without, when they name nobody and one person is held, they are the change for that person
                            String who = named, vary = "";
                            if (sub.equals("search") && !words.isEmpty()) {
                                if (!whose.isEmpty()) { who = whose; vary = String.join(" ", words); }
                                else if (Career.seeker(store, named) == null && Career.seekers(store).size() == 1) { who = ""; vary = named; }
                            }
                            if (!here && Share.serviceRunning.getAsBoolean()) { System.out.println(lp.career(a.put("op", sub).put("seeker", who).put("vary", vary)).path("summary").asText()); return 0; }
                            Career.Seeker sk = Career.seeker(store, who);   // no service to run it, or asked to run here: it runs in this terminal
                            if (sk == null) { System.out.println(lp.career(a.put("op", "read").put("seeker", who)).path("summary").asText()); return 0; }
                            System.out.println((here ? "The " : "The library's service is not running, so the ") + (sub.equals("more") ? "readings run" : "search runs") + " here, in this terminal. "
                                    + (sub.equals("more") ? "The model reads about one opening a minute." : CareerFind.TAKES));
                            long[] last = {0}; String[] phase = {""};
                            CareerFind.Progress p = line -> {
                                String head = line.replaceFirst(",.*", ""); long now = System.currentTimeMillis();
                                if (!head.equals(phase[0]) || now - last[0] > 20_000) { System.out.println("  " + line); last[0] = now; phase[0] = head; }
                            };
                            System.out.println(sub.equals("more") ? CareerFind.more(store, sk, p, () -> false) : CareerFind.run(store, sk, p, () -> false, vary));
                            System.out.println("Type researchzosho career openings to read what it found, or open the Career page.");
                            String fieldJob = sub.equals("search") && !Share.serviceRunning.getAsBoolean() ? CareerEmployers.waiting(store, sk) : "";   // the research of the person's field, filed by the search: no service runs it, so it runs here, after the openings are on the page
                            if (!fieldJob.isEmpty()) {
                                System.out.println("The research of the employers in your field runs now, here, as a run of its own (" + fieldJob + "), " + CareerEmployers.TAKES
                                        + ". The openings above are on your page already; its employers join your list when it ends. If you close this terminal, the next search runs it again.");
                                System.out.println(CareerEmployers.runHere(store, fieldJob, p));
                            }
                        }
                        case "openings" -> {
                            Career.Seeker sk = Career.seeker(store, named);
                            String fresh = sk == null ? "" : CareerWatch.text(store, sk);
                            System.out.println((fresh.isEmpty() ? "" : fresh + "\n") + lp.career(a.put("op", "openings").put("seeker", named).put("show", 40)).path("text").asText());
                            if (sk != null) CareerWatch.looked(store, sk);   // the person has looked: what arrived is no longer new
                        }
                        case "watch" -> {
                            if (!words.isEmpty() && words.get(0).equals("now")) {   // tonight's watch, at once, in this terminal
                                Career.Seeker sk = Career.seeker(store, whose);
                                if (sk == null) { System.out.println(lp.career(a.put("op", "read").put("seeker", whose)).path("summary").asText()); return 0; }
                                System.out.println("The watch reads your companies again now, here in this terminal; the model reads the new openings that pass, about a minute each.");
                                System.out.println(CareerWatch.watch(store, sk, true, () -> false));
                                return 0;
                            }
                            a.put("op", "watch").put("seeker", whose);
                            if (!words.isEmpty() && (words.get(0).equals("on") || words.get(0).equals("off"))) a.put("on", words.get(0).equals("on"));
                            System.out.println(lp.career(a).path("summary").asText());
                        }
                        case "like", "pass" -> {
                            if (words.isEmpty()) { System.err.println(usage); return 2; }
                            if (words.get(0).replace("[", "").replace("]", "").matches("[0-9a-f]{4,10}")) System.out.println(lp.career(a.put("op", "react").put("seeker", whose).put("id", words.get(0)).put("reaction", sub).put("why", String.join(" ", words.subList(1, words.size())))).path("summary").asText());
                            else { String all = String.join(" ", words); int sep = all.indexOf(" - "); System.out.println(lp.career(a.put("op", "react").put("seeker", whose).put("company", sep > 0 ? all.substring(0, sep) : all).put("reaction", sub).put("why", sep > 0 ? all.substring(sep + 3) : "")).path("summary").asText()); }
                        }
                        case "shape" -> System.out.println(lp.career(a.put("op", "shape").put("seeker", whose).put("words", String.join(" ", words))).path("text").asText());   // how seats are filled for them; with words, their own word on it
                        case "companies" -> System.out.println(lp.career(a.put("op", "companies").put("seeker", named).put("show", 20)).path("text").asText());
                        case "keep", "drop" -> {
                            if (words.isEmpty()) { System.err.println(usage); return 2; }
                            System.out.println(lp.career(a.put("op", "company_state").put("seeker", whose).put("name", String.join(" ", words)).put("state", sub.equals("keep") ? "kept" : "dropped")).path("summary").asText());
                        }
                        case "cut" -> {
                            a.put("op", "cut").put("seeker", whose);
                            if (!words.isEmpty() && words.get(0).equals("again")) a.put("again", true);
                            else if (!words.isEmpty()) a.put(words.get(0).replace('-', '_'), String.join(" ", words.subList(1, words.size())));
                            System.out.println(lp.career(a).path("summary").asText());
                        }
                        case "town" -> {   // which of two towns of one name: career town Spain, or career town Valencia, Spain (0.8.5)
                            if (words.isEmpty()) { System.out.println(lp.career(a.put("op", "cut").put("seeker", whose)).path("summary").asText()); return 0; }
                            String all = String.join(" ", words); int comma = all.lastIndexOf(',');
                            try { System.out.println(lp.career(a.put("op", "town").put("seeker", whose).put("town", comma > 0 ? all.substring(0, comma).strip() : "").put("country", comma > 0 ? all.substring(comma + 1).strip() : all)).path("summary").asText()); }
                            catch (ProtocolError e) { System.out.println(e.getMessage()); return 2; }
                        }
                        case "interview" -> {   // the interview at the terminal, one question at a time, as in the chat
                            Career.Seeker sk = Career.seeker(store, named);
                            if (sk == null) { System.out.println(lp.career(a.put("op", "read").put("seeker", named)).path("summary").asText()); return 0; }
                            System.out.println(CareerInterview.start(store, sk, "cli"));
                            BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
                            while (CareerInterview.holder(store, "cli") != null) {
                                System.out.print("\n> "); System.out.flush();
                                String said = in.readLine();
                                if (said == null) { CareerInterview.take(store, "cli", "stop"); break; }
                                if (said.isBlank()) continue;
                                String r = CareerInterview.take(store, "cli", said);
                                if (r != null) System.out.println(r);
                            }
                        }
                        default -> { System.err.println(usage); return 2; }
                    }
                    } catch (NullPointerException | IllegalStateException e) {   // the model is what writes the reading, drafts what you want and reads openings: without one, say so in words
                        String m = e.getMessage() == null ? "" : e.getMessage();
                        if (!m.contains("Drive") && !m.contains("drive") && !m.contains("classify") && !m.contains("prose")) throw e;
                        System.out.println("No model answered, so the library could not do that: writing the reading, drafting what you want and reading openings need the model. "
                                + "Check researchzosho doctor, or set the model server with researchzosho settings set drive <address>, then try again.");
                        return 1;
                    }
                    return 0;
                }
                case "home" -> {
                    String usage = Chrome.now().t("researchzosho home, on its own, says where the search stands.") + "\n" + Chrome.now().t("usage:") + " researchzosho home start <name> | read [name] | records <street, city, state> | tell <words> | want <topic> <decided|guess|open> <words> | keep-out [drop] <words> | search [name] [--here] [--more] | listings [name] | like <id> [why] | pass <id> [why] | card <id> | add <the listing as the portal shows it> [address of its page] | cut | list";
                    ObjectNode a = new ObjectMapper().createObjectNode();
                    a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
                    boolean bare = args.length < 3;
                    List<String> words = new ArrayList<>(bare ? List.of() : Arrays.asList(args).subList(3, args.length));
                    String sub = bare ? "read" : args[2].toLowerCase(Locale.ROOT);
                    String joined = String.join(" ", words);
                    LibraryProtocol lp = new LibraryProtocol(store);
                    try {
                        switch (sub) {
                            case "list" -> System.out.println(lp.home(a.put("op", "list")).path("summary").asText());
                            case "read" -> System.out.println(lp.home(a.put("op", "read").put("search", joined)).path("text").asText());
                            case "start" -> { if (words.isEmpty()) { System.err.println(usage); return 2; } System.out.println(lp.home(a.put("op", "start").put("name", joined)).path("summary").asText()); }
                            case "tell" -> { if (words.isEmpty()) { System.err.println(usage); return 2; } System.out.println(HomeJapan.isJapanese(joined) ? "あなたの言葉を読み取ります。少々お待ちください。" : Chrome.now().t("The model reads your words for what they settle. A moment.")); System.out.println(lp.home(a.put("op", "tell").put("words", joined)).path("summary").asText()); }
                            case "want" -> {
                                int st = -1; for (int i = 1; i < words.size(); i++) if (!Home.state(words.get(i)).isEmpty()) { st = i; break; }
                                if (st < 1) { System.err.println(usage + "\n" + Chrome.now().t("The topics are: {0}.", String.join(", ", Home.DIMENSIONS))); return 2; }
                                System.out.println(lp.home(a.put("op", "want").put("dimension", String.join(" ", words.subList(0, st))).put("state", words.get(st)).put("want", String.join(" ", words.subList(st + 1, words.size())))).path("summary").asText());
                            }
                            case "keep-out" -> {
                                if (words.isEmpty()) { System.err.println(usage); return 2; }
                                boolean drop = words.get(0).equals("drop"); if (drop) words.remove(0);
                                System.out.println(lp.home(a.put("op", "keep_out").put("words", String.join(" ", words)).put("drop", drop)).path("summary").asText());
                            }
                            case "records" -> { if (words.isEmpty()) { System.err.println(usage); return 2; } System.out.println(lp.home(a.put("op", "records").put("address", joined)).path("summary").asText()); }
                            case "search" -> {
                                boolean here = words.remove("--here");   // --here: in this terminal, now, with the phases printed; else filed as one of the library's runs
                                boolean more = words.remove("--more");   // --more: the next page from RentCast, one call, and nothing else
                                if (here) {
                                    Home.Search hs = Home.search(store, String.join(" ", words));
                                    if (hs == null) { System.out.println(lp.home(a.put("op", "list")).path("summary").asText()); return 1; }
                                    System.out.println(HomeFind.run(store, hs, ph -> System.out.println("  " + ph), () -> false, "person", more));
                                } else System.out.println(lp.home(a.put("op", "search").put("search", String.join(" ", words)).put("more", more)).path("summary").asText());
                            }
                            case "listings" -> System.out.println(lp.home(a.put("op", "listings").put("search", joined)).path("text").asText());
                            case "cut" -> System.out.println(Chrome.now().t("What counts as a fit: {0}.", lp.home(a.put("op", "listings").put("search", joined).put("show", 1)).path("cut").asText()));
                            case "like", "pass" -> { if (words.isEmpty()) { System.err.println(usage); return 2; } System.out.println(lp.home(a.put("op", "react").put("id", words.get(0).replace("[", "").replace("]", "")).put("reaction", sub).put("why", String.join(" ", words.subList(1, words.size())))).path("summary").asText()); }
                            case "card" -> { if (words.isEmpty()) { System.err.println(usage); return 2; } System.out.println(lp.home(a.put("op", "card").put("id", words.get(0).replace("[", "").replace("]", ""))).path("summary").asText()); }
                            case "add" -> {
                                if (words.isEmpty()) { System.err.println(usage); return 2; }
                                String url = ""; for (String w : words) if (w.startsWith("http://") || w.startsWith("https://")) url = w;
                                System.out.println(lp.home(a.put("op", "add").put("words", joined.replace(url, "").strip()).put("url", url)).path("summary").asText());
                            }
                            default -> { System.err.println(usage); return 2; }
                        }
                    } catch (ProtocolError e) { System.out.println(e.getMessage()); return 1; }
                    return 0;
                }
                case "story" -> {
                    if (args.length < 3) { System.err.println("usage: researchzosho story <a person or an organisation>"); return 2; }
                    ObjectNode a = new ObjectMapper().createObjectNode();
                    a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
                    String subject = String.join(" ", Arrays.asList(args).subList(2, args.length));
                    a.put("subject", subject); a.put("op", "story");
                    JsonNode r = new LibraryProtocol(store).dossier(a);
                    System.out.println("The story of " + r.path("subject").asText() + " is written as " + r.path("id").asText() + ": " + r.path("chapters").asInt() + " chapter" + (r.path("chapters").asInt() == 1 ? "" : "s") + " from " + r.path("claims").asInt() + " claims. It is listed on the dossier; researchzosho dossier \"" + subject + "\" shows it, and the pages have it at /entry/" + r.path("id").asText());
                    return 0;
                }
                case "tell" -> {
                    if (args.length < 4) { System.err.println("usage: researchzosho tell <subject> <what you know, in a sentence or more>   (quote the subject when it has spaces)"); return 2; }
                    ObjectNode a = new ObjectMapper().createObjectNode();
                    a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
                    a.put("subject", args[2]); a.put("text", String.join(" ", Arrays.asList(args).subList(3, args.length)));
                    System.out.println(new LibraryProtocol(store).tell(a).path("summary").asText());
                    return 0;
                }
                case "directory" -> { return directory(store, args); }
                case "vault" -> {
                    Path out = Vault.dir(store);
                    for (int i = 2; i < args.length; i++) if (args[i].equals("--out")) out = Path.of(flagValue(args, i++));
                    var o = Vault.generate(store, out);
                    System.out.println("vault at " + o.dir() + ": " + o.written() + " written, " + o.unchanged() + " unchanged, " + o.removed() + " removed");
                    System.out.println("  open that folder in Obsidian, SoloMD or SilverBullet; start at Home. It follows the library as it changes.");
                    System.out.println("  it is a view: to accept, dispute or retire, use `researchzosho inbox` or the editor's agent panel over MCP.");
                }
                case "requests" -> {
                    var open = Requests.open(store);
                    if (open.isEmpty()) System.out.println("No documents are being asked for.");
                    for (var r : open) System.out.println(r.date() + "  " + r.locator() + "  — " + r.reason() + (r.context().isEmpty() ? "" : "  (for: " + r.context() + ")"));
                    if (!open.isEmpty()) System.out.println("supply one: researchzosho add <file> --for <url>");
                }
                case "perspectives" -> {
                    if (args.length < 3) { System.err.println("usage: researchzosho perspectives <question…>"); return 2; }
                    var ps = Perspectives.discover(String.join(" ", Arrays.asList(args).subList(2, args.length)), LibraryProtocol.perspectivesDrive(baseUrl, model), Researcher.webTools(), 5);   // watched: a decline is said, not printed as "no perspectives"
                    for (var p : ps) { System.out.println(p.name() + " — " + p.why()); for (String q : p.questions()) System.out.println("  - " + q); }
                    if (ps.isEmpty()) System.out.println("(no perspectives were found)");
                }
                case "graph" -> { return graph(store, args); }
                case "profile" -> { return profile(store, args); }
                case "bib" -> {
                    if (args.length < 3) { System.err.println("usage: researchzosho bib <F-…|I-…> [more ids…]   — BibTeX for everything they cite"); return 2; }
                    System.out.print(Bibliography.bibtex(store, Bibliography.sourcesOf(store, Arrays.asList(args).subList(2, args.length)), Citations.LIVE));
                }
                case "review" -> review(store, args.length > 2 ? args[2] : baseUrl, model);
                case "settle" -> {
                    // a write-up's claims onto the shelves and onto the map now, not at three in the morning: the review pass, then triples
                    List<String> ids = new ArrayList<>(Arrays.asList(args).subList(2, args.length));
                    var client = new DriveClient(baseUrl, model);
                    if (!Crews.driveAnswers(baseUrl)) { System.err.println("No model answers at " + baseUrl + ". settle needs one."); return 1; }
                    var review = new LibrarianReview(store, new LibrarianIndex(store), LibrarianReview.driveJudge(client), "librarian:" + model).searcher(LibrarianReview.liveSearcher());
                    if (ids.isEmpty()) {
                        try (var files = Files.list(store.investigationsDir())) {
                            for (var p : files.sorted().toList()) if (p.toString().endsWith(".md")) {
                                Investigation inv = Investigation.parse(Files.readString(p, StandardCharsets.UTF_8));
                                if (inv.state() == Finding.State.draft && !ReportStanding.reviewedWhileHeld(store, inv)) ids.add(inv.id());   // a report that waits for the keeper, its claims read out, is not read again
                            }
                        }
                        if (ids.isEmpty()) System.out.println("No report is waiting for review. Filing subjects and map links for the claims that lack them.");
                    }
                    for (String id : ids) {
                        Investigation inv = store.investigation(id);
                        if (inv == null) { System.err.println("No report has the id " + id); continue; }
                        System.out.println("reviewing " + id + " for claims…");
                        var out = review.review(inv);
                        System.out.println(id + ": " + out.accepted().size() + " claim(s) accepted, " + out.disputed().size() + " disputed, " + out.keptDraft().size() + " kept as draft"
                                + (out.problems().isEmpty() ? "" : "; " + String.join("; ", out.problems())));
                    }
                    long lacking = Cataloger.waiting(store);   // family claims are not filed under subjects, and a claim answered for this list is not asked again
                    if (lacking > 0) System.out.println("filing " + lacking + " claim(s) under subjects — one model call each, about " + Math.max(1, lacking * 3 / 60) + " minute(s)…");
                    var cat = Cataloger.run(store, Cataloger.driveJudge(client), false);
                    System.out.println("subjects: " + cat.grounded() + " claim(s) filed under known subjects" + (cat.proposals() > 0 ? ", " + cat.proposals() + " new subject(s) proposed for you (catalog/subjects.proposed.md)" : ""));
                    var t = Triples.fill(store, Triples.driveExtractor(client), 60);
                    System.out.println("map: " + t.filled() + " of " + t.asked() + " new claim(s) added to the map");
                    var ret = Retractions.check(store, Retractions.live(), 60, LocalDate.now());
                    System.out.println("retractions: " + ret.checked() + " DOI(s) checked at Crossref, " + ret.retracted() + " retracted, " + ret.concerns() + " concern(s)" + (ret.notes().isEmpty() ? "" : " — " + String.join("; ", ret.notes())));
                    System.out.println("rewriting the summaries of the subjects that changed — a minute or so each…");
                    var abs = Abstracts.run(store, Abstracts.driveWriter(client), null);
                    System.out.println("summaries: " + abs.written() + " subject summar" + (abs.written() == 1 ? "y" : "ies") + " rewritten, " + abs.unchanged() + " unchanged" + (abs.problems().isEmpty() ? "" : "; " + String.join("; ", abs.problems())));
                }
                case "looked" -> { return looked(store, args); }
                case "inbox" -> { return inbox(store, args); }
                case "accept", "retire", "dispute" -> { return council(store, args); }
                case "catalog" -> Cataloger.cli(store, args, baseUrl, model);
                case "shelf" -> { return Serials.shelfCli(store, args); }
                case "serials" -> Serials.check(store);
                case "tonight" -> { System.out.print(Tonight.text(Tonight.plan(store))); return 0; }
                case "update" -> {
                    // --json: for a program that updates ResearchZosho (CodeZaiku, Wyrdsekai), which reads the answer instead of the words
                    boolean json = Arrays.asList(args).contains("--json");
                    String op = args.length > 2 && !args[2].startsWith("--") ? args[2] : "status";
                    switch (op) {
                        case "status" -> { System.out.print(json ? Updater.statusJson() + "\n" : Updater.status()); return 0; }
                        case "now" -> {
                            boolean restart = !Arrays.asList(args).contains("--no-restart");
                            String ver = null; for (int i = 3; i < args.length; i++) if (args[i].matches("\\d+\\.\\d+\\.\\d+")) ver = args[i];
                            if (Arrays.asList(args).contains("--auto")) return Updater.autoNow(ver, store);   // the automatic update's own program: its words go to its log
                            Updater.unhold();   // asked for by hand: a version gone back from is no longer held back
                            String again = restart ? Jobs.beginsAgainOnUpdate(store, Chrome.now()) : "";   // said before the restart, so nobody is surprised after it (0.8.5)
                            if (!again.isEmpty()) (json ? System.err : System.out).println(again);
                            // with --json the progress lines go to the error stream, so the output is one JSON document
                            Updater.Outcome o = Updater.now(ver, restart, json ? System.err : System.out);
                            System.out.println(json ? Updater.outcomeJson(o) : o.note());
                            return o.result().code;
                        }
                        case "back" -> {   // the version before runs again, and the service restarts onto it
                            Updater.Outcome o = Updater.back(!Arrays.asList(args).contains("--no-restart"), json ? System.err : System.out);
                            System.out.println(json ? Updater.outcomeJson(o) : o.note());
                            return o.result().code;
                        }
                        case "auto" -> {
                            if (args.length < 4 || !(args[3].equals("on") || args[3].equals("off"))) { System.err.println("usage: researchzosho update auto on|off"); return 2; }
                            Config.set("RESEARCHZOSHO_UPDATE", args[3].equals("on") ? "auto" : "check");
                            System.out.println(args[3].equals("on") ? "auto-update is on: after each nightly maintenance a newer release is installed beside the running one and the service restarts at once; a job that was running resumes where it was"
                                                                    : "auto-update is off: researchzosho status says when a newer release exists. researchzosho update now installs it");
                            return 0;
                        }
                        default -> { System.err.println("usage: researchzosho update [status | now [version] [--no-restart] | back [--no-restart] | auto on|off] [--json]"); return 2; }
                    }
                }
                case "questions" -> {
                    // the queue the explorer draws from: see it (by type, parked too), add, drop, reorder, park, and set the nightly budget
                    String op = args.length > 2 ? args[2] : "list";
                    var open = new ArrayList<Frontier.Line>();
                    for (Frontier.Line l : Frontier.read(store)) if (l.open()) open.add(l);
                    Function<String, String> pick = ref -> ref.matches("\\d+") && Integer.parseInt(ref) >= 1 && Integer.parseInt(ref) <= open.size() ? open.get(Integer.parseInt(ref) - 1).text() : ref;
                    switch (op) {
                        case "file" -> {
                            // a whole file of questions onto the queue in order (or the first few out as runs)
                            if (args.length < 4) { System.err.println("usage: researchzosho questions file <file|url> [--as frontier|runs] [--title <t>] [--limit <n>] [--field <name>]"); return 2; }
                            String[] sub = new String[args.length - 1];
                            sub[0] = args[0]; sub[1] = "questions"; System.arraycopy(args, 3, sub, 2, args.length - 3);
                            return launch(store, sub);
                        }
                        case "list" -> {
                            // the filters a person sorts a long list by: the same ones the page and library_frontier take
                            var f = new LinkedHashMap<String, String>();
                            boolean byReport = false, hints = false;
                            for (int i = 3; i < args.length; i++) {
                                switch (args[i]) {
                                    case "--parked" -> f.put("show", "parked");
                                    case "--all" -> f.put("show", "all");
                                    case "--by-report" -> byReport = true;
                                    case "--hints" -> hints = true;
                                    case "--type", "--report", "--fate", "--who", "--subject", "--language", "--grep" -> {
                                        if (i + 1 >= args.length) { System.err.println("usage: researchzosho questions list " + args[i] + " <value>"); return 2; }
                                        f.put(args[i].equals("--grep") ? "q" : args[i].substring(2), args[++i]);
                                    }
                                    default -> { System.err.println("unknown option " + args[i] + "; usage: researchzosho questions list [--type t] [--parked | --all] [--report I-…] [--fate kept|waiting|disputed|retired|none] [--who text] [--subject slug] [--language x] [--grep words] [--by-report] [--hints]"); return 2; }
                                }
                            }
                            f.putIfAbsent("show", "queued");
                            if (open.isEmpty()) { System.out.println("No open questions yet. researchzosho questions add <question…> adds one."); return 0; }
                            int budget = Crews.explorerBudget();
                            var listed = new LibraryProtocol(store).frontierList(hints);
                            var rows = new ArrayList<ObjectNode>();
                            for (var o : listed) if (LibraryProtocol.matches(o, f)) rows.add(o);
                            String lastGroup = null;
                            for (var o : rows) {
                                if (byReport) {
                                    String grp = o.path("report").asText("");
                                    if (!grp.equals(lastGroup)) {
                                        System.out.println(grp.isEmpty() ? "not from a report:" : "left by " + grp + (o.hasNonNull("report_title") ? " — " + o.path("report_title").asText() : "") + " [" + o.path("report_fate").asText("") + "]:");
                                        lastGroup = grp;
                                    }
                                }
                                String mark = o.path("tonight").asBoolean() ? "tonight " : o.path("parked").asBoolean() ? "parked  " : open.get(o.path("position").asInt() - 1).researchable() ? "queued  " : "waits   ";
                                StringBuilder tail = new StringBuilder();
                                if (!o.path("language").asText("english").equals("english")) tail.append(" · ").append(o.path("language").asText());
            if (o.path("checked_against").asText("").startsWith("a machine reading")) tail.append(" · read from a picture whose reading nobody has checked");
                                for (var sj : o.path("subjects")) tail.append(" · ").append(sj.asText());
                                if (o.hasNonNull("similar") && !o.path("similar").asText().equals(o.path("text").asText())) { for (var x : listed) if (x.path("text").asText().equals(o.path("similar").asText())) tail.append(" · reads like #").append(x.path("position").asInt()); }
                                if (o.hasNonNull("answered")) tail.append(" · maybe answered already: ").append(o.path("answered").path("id").asText());
                                System.out.println("  " + o.path("position").asInt() + ". " + mark + "[" + o.path("type").asText() + (o.path("type").asText().equals("asked") ? " ×" + o.path("asked").asInt() : "") + "] "
                                        + (byReport ? Frontier.strip(o.path("text").asText()) : o.path("text").asText()) + (tail.length() > 0 ? "  (" + tail.substring(3) + ")" : "")
                                        + (o.hasNonNull("parked_why") ? "\n      waits: " + o.path("parked_why").asText() : ""));
                            }
                            long parked = open.stream().filter(Frontier.Line::parked).count();
                            int dups = Frontier.duplicates(store).size();
                            System.out.println("  " + rows.size() + " shown of " + open.size() + (parked > 0 && f.get("show").equals("queued") ? ", " + parked + " parked (--parked shows them, --all everything)" : "") + ". Types: report, asked, person, dispute, check (--type <t>). The nightly research takes " + budget + " research run(s) a night from " + String.join(", ", new TreeSet<>(Frontier.explorerTypes())) + ". \"waits\" = asked fewer than " + Frontier.MIN_ASKS + " times, or a type it leaves to you. A report's leftover questions are parked."
                                    + (dups > 0 ? "\n  " + dups + " line(s) are second copies of the same question. researchzosho questions tidy removes them." : ""));
                            return 0;
                        }
                        case "tidy" -> {
                            int removed = Frontier.tidy(store);
                            System.out.println(removed == 0 ? "no duplicate questions" : "removed " + removed + " duplicate line(s)");
                            return 0;
                        }
                        case "add" -> {
                            if (args.length < 4) { System.err.println("usage: researchzosho questions add <question…>"); return 2; }
                            String q = String.join(" ", Arrays.copyOfRange(args, 3, args.length)).strip();
                            store.frontier("person", q);
                            System.out.println("queued. researchzosho tonight shows when the nightly research takes it");
                            return 0;
                        }
                        case "drop", "next", "later", "park", "unpark" -> {
                            if (args.length < 4) { System.err.println("usage: researchzosho questions " + op + " <number from the list | the question>" + (op.equals("park") ? " [--why <the reason, for example: waits on the record office's answer>]" : "")); return 2; }
                            List<String> words = new ArrayList<>(Arrays.asList(args).subList(3, args.length));
                            String why = "";
                            int w = words.indexOf("--why");
                            if (op.equals("park") && w >= 0) { why = String.join(" ", words.subList(w + 1, words.size())); words = new ArrayList<>(words.subList(0, w)); }
                            String text = pick.apply(String.join(" ", words).strip());
                            boolean ok = switch (op) {
                                case "drop" -> Frontier.drop(store, text, "person");
                                case "next" -> Frontier.next(store, text);
                                case "later" -> Frontier.later(store, text);
                                case "park" -> Frontier.park(store, text, why);
                                default -> Frontier.unpark(store, text);
                            };
                            if (!ok && op.equals("park") && Frontier.isParked(store, text)) {
                                System.out.println("This question is already parked: " + text + (why.isBlank() ? "" : "\n  The reason kept with it is now: " + why));
                                return 0;
                            }
                            if (!ok) { System.err.println("No open question matches: " + text + (op.equals("unpark") ? " (or it is not parked)" : "")); return 1; }
                            System.out.println(switch (op) { case "drop" -> "dropped: "; case "next" -> "runs next: "; case "later" -> "moved to the end: "; case "park" -> "parked: "; default -> "back in the queue: "; } + text + (why.isBlank() ? "" : "\n  The reason is kept with it: " + why));
                            return 0;
                        }
                        case "budget", "tonight" -> {
                            if (args.length < 4 || !args[3].matches("\\d+")) { System.err.println("usage: researchzosho questions " + op + " <runs per night>"); return 2; }
                            if (op.equals("budget")) { Config.set("RESEARCHZOSHO_EXPLORER_PER_NIGHT", args[3]); System.out.println("the nightly research takes " + args[3] + " research run(s) a night from now on" + (args[3].equals("0") ? " (off)" : "")); }
                            else { Config.set("explorer.tonight", args[3]); System.out.println("tonight the nightly research takes " + args[3] + " research run(s). The usual number stays " + Crews.explorerPerNight()); }
                            return 0;
                        }
                        default -> { System.err.println("usage: researchzosho questions [list [--type t] [--parked | --all] [--report I-…] [--fate f] [--who text] [--subject slug] [--language x] [--grep words] [--by-report] [--hints] | add <question…> | file <file|url> [--as runs] | next|later|park|unpark|drop <n|question> | tidy | budget <n> | tonight <n>]"); return 2; }
                    }
                }
                case "bench" -> {   // the retrieval bench, the decision bench (DESIGN_BRAIN.md) and the find-one bench (FINDONEBENCH.md): for measuring, not in the help
                    if (args.length > 2 && args[2].equalsIgnoreCase("decisions")) return benchCommand(store, args);
                    if (args.length > 2 && args[2].equalsIgnoreCase("findone")) return FindOneBench.cli(args);
                    RetrievalBench.cli(store, args);
                }
                case "subjects" -> {
                    if (args.length > 2) return subjectsProposed(store, args);
                    var counts = Related.counts(store);
                    var edges = Related.coOccurrence(store);
                    for (var e : counts.entrySet()) {
                        var co = edges.getOrDefault(e.getKey(), Map.of());
                        String top = co.entrySet().stream()
                                .sorted((a, b) -> b.getValue() - a.getValue()).limit(3)
                                .map(x -> x.getKey() + "×" + x.getValue()).reduce((a, b) -> a + " " + b).orElse("");
                        System.out.printf("  %-36s %3d  %s%n", e.getKey(), e.getValue(), top);
                    }
                }
                case "abstract" -> Abstracts.cli(store, args, baseUrl, model);
                case "enrich" -> Enrichment.cli(store, args, baseUrl, model);
                case "patron", "reader", "readers" -> { return patron(store, args); }
                case "serve" -> { return serve(store, args, baseUrl, model); }
                case "service" -> {
                    String op = args.length > 2 ? args[2] : "status";
                    String exec = null, host = "127.0.0.1"; int port = LibrarianDaemon.DEFAULT_PORT, hour = 3;
                    boolean yes = false, stopJobs = false;
                    try {
                        for (int i = 3; i < args.length; i++) {
                            switch (args[i]) {
                                case "--yes", "-y" -> yes = true;
                                case "--stop-jobs" -> stopJobs = true;   // service stop: the running jobs stop for good too, rather than resuming at the next start
                                case "--exec" -> exec = flagValue(args, i++);
                                case "--host" -> host = flagValue(args, i++);   // 0.0.0.0: the LAN may reach it; the reader list decides who may do what
                                case "--port" -> port = flagInt(args, i++);
                                case "--crew-hour" -> { hour = flagInt(args, i++); if (hour > 23) { System.err.println("--crew-hour takes 0 to 23 (the hour nightly maintenance runs), or a negative number to turn it off"); return 2; } }
                                default -> { System.err.println("unknown option " + args[i]); return 2; }
                            }
                        }
                    } catch (IllegalArgumentException e) {
                        System.err.println(Service.USAGE + " — " + e.getMessage()); return 2;
                    }
                    var plan = Service.plan(Service.os(), op.equals("install") ? Service.resolveExec(exec) : (exec == null ? "researchzosho" : exec),
                            host, port, hour, Path.of(System.getProperty("user.home")));
                    // a restart, or an install that changes a running service's settings, stops a run that is going, and the run resumes
                    // from the work it kept when the service is back: said, not asked
                    boolean restarts = op.equals("restart") || (op.equals("install") && Service.changes(plan));
                    if (restarts && !yes) {
                        String going = runningResearch();
                        if (going != null) System.out.println("A research run is going: " + going + ". It stops for the restart and resumes where it was when the service is back.");
                    }
                    if (op.equals("stop")) serviceStopJobs(stopJobs);
                    int rc = Service.run(op, plan, System.out);
                    if (rc == 0 && op.equals("install") && !Service.hostFlag(host, "x", "").isEmpty()) {
                        System.out.println("  the pages answer on this computer's network address too. " + (WebAccess.signInRequired() ? "A browser needs a reader token to send questions." : WebAccess.OPEN_NOTICE + " " + WebAccess.OPEN_HOWTO));
                    }
                    return rc;
                }
                case "mcp" -> {
                    // `mcp` alone serves the library over stdio, as every MCP host starts it; `mcp add|list|…` sets up the other MCP servers research may use
                    if (args.length > 2 && McpSetup.VERBS.contains(args[2].toLowerCase(Locale.ROOT))) return McpSetup.cli(args, a -> { a.set("patron", LibrarianDaemon.patronNode(Patrons.Patron.PERSON)); return new LibraryProtocol(store).mcp(a); }, System.out, System.err);
                    SearchByMeaning.lookInBackground();   // its library_status says what the look found, never waiting on it
                    InstallCount.servesMcp();   // long-lived as its host: the day's check in the background, the id on its occasions, no notice (0.8.8)
                    StepAside.longLived(PersonEncryption.folder(store), null);   // it lets go of the library while a conversion of it runs, and answers at the door meanwhile (stage 4b)
                    McpServer.serveStdio(n -> n.startsWith("library_"));
                }
                case "probe" -> {
                    if (args.length < 3) { System.err.println("usage: researchzosho probe <query…>"); return 2; }
                    System.out.print(new LibrarianIndex(store).explain(String.join(" ", Arrays.copyOfRange(args, 2, args.length)), 8));
                }
                case "crews" -> {
                    boolean weekly = Arrays.asList(args).contains("--weekly"), monthly = Arrays.asList(args).contains("--monthly");
                    var cadence = weekly || monthly ? new Crews.Cadence(weekly, monthly) : Crews.Cadence.tonight(LocalDate.now());
                    for (var st : Crews.runAll(store, baseUrl, model, Crews.driveResearcher(store, baseUrl, model, Crews.EXPLORER_TURNS), Crews.EXPLORER_PER_NIGHT, cadence))
                        System.out.println(st.name() + ": " + st.outcome() + " (" + st.ms() + "ms)");
                }
                case "raw" -> {
                    if (args.length > 2 && args[2].equals("prune")) {
                        int n = Reports.prune(store);
                        System.out.println(n + " orphaned saved page(s) deleted (the list was catalog/orphans.md). `researchzosho rebuild` or the next nightly maintenance drops them from the index");
                    } else { System.err.println("usage: researchzosho raw prune   — delete the saved pages the weekly orphans report listed"); return 2; }
                }
                default -> {
                    Profile prof = Profiles.named(args[1]);
                    if (prof != null) {
                        if (!Profiles.isEnabled(store, prof.name())) { System.err.println("the " + prof.name() + " profile is not enabled on this library — `researchzosho profile enable " + prof.name() + "`"); return 2; }
                        Integer rc = prof.cli(store, args);
                        if (rc != null) return rc;
                    }
                    System.err.print(USAGE); return 2;
                }
            }
            return 0;
        } catch (Declined d) {
            System.err.println(d.statement());   // the model declined: said plainly, not as the program failing
            return 1;
        } catch (Exception e) {
            System.err.println("librarian: " + e.getMessage());
            return 1;
        }
    }

    /**
     * The library's guard model in a sentence for `status` ({@link GuardFound#account}): the one the settings name, the one the library
     * found by itself (beside the model, on this machine's card, on the helpers machine), off, or none and why, when the why is this
     * library's: this machine's model server's "no room" only when the library's model is that server (until 2026-12-04 it was said of a
     * library whose model is on another machine). What this machine's own model server lacks may follow, worded as this machine's. ""
     * when nothing is known.
     */
    static String guardStatus() {
        Chrome c = Chrome.now();
        GuardFound.Account a = GuardFound.account();   // a command: the looks that are due made now
        switch (a.state()) {
            case GuardFound.OFF: return c.t("The guard model is off (page_guard_drive off), so the model checks every page alone.");
            case GuardFound.SET: return c.t("Pages are screened first by a guard model: the model {0} at {1}.", a.model(), a.at());
            case GuardFound.FOUND: return switch (a.where()) {
                case GuardFound.ON_THIS_MACHINE -> c.t("Pages are screened first by the guard model on this machine's card, at {0}.", a.at());
                case GuardFound.ON_HELPERS -> c.t("Pages are screened first by the guard model the helpers machine serves, at {0}.", a.at());
                default -> c.t("Pages are screened first by the guard model beside the model, at {0}.", a.at());
            };
            default: break;
        }
        String none = switch (a.why()) {
            case GuardFound.HALF -> c.t("No guard model: page_guard_drive names a server, but page_guard_model names no model on it, so the model checks every page alone.");
            case GuardFound.NO_ROOM -> c.t("No guard model: the card has no room for it beside the model, so the model checks every page alone.");
            case GuardFound.TAKEN_OUT -> c.t("No guard model: it was tried beside the model on {0} and taken out again; researchzosho model status says why.", a.tried());
            case GuardFound.LISTS_NONE -> c.t("No guard model: the model server at {0} serves none, so the model checks every page alone.", a.server());
            // a place that could serve one did not answer: what is known is that none is in use now, and no more
            case GuardFound.NOT_KNOWN -> a.serverSilent() && a.helpersSilent()
                    ? c.t("No guard model is in use now: the model server at {0} and the helpers machine at {1} do not answer, so whether either serves one is not known.", a.server(), a.helpers())
                    : a.serverSilent() ? c.t("No guard model is in use now: the model server at {0} does not answer, so whether it serves one is not known.", a.server())
                    : c.t("No guard model is in use now: the helpers machine at {0} does not answer, so whether it serves one is not known.", a.helpers());
            default -> a.here().isEmpty() ? "" : c.t("No guard model, so the model checks every page alone.");
        };
        String here = switch (a.here()) {   // this machine's own model server, which could have held one: a second fact, about this machine
            case GuardFound.NO_ROOM -> c.t("This machine's own model server has none: its card has no room for it beside its model.");
            case GuardFound.TAKEN_OUT -> c.t("This machine's own model server has none: it was tried there on {0} and taken out again; researchzosho model status says why.", a.tried());
            default -> "";
        };
        return here.isEmpty() ? none : none + " " + here;
    }

    /** The most `status` waits for its look at the embeddings server; the look's own bounds end it sooner (two seconds to connect, ten to answer). */
    static final Duration STATUS_LOOK_WAIT = Duration.ofSeconds(20);

    /** After refresh and rebuild: the vectors of the reports' questions and sections that wait, made now, to the end, saying how far it is. */
    private static void vectorsToTheEnd(LibraryStore store) throws IOException {
        LibrarianIndex.Shape s = new LibrarianIndex(store, Embeddings.none()).shape();
        if (!s.vectorsWait() || "none".equals(Embeddings.configured(false).modelId())) return;
        System.out.println("search by meaning: making the vectors of " + (s.questionsWaiting() > 0 ? s.questionsWaiting() + " report question(s) and " : "") + s.partsWaiting() + " part(s) of " + s.reportsWaiting() + " report(s); searches answer meanwhile");
        LibrarianIndex.Filled f = IndexUpkeep.toTheEnd(store, System.out::println);
        System.out.println("search by meaning: " + f.made() + " vector(s) made in " + String.format(Locale.ROOT, "%.0f", f.seconds()) + " s" + (f.stopped().isEmpty() ? "" : "; stopped: " + f.stopped()
                + (f.blocked() ? "" : ". The rest follow " + (IndexUpkeep.State.nights(store) ? "at night, or with researchzosho refresh" : "with researchzosho refresh"))));
    }

    private static void status(LibraryStore store) throws Exception {
        Path folder = PersonEncryption.folder(store);
        if (!AccountService.on() && PersonEncryption.busy(folder)) {   // being converted: nothing of it can be read meanwhile, its progress can
            System.out.println("library at " + folder);
            System.out.println("  " + PersonEncryption.statusLine(folder));
            return;
        }
        var scan = store.scanFindings();
        long stale = scan.findings().stream().filter(Finding::reviewStale).count();
        long drafts = scan.findings().stream().filter(f -> f.state() == Finding.State.draft).count();
        long invs = 0;
        try (var l = Files.list(store.investigationsDir())) {
            invs = l.filter(p -> p.toString().endsWith(".md")).count();
        } catch (Exception ignored) { }
        long raw = 0;
        try (var l = Files.list(store.rawDir())) { raw = l.filter(p -> p.toString().endsWith(".md")).count(); }
        catch (Exception ignored) { }
        System.out.println("library at " + store.root());
        System.out.println("  claims: " + scan.findings().size() + " (" + drafts + " draft, " + stale + " with stale review)");
        System.out.println("  reports: " + invs + "   saved pages: " + raw);
        if (!AccountService.on()) System.out.println("  " + PersonEncryption.statusLine(folder));   // encrypted or not, and where its keys are (stage 4b)
        long waiting = AccessRequests.pending(store);
        if (waiting > 0) System.out.println("  access requests waiting: " + waiting + "   (researchzosho reader requests)");
        System.out.println("  " + Share.statusLine());
        System.out.println("  " + InstallCount.statusLine());   // on or off, and when the id was last sent (0.8.8)
        System.out.println("  updates: " + Updater.modeLine() + (Updater.cannotReplace() != null && Version.isRelease() ? "; " + Updater.cannotReplace() : ""));   // 2026-12-16
        if (Updater.tellDue()) Updater.told("status");
        for (String line : PersonNotice.forStatus()) System.out.println("  " + line);   // a message from the project while it holds, and a newer version this install does not take by itself, with its step (0.8.11)
        System.out.println("  " + AgentTools.statusLine(ChatShown.address(store)));   // where an assistant connects, and what it is shown there (2026-12-05)
        System.out.println("  " + ServedSkill.statusLine());   // and whether it is handed the skill with the connection (2026-12-05)
        if (AccountService.on() && !AppSignIn.statusLine().isEmpty()) System.out.println("  " + AppSignIn.statusLine());   // and, with accounts on, whether its own app signs in (2026-12-05)
        for (String line : ServiceChoices.overruled()) System.out.println("  " + line);   // and what this machine says otherwise than the whole service (0.8.11)
        String agents = AgentTools.saidNow();
        if (!agents.isEmpty()) System.out.println("  " + agents);
        String[] pageCheck = ContentJudge.ownPageSeat();   // the page check on a model server of its own: said, since it is not the research model
        if (pageCheck != null) System.out.println("  " + Chrome.now().t("The page check is asked of a model server of its own: the model {0} at {1}.", pageCheck[1], pageCheck[0]));
        String guardLine = guardStatus();   // the guard model that screens pages first: said, since it decides which questions the page check asks
        if (!guardLine.isEmpty()) System.out.println("  " + guardLine);
        System.out.println("  subjects: " + Cataloger.vocabulary(store).size()
                + "   saved searches: " + Serials.shelves(store).size());
        System.out.println("  " + SearchByMeaning.standingNow(STATUS_LOOK_WAIT).sentence());   // a command run once knows nothing before it asks: the look made now, within its own bounds
        String waits = Jobs.waitingSaid(store, Chrome.now());   // runs whose model is away (0.8.5): said where a person looks first
        if (!waits.isEmpty()) System.out.println("  " + waits + " " + Chrome.now().t("researchzosho jobs lists them."));
        String kept = Jobs.keptSaid(store, Chrome.now());   // what is kept for taking runs up again, and when it goes (0.8.5)
        if (!kept.isEmpty()) System.out.println("  " + kept);
        String night = Crews.cappedSaid(store);   // the last night: a step a cap stopped (0.8.5)
        if (!night.isEmpty()) System.out.println("  " + night);
        IndexUpkeep.Standing ix = IndexUpkeep.standing(store);   // the search index brought to this version's shape (0.8.5): said while it is under way
        if (ix != null && ix.tells()) System.out.println("  " + ix.sentence(Chrome.now()));
        String unfinished = IndexRewrites.unfinishedSaid(store);   // a removal begun and not finished, its program gone: and how it is finished (2026-12-07)
        if (!unfinished.isEmpty()) System.out.println("  " + unfinished);
        for (String p : scan.problems()) System.out.println("  PROBLEM: " + p);
        for (String told : UncheckedPages.tell(store)) System.out.println("  " + told);   // pages saved before their check, and pages a later check removed
        if (drafts + stale > 0) System.out.println("  → `researchzosho inbox` has " + (drafts + stale) + " item(s) for you");
    }

    /** `researchzosho directory …`: list this library in a directory (a library of listings), or search one. */
    static int directory(LibraryStore store, String[] args) throws IOException {
        String op = args.length > 2 ? args[2] : "list";
        switch (op) {
            case "list" -> {
                var all = Directory.published(store);
                if (all.isEmpty()) System.out.println("not listed anywhere yet — researchzosho directory publish <directory-url> --token <t> --url <this library's address>");
                for (String l : all) System.out.println(l);
            }
            case "publish" -> {
                if (args.length < 4) { System.err.println("usage: researchzosho directory publish <directory-url> --token <writer token there> --url <this library's public address>"); return 2; }
                String token = "", myUrl = "";
                for (int i = 4; i < args.length; i++) {
                    if (args[i].equals("--token")) token = flagValue(args, i++);
                    else if (args[i].equals("--url")) myUrl = flagValue(args, i++);
                }
                if (myUrl.isBlank()) { System.err.println("--url is needed: the address other libraries can reach this one at"); return 2; }
                System.out.println("listing:\n  " + Directory.listing(store, myUrl).get("claim").asText());
                String id = Directory.publish(store, args[3], token, myUrl);
                System.out.println("published as " + id + " at " + args[3] + " (a draft there until the directory's owner accepts it)");
            }
            case "find" -> {
                if (args.length < 5) { System.err.println("usage: researchzosho directory find <directory-url> <what you are looking for…> [--token t]"); return 2; }
                String token = ""; List<String> words = new ArrayList<>();
                for (int i = 4; i < args.length; i++) { if (args[i].equals("--token")) token = flagValue(args, i++); else words.add(args[i]); }
                System.out.println(Directory.find(args[3], token, String.join(" ", words)));
            }
            default -> { System.err.println("usage: researchzosho directory list | publish <directory-url> --token <t> --url <my-url> | find <directory-url> <query…>"); return 2; }
        }
        return 0;
    }

    /** `researchzosho seeks …`: the same question researched several times apart, and one report merged from them ({@link Seeks}). */
    static int seeks(LibraryStore store, String[] args) throws IOException {
        String op = args.length > 2 ? args[2] : "list";
        LibraryProtocol p = new LibraryProtocol(store);
        ObjectNode a = new ObjectMapper().createObjectNode();
        a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
        try {
            switch (op) {
                case "list" -> {
                    JsonNode r = p.seeks(a.put("op", "list"));
                    if (r.path("groups").isEmpty()) { System.out.println("No seeks yet. researchzosho research ask \"…\" --seek <group> files one; two or more of a group merge with researchzosho seeks merge <group>."); return 0; }
                    for (JsonNode g : r.path("groups")) {
                        System.out.println(g.path("group").asText() + ": " + g.path("question").asText());
                        for (JsonNode s : g.path("seeks")) System.out.println("  " + s.path("job_id").asText() + "  " + (s.path("model").asText().isEmpty() ? "the library's model" : s.path("model").asText()) + "  " + s.path("sources").asText() + "  " + s.path("state").asText() + (s.path("investigation").asText().isEmpty() ? "" : "  " + s.path("investigation").asText()));
                        if (g.has("merged")) System.out.println("  merged: " + g.path("merged").path("investigation").asText() + " (" + g.path("merged").path("agreed").asInt() + " agreed, " + g.path("merged").path("disputed").asInt() + " disputed, " + g.path("merged").path("lone").asInt() + " by one seek)");
                    }
                    return 0;
                }
                case "read" -> {
                    if (args.length < 4) { System.err.println("usage: researchzosho seeks read <group> [<J-…>]   (the merged report, or one seek's)"); return 2; }
                    a.put("op", "read"); a.put("group", args[3]); if (args.length > 4) a.put("job_id", args[4]);
                    JsonNode r = p.seeks(a);
                    System.out.println(r.path("id").asText() + " — " + r.path("title").asText() + "\n");
                    System.out.println(r.path("body").asText());
                    return 0;
                }
                case "merge" -> {
                    if (args.length < 4) { System.err.println("usage: researchzosho seeks merge <group>"); return 2; }
                    JsonNode r = p.seeks(a.put("op", "merge").put("group", args[3]));
                    System.out.println("sent as " + r.path("job_id").asText() + ": the merge of " + args[3] + ". researchzosho jobs " + r.path("job_id").asText() + " shows how it goes; researchzosho seeks read " + args[3] + " prints the report once it is written.");
                    return 0;
                }
                case "drop" -> {
                    if (args.length < 4) { System.err.println("usage: researchzosho seeks drop <group>"); return 2; }
                    p.seeks(a.put("op", "drop").put("group", args[3]));
                    System.out.println(args[3] + " dropped: its seeks' shelves are gone. A merged report stays on the library's shelves.");
                    return 0;
                }
                default -> { System.err.println("usage: researchzosho seeks [list | read <group> [<J-…>] | merge <group> | drop <group>]"); return 2; }
            }
        } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
    }

    /** `researchzosho peer …`: other libraries this one may ask. */
    static int peer(LibraryStore store, String[] args) throws IOException {
        String op = args.length > 2 ? args[2] : "list";
        switch (op) {
            case "list" -> {
                var all = Peers.list(store);
                if (all.isEmpty()) { System.out.println("no peers yet — researchzosho peer add <name> <url> <token> [--group a,b]"); return 0; }
                for (var p : all) System.out.println(p.name() + "  " + p.url() + "  groups: " + (p.groups().isEmpty() ? "(none)" : String.join(",", p.groups())));
                String d = Peers.defaultGroup();
                System.out.println(d.isEmpty() ? "asked only when a question names them (peers.default is not set)" : "asked when this library holds nothing: " + d + " (peers.default)");
            }
            case "add" -> {
                String addUsage = "usage: researchzosho peer add <name> <url> <token | --file path> [--group a,b]";
                if (args.length < 6) { System.err.println(addUsage); return 2; }
                CommandValue.Given token = CommandValue.one(args, 5, "researchzosho peer add");   // typed, or read from a file (0.8.4: before, the word --file was kept as the token)
                if (!token.ok()) { System.err.println(token.refused() + (token.usage() ? "\n" + addUsage + "\nNothing was changed." : "")); return token.usage() ? 2 : 1; }
                List<String> groups = new ArrayList<>();
                for (int i = 5 + token.words(); i < args.length; i++) if (args[i].equals("--group")) groups = List.of(flagValue(args, i++).split(","));
                Peers.add(store, args[3], args[4], token.value(), groups);
                System.out.println("peer " + args[3] + " → " + args[4] + (groups.isEmpty() ? "" : "  groups: " + String.join(",", groups)) + (token.file().isEmpty() ? "" : "  (the token was read from " + token.file() + ")"));
            }
            case "remove" -> {
                if (args.length < 4) { System.err.println("usage: researchzosho peer remove <name>"); return 2; }
                System.out.println(Peers.remove(store, args[3]) ? "removed" : "no such peer");
            }
            case "ask" -> {
                if (args.length < 5) { System.err.println("usage: researchzosho peer ask <name|group|all> <question…>"); return 2; }
                var peers = Peers.select(store, args[3]);
                if (peers.isEmpty()) { System.out.println("no peer or group named " + args[3]); return 1; }
                String q = String.join(" ", Arrays.asList(args).subList(4, args.length));
                System.out.println(Peers.render(Peers.ask(peers, q, 6)));
            }
            default -> { System.err.println("usage: researchzosho peer list | add <name> <url> <token> [--group a,b] | remove <name> | ask <name|group|all> <question…>"); return 2; }
        }
        return 0;
    }

    /** The sharing settings, live; `researchzosho research` shows them, the sub-verbs change them in the config file. */
    static int research(LibraryStore store, String[] args) throws IOException {
        if (args.length < 3) {
            System.out.println("research: " + ResearchSettings.describe());
            System.out.println("  settings live in " + Config.userConfigPath() + " (research.workers, research.pause, research.window). A running question follows at its next turn");
            Jobs jobs = new Jobs(store, j -> { throw new IllegalStateException("read only"); });
            var today = jobs.turnsTodayByPatron();
            if (today.isEmpty()) System.out.println("  today: no research turns spent yet");
            else for (var e : today.entrySet()) System.out.println("  today: " + e.getKey() + " spent " + e.getValue() + " turn(s)");
            for (var j : jobs.active()) {
                if (!"research".equals(j.path("kind").asText())) continue;
                System.out.println("  " + j.path("job_id").asText() + " [" + j.path("state").asText() + "] " + Acquisitions.compress(j.path("args").path("question").asText(), 90));
            }
            return 0;
        }
        switch (args[2]) {
            case "workers" -> {
                if (args.length >= 4 && args[3].equalsIgnoreCase("auto")) {
                    Config.set(ResearchSettings.WORKERS, "auto");
                    System.out.println("research.workers = auto: " + ModelSlots.current().readers() + " readers a run, from what the model server answers at once. A running question follows at its next turn");
                    return 0;
                }
                if (args.length < 4 || !args[3].matches("\\d+") || Integer.parseInt(args[3]) < 1) { System.err.println("usage: researchzosho research workers <n≥1>|auto"); return 2; }
                Config.set(ResearchSettings.WORKERS, args[3]);
                System.out.println("research.workers = " + args[3] + ". A running question follows at its next turn");
            }
            case "ask" -> {
                // file a question from the command line, as the person; the service picks it up within seconds
                if (args.length < 4) { System.err.println("usage: researchzosho research ask \"<question…>\" [--goal <name>] [--model <name>] [--seek <group>] [--depth] [--quick|--priority] [--shelves|--web] [--max-turns N] [--max-minutes N] [--no-paid] [--length short|medium|long|<words>] [--citations numbered|apa|mla|chicago|ieee] [--shape report|reading-list|outline] [--field <name>] [--allow explicit,howto]\n  --length, --citations and --shape: how long the report is, how its sources are written, and whether it is a report, a reading list or an outline\n  --no-paid leaves the paid search places (Exa, Tavily, your own search service, Serper, SerpApi, Brave) and Firecrawl off for this run; the free places answer\n  --field <name>, or --<name>, researches the question in that field's mode\n  --allow explicit lets into this run the pornography and gore the library leaves out by default; --allow howto lets in step-by-step instructions for making weapons, explosives and illegal drugs and for running exploit code\n  --allow self-harm sends a question that reads as a person asking about harming themselves, which is otherwise sent only after a yes at a terminal"); return 2; }
                List<String> words = new ArrayList<>();
                List<String> allow = new ArrayList<>();
                String mode = "broad", sources = "both", field = "", goal = "", how = "cli-flag", allowHow = "cli-flag", modelEntry = "", seek = "", length = "", citations = "", shape = ""; boolean quick = false, priority = false, paid = true; int maxTurns = -1, maxMinutes = -1;
                try {
                    for (int i = 3; i < args.length; i++) {
                        switch (args[i]) {
                            case "--depth" -> mode = "depth";
                            case "--broad" -> mode = "broad";
                            case "--quick", "--now" -> quick = true;
                            case "--priority", "--first" -> priority = true;
                            case "--shelves" -> sources = "shelves";
                            case "--web" -> sources = "web";
                            case "--max-turns" -> maxTurns = flagInt(args, i++);
                            case "--max-minutes" -> maxMinutes = flagInt(args, i++);
                            case "--no-paid" -> paid = false;
                            case "--field" -> { if (i + 1 >= args.length) throw new IllegalArgumentException("--field needs the name of a field, for example --field science"); field = args[++i]; }
                            case "--goal" -> { if (i + 1 >= args.length) throw new IllegalArgumentException("--goal needs the name of a goal, for example --goal home"); goal = args[++i]; }
                            case "--model" -> { if (i + 1 >= args.length) throw new IllegalArgumentException("--model needs the name of a model, for example --model deepseek (researchzosho models lists them)"); modelEntry = args[++i]; }
                            case "--seek" -> { if (i + 1 >= args.length) throw new IllegalArgumentException("--seek needs the name of a seek group, for example --seek gedcom-7"); seek = Seeks.checkedName(args[++i]); }
                            case "--length" -> { if (i + 1 >= args.length) throw new IllegalArgumentException("--length needs short, medium, long or a number of words, for example --length short"); length = args[++i]; }
                            case "--citations" -> { if (i + 1 >= args.length) throw new IllegalArgumentException("--citations needs numbered, apa, mla, chicago or ieee, for example --citations apa"); citations = args[++i]; }
                            case "--shape" -> { if (i + 1 >= args.length) throw new IllegalArgumentException("--shape needs report, reading-list or outline, for example --shape reading-list"); shape = args[++i]; }
                            case "--allow" -> {
                                if (i + 1 >= args.length) throw new IllegalArgumentException("--allow needs what to let in: explicit, howto, or both as explicit,howto");
                                for (String a : args[++i].split(",")) if (!a.isBlank()) allow.add(a.strip().toLowerCase(Locale.ROOT));
                            }
                            default -> {
                                // --<a field's name> asks for that field, as --field <name> does
                                if (args[i].startsWith("--") && Profiles.named(args[i].substring(2)) != null) field = args[i].substring(2);
                                else words.add(args[i]);
                            }
                        }
                    }
                } catch (IllegalArgumentException e) { System.err.println(e.getMessage()); return 2; }
                String q = String.join(" ", words).strip();
                ObjectNode ask = new ObjectMapper().createObjectNode();
                ask.put("question", q); ask.put("mode", mode); ask.put("sources", sources);
                if (!paid) ask.put("paid", false);
                if (!modelEntry.isEmpty()) ask.put("model", modelEntry);
                if (!seek.isEmpty()) ask.put("seek", seek);
                if (quick) ask.put("quick", true);
                if (priority) ask.put("priority", true);
                if (maxTurns >= 0) ask.put("max_turns", maxTurns);
                if (maxMinutes >= 0) ask.put("max_minutes", maxMinutes);
                if (!length.isEmpty()) ask.put("length", length);
                if (!citations.isEmpty()) ask.put("citations", citations);
                if (!shape.isEmpty()) ask.put("shape", shape);
                ReportOptions options;
                try { options = ReportOptions.of(ask); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 2; }
                ask.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
                // a question that looks like a field's that joins only when asked: a person at the keyboard is asked once, no being the answer
                // Enter gives; a script is told the command that asks for it, and the question goes as ordinary research
                String told = null;
                if (field.isEmpty() && q.length() >= 12) {
                    Fields.Suggestion s = Fields.suggest(store, q);
                    // at a terminal, the person said yes to this question before: it goes as they said, and they are not asked again
                    if (s != null && Interaction.interactive() && "yes".equals(Fields.answered(store, q, s.field()))) { field = s.field(); how = "cli-yes"; }
                    else if (s != null && Interaction.interactive() && !Fields.seen(store, q, s.field())) {
                        boolean yes = Interaction.yes(s.question());
                        Fields.note(store, q, s.field(), "asked", yes ? "yes" : "no", "cli");
                        if (yes) { field = s.field(); how = "cli-yes"; }
                    } else if (s != null && !Fields.seen(store, q, s.field())) {
                        Fields.note(store, q, s.field(), "told", "", "cli");
                        told = s.command(q);
                    }
                }
                // what answering it may need that the library leaves out by default: asked every time at a terminal, never remembered; a script is
                // told the flag that lets it in, and the run goes with it left out
                String toldContent = null;
                if (!q.isBlank()) {   // every question, however short: a short one is still asked whether it is a person asking about harming themselves
                    ContentOffer.Detected detected = ContentOffer.detect(q, null);
                    // a person asking about harming themselves: where to find help first; then, at a terminal, whether to research it at all
                    if (detected.showHelp() && !allow.contains(ContentPolicy.SELF_HARM)) {
                        System.out.println(CrisisHelp.text());
                        System.out.println();
                        if (detected.harm() == ContentOffer.Harm.SURE) {
                            if (!Interaction.interactive()) {
                                System.out.println("Nothing was sent. To research this question, send it again with --allow self-harm: researchzosho research ask " + Fields.quoted(q) + " --allow self-harm");
                                return 1;
                            }
                            if (!Interaction.yes(CrisisHelp.QUESTION)) { System.out.println("Nothing was sent. The question is not researched."); return 0; }
                            allow.add(ContentPolicy.SELF_HARM);
                            allowHow = "cli-yes";
                        }
                    }
                    List<String> needs = new ArrayList<>(detected.needs());
                    needs.removeAll(allow);
                    if (!needs.isEmpty() && Interaction.interactive()) {
                        if (Interaction.yes(ContentOffer.question(needs, 1))) { allow.addAll(needs); allowHow = "cli-yes"; }
                    } else if (!needs.isEmpty()) toldContent = ContentOffer.command(q, needs);
                }
                if (!field.isEmpty()) ask.put("field", field);
                if (!goal.isEmpty()) ask.put("goal", goal);
                if (!allow.isEmpty()) { var al = ask.putArray("allow"); allow.forEach(al::add); ask.put("allow_how", allowHow); }
                try {
                    var r = new LibraryProtocol(store).research(ask, new LibraryProtocol.Way(how, "cli", false));
                    System.out.println("sent as " + r.path("job_id").asText() + (r.hasNonNull("field") ? ", in " + r.path("field").asText() + " mode" : "") + (quick ? " (quick: front of the line, short limits)" : "") + ". The service picks it up within seconds. researchzosho jobs " + r.path("job_id").asText() + " shows how it goes");
                    if (!options.isEmpty()) System.out.println("The report is to be " + options.described() + ".");
                    if (!r.path("cost").path("said").asText("").isEmpty()) System.out.println(r.path("cost").path("said").asText());   // what it may cost, and what is left under its caps (0.8.5)
                    String letIn = ContentOffer.described(LibraryProtocol.allowOf(r));
                    if (!letIn.isEmpty()) System.out.println("This run lets in " + letIn + ", for this question only, because you asked for it.");
                    Profile yt = Fields.enabledNamed(store, "youtube");
                    if (yt != null && ("youtube".equalsIgnoreCase(field) || yt.applies(q)) && !Video.installed()) System.out.println(Video.NOT_INSTALLED_NOTE);
                    if (told != null) System.out.println(told);
                    if (toldContent != null) System.out.println(toldContent);
                } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
            }
            case "stop" -> {
                if (args.length < 4) { System.err.println("usage: researchzosho research stop <J-…>"); return 2; }
                var a = new ObjectMapper().createObjectNode(); a.put("op", "stop"); a.put("job_id", args[3]);
                a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
                try {
                    var r = new LibraryProtocol(store).job(a);
                    String id = args[3];
                    System.out.println(stopSaid(id, r));
                }
                catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
            }
            case "pause" -> { Config.set(ResearchSettings.PAUSE, "on"); System.out.println("research paused. Queued questions wait, and a running question stops at its next turn (resume: researchzosho research resume)"); }
            case "resume" -> { Config.set(ResearchSettings.PAUSE, "off"); System.out.println("research resumed"); }
            case "window" -> {
                if (args.length < 4) { System.err.println("usage: researchzosho research window <HH:MM-HH:MM|off>"); return 2; }
                if (!args[3].equalsIgnoreCase("off") && !ResearchSettings.validWindow(args[3])) { System.err.println("a window is HH:MM-HH:MM (it may cross midnight), or off"); return 2; }
                Config.set(ResearchSettings.WINDOW, args[3].equalsIgnoreCase("off") ? "off" : args[3]);
                System.out.println(args[3].equalsIgnoreCase("off") ? "research.window = off. Questions are picked up at any hour" : "research.window = " + args[3] + ". Questions are picked up only inside it. A running question finishes");
            }
            default -> { System.err.println("usage: researchzosho research [ask \"<question…>\" [--depth] [--quick|--priority] | workers <n> | pause | resume | window <HH:MM-HH:MM|off>]"); return 2; }
        }
        return 0;
    }

    /** `researchzosho stats [<n>]`: the run ledger — the last rows and the aggregates over them. */
    static int stats(LibraryStore store, String[] args) throws Exception {
        int n = args.length > 2 && args[2].matches("\\d+") ? Integer.parseInt(args[2]) : 20;
        var rows = RunLedger.read(store, n);
        if (rows.isEmpty()) { System.out.println("No research runs recorded yet (" + RunLedger.file(store) + "). A research run writes its row when it finishes"); return 0; }
        System.out.println("the last " + rows.size() + " research run(s), oldest first:");
        for (var r : rows) System.out.println("  " + RunLedger.line(r));
        System.out.println();
        for (var e : RunLedger.summary(rows).entrySet()) System.out.println("  " + e.getKey() + ": " + e.getValue());
        System.out.println("  traces: " + store.root().resolve("catalog").resolve("traces") + " (every model call of a run, one file each)");
        return 0;
    }

    /** `researchzosho chat`: the terminal front of the Librarian. Lines in, replies out; a few slash commands. */
    /** The day a chat session began, from its id (C-2026-09-17-14-39-52), or null. */
    static LocalDate sessionDay(String id) {
        Matcher m = Pattern.compile("^C-(\\d{4}-\\d{2}-\\d{2})").matcher(id == null ? "" : id);
        try { return m.find() ? LocalDate.parse(m.group(1)) : null; } catch (Exception e) { return null; }
    }

    /** How often the terminal chat looks at the runs it follows. */
    static final int CHAT_WATCH_SECONDS = Config.getInt("RESEARCHZOSHO_CHAT_WATCH_SECONDS", 15);
    /** The terminal chat prints a followed run's line on every stage change, and this often in between. */
    static final int CHAT_STATUS_MINUTES = Math.max(1, Config.getInt("RESEARCHZOSHO_CHAT_STATUS_MINUTES", 5));

    static int chat(LibraryStore store, String[] args, String baseUrl, String model) throws Exception {
        if (InstallCount.TERMINAL.getAsBoolean()) Version.checksOnItsOwn(0, Updater::autoTurn);   // a chat that stays open for days is kept up to date too (2026-12-16)
        Librarian.Session session = null;
        for (int i = 2; i < args.length; i++) {
            if (args[i].equals("--new")) session = Librarian.Session.open(store);
            else if (args[i].equals("--resume") && i + 1 < args.length) { session = Librarian.Session.resume(store, args[++i]); if (session == null) { System.err.println("no session " + args[i] + " (researchzosho chat --sessions lists them)"); return 2; } }
            else if (args[i].equals("--sessions")) { for (String id : Librarian.Session.list(store)) { var sx = Librarian.Session.resume(store, id); System.out.println("  " + id + "  " + (sx == null ? "" : sx.title())); } return 0; }
            else if (args[i].equals("--delete")) return chatDelete(store, i + 1 < args.length && !args[i + 1].startsWith("--") ? args[i + 1] : "", List.of(args).contains("--yes"));
        }
        // the latest conversation continues only while it has been quiet for less than a day, the web chat's rule too; an older one is kept, and said,
        // not resumed in silence (the chat opened on a three-week-old session and showed its last reply as if new, 2026-10-08)
        String kept = null;
        if (session == null) {
            session = Librarian.Session.latest(store);
            LocalDate began = sessionDay(session.id);
            if (session.quietForADay(System.currentTimeMillis())) { kept = session.id + (began == null ? "" : " (" + began + ")"); session = Librarian.Session.open(store); }
        }
        Researcher.Drive drive = Researcher.watchedChat(baseUrl, model);   // watched: when the model declines, the chat says so
        if (!Crews.driveAnswers(baseUrl)) { System.err.println("no model answers at " + baseUrl + " — the Librarian needs one to talk (researchzosho setup, or researchzosho model install)"); return 1; }
        // a quiet screen: the drive's request lines belong in a log, not between the person and the Librarian
        try { Logs.warnOnly("org.researchzosho"); } catch (Throwable ignored) { }
        Librarian lib = new Librarian(store, drive, Librarian.person(), session);
        final ChatIo[] ioH = {ChatIo.open(store)};
        // a chat in a terminal lives past one command: while the library is encrypted or opened it lets go of it, keeps no history in it, and
        // says how far it has come; after, it reads the library afresh (stage 4b)
        StepAside.longLived(PersonEncryption.folder(store), () -> ioH[0].historyAt(null));
        final long[] cameBack = {StepAside.cameBack()};
        String name = store.identity().name();
        System.out.println((session.messages().isEmpty() ? Chrome.now().t("The Librarian of {0}. Session {1}.", name, session.id) : Chrome.now().t("The Librarian of {0}. Session {1}, continued.", name, session.id)) + " " + Chrome.now().t("/help for the commands, /quit to leave."));
        if (kept != null) System.out.println(Chrome.now().t("Your last conversation, {0}, is kept: {1} continues it.", kept, "researchzosho chat --resume " + kept.replaceAll(" .*$", "")));
        if (!session.messages().isEmpty()) System.out.println("\n" + Chrome.now().t("Earlier in this session:"));
        if (!session.messages().isEmpty()) { var ms = session.messages(); for (int i = Math.max(0, ms.size() - 2); i < ms.size(); i++) { var m = ms.get(i); if (m.path("role").asText().equals("user")) System.out.println("\n> " + m.path("content").asText()); else if (m.path("role").asText().equals("assistant") && !m.path("content").asText("").isBlank()) System.out.println("\n" + ChatShown.terminal(m.path("content").asText(), m.path("shown"), ChatShown.address(store), Chrome.now())); } }   // the library's addresses full, and what it showed under the reply
        // the chat follows the runs it starts: a line when a run's stage changes, one notice when it is done
        final Librarian.Session[] current = {session};
        Thread watcher = new Thread(() -> {
            Map<String, String> lastStage = new HashMap<>(), lastMinute = new HashMap<>();
            LibraryProtocol lp = new LibraryProtocol(store);
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(CHAT_WATCH_SECONDS * 1000L);
                    for (String jobId : current[0].watched()) {
                        var a = new ObjectMapper().createObjectNode().put("job_id", jobId);
                        a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
                        RunProgress.View v = RunProgress.of(lp.job(a).path("job"), System.currentTimeMillis(), RunProgress.typicalSeconds(lp, a.path("patron")));
                        if (!v.active()) {
                            int before = current[0].size();
                            String told = current[0].told(jobId, v);
                            for (ObjectNode m : current[0].repliesSince(before)) told = ChatShown.terminal(told, m.path("shown"), ChatShown.address(store), Chrome.now());   // a collection's end: its gallery and pictures by their full addresses
                            ioH[0].notifyLine("  " + ChatShown.forTerminal(told, ChatShown.address(store)).replace("\n", "\n  ")); lastStage.remove(jobId); continue;
                        }
                        long minute = v.elapsedSeconds() / 60;
                        boolean due = minute > 0 && minute % CHAT_STATUS_MINUTES == 0 && !String.valueOf(minute).equals(lastMinute.put(jobId, String.valueOf(minute)));   // a long stage is not silent
                        if (!v.stage().equals(lastStage.put(jobId, v.stage())) || due) ioH[0].notifyLine("  " + RunProgress.line(v));
                    }
                } catch (InterruptedException e) { return; } catch (Exception ignored) { }
            }
        }, "chat-runs");
        watcher.setDaemon(true); watcher.start();
        Set<String> announced = new HashSet<>(session.watched());
        // the chat's own commands, one path with the Chat page (ChatCommands): what the terminal alone can do is behind its front
        final Librarian[] libH = {lib};
        final Researcher.Drive[] driveH = {drive};
        ChatCommands.Front front = new ChatCommands.Front() {
            @Override public Librarian.Session session() { return current[0]; }
            @Override public String open() throws IOException {
                libH[0].leaveUnanswered();
                current[0] = Librarian.Session.open(store);
                libH[0] = new Librarian(store, driveH[0], Librarian.person(), current[0]);
                return current[0].id;
            }
            @Override public Librarian.Session resume(String id) throws IOException {
                Librarian.Session sx = Librarian.Session.resume(store, id);
                if (sx == null) return null;
                current[0] = sx; libH[0] = new Librarian(store, driveH[0], Librarian.person(), sx);
                return sx;
            }
            @Override public void modelChanged(ModelEntries.Entry e) {
                if (e == null) { Auto.Pick pick = Auto.choose(store, Auto.Job.chat()); driveH[0] = Researcher.watchedChat(pick.entry().drive(), pick.entry().model()); }
                else driveH[0] = Researcher.watchedChat(e.drive(), e.model());
                libH[0] = new Librarian(store, driveH[0], Librarian.person(), current[0]);
            }
            @Override public boolean atTheTerminal() { return true; }
            @Override public String helpExtra() { return Chrome.now().t("up and down arrows go through what you typed before, Ctrl-R searches it, Ctrl-C clears the line, Ctrl-D leaves"); }
        };
        final String[] defaultSig = {Config.get("RESEARCHZOSHO_DRIVE", "") + "\0" + Config.get("RESEARCHZOSHO_MODEL", "")};
        while (true) {
            System.out.println();
            String line = ioH[0].readLine("> ");
            if (line == null) break;
            line = line.strip();
            if (line.isEmpty() && !libH[0].waitingForAnswer()) continue;   // while the library waits for a (y/N) answer, Enter is no
            if (Librarian.QUIT.contains(line)) break;
            try (StepAside.Held held = StepAside.enter()) {
            if (held.door() != null) { System.out.println("  " + held.door()); continue; }
            if (StepAside.cameBack() != cameBack[0]) {   // the library was encrypted or opened while this chat was open: its paths read afresh
                cameBack[0] = StepAside.cameBack();
                store.reopen();
                Librarian.Session again = Librarian.Session.resume(store, current[0].id);
                if (again != null) current[0] = again;
                libH[0] = new Librarian(store, driveH[0], Librarian.person(), current[0]);
                ioH[0].historyAt(ChatIo.historyFile(store));
            }
            if (current[0].gone()) System.out.println("  " + Chrome.now().t("This conversation was deleted elsewhere, so a fresh one is open: {0}.", front.open()));   // the page deleted it while this chat sat open: nothing goes back into it
            String nowSig = Config.get("RESEARCHZOSHO_DRIVE", "") + "\0" + Config.get("RESEARCHZOSHO_MODEL", "");
            if (!nowSig.equals(defaultSig[0])) {
                defaultSig[0] = nowSig;
                if (current[0].model().isEmpty() || current[0].model().equals(ModelEntries.DEFAULT)) front.modelChanged(ModelEntries.defaultEntry());
            }
            String taken;
            if (line.startsWith("/") || !libH[0].waitingForAnswer()) { System.out.print("  …"); System.out.flush(); }   // a field's reply may take the model a moment
            try { taken = ChatCommands.reply(store, Patrons.Patron.PERSON, "terminal", line, libH[0].waitingForAnswer(), front); }
            catch (IOException e) { taken = Chrome.now().t("That did not work: {0}", e.getMessage()); }
            System.out.print("\r   \r"); System.out.flush();
            if (taken != null) { defaultSig[0] = Config.get("RESEARCHZOSHO_DRIVE", "") + "\0" + Config.get("RESEARCHZOSHO_MODEL", ""); for (String l : ChatIo.plain(taken).split("\n")) System.out.println("  " + l); continue; }   // a report read in, a field's reply: words a model may have written
            QuickTurn.Asked quickly = QuickTurn.parse(line);   // a quick answer or a draft check: what it does, and the most time it takes
            if (quickly != null && !quickly.words().isEmpty()) System.out.println("  " + QuickTurn.waiting(store, current[0], quickly.kind()));
            System.out.print("  …"); System.out.flush();
            String reply;
            int before = current[0].size();
            // the reply is printed the moment it is saved, with every line of the library's own; a picture under it is asked for after, and
            // printed when it comes (2026-12-06: the terminal waited for that ask before it showed anything)
            String[] printed = {null};
            libH[0].whenSaved(saved -> { String shown = forTerminal(store, current[0], saved, before); System.out.print("\r   \r"); synchronized (System.out) { System.out.println(ChatIo.plain(shown)); } printed[0] = saved; });
            try { reply = libH[0].say(line, line); } catch (Exception e) { String away = Librarian.awayReply(e); reply = away.isEmpty() ? Chrome.now().t("(the model did not answer: {0})", e.getMessage()) : away; }
            finally { libH[0].whenSaved(null); }
            String afterSig = Config.get("RESEARCHZOSHO_DRIVE", "") + "\0" + Config.get("RESEARCHZOSHO_MODEL", "");
            if (!afterSig.equals(defaultSig[0])) {
                defaultSig[0] = afterSig;
                if (current[0].model().isEmpty() || current[0].model().equals(ModelEntries.DEFAULT)) front.modelChanged(ModelEntries.defaultEntry());
            }
            if (printed[0] == null) {
                String shown = forTerminal(store, current[0], reply, before);
                System.out.print("\r   \r");
                synchronized (System.out) { System.out.println(ChatIo.plain(shown)); }   // the model's words, with no control character a terminal would obey
            } else if (reply.startsWith(printed[0]) && reply.length() > printed[0].length()) {
                synchronized (System.out) { System.out.println(ChatIo.plain(ChatShown.forTerminal(reply.substring(printed[0].length()).strip(), ChatShown.address(store)))); }   // the picture, as it came
            }
            for (String jobId : current[0].watched()) if (announced.add(jobId)) System.out.println("  " + Chrome.now().t("following {0}: this chat shows its stage and says when it is done. /runs shows it now", jobId));
            }
        }
        lib = libH[0]; session = current[0];
        watcher.interrupt();
        ioH[0].close();
        if (lib.waitingForAnswer()) { String left = lib.leaveUnanswered(); if (!left.isEmpty()) System.out.println(left); }
        System.out.println(Chrome.now().t("Session {0} is kept; researchzosho chat continues it.", session.id));
        return 0;
    }

    /**
     * A reply as the terminal shows it: the library's own addresses in it as a terminal opens them, and what the library shows under the
     * replies saved since {@code before}: the gallery and each picture by its full address.
     */
    static String forTerminal(LibraryStore store, Librarian.Session session, String reply, int before) {
        String out = ChatShown.forTerminal(reply, ChatShown.address(store));
        for (ObjectNode m : session.repliesSince(before)) { String under = ChatShown.text(m.path("shown"), ChatShown.address(store), Chrome.now(), ChatShown.galleryIn(m.path("content").asText(""), m.path("shown"))); if (!under.isEmpty()) out = out + "\n\n" + under; }
        return out;
    }

    /**
     * {@code researchzosho chat --delete <id> [--yes]}: one of the conversations, by its id or a unique start of it as --resume takes it.
     * Without --yes it says what deleting means and the command that does it; with --yes it is deleted ({@link Librarian.Session#delete}).
     */
    static int chatDelete(LibraryStore store, String id, boolean yes) throws IOException {
        Chrome c = Chrome.now();
        if (id.isEmpty()) { System.err.println(c.t("Say which conversation: researchzosho chat --delete and its id. researchzosho chat --sessions lists them.")); return 2; }
        Librarian.Session s = Librarian.Session.resume(store, id, Librarian.person());
        if (s == null) { System.err.println(c.t("No conversation of yours has the id {0}, so nothing was deleted. researchzosho chat --sessions lists them.", id)); return 2; }
        if (!yes) { System.out.println(c.t("Delete the conversation “{0}” ({1})?", s.named(), s.id) + " " + c.t(Librarian.DELETE_MEANS) + "\n" + c.t("To go ahead: {0}", "researchzosho chat --delete " + s.id + " --yes")); return 0; }
        Librarian.Session.Deleted d = Librarian.Session.delete(store, s.id, Librarian.person());
        if (d.outcome() != Librarian.Session.Outcome.DELETED) { System.err.println(d.said()); return 1; }
        System.out.println(d.said());
        return 0;
    }

    /** `researchzosho jobs [<J-…>]`: the runs, or one run — the line the CLI names after `research ask` (it was named and missing through 0.1.8). */
    /** {@code researchzosho owned}: the ledger of what the person owns — import a file of their records, look something up, forget a file. */
    static int myShelfCommand(LibraryStore store, String[] args) throws IOException {
        var a = new ObjectMapper().createObjectNode();
        a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
        String sub = args.length > 2 ? args[2] : "profile";
        List<String> words = new ArrayList<>();
        try {
            switch (sub) {
                case "profile" -> a.put("op", "profile");
                case "have" -> a.put("op", "have");
                case "liked" -> a.put("op", "liked");
                case "refresh" -> a.put("op", "refresh");
                case "dna" -> a.put("op", "dna");
                case "like" -> a.put("op", "like");
                case "browse" -> a.put("op", "browse");
                default -> { System.err.println("usage: researchzosho myshelf [profile | have <title> [--by <author>] | liked <words> [--stars N] [--limit N] | refresh [--minutes N] | dna [<title> [--by <author>]] [--minutes N] | like <title> [--by <author>] [--limit N] | browse [--limit N] [--seed N]]"); return 2; }
            }
            for (int i = 3; i < args.length; i++) {
                switch (args[i]) {
                    case "--by" -> a.put("author", flagValue(args, i++));
                    case "--stars" -> a.put("stars", Double.parseDouble(flagValue(args, i++)));
                    case "--minutes" -> a.put("minutes", flagInt(args, i++));
                    case "--limit" -> a.put("limit", flagInt(args, i++));
                    case "--seed" -> a.put("seed", flagInt(args, i++));
                    default -> { if (args[i].startsWith("--")) { System.err.println("unknown flag " + args[i]); return 2; } words.add(args[i]); }
                }
            }
        } catch (IllegalArgumentException e) { System.err.println(e.getMessage()); return 2; }
        if (sub.equals("have")) { if (words.isEmpty()) { System.err.println("usage: researchzosho myshelf have <title> [--by <author>]"); return 2; } a.put("title", String.join(" ", words)); }
        else if (sub.equals("dna")) { if (!words.isEmpty()) a.put("title", String.join(" ", words)); else System.out.println("Reading the shelf for its DNA now; a book takes the model about a minute."); }
        else if (sub.equals("like")) { if (words.isEmpty()) { System.err.println("usage: researchzosho myshelf like <title> [--by <author>] [--limit N]"); return 2; } a.put("title", String.join(" ", words)); if (!a.has("limit")) a.put("limit", 10); }
        else if (!words.isEmpty()) a.put("words", String.join(" ", words));
        ObjectNode r;
        try { r = new LibraryProtocol(store).myShelf(a); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
        if ((sub.equals("profile") || sub.equals("dna") || sub.equals("like") || sub.equals("browse")) && r.hasNonNull("text")) { System.out.println(r.path("text").asText().stripTrailing()); return 0; }
        System.out.println(r.path("summary").asText());
        for (var f : r.path("found")) System.out.println("  " + f.path("where").asText() + ": " + f.path("detail").asText());
        for (var b : r.path("books")) System.out.println("  " + b.asText());
        return 0;
    }

    static int prefsCommand(LibraryStore store, String[] args) throws IOException {
        var a = new ObjectMapper().createObjectNode();
        a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
        String sub = args.length > 2 ? args[2] : "show";
        switch (sub) {
            case "show", "draft", "learn" -> a.put("op", sub);
            case "set" -> { if (args.length < 5) { System.err.println("usage: researchzosho prefs set <name> <value…>   (names: weight.subject, roam, popularity, words, exclude.author, prefer.mood, avoid.kind …)"); return 2; } a.put("op", "set"); a.put("name", args[3]); a.put("value", String.join(" ", Arrays.copyOfRange(args, 4, args.length))); }
            case "unset" -> { if (args.length < 4) { System.err.println("usage: researchzosho prefs unset <name> [<value>]"); return 2; } a.put("op", "unset"); a.put("name", args[3]); if (args.length > 4) a.put("value", String.join(" ", Arrays.copyOfRange(args, 4, args.length))); }
            case "export", "import" -> { if (args.length < 4) { System.err.println("usage: researchzosho prefs " + sub + " <file>"); return 2; } a.put("op", sub); a.put("path", Path.of(args[3]).toAbsolutePath().normalize().toString()); }
            default -> { System.err.println("usage: researchzosho prefs [show | draft | set <name> <value…> | unset <name> [<value>] | export <file> | import <file> | learn]"); return 2; }
        }
        ObjectNode r;
        try { r = new LibraryProtocol(store).prefs(a); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
        System.out.println(r.path("summary").asText());
        if (sub.equals("show") || sub.equals("draft") || sub.equals("learn")) System.out.println(r.path("text").asText().stripTrailing());
        return 0;
    }

    static int dnaCommand(LibraryStore store, String[] args) throws IOException {
        var a = new ObjectMapper().createObjectNode();
        a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
        String sub = args.length > 2 ? args[2] : "status";
        String usage = "usage: researchzosho dna [status | records [--minutes N] | pack export <file> [--kind book|podcast] [--as <name>] | pack import <file> | pack refresh [--kind book|podcast]]";
        if (sub.equals("status")) a.put("op", "status");
        else if (sub.equals("records")) { a.put("op", "records"); for (int i = 3; i + 1 < args.length; i++) if (args[i].equals("--minutes")) a.put("minutes", Integer.parseInt(args[i + 1])); System.out.println("Asking the catalogue for your books' records now, the labelled ones first, a few a second."); }
        else if (sub.equals("pack") && args.length > 3) {
            String what = args[3];
            List<String> rest = new ArrayList<>();
            try {
                for (int i = 4; i < args.length; i++) {
                    switch (args[i]) {
                        case "--kind" -> a.put("kind", flagValue(args, i++));
                        case "--as" -> a.put("contributor", flagValue(args, i++));
                        default -> { if (args[i].startsWith("--")) { System.err.println("unknown flag " + args[i]); return 2; } rest.add(args[i]); }
                    }
                }
            } catch (IllegalArgumentException e) { System.err.println(e.getMessage()); return 2; }
            switch (what) {
                case "export", "import" -> { if (rest.isEmpty()) { System.err.println("usage: researchzosho dna pack " + what + " <file>"); return 2; } a.put("op", "pack-" + what); a.put("path", Path.of(rest.get(0)).toAbsolutePath().normalize().toString()); }
                case "refresh" -> a.put("op", "pack-refresh");
                default -> { System.err.println(usage); return 2; }
            }
        } else { System.err.println(usage); return 2; }
        ObjectNode r;
        try { r = new LibraryProtocol(store).dna(a); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
        System.out.println(sub.equals("status") ? r.path("text").asText() : r.path("summary").asText());
        return 0;
    }

    static int reactCommand(LibraryStore store, String[] args) throws IOException {
        var a = new ObjectMapper().createObjectNode();
        a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
        if (args.length < 4) { System.err.println("usage: researchzosho react <like|dislike|seen|own> <title…> [--by <author>] [--about <title>]"); return 2; }
        a.put("reaction", args[2]);
        List<String> words = new ArrayList<>();
        try {
            for (int i = 3; i < args.length; i++) {
                switch (args[i]) {
                    case "--by" -> a.put("author", flagValue(args, i++));
                    case "--about" -> a.put("about", flagValue(args, i++));
                    default -> { if (args[i].startsWith("--")) { System.err.println("unknown flag " + args[i]); return 2; } words.add(args[i]); }
                }
            }
        } catch (IllegalArgumentException e) { System.err.println(e.getMessage()); return 2; }
        if (words.isEmpty()) { System.err.println("usage: researchzosho react <like|dislike|seen|own> <title…> [--by <author>] [--about <title>]"); return 2; }
        a.put("title", String.join(" ", words));
        ObjectNode r;
        try { r = new LibraryProtocol(store).react(a); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
        System.out.println(r.path("summary").asText());
        return 0;
    }

    static int ownedCommand(LibraryStore store, String[] args) throws IOException {
        var a = new ObjectMapper().createObjectNode();
        a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
        String sub = args.length > 2 ? args[2] : "status";
        List<String> words = new ArrayList<>();
        try {
            switch (sub) {
                case "import" -> { if (args.length < 4) { System.err.println("usage: researchzosho owned import <file|folder> [--from amazon|mail|bank|google|apple] [--currency USD]"); return 2; } a.put("op", "import"); a.put("path", Path.of(args[3]).toAbsolutePath().normalize().toString()); }
                case "find" -> a.put("op", "find");
                case "list", "status" -> a.put("op", sub);
                case "recalls" -> { a.put("op", "recalls"); if (args.length > 3 && args[3].equals("check")) a.put("check", true); else if (args.length > 4 && args[3].equals("dismiss")) a.put("hit", args[4]); }
                case "forget" -> { if (args.length < 4) { System.err.println("usage: researchzosho owned forget <file as `researchzosho owned` lists it>"); return 2; } a.put("op", "forget"); a.put("file", args[3]); }
                default -> { System.err.println("usage: researchzosho owned [import <file> | find <words> | list | recalls [check | dismiss <id>] | forget <file>]"); return 2; }
            }
            for (int i = sub.equals("import") || sub.equals("forget") ? 4 : sub.equals("recalls") ? args.length : 3; i < args.length; i++) {
                switch (args[i]) {
                    case "--from" -> a.put("kind", flagValue(args, i++));
                    case "--currency" -> a.put("currency", flagValue(args, i++));
                    case "--year" -> a.put("year", flagValue(args, i++));
                    case "--shop" -> a.put("shop", flagValue(args, i++));
                    case "--limit" -> a.put("limit", flagInt(args, i++));
                    default -> { if (args[i].startsWith("--")) { System.err.println("unknown flag " + args[i]); return 2; } words.add(args[i]); }
                }
            }
        } catch (IllegalArgumentException e) { System.err.println(e.getMessage()); return 2; }
        if (!words.isEmpty()) a.put("words", String.join(" ", words));
        ObjectNode r;
        try { r = new LibraryProtocol(store).owned(a); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
        System.out.println(r.path("summary").asText());
        for (var l : r.path("lines")) {
            String price = l.path("total").asText().isEmpty() ? l.path("unit_price").asText() : l.path("total").asText();
            System.out.println("  " + l.path("date").asText() + "  " + l.path("shop").asText() + "  " + l.path("title").asText()
                    + (l.path("qty").asInt(1) > 1 ? "  ×" + l.path("qty").asInt() : "") + (price.isEmpty() ? "" : "  " + price + " " + l.path("currency").asText()).stripTrailing()
                    + (l.path("confidence").asText().equals("guessed") ? "  (read from the mail's text; may be off)" : ""));
        }
        if (sub.equals("status") || sub.equals("list") && r.path("count").asInt() == 0) {
            for (var s : r.path("sources")) System.out.println("  " + s.path("kind").asText() + ": " + s.path("file").asText() + " — " + s.path("lines").asInt() + " line(s), " + (s.path("records_begin").asText().isEmpty() ? "no dates" : s.path("records_begin").asText() + " to " + s.path("records_end").asText()));
            var shops = r.path("shops");
            if (shops.size() > 0) { StringBuilder sb = new StringBuilder("  shops: "); int n = 0; var it = shops.fields(); while (it.hasNext() && n++ < 12) { var e = it.next(); sb.append(e.getKey()).append(' ').append(e.getValue().asInt()).append(it.hasNext() && n < 12 ? ", " : ""); } System.out.println(sb); }
        }
        for (var h : r.path("hits")) System.out.println("  " + h.path("id").asText() + "  " + h.path("notice_title").asText() + " (" + h.path("feed").asText().toUpperCase(Locale.ROOT) + ", " + h.path("notice_date").asText() + ")\n      you have: " + h.path("line_title").asText() + " — " + h.path("shop").asText() + ", " + h.path("line_date").asText() + "\n      found by " + h.path("why").asText() + " (" + h.path("tier").asText() + ")\n      " + h.path("notice_url").asText());
        for (var n : r.path("notes")) System.out.println("  " + n.asText());
        if (r.hasNonNull("next")) System.out.println("  " + r.path("next").asText());
        return 0;
    }

    /** {@code researchzosho podcast}: shows by words; follow and unfollow a show (a serials shelf whose query names the feed); the followed shows. */
    static int podcastCommand(LibraryStore store, String[] args) throws IOException {
        String op = args.length > 2 ? args[2].strip().toLowerCase() : "list";
        switch (op) {
            case "dna", "like" -> {
                var a = new ObjectMapper().createObjectNode();
                a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
                a.put("kind", "podcast");
                if (op.equals("dna")) { a.put("op", "podcast-read"); for (int i = 3; i + 1 < args.length; i++) if (args[i].equals("--minutes")) a.put("minutes", Integer.parseInt(args[i + 1])); System.out.println("Reading the transcripts the library holds for their DNA now; an episode takes the model about a minute."); }
                else { String words = args.length > 3 ? String.join(" ", Arrays.asList(args).subList(3, args.length)) : ""; if (words.isBlank()) { System.err.println("usage: researchzosho podcast like <words of the episode's show or title>"); return 2; } a.put("op", "podcast-like"); a.put("words", words); }
                ObjectNode r;
                try { r = new LibraryProtocol(store).dna(a); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
                System.out.println(r.hasNonNull("text") ? r.path("text").asText().stripTrailing() : r.path("summary").asText());
                return 0;
            }
            case "search" -> {
                String words = args.length > 3 ? String.join(" ", Arrays.asList(args).subList(3, args.length)) : "";
                if (words.isBlank()) { System.err.println("usage: researchzosho podcast search <words…>"); return 2; }
                System.out.println(new PodcastSearchTool().execute(new ObjectMapper().createObjectNode().put("kind", "shows").put("query", words).put("limit", 10)));
                return 0;
            }
            case "follow" -> {
                if (args.length < 4) { System.err.println("usage: researchzosho podcast follow <feed address> [--every N]   (podcast search shows the feed address)"); return 2; }
                String feed = args[3].strip(); int every = 1;
                for (int i = 4; i + 1 < args.length; i++) if (args[i].equals("--every")) every = Math.max(1, Integer.parseInt(args[i + 1]));
                var fe = Podcasts.feed(feed, 1);
                if (fe == null) { System.err.println("The feed at " + feed + " did not answer or is not a podcast feed."); return 1; }
                List<Serials.Shelf> shelves = new ArrayList<>(Serials.shelves(store));
                for (Serials.Shelf sh : shelves) if (sh.podcast() && sh.feedUrl().equalsIgnoreCase(feed)) { System.out.println("Already following " + fe.getKey().title() + " (" + sh.slug() + ")."); return 0; }
                String slug = fe.getKey().title().toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", "-").replaceAll("^-|-$", "");
                if (slug.isEmpty()) slug = "podcast";
                String base = slug; int n = 2;
                while (true) { String want = slug; if (shelves.stream().noneMatch(sh -> sh.slug().equals(want))) break; slug = base + "-" + n++; }
                shelves.add(new Serials.Shelf(slug, Serials.PODCAST + feed, every, "", false));
                Serials.writeShelves(store, shelves);
                System.out.println("Following " + fe.getKey().title() + " as " + slug + ": its new episodes arrive on the arrival table every " + (every == 1 ? "day" : every + " days") + ", and the housekeeping transcribes them at night"
                        + " (RESEARCHZOSHO_TRANSCRIBE_FOLLOWED_MINUTES caps the minutes per night; unset, no cap). researchzosho podcast unfollow " + slug + " stops it.");
                return 0;
            }
            case "unfollow" -> {
                if (args.length < 4) { System.err.println("usage: researchzosho podcast unfollow <feed address or name>"); return 2; }
                String which = args[3].strip();
                List<Serials.Shelf> shelves = new ArrayList<>(Serials.shelves(store));
                boolean removed = shelves.removeIf(sh -> sh.podcast() && (sh.slug().equalsIgnoreCase(which) || sh.feedUrl().equalsIgnoreCase(which)));
                if (!removed) { System.err.println("No followed podcast is " + which + ". researchzosho podcast list names them."); return 1; }
                Serials.writeShelves(store, shelves);
                System.out.println("No longer following " + which + ". The transcripts already in the library stay.");
                return 0;
            }
            case "index" -> {
                String what = args.length > 3 ? args[3].strip().toLowerCase() : "status";
                switch (what) {
                    case "download" -> { try { PodcastIndexLocal.download(System.out); return 0; } catch (IOException e) { System.err.println("The Podcast Index could not be fetched: " + e.getMessage()); return 1; } }
                    case "remove" -> {
                        if (!PodcastIndexLocal.present()) { System.out.println("There is no Podcast Index file on this machine."); return 0; }
                        Files.deleteIfExists(PodcastIndexLocal.file()); Config.set("RESEARCHZOSHO_PODCASTINDEX_LOCAL", "off");
                        System.out.println("The Podcast Index file is removed; show search goes through the live directories again."); return 0;
                    }
                    default -> {
                        if (!PodcastIndexLocal.present()) System.out.println("No Podcast Index file on this machine. researchzosho podcast index download fetches the directory's weekly file (about 1.8 GB) for searching and browsing shows by word, category and language without the API.");
                        else System.out.println("The Podcast Index file: " + PodcastIndexLocal.count() + " shows, fetched " + PodcastIndexLocal.fetchedAt().toString().replaceAll("T.*", "") + ", at " + PodcastIndexLocal.file()
                                + (PodcastIndexLocal.refreshDue() ? "; a week old, the housekeeping fetches the new one tonight" : "") + ". researchzosho podcast index download fetches it again now; remove deletes it.");
                        return 0;
                    }
                }
            }
            case "list" -> {
                int n = 0;
                for (Serials.Shelf sh : Serials.shelves(store)) if (sh.podcast()) { n++; System.out.println("  " + sh.slug() + "  " + sh.feedUrl() + "  every " + sh.everyDays() + " day(s)" + (sh.lastChecked().isEmpty() ? "" : ", last " + sh.lastChecked()) + (sh.parked() ? "  (parked)" : "")); }
                if (n == 0) System.out.println("No podcast is followed. researchzosho podcast follow <feed address> follows one; podcast search <words> finds the address.");
                return 0;
            }
            default -> { System.err.println("usage: researchzosho podcast search <words> | follow <feed> [--every N] | unfollow <feed|name> | list | index [download|status|remove] | dna [--minutes N] | like <words>"); return 2; }
        }
    }

    /** {@code researchzosho settings}: the library's settings as a person reads them; set and unset write the config file. */
    /** researchzosho models [list | add <name> <address|word> <model> [--prices in/out/cache] [--effort e] [--cap dollars] [--note text] | remove <name> | key <host|word> <key | --file path> | test <name>] */
    /** {@code researchzosho spend}: what the model calls cost at list prices, by host, by named model and by use; runs at prices an entry does not state apart, in tokens. */
    static int spendCommand(LibraryStore store) {
        ObjectNode sum = Spend.summary(store);
        System.out.println("What the model calls cost, at each model's list prices (the library's arithmetic on the servers' usage counts, not a bill). This month is " + sum.path("month").asText() + ".");
        for (String part : new String[]{"hosts", "entries"}) {
            if (sum.path(part).isEmpty()) continue;
            System.out.println(part.equals("hosts") ? "  By host:" : "  By named model:");
            for (JsonNode r : sum.path(part)) System.out.println("    " + Spend.rowSaid(r, Chrome.ENGLISH));   // runs at prices the entry does not state apart, in tokens; a cap with nothing to count said
        }
        if (!sum.path("uses").isEmpty()) {   // what the calls were for: the chat, the nightly work, research, translation, pictures, other work
            System.out.println("  By use:");
            for (JsonNode u : sum.path("uses")) System.out.println("    " + Spend.useRowSaid(u, Chrome.ENGLISH));
        }
        if (sum.path("hosts").isEmpty()) System.out.println("  Nothing has been recorded yet. A call to a model with prices (researchzosho models), or to a paid service, is counted when its work ends: a chat turn when it is answered, a run when it files its report.");
        return 0;
    }

    /** Beside an entry's line: where its prices were read and when, and that a cap with no prices to count with counts nothing. */
    static String pricesNote(JsonNode m) {
        String read = m.path("prices_read").asText(""), name = m.path("name").asText("");
        int cut = read.indexOf(' ');
        return (read.isEmpty() ? "" : "; prices as read from " + (cut < 0 ? read : read.substring(0, cut) + "'s list on " + read.substring(cut + 1)))
                + (m.path("cap_counts").asBoolean(true) ? "" : "; the cap counts nothing until " + name + " has prices (researchzosho models set " + name + " --prices " + ("openrouter.ai".equals(m.path("host").asText()) ? "list" : "in/out/cache") + ")");
    }

    /** library_models, through a library or, on a machine that only serves accounts, with none. */
    private interface ModelsCall { JsonNode models(JsonNode args) throws IOException; }

    /** {@code researchzosho models …}; {@code store} null on a machine that only serves accounts, whose entries are its settings all the same (not auto, which reads a library). */
    static int modelsCommand(LibraryStore store, String[] args) throws IOException {
        String op = args.length > 2 ? args[2].strip().toLowerCase() : "list";
        ModelsCall p = store != null ? new LibraryProtocol(store)::models : a -> LibraryProtocol.modelEntries(a, new ObjectMapper().createObjectNode());
        ObjectNode a = new ObjectMapper().createObjectNode();
        a.putObject("patron").put("did", "person").put("name", "").put("runtime", "cli");
        try {
            switch (op) {
                case "list" -> {
                    JsonNode r = p.models(a.put("op", "list"));
                    System.out.println("The models this library can run on (researchzosho ask … --model <name>; /model <name> in the chat):");
                    boolean router = false;
                    for (JsonNode m : r.path("models")) {
                        System.out.println("  " + m.path("line").asText() + pricesNote(m) + "; " + m.path("sees_text").asText("not probed for pictures") + ("missing".equals(m.path("key").asText()) ? "  — no key kept for " + m.path("host").asText() : ""));
                        if (m.hasNonNull("where")) System.out.println("      " + m.path("where").asText());   // who serves it and who is left out, or where its host is run from
                        router |= DriveClient.hostIs(m.path("host").asText(""), "openrouter.ai");
                    }
                    System.out.println(r.path("summary").asText());
                    if (router) System.out.println(OpenRouterProviders.listSaid());
                    System.out.println("researchzosho models add <name> <address or word> <model id> [--prices in/out/cache] [--cap dollars a month] [--sees yes|no] adds one (on openrouter the prices are read from its public list); models set <name> --prices list reads them again; models key <host> <key> keeps a host's key; models remove <name>; models test <name> asks whether it answers and whether it sees pictures.");
                    return 0;
                }
                case "add" -> {
                    if (args.length < 6) { System.err.println("usage: researchzosho models add <name> <address or word: openrouter, anthropic, openai, gemini, nebius, huggingface> <model id> [--prices in/out/cache] [--effort e] [--cap dollars] [--note text] [--sees yes|no] [--fallbacks a,b]\n  On openrouter, with no --prices, the prices are read from openrouter.ai's public list; researchzosho models set <name> --prices list reads them again."); return 2; }
                    a.put("op", "add"); a.put("name", args[3]); a.put("drive", args[4]); a.put("model", args[5]);
                    for (int i = 6; i + 1 < args.length; i += 2) switch (args[i]) { case "--prices" -> a.put("prices", args[i + 1]); case "--effort" -> a.put("effort", args[i + 1]); case "--cap" -> a.put("cap", args[i + 1]); case "--note" -> a.put("note", args[i + 1]); case "--sees" -> a.put("sees", args[i + 1]); case "--fallbacks" -> a.put("fallbacks", args[i + 1]); default -> { System.err.println("unknown flag " + args[i]); return 2; } }
                    JsonNode r = p.models(a);
                    System.out.println(r.path("note").asText() + ServiceChoices.heldSaid());
                    return 0;
                }
                case "set" -> {
                    if (args.length < 5) { System.err.println("usage: researchzosho models set <name> [--address a] [--model m] [--prices in/out/cache | --prices list] [--effort e] [--cap dollars] [--note text] [--tier A|B|C] [--sees yes|no] [--fallbacks a,b|none]"); return 2; }
                    a.put("op", "add"); a.put("name", args[3]);
                    for (int i = 4; i + 1 < args.length; i += 2) switch (args[i]) { case "--tier" -> a.put("tier", args[i + 1]); case "--address", "--drive" -> a.put("drive", args[i + 1]); case "--model" -> a.put("model", args[i + 1]); case "--prices" -> a.put("prices", args[i + 1]); case "--effort" -> a.put("effort", args[i + 1]); case "--cap" -> a.put("cap", args[i + 1]); case "--note" -> a.put("note", args[i + 1]); case "--sees" -> a.put("sees", args[i + 1]); case "--fallbacks" -> a.put("fallbacks", args[i + 1]); default -> { System.err.println("unknown flag " + args[i]); return 2; } }
                    System.out.println(p.models(a).path("note").asText() + ServiceChoices.heldSaid());
                    return 0;
                }
                case "remove" -> {
                    if (args.length < 4) { System.err.println("usage: researchzosho models remove <name>"); return 2; }
                    System.out.println(p.models(a.put("op", "remove").put("name", args[3])).path("note").asText() + ServiceChoices.heldSaid());
                    return 0;
                }
                case "key" -> {
                    String keyUsage = "usage: researchzosho models key <host or word> <key>   (or --file <path> to read it from a file of one line; a blank key forgets it)";
                    if (args.length < 5) { System.err.println(keyUsage); return 2; }
                    CommandValue.Given given = CommandValue.one(args, 4, "researchzosho models key");   // before 0.8.4 a --file with no path forgot the host's key
                    if (!given.ok()) { System.err.println(given.refused() + (given.usage() ? "\n" + keyUsage + "\nNothing was changed." : "")); return given.usage() ? 2 : 1; }
                    System.out.println(p.models(a.put("op", "key").put("host", args[3]).put("value", given.value())).path("note").asText() + (given.file().isEmpty() ? "" : " The key was read from " + given.file() + "."));
                    return 0;
                }
                case "auto" -> {
                    // what best judgement would pick for a research run (or --chat a chat turn) and why
                    boolean chat = args.length > 3 && args[3].equals("--chat");
                    Auto.Job job = chat ? Auto.Job.chat() : Auto.Job.research(args.length > 3 && args[3].equals("--quick"));
                    if (!Auto.isDefault()) System.out.println(Config.isOn("RESEARCHZOSHO_AUTO", true) ? "auto is not in charge yet: only the default model is named (researchzosho models add … names a second one)." : "auto is off (researchzosho settings set auto on turns it on).");
                    System.out.println("candidates:");
                    for (ModelEntries.Entry e : ModelEntries.all().values()) { Auto.Candidate c = Auto.candidate(store, e, job); System.out.println("  " + e.name() + ": tier " + c.tier() + ", about " + String.format(Locale.ROOT, "%.0f", c.minutes()) + " min, " + (c.free() ? "free" : "about " + Spend.dollars(c.dollars())) + (c.usable() ? "" : " — not now: " + c.whyNot())); }
                    System.out.println(Auto.choose(store, job).why());
                    return 0;
                }
                case "test" -> {
                    if (args.length < 4) { System.err.println("usage: researchzosho models test <name>"); return 2; }
                    ModelEntries.Entry e = ModelEntries.get(args[3]);
                    if (e == null) { System.err.println("No entry is named " + args[3] + ". researchzosho models lists them."); return 1; }
                    Crews.DriveState st = LibraryProtocol.MODEL_PROBE.apply(e);
                    System.out.println(e.line() + "\n  " + (st == Crews.DriveState.ANSWERS ? "answers" : st == Crews.DriveState.STARTING ? "is starting; ask again in a moment" : "does not answer" + (e.hosted() && DriveClient.hostKey(e.host()) == null ? " — no key is kept for " + e.host() + ": researchzosho models key " + e.host() + " <key>" : "")));
                    if (st == Crews.DriveState.ANSWERS) {   // then whether it sees pictures: a small square and its colour, kept on the entry
                        Vision.Probe pr = LibraryProtocol.VISION_PROBE.apply(e);
                        ModelEntries.sees(e.name(), pr.sees());
                        System.out.println("  " + pr.word() + " (" + pr.why() + ")");
                    }
                    return st == Crews.DriveState.ANSWERS ? 0 : 1;
                }
                case "lookup" -> {
                    a.put("op", "lookup");
                    if (args.length > 3) a.put("drive", args[3]);
                    if (args.length > 4) a.put("query", String.join(" ", Arrays.copyOfRange(args, 4, args.length)));
                    System.out.println(ModelLookup.format(p.models(a)));
                    return 0;
                }
                case "use" -> {
                    if (args.length < 4) { System.err.println("usage: researchzosho models use <name | address | host | bedrock:region> [<model>] [--save <name>]"); return 2; }
                    a.put("op", "use");
                    String target = args[3], modelArg = "", saveAs = "";
                    for (int i = 4; i < args.length; i++) {
                        if (args[i].equals("--save") && i + 1 < args.length) saveAs = args[++i];
                        else if (modelArg.isEmpty()) modelArg = args[i];
                    }
                    boolean isDrive = target.matches("(?i)^https?://.*") || target.toLowerCase(Locale.ROOT).startsWith("bedrock") || ModelEntries.knownHost(target) != null;
                    if (isDrive) a.put("drive", target); else a.put("name", target);
                    if (!modelArg.isEmpty()) a.put("model", modelArg);
                    if (!saveAs.isEmpty()) a.put("name", saveAs);
                    System.out.println(p.models(a).path("note").asText() + ServiceChoices.heldSaid());
                    return 0;
                }
                default -> { System.err.println("usage: researchzosho models [list | lookup [local|gguf|<host>|<url>] [query] | use <name|drive> [model] | add … | set <name> --tier A|B|C … | remove <name> | key <host> <key> | test <name> | auto [--chat|--quick]]"); return 2; }
            }
        } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
    }

    /**
     * {@code researchzosho bench decisions <situations.jsonl> [--model <entry>] [--tier small|large] [--out <file>] [--parallel n] [--timeout seconds]
     * [--brain standin|always:<name>]}: the decision bench (DESIGN_BRAIN.md, section 11) put to a brain, one call a situation, the counts
     * said at the end and the outcomes written to {@code --out}. Not in the help: a bench, not a thing a library does for its reader.
     */
    static int benchCommand(LibraryStore store, String[] args) throws IOException {
        String op = args.length > 2 ? args[2].strip().toLowerCase(Locale.ROOT) : "";
        if (!op.equals("decisions") || args.length < 4) {
            System.err.println("usage: researchzosho bench decisions <situations.jsonl> [--model <entry>] [--tier small|large] [--out <file>] [--parallel n] [--timeout seconds] [--brain standin|always:<name>]");
            return 2;
        }
        Path file = Path.of(args[3]);
        String own = OwnFolders.refusal(file, store);   // the programs' own folders: never sent to a model
        if (own != null) { System.err.println(own); return 2; }
        String model = "", tier = "", brainWord = "", out = "";
        int parallel = 4, timeout = 60;
        for (int i = 4; i + 1 < args.length; i += 2) switch (args[i]) {
            case "--model" -> model = args[i + 1];
            case "--tier" -> tier = args[i + 1].strip().toLowerCase(Locale.ROOT);
            case "--out" -> out = args[i + 1];
            case "--parallel" -> parallel = Integer.parseInt(args[i + 1]);
            case "--timeout" -> timeout = Integer.parseInt(args[i + 1]);
            case "--brain" -> brainWord = args[i + 1];
            default -> { System.err.println("The bench does not know the flag " + args[i] + "."); return 2; }
        }
        List<DecisionBench.Situation> situations = DecisionBench.load(file);
        List<String> wrong = DecisionBench.check(situations);
        if (!wrong.isEmpty()) { System.err.println("The situations file has " + wrong.size() + " fault(s):"); for (String w : wrong) System.err.println("  " + w); return 1; }
        DecisionBench.Decider brain;
        String name;
        ModelEntries.Entry e = null;
        if (brainWord.equals("standin")) { brain = DecisionBench.alwaysRight(situations); name = "standin"; }
        else if (brainWord.startsWith("always:")) { brain = DecisionBench.always(brainWord.substring(7)); name = brainWord; }
        else {
            e = model.isEmpty() ? ModelEntries.defaultEntry() : ModelEntries.get(model);
            if (e == null) { System.err.println("No model entry is named " + model + "; researchzosho models list names them."); return 2; }
            if (tier.isEmpty()) tier = Brain.tierOf(e.model()).name().toLowerCase(Locale.ROOT);
            brain = DecisionBench.forModel(store, e, tier);
            name = e.name();
        }
        if (tier.isEmpty()) tier = "large";
        long p0 = DriveClient.SESSION_PROMPT_TOKENS.get(), k0 = DriveClient.SESSION_CACHED_TOKENS.get(), c0 = DriveClient.SESSION_COMPLETION_TOKENS.get();
        System.out.println("Putting " + situations.size() + " situations to " + name + " in the " + tier + " tier, " + parallel + " at a time, " + timeout + " seconds each.");
        List<DecisionBench.Outcome> outcomes = DecisionBench.run(situations, brain, tier, parallel, Duration.ofSeconds(timeout));
        DecisionBench.Summary summary = DecisionBench.summarise(outcomes);
        System.out.println(summary.lines());
        long p = DriveClient.SESSION_PROMPT_TOKENS.get() - p0, k = DriveClient.SESSION_CACHED_TOKENS.get() - k0, cc = DriveClient.SESSION_COMPLETION_TOKENS.get() - c0;
        ObjectNode spend = new ObjectMapper().createObjectNode(); spend.put("prompt_tokens", p).put("cached_tokens", k).put("completion_tokens", cc);
        if (e != null) { double cost = e.cost(p, k, cc); spend.put("cost", cost); System.out.println(String.format(Locale.ROOT, "Tokens: %,d in, %,d out; cost at the entry's prices: $%.4f.", p, cc, cost)); }
        if (!out.isEmpty()) { DecisionBench.write(Path.of(out), name, tier, outcomes, summary, spend); System.out.println("The outcomes are in " + out + "."); }
        return 0;
    }

    static int settingsCommand(LibraryStore store, String[] args) throws IOException {
        String op = args.length > 2 ? args[2].strip().toLowerCase() : "list";
        LibraryProtocol p = new LibraryProtocol(store);
        ObjectNode a = new ObjectMapper().createObjectNode();
        a.putObject("patron").put("did", "person").put("name", "").put("runtime", "cli");
        try {
            if (op.equals("list")) {
                JsonNode r = p.settings(a.put("op", "list"));
                System.out.println("Settings of this library (" + r.path("config_file").asText() + "). A key is shown only as set or not.");
                for (JsonNode s : r.path("settings")) {
                    String v = s.path("value").asText("");
                    System.out.println("  " + s.path("name").asText() + (v.isEmpty() ? "  (not set" + (s.hasNonNull("example") && !s.path("example").asText().isEmpty() ? "; for example " + s.path("example").asText() : "") + ")" : "  = " + v)
                            + ServiceChoices.marker(s.path("key").asText()));
                    System.out.println("      " + s.path("what").asText());
                    if (s.hasNonNull("service")) {   // a key: its service's terms as read on the day, the link, this month's use and the last check
                        System.out.println("      " + Character.toUpperCase(s.path("terms").asText().charAt(0)) + s.path("terms").asText().substring(1) + ". Read on " + s.path("checked_on").asText() + ". A key: " + s.path("link").asText() + ". This month: " + s.path("use_this_month").asText("none") + "." + (s.has("last_check") ? " Last check: " + s.path("last_check").path("said").asText() + "." : ""));
                    }
                }
                String mine = r.path("read_in").asText("");
                System.out.println(mine.isEmpty() ? "You read every report as it was written. researchzosho settings read-in <language> reads each in that language, translated by the model." : "You read every report in " + ReadIn.name(mine) + ". researchzosho settings read-in with no language reads each as it was written.");
                System.out.println("researchzosho settings set <name> <value> changes one, settings set <name> --file <path> reads it from a file (for a key); unset <name> removes it. The web page /settings and the chat do the same.");
                if (ServiceChoices.held()) System.out.println("The settings marked as the whole service's are kept in its store, and a change of one holds in every process of the service; one this machine's file sets for now goes into the store at the service's next start. The others are this machine's own.");
                for (String line : ServiceChoices.overruled()) System.out.println(line);
                return 0;
            }
            if (op.equals("read-in") || op.equals("read_in")) {   // the person's own language to read reports in
                for (int i = 3; i < args.length; i++) if (args[i].startsWith("--")) { System.err.println("researchzosho settings read-in does not take " + args[i] + ".\nusage: researchzosho settings read-in <language>   (with no language, every report as it was written)"); return 2; }
                a.put("op", "read_in"); a.put("value", args.length > 3 ? String.join(" ", Arrays.asList(args).subList(3, args.length)) : "");
                System.out.println(p.settings(a).path("note").asText());
                return 0;
            }
            if ((op.equals("set") || op.equals("unset")) && args.length > 3 && Settings.named(args[3]) != null && Settings.named(args[3]).key().equals(PersonEncryption.SETTING) && !Hosted.any()) {   // two steps, and the person's own yes in a terminal (stage 4b)
                String value = op.equals("unset") ? "off" : args.length > 4 ? args[4] : "";
                return EncryptionCommand.set(store, value, System.out, Interaction.interactive() ? Interaction.reader() : null, HomeMove::serviceRuns);   // a terminal a person types into; never a pipe, whatever the Java
            }
            if (op.equals("set") || op.equals("unset")) {
                if (args.length < 4 || args[3].startsWith("--")) { System.err.println("researchzosho settings " + op + " takes the setting's name first.\n" + (op.equals("set") ? SET_USAGE : "usage: researchzosho settings unset <name>") + "\nNothing was changed."); return 2; }
                a.put("op", op); a.put("name", args[3]);
                CommandValue.Given given = null;
                if (op.equals("unset") && args.length > 4) { System.err.println("researchzosho settings unset takes the setting's name alone.\nusage: researchzosho settings unset <name>\nNothing was changed."); return 2; }
                if (op.equals("set")) {
                    given = CommandValue.rest(args, 4, "researchzosho settings set");
                    if (!given.ok()) { System.err.println(given.refused() + (given.usage() ? "\n" + SET_USAGE + "\nNothing was changed." : "")); return given.usage() ? 2 : 1; }
                    a.put("value", given.value());
                }
                JsonNode r = p.settings(a);
                System.out.println(r.path("note").asText() + (r.path("set").asBoolean(false) && !r.path("value").asText().isEmpty() ? " (" + r.path("value").asText() + ")" : "")
                        + ServiceChoices.heldSaid() + (ServiceChoices.heldSaid().isEmpty() ? "" : HouseRules.fromItsNextStart(r.path("key").asText()))
                        + (given != null && !given.file().isEmpty() ? " The value was read from " + given.file() + "." : ""));
                return 0;
            }
            System.err.println("usage: researchzosho settings [list | set <name> <value> | set <name> --file <path> | unset <name> | read-in <language>]"); return 2;
        } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
    }

    /** How {@code settings set} is given: a value typed, read from a file (for a key), or one that begins with two dashes. */
    static final String SET_USAGE = """
            usage: researchzosho settings set <name> <value>
                   researchzosho settings set <name> --file <path>   the value read from a file of one line: a key stays off the command line
                   researchzosho settings set <name> -- <value>      a value that begins with two dashes""";

    static int jobs(LibraryStore store, String[] args) throws Exception {
        var a = new ObjectMapper().createObjectNode();
        a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
        String id = args.length > 2 && !args[2].startsWith("--") ? args[2].strip() : "";
        Remote.JobsAsked asked = id.isEmpty() ? Remote.JobsAsked.of(args) : null;   // the list: a kind, a length, the run it goes on after (0.8.5)
        if (asked != null && asked.usage() != null) { System.err.println(asked.usage()); return 2; }
        if (!id.isEmpty()) a.put("job_id", id);
        else { a.put("limit", asked.limit()); if (!asked.after().isEmpty()) a.put("cursor", asked.after()); if (!asked.kind().isEmpty()) a.put("kind", asked.kind()); }
        // the person's answer to a run that waits for one of its named choices: the number or the name, as the run listed them
        if (!id.isEmpty() && args.length > 4 && args[3].equals("--choose")) {
            a.put("op", "choose"); a.put("choice", String.join(" ", Arrays.asList(args).subList(4, args.length)).strip());
            JsonNode r;
            try { r = new LibraryProtocol(store).job(a); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
            System.out.println("Taken: " + r.path("choice").asText() + ". Research run " + id + " is " + r.path("state").asText() + ".");
            return 0;
        }
        // a job stopped: a queued one never starts, a running one ends within seconds, also in the middle of a step, and stays stopped through a restart
        if (!id.isEmpty() && args.length > 3 && args[3].equals("--stop")) {
            a.put("op", "stop");
            JsonNode r;
            try { r = new LibraryProtocol(store).job(a); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
            System.out.println(stopSaid(id, r));
            return 0;
        }
        // a run that failed or was stopped, taken up again where it stopped, from the work it kept (0.8.5); one a cap stopped, as before
        if (!id.isEmpty() && args.length > 3 && args[3].equals("--resume")) {
            a.put("op", "take_up");
            JsonNode r;
            try { r = new LibraryProtocol(store).job(a); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
            System.out.println(r.hasNonNull("said") ? r.get("said").asText() : "Run " + id + " is " + r.path("state").asText() + ": it goes on where its cap stopped it.");
            return 0;
        }
        // a translation's units taken off the record the checks' thresholds are measured from, as `translate scores withdraw <job>` does
        if (!id.isEmpty() && args.length > 3 && args[3].equals("--withdraw-scores")) { System.out.println(TranslationScores.withdrawnSaid(store, TranslationScores.withdraw(store, id), Chrome.now())); return 0; }
        // the person's answer to a run the service held for it: the question read as a person asking about harming themselves
        if (!id.isEmpty() && args.length > 3 && (args[3].equals("--yes") || args[3].equals("--no"))) {
            a.put("op", args[3].equals("--yes") ? "allow" : "decline");
            JsonNode r;
            try { r = new LibraryProtocol(store).job(a); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
            System.out.println(args[3].equals("--yes") ? "Research run " + id + " starts: it is " + r.path("state").asText() + "." : "Research run " + id + " is not started; it is " + r.path("state").asText() + ".");
            return 0;
        }
        JsonNode r;
        try { r = new LibraryProtocol(store).job(a); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
        if (!id.isEmpty()) {
            var j = r.path("job");
            System.out.println(j.path("job_id").asText() + "  " + j.path("state").asText() + "  " + j.path("kind").asText() + (j.path("restarted").asInt(0) > 1 ? "  (interrupted " + j.path("restarted").asInt() + " times)" : ""));
            if (j.hasNonNull("question")) System.out.println("  question: " + j.get("question").asText());
            if (j.path("translation").isObject()) System.out.println("  " + j.path("translation").path("said").asText(""));   // a document's translation: who translates, who reads, where the scores are made, the tier, the notes, the direction
            if (j.hasNonNull("resumed")) System.out.println("  " + j.get("resumed").asText());   // where a restart or an update interrupted it, and where it picked up
            System.out.println("  queued " + j.path("queued_at").asText() + (j.hasNonNull("started_at") ? " · started " + j.get("started_at").asText() : "") + (j.hasNonNull("ended_at") ? " · ended " + j.get("ended_at").asText() : "") + " · " + elapsed(j.path("elapsed_s").asLong()));
            if (j.hasNonNull("drive")) System.out.println("  drive: " + j.get("drive").asText() + (j.hasNonNull("model") ? "  (model: " + j.get("model").asText() + ")" : ""));
            if (j.hasNonNull("waiting")) System.out.println("  waiting: " + j.get("waiting").asText());
            if (j.hasNonNull("cost_said") && !"done".equals(j.path("state").asText())) System.out.println("  cost: " + j.get("cost_said").asText());   // what it was told before it started (0.8.5)
            if (j.path("waiting_for_model").isObject()) {   // a run whose model is away (0.8.5): since when, what the server did, that it goes on, and the stop
                JsonNode w = j.path("waiting_for_model");
                System.out.println("  " + Character.toUpperCase(w.path("said").asText().charAt(0)) + w.path("said").asText().substring(1) + "."
                        + (w.path("drive").asText("").isEmpty() ? "" : " The model server at " + w.path("drive").asText() + ": " + w.path("seen").asText("it does not answer") + ".")
                        + " It keeps what it has; the wait does not count against its limits. To stop it: researchzosho jobs " + j.path("job_id").asText() + " --stop");
            } else if (j.path("waited_for_model_s").asLong(0) >= 60) System.out.println("  It waited " + Jobs.durationSaid(j.path("waited_for_model_s").asLong() * 1000) + " for the model, which does not count against its limits.");
            if (j.path("state").asText().equals("running")) { RunProgress.View v = RunProgress.of(j, System.currentTimeMillis(), RunProgress.typicalSeconds(new LibraryProtocol(store), a.path("patron"))); System.out.println("  " + v.stage() + " · " + RunProgress.elapsed(v.elapsedSeconds()) + " elapsed · about " + v.percent() + "% done"); }
            if (j.has("progress") && j.get("progress").isObject()) System.out.println("  progress: " + progressWords(j.get("progress")));
            if (j.hasNonNull("no_progress_since")) System.out.println("  The run has shown no progress since " + localTime(j.get("no_progress_since").asText()) + ". It may be waiting for something that does not come, such as a model or a site that does not answer. "
                    + "The service has written where the run is waiting into its log, for whoever looks into it. To stop the run: researchzosho research stop " + j.path("job_id").asText());
            if (j.hasNonNull("investigation")) System.out.println("  report: " + j.get("investigation").asText() + "  (researchzosho export " + j.get("investigation").asText() + " --md, or the Runs page)");
            boolean declinedRun = j.path("declined").path("run").asBoolean(false);
            if (j.path("declined").isObject()) System.out.println("  declined: " + j.path("declined").path("statement").asText());
            if (!declinedRun && j.hasNonNull("result") && !j.get("result").asText().isBlank()) System.out.println("  " + (j.path("is_error").asBoolean(false) ? "error: " : "result: ") + Acquisitions.compress(j.get("result").asText(), 300));
            String takeUp = Jobs.takeUpLine(store, j);   // a failed or stopped run: why, what it kept, and the command, until when (0.8.5)
            if (!takeUp.isEmpty()) System.out.println("  " + takeUp);
            List<String> spent = CareerFind.spentOfJob(store, new Jobs(store, x -> "").get(id));   // a job search's report: what it spent on web searches (0.8.5)
            if (!spent.isEmpty()) System.out.println("  web searches and what they cost: " + String.join(" ", spent));
            if (Translation.JOB_KIND.equals(j.path("kind").asText())) {   // a translation: its units on the record the checks are measured from, and the way to take them off
                String rec = Translation.onRecordSaid(store, j.path("job_id").asText(), Chrome.now());
                if (!rec.isEmpty()) System.out.println("  " + rec + " " + Chrome.now().t("researchzosho jobs {0} --withdraw-scores takes this translation off the record.", j.path("job_id").asText()));
            }
            return 0;
        }
        int running = 0, queued = 0;
        for (var j : r.path("active")) { if ("running".equals(j.path("state").asText())) running++; else queued++; }
        System.out.println((asked.kind().isEmpty() || asked.kind().equals("research") ? "research runs" : "runs of the kind " + asked.kind()) + ": " + running + " running, " + queued + " queued" + (r.path("paused").asBoolean(false) ? "  (research paused)" : ""));
        for (var j : r.path("active")) System.out.println("  " + jobRow(j));
        if (r.path("finished").size() > 0) { System.out.println(asked.after().isEmpty() ? "finished (newest first):" : "finished, older than " + asked.after() + ":"); for (var j : r.path("finished")) System.out.println("  " + jobRow(j)); }
        if (r.path("active").size() == 0 && r.path("finished").size() == 0) System.out.println(asked.after().isEmpty() && asked.kind().isEmpty() ? "  No research runs yet. researchzosho research ask \"<question…>\" starts one" : "  None.");
        if (r.hasNonNull("next_cursor")) System.out.println(asked.olderSaid(r.path("next_cursor").asText()));
        if (r.path("finished").size() > 0) System.out.println("researchzosho jobs <J-…> says how one went; researchzosho get <I-…> opens a report; researchzosho reports lists every report.");
        return 0;
    }

    static String jobRow(JsonNode j) {
        StringBuilder b = new StringBuilder(j.path("job_id").asText()).append(" [").append(j.path("state").asText()).append("] ").append(j.path("kind").asText());
        b.append(" · ").append(elapsed(j.path("elapsed_s").asLong()));
        if (j.has("progress") && j.get("progress").isObject()) b.append(" · ").append(progressWords(j.get("progress")));
        if (j.path("waiting_for_model").isObject()) b.append(" · ").append(j.path("waiting_for_model").path("said").asText("waiting for the model"));   // since when, and that it goes on (0.8.5)
        else if (j.hasNonNull("waiting") && !Jobs.CAPPED.equals(j.path("state").asText())) b.append(" · waiting for the model");
        if (j.path("waited_for_model_s").asLong(0) >= 60 && !j.path("waiting_for_model").isObject()) b.append(" · waited ").append(Jobs.durationSaid(j.path("waited_for_model_s").asLong() * 1000)).append(" for the model");
        boolean saidWaiting = j.path("waiting_for_model").isObject() && Jobs.MODEL.equals(j.path("resume").path("why").asText());   // the wait is said once
        if (j.hasNonNull("resumed") && !saidWaiting) b.append(" · ").append(j.get("resumed").asText().replaceFirst("\\.$", "").replaceFirst("^R", "r").replaceFirst("^S", "s"));
        if (j.hasNonNull("no_progress_since")) b.append(" · no progress since ").append(localTime(j.get("no_progress_since").asText()));
        if (j.path("declined").path("run").asBoolean(false)) b.append(" · declined by the model");
        else if (j.path("declined").isObject()) b.append(" · parts declined by the model");
        if (j.hasNonNull("question")) b.append(" · ").append(Acquisitions.compress(j.get("question").asText(), 70));
        if (j.path("translation").isObject()) b.append(" · ").append(j.path("translation").path("short").asText(""));   // a document's translation: who translates and who reads, in a few words
        if (j.hasNonNull("investigation")) b.append(" · report ").append(Remote.shortId(j.get("investigation").asText()));   // a finished run's write-up, by the id get takes (0.8.5)
        if ("failed".equals(j.path("state").asText()) && j.path("take_up").isObject())   // it can be taken up again where it stopped (0.8.5)
            b.append(" · ").append(j.path("take_up").path("reason").asText("").isEmpty() ? "" : j.path("take_up").path("reason").asText().replaceFirst("\\.$", "") + "; ")
             .append("can be resumed until ").append(Jobs.daySaid(j.path("take_up").path("until").asText())).append(": ").append(j.path("take_up").path("command").asText());
        return b.toString();
    }

    static String progressWords(JsonNode p) {
        List<String> parts = new ArrayList<>();
        if (!p.path("phase").asText("").isEmpty()) parts.add(p.path("phase").asText());
        if (p.path("round").asInt() > 0) parts.add("round " + p.path("round").asInt() + " of up to " + p.path("rounds").asInt());
        if (p.path("workers_total").asInt() > 0) parts.add("workers " + p.path("workers_done").asInt() + "/" + p.path("workers_total").asInt());
        if (p.path("turns_ceiling").asInt() > 0) parts.add("turns " + p.path("turns_used").asInt() + " of " + p.path("turns_ceiling").asInt());
        else parts.add("turns " + p.path("turns_used").asInt() + ", no turn ceiling");
        if (p.hasNonNull("deadline_at")) { try { long min = (Instant.parse(p.get("deadline_at").asText()).toEpochMilli() - System.currentTimeMillis()) / 60_000; parts.add(min >= 0 ? min + " min left" : "past its deadline, wrapping up"); } catch (Exception ignored) { } }
        var it = p.fields();
        Set<String> known = Set.of("phase", "round", "rounds", "workers_done", "workers_total", "turns_used", "turns_ceiling", "deadline_at", "at");
        while (it.hasNext()) { var e = it.next(); if (!known.contains(e.getKey())) parts.add(e.getKey().replace('_', ' ') + " " + (e.getValue().isTextual() ? e.getValue().asText() : e.getValue().toString())); }
        return String.join(", ", parts);
    }

    /** An instant as a person reads it: the date and the time of day where the computer is, "2026-09-24 05:51". */
    static String localTime(String instant) {
        try { return LocalDateTime.ofInstant(Instant.parse(instant), ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")); }
        catch (Exception e) { return instant; }
    }

    static String elapsed(long s) { return s < 60 ? s + " s" : s < 3600 ? (s / 60) + " min" : String.format("%dh%02d", s / 3600, (s % 3600) / 60); }

    /** `researchzosho subjects proposed|accept|drop`: the cataloger's proposed subjects, and what the person does with them. */
    static int subjectsProposed(LibraryStore store, String[] args) throws Exception {
        String op = args[2];
        if (op.equals("proposed") || op.equals("list")) {
            List<ProposedSubjects.Proposal> proposed = ProposedSubjects.list(store);
            if (proposed.isEmpty()) { System.out.println("no proposed subjects"); return 0; }
            for (int i = 0; i < proposed.size(); i++) System.out.printf("  %2d  %-40s %s%n", i + 1, proposed.get(i).slug(), Acquisitions.compress(proposed.get(i).description(), 90));
            System.out.println("  researchzosho subjects accept <n|slug>… (or all) · subjects drop <n|slug>… (or all)");
            return 0;
        }
        if (!op.equals("accept") && !op.equals("drop")) { System.err.println("usage: researchzosho subjects [proposed | accept <n|slug>…|all | drop <n|slug>…|all]"); return 2; }
        if (args.length < 4) { System.err.println("say which: numbers from `subjects proposed`, slugs, or all"); return 2; }
        ProposedSubjects.Decided d = ProposedSubjects.decide(store, op, Arrays.asList(args).subList(3, args.length));
        for (String u : d.unknown()) System.err.println(u.matches("\\d+") ? "no proposal " + u : "not a proposal: " + u);
        if (d.taken().isEmpty()) return 1;
        for (ProposedSubjects.Proposal p : d.taken()) System.out.println(op.equals("accept") ? "accepted " + p.slug() + " — " + p.description() : "dropped " + p.slug());
        if (op.equals("accept")) System.out.println("  now `researchzosho settle` files the claims under " + (d.taken().size() == 1 ? "it" : "them"));
        return 0;
    }

    /** `researchzosho explain` — a reading aid: an entry at a rung, or a term in an entry; the shelves only. */
    static int explain(LibraryStore store, String[] args) throws Exception {
        String usage = "usage: researchzosho explain <F-…|I-…|A-…> [--beginner|--familiar|--written] [--fresh]\n"
                + "       researchzosho explain \"<term>\" [--in <id>] [--beginner|--familiar|--written] [--now|--full] [--fresh]";
        if (args.length < 3) { System.err.println(usage); return 2; }
        String what = args[2]; String in = null; Explain.Rung rung = Explain.Rung.beginner; boolean fresh = false, now = false, overnight = false;
        try {
            for (int i = 3; i < args.length; i++) {
                switch (args[i]) {
                    case "--beginner" -> rung = Explain.Rung.beginner;
                    case "--familiar" -> rung = Explain.Rung.familiar;
                    case "--written", "--as-written" -> rung = Explain.Rung.written;
                    case "--rung" -> rung = Explain.Rung.of(flagValue(args, i++));
                    case "--in" -> in = flagValue(args, i++);
                    case "--fresh" -> fresh = true;
                    case "--now" -> now = true;
                    case "--full" -> overnight = true;
                    default -> { System.err.println("unknown option " + args[i] + "\n" + usage); return 2; }
                }
            }
        } catch (IllegalArgumentException e) { System.err.println(usage + " — " + e.getMessage()); return 2; }
        boolean isId = what.matches("[FIA]-\\d{4}-[a-z0-9-]+");
        Explain.Reading r;
        try {
            Explain.Progress say = st -> { System.err.print("\r  … " + st + "                                        "); System.err.flush(); };
            r = isId ? Explain.entry(store, rung == Explain.Rung.written ? null : Explain.drive(), what, rung, fresh, say)
                     : Explain.term(store, Explain.drive(), what, in, rung, fresh, say);
            if (!r.cached()) System.err.print("\r" + " ".repeat(90) + "\r");
        } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
        printReading(r);
        if (!"none".equals(r.grounding()) || r.offer() == null) return 0;
        if (!now && !overnight) {
            System.out.println("  quick look (a few minutes, front of the line):   researchzosho explain \"" + what + "\"" + (in == null ? "" : " --in " + in) + " --now");
            System.out.println("  full research (no limits, waits its turn):       researchzosho explain \"" + what + "\"" + (in == null ? "" : " --in " + in) + " --full");
            return 0;
        }
        ObjectNode ask = r.offer().deepCopy();
        if (!now) ask.remove("quick");
        ask.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
        ObjectNode filed = new LibraryProtocol(store).research(ask, new LibraryProtocol.Way("cli-flag", "cli", true));
        String jobId = filed.path("job_id").asText();
        if (filed.has("suggestion")) System.out.println(filed.path("suggestion").path("why").asText() + " To research it that way: researchzosho research ask " + Fields.quoted(ask.path("question").asText()) + " --" + filed.path("suggestion").path("field").asText());
        if (!now) { System.out.println("sent as " + jobId + " (full research: no limits, it waits its turn) — then: researchzosho explain \"" + what + "\"" + (in == null ? "" : " --in " + in)); return 0; }
        System.out.println("looking it up now as " + jobId + " (the service picks it up within seconds. Limits: " + ask.path("max_turns").asInt() + " turns, " + ask.path("max_minutes").asInt() + " minutes)");
        Jobs jobs = new Jobs(store, j -> { throw new IllegalStateException("read only"); });
        long deadline = System.currentTimeMillis() + (ask.path("max_minutes").asInt(6) + 3) * 60_000L;
        String state = "queued"; long queuedSince = System.currentTimeMillis();
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(3_000);
            ObjectNode j = jobs.get(jobId);
            state = j == null ? "gone" : j.path("state").asText();
            if ("done".equals(state) || "failed".equals(state) || "gone".equals(state)) break;
            if ("queued".equals(state) && System.currentTimeMillis() - queuedSince > 30_000) {
                System.out.println("  nothing has picked it up in 30 s — is the service running? (researchzosho service status). It stays filed as " + jobId + ".");
                return 1;
            }
            System.out.print("."); System.out.flush();
        }
        System.out.println();
        if (!"done".equals(state)) { System.out.println("  the research run ended as " + state + ". researchzosho jobs " + jobId + " says why"); return 1; }
        try { printReading(Explain.term(store, Explain.drive(), what, in, rung, true)); }
        catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
        return 0;
    }

    /** The reading level as a person reads it: Simple, Familiar or Original. */
    private static String levelWord(Explain.Rung rung) {
        return switch (rung) { case beginner -> "Simple"; case familiar -> "Familiar"; default -> "Original"; };
    }

    private static void printReading(Explain.Reading r) {
        String head = (r.term().isEmpty() ? r.of() : "\"" + r.term() + "\"" + (r.of().isEmpty() ? "" : " in " + r.of())) + " · " + levelWord(r.rung())
                + " · based on the library: " + ("shelves".equals(r.grounding()) ? "fully" : "thin".equals(r.grounding()) ? "partly" : r.grounding()) + (r.checked() > 0 ? " (" + r.checked() + " paragraph(s) checked, " + r.unsupported() + " not backed up)" : "")
                + (r.cached() ? " · cached" : " · just written");
        System.out.println(head);
        System.out.println();
        System.out.println(r.text().isEmpty() ? "  (nothing to show)" : r.text());
        if (!r.terms().isEmpty()) {
            System.out.println();
            System.out.println("words you may meet next (researchzosho explain \"<term>\" --in " + (r.of().isEmpty() ? "<id>" : r.of()) + "):");
            for (Explain.Term t : r.terms()) System.out.println("  - " + t.term() + " — " + t.gloss());
        }
        System.out.println();
    }

    /** researchzosho bridges [<area>] [--dry] [--propose N] [--sources l,w] [--reach r] [--strict|--loose] [--toward a] [--away w] [--since d] | list | accept <q> | dismiss <q> | settings [<area>] [dials] | measure */
    static int bridges(LibraryStore store, String[] args) throws Exception {
        var a = new ObjectMapper().createObjectNode();
        a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
        String op = args.length > 2 ? args[2] : "list";
        int i = 3;
        switch (op) {
            case "list", "measure" -> a.put("op", op);
            case "accept", "dismiss" -> { if (args.length < 4) { System.err.println("usage: researchzosho bridges " + op + " <question…>"); return 2; } a.put("op", op); a.put("question", String.join(" ", Arrays.asList(args).subList(3, args.length))); i = args.length; }
            case "settings" -> { a.put("op", "settings"); if (args.length > 3 && !args[3].startsWith("--")) { a.put("area", args[3]); i = 4; } }
            case "distance" -> { if (args.length < 5) { System.err.println("usage: researchzosho bridges distance <area> <other>"); return 2; } a.put("op", "distance"); a.put("area", args[3]); a.put("other", args[4]); i = 5; }
            default -> { a.put("op", "run"); if (!op.startsWith("--")) a.put("area", op); else i = 2; }
        }
        try {
            for (; i < args.length; i++) {
                switch (args[i]) {
                    case "--dry" -> a.put("dry", true);
                    case "--propose" -> a.put("propose", flagInt(args, i++));
                    case "--per-night" -> a.put("per_night", flagInt(args, i++));
                    case "--sources" -> a.put("sources", flagValue(args, i++));
                    case "--reach" -> a.put("reach", flagValue(args, i++));
                    case "--strict" -> a.put("strict", true);
                    case "--loose" -> a.put("strict", false);
                    case "--toward" -> a.put("toward", flagValue(args, i++));
                    case "--away" -> a.put("away", flagValue(args, i++));
                    case "--since" -> a.put("since", flagValue(args, i++));
                    case "--via" -> a.put("via", flagValue(args, i++));
                    default -> { System.err.println("unknown flag " + args[i]); return 2; }
                }
            }
        } catch (IllegalArgumentException e) { System.err.println(e.getMessage()); return 2; }
        ObjectNode r;
        try { r = new LibraryProtocol(store).bridges(a); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
        switch (a.path("op").asText()) {
            case "run" -> {
                System.out.println(r.path("summary").asText());
                for (var p : r.path("proposals")) {
                    System.out.println("  " + p.path("a_label").asText() + "  ↔  " + p.path("c_label").asText() + "   [" + p.path("sensor").asText() + "] via " + String.join(", ", StreamSupport.stream(p.path("via").spliterator(), false).map(JsonNode::asText).toList()) + "   (score " + p.path("score").asText() + ", " + (p.path("hops").asInt() < 0 ? "not connected on the map" : p.path("hops").asInt() + " step(s) apart on the map") + (p.path("random").asBoolean() ? ", random pick" : "") + ")");
                    for (var path : p.path("paths")) System.out.println("      path: " + path.asText());
                    for (var j : p.path("from_outside")) {
                        System.out.println("      from outside the library: " + j.path("middle").asText());
                        System.out.println("        with " + p.path("a_label").asText() + ": " + j.path("with_a").asText());
                        System.out.println("        with " + p.path("c_label").asText() + ": " + j.path("with_c").asText());
                    }
                    System.out.println("    ? " + p.path("question").asText() + (p.path("filed").asBoolean(false) ? "   [filed]" : ""));
                }
                for (var t : r.path("tried_outside")) System.out.println("  tried outside the library: " + t.asText());
                for (var n : r.path("not_novel")) System.out.println("  already known: " + n.path("a").asText() + " ↔ " + n.path("c").asText() + " — " + n.path("sources_naming_both").asInt() + " source(s) already name both");
                System.out.println("  " + r.path("next").asText());
            }
            case "list" -> {
                if (r.path("count").asInt() == 0) System.out.println("No proposed connections yet. researchzosho bridges looks for some.");
                for (var p : r.path("proposals")) {
                    System.out.println("  ? " + p.path("question").asText() + "\n      " + p.path("found_by").asText());
                    for (String line : p.path("evidence").asText("").split("\n")) if (!line.isBlank()) System.out.println("      " + line);
                }
                System.out.println("  " + r.path("next").asText());
            }
            case "accept" -> System.out.println("accepted: " + r.path("job_id").asText() + " tests it — researchzosho jobs " + r.path("job_id").asText());
            case "dismiss" -> System.out.println("dismissed: " + r.path("dismissed").asText());
            case "settings" -> System.out.println(r.path("area").asText() + ": " + r.path("settings").asText() + " per_night=" + r.path("per_night").asInt() + (r.path("changed").asBoolean() ? "  (saved)" : ""));
            case "distance" -> {
                System.out.println(r.path("summary").asText());
                if (r.path("shared_terms").size() > 0) System.out.println("  shared terms: " + String.join(", ", StreamSupport.stream(r.path("shared_terms").spliterator(), false).map(JsonNode::asText).toList()));
                for (var path : r.path("paths")) System.out.println("  path: " + path.asText());
                System.out.println("  concepts: " + r.path("concepts_a").asInt() + " on one side, " + r.path("concepts_c").asInt() + " on the other; embedder: " + r.path("embedder").asText() + "; fold at " + r.path("fold_at").asText());
                for (var n : r.path("nearest_concepts")) System.out.println("    " + n.path("cosine").asText() + "  " + n.path("a").asText() + "  ~  " + n.path("c").asText() + (n.path("folded").asBoolean() ? "  (one node)" : ""));
            }
            default -> System.out.println("proposed " + r.path("proposed").asInt() + ", kept " + r.path("kept").asInt() + ", dismissed " + r.path("dismissed").asInt() + ", confirmed by a second source " + r.path("corroborated").asInt());
        }
        return 0;
    }

    /** A field's own command in the terminal chat ("/family …" is genealogy's): true when a field took the line. */
    /** A plain line of the terminal chat taken by the field that holds the conversation, as the field's reply; null when none holds it. */
    static String fieldTakes(LibraryStore store, String line) {
        for (Profile p : Fields.enabled(store)) {
            try {
                if (!p.chatHolds(store, "terminal")) continue;
                System.out.print("  …"); System.out.flush();
                if (line.equals("/sources") || line.startsWith("/sources ")) { System.out.println(SourcesPage.chat(store, Patrons.Patron.PERSON, line, "/sources")); continue; }
                String r = p.chatReply(store, Patrons.Patron.PERSON, "terminal", line);
                System.out.print("\r   \r"); System.out.flush();
                if (r != null) return r;
            } catch (IOException e) { return "That did not work: " + e.getMessage(); }
        }
        return null;
    }

    static boolean fieldCommand(LibraryStore store, String line) {
        for (Profile p : Profiles.known()) if (p.chatCommand(store, line)) return true;
        return false;
    }

    /** The chat's help for the fields' own commands, each followed by " · "; "" when no enabled field has one. */
    static String fieldCommandsHelp(LibraryStore store) {
        StringBuilder b = new StringBuilder();
        for (Profile p : Fields.enabled(store)) if (!p.chatCommandHelp().isBlank()) b.append(p.chatCommandHelp().strip()).append(" · ");
        return b.toString();
    }

    /** {@code /family …} in the chat, the words after it given: kept for the tests and scripts that call it by this name. */
    static void familyCommand(LibraryStore store, String rest) { fieldCommand(store, ("/family " + rest).strip()); }

    /** check | reading | questions | bookmarks | meeting <file|url> [flags]: the launching points that share one shape. */
    static int launch(LibraryStore store, String[] args) throws Exception {
        String verb = args[1];
        if (args.length < 3) { System.err.println("usage: researchzosho " + verb + " <file|url> [--title <t>] [--collection <name>] [--verify] [--watch] [--as frontier|runs] [--folder <f>] [--limit <n>] [--no-citations] [--field <name>]\n  --field <name>, or --<name>, researches the runs it starts in that field's mode"); return 2; }
        var a = new ObjectMapper().createObjectNode();
        String what = args[2];
        if (what.startsWith("http://") || what.startsWith("https://")) a.put("url", what); else a.put("path", Path.of(what).toAbsolutePath().normalize().toString());
        try {
            for (int i = 3; i < args.length; i++) {
                switch (args[i]) {
                    case "--title" -> a.put("title", flagValue(args, i++));
                    case "--collection" -> a.put("collection", flagValue(args, i++));
                    case "--verify" -> a.put("verify", true);
                    case "--watch" -> a.put("watch", true);
                    case "--as" -> a.put("as", flagValue(args, i++));
                    case "--folder" -> a.put("folder", flagValue(args, i++));
                    case "--limit" -> a.put("limit", flagInt(args, i++));
                    case "--no-citations" -> a.put("fetch_citations", false);
                    case "--field" -> a.put("field", flagValue(args, i++));
                    default -> {
                        if (!fieldFlag(a, args[i])) { System.err.println("unknown flag " + args[i]); return 2; }
                    }
                }
            }
        } catch (IllegalArgumentException e) { System.err.println(e.getMessage()); return 2; }
        a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
        LibraryProtocol p = new LibraryProtocol(store);
        ObjectNode r;
        try {
            r = switch (verb) {
                case "check" -> p.check(a);
                case "reading" -> p.reading(a);
                case "questions" -> p.questions(a);
                case "bookmarks" -> p.bookmarks(a);
                default -> p.meeting(a);
            };
        } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
        System.out.println(r.path("summary").asText());
        for (var q : r.path("questions_filed")) System.out.println("    ? " + q.asText());
        for (var q : r.path("questions_already_open")) System.out.println("    = " + q.asText() + "  (already open)");
        for (var c : r.path("claims_to_check")) System.out.println("    • " + c.asText());
        for (var d : r.path("decisions")) System.out.println("    ✓ " + d.asText());
        for (var c : r.path("citations")) System.out.println("    " + c.path("state").asText() + ": " + c.path("locator").asText() + (c.hasNonNull("problem") ? " — " + c.path("problem").asText() : ""));
        for (var e : r.path("entries")) System.out.println("    " + e.path("state").asText() + ": " + e.path("title").asText() + (e.hasNonNull("problem") ? " — " + e.path("problem").asText() : ""));
        for (var b : r.path("bookmarks")) System.out.println("    " + b.path("state").asText() + ": " + (b.path("title").asText().isEmpty() ? b.path("url").asText() : b.path("title").asText()) + (b.hasNonNull("problem") ? " — " + b.path("problem").asText() : ""));
        for (var q : r.path("questions")) if (q.hasNonNull("job_id")) System.out.println("    run " + q.path("job_id").asText() + ": " + q.path("question").asText()); else if (q.path("filed").asBoolean(false)) System.out.println("    ? " + q.path("question").asText());
        if (r.path("remaining").asInt() > 0) System.out.println("  " + r.path("remaining").asInt() + " more in the file; --limit takes more");
        if (r.hasNonNull("verify_job_id")) System.out.println("  checking the claims: " + r.path("verify_job_id").asText() + " — researchzosho jobs " + r.path("verify_job_id").asText());
        printSuggestion(r);
        System.out.println("  " + r.path("next").asText());
        return 0;
    }

    /** {@code --<a field's name>}, as the research command takes it: the runs a batch starts are that field's. False for any other flag. */
    static boolean fieldFlag(ObjectNode a, String flag) {
        if (!flag.startsWith("--") || Profiles.named(flag.substring(2)) == null) return false;
        a.put("field", flag.substring(2));
        return true;
    }

    /** A batch one of whose runs looks like a field's: what that field's mode does, and the command that researches the question that way. */
    static void printSuggestion(ObjectNode r) {
        JsonNode s = r.path("suggestion");
        if (!s.isObject()) return;
        System.out.println("  " + new Fields.Suggestion(s.path("field").asText(), s.path("why").asText()).command(s.path("question").asText()));
    }

    /** researchzosho items <file|url> [--lens "…"] [--as frontier|runs|none] [--column C] [--title T] [--limit N]: a list of things as a starting point. */
    static int items(LibraryStore store, String[] args) throws Exception {
        if (args.length < 3) { System.err.println("usage: researchzosho items <list.txt|list.md|list.csv|url|calibre-library|metadata.db> [--lens \"{item}: …\"] [--as frontier|runs|none] [--column <name>] [--title <t>] [--limit <n>] [--match <text>]... [--sample <n>] [--field <name>]\n  --field <name>, or --<name>, researches the runs it starts in that field's mode"); return 2; }
        var a = new ObjectMapper().createObjectNode();
        String what = args[2];
        if (what.startsWith("http://") || what.startsWith("https://")) a.put("url", what); else a.put("path", Path.of(what).toAbsolutePath().normalize().toString());
        try {
            for (int i = 3; i < args.length; i++) {
                switch (args[i]) {
                    case "--lens" -> a.put("lens", flagValue(args, i++));
                    case "--as" -> a.put("as", flagValue(args, i++));
                    case "--column" -> a.put("column", flagValue(args, i++));
                    case "--title" -> a.put("title", flagValue(args, i++));
                    case "--collection" -> a.put("collection", flagValue(args, i++));
                    case "--limit" -> a.put("limit", flagInt(args, i++));
                    case "--match" -> { if (!a.has("match")) a.putArray("match"); ((ArrayNode) a.get("match")).add(flagValue(args, i++)); }
                    case "--sample" -> a.put("sample", flagInt(args, i++));
                    case "--field" -> a.put("field", flagValue(args, i++));
                    default -> {
                        if (!fieldFlag(a, args[i])) { System.err.println("unknown flag " + args[i]); return 2; }
                    }
                }
            }
        } catch (IllegalArgumentException e) { System.err.println(e.getMessage()); return 2; }
        a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
        ObjectNode r;
        try { r = new LibraryProtocol(store).items(a); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
        System.out.println(r.path("summary").asText());
        System.out.println("  asked about each item: " + r.path("lens").asText());
        for (var it : r.path("items")) {
            String mark = it.path("held").isNull() ? "  " : "= ";
            System.out.println("  " + mark + it.path("item").asText() + (it.hasNonNull("note") ? " — " + it.path("note").asText() : "")
                    + (it.path("held").isNull() ? "" : "  (in the library: " + it.path("held").asText() + ")") + (it.path("filed").asBoolean(false) ? "  ? question saved" : ""));
        }
        if (r.path("remaining").asInt() > 0) System.out.println("  " + r.path("remaining").asInt() + " more item(s) in the list; --limit takes more");
        for (var j : r.path("jobs")) System.out.println("  research run: " + j.asText() + " — researchzosho jobs " + j.asText());
        printSuggestion(r);
        System.out.println("  " + r.path("next").asText());
        return 0;
    }

    /** researchzosho survey <thing> [--kind k] [--pick 1,3] [--do "…"]: a repository, a paper, a page or an issue tracker as a starting point. Without flags: read and offer directions. */
    /** The places besides the web, each with whether it can be searched here: "pubmed (free)", "exa (no key)", "tavily (this month's searches used)". */
    static List<String> placesWords() {
        List<String> out = new ArrayList<>();
        for (String n : List.of("pubmed", "semantic-scholar", "exa", "tavily")) {
            Source s = Places.named(n);
            if (s == null) continue;
            out.add(n + (s.available() ? (n.equals("exa") || n.equals("tavily") ? " (a key is set)" : " (free)") : n.equals("exa") ? (ExaSearchTool.keySet() ? " (this month's searches are used)" : " (no key)")
                    : TavilySearchTool.keySet() ? " (this month's searches are used)" : " (no key)"));
        }
        out.add(CustomSearchTool.set() ? Places.customName() + " (your own search service)" : "a search service of your own (none set)");
        return out;
    }

    /** What one search cost, for a paid place: "Exa: 3 of the 714 searches a month the library stops at; this search cost $0.007." "" for a free place. */
    static String placeSpend(String where) {
        String service = where.equals("exa") ? ExaSearchTool.TALLY : where.equals("tavily") ? TavilySearchTool.TALLY : where.equals(Places.customName()) || where.equals("custom") ? CustomSearchTool.TALLY : "";
        if (service.isEmpty()) return "";
        int used = SearchTally.thisMonth().getOrDefault(service, new int[]{0, 0})[0], limit = SearchTally.limit(service);
        String month = used + (limit >= 0 ? " of the " + limit + " searches a month the library stops at" : used == 1 ? " search this month" : " searches this month");
        double d = SearchTally.dollarsThisMonth(service);
        return "This month through " + (where.equals("exa") ? "Exa" : where.equals("tavily") ? "Tavily" : "your own search service") + ": " + month
                + (d > 0 ? ", " + SearchTally.money(d) + " in all" : "") + (where.equals("exa") && ExaSearchTool.lastCost > 0 ? "; this search cost " + SearchTally.money(ExaSearchTool.lastCost) : "") + ".";
    }

    /**
     * A tool's answer as a person reads it: the fence markers and the rule about fenced text are for a model reading evidence; a person
     * at a terminal gets the text alone.
     */
    static String forPerson(String toolAnswer) {
        StringBuilder sb = new StringBuilder();
        for (String line : toolAnswer.split("\\R")) {
            if (line.startsWith("<<<") && line.endsWith(">>>")) continue;
            if (line.startsWith("(The text between the ") && line.contains("markers is quoted material")) continue;
            sb.append(line.replace(" — YouTube's own text, fenced; days come with video_details:", "; days come with `youtube video <address>`:")
                          .replace(" — YouTube's own text, fenced:", ":").replace(" (YouTube's own text, fenced):", ":")).append('\n');
        }
        return sb.toString().stripTrailing();
    }

    static int survey(LibraryStore store, String[] args) throws Exception {
        if (args.length < 3) { System.err.println("usage: researchzosho survey <folder|file|url> [--kind repo|paper|site|issues] [--pick 1,3] [--do \"what to research\"]\n       researchzosho survey --from <report id> [--top 5] [--do \"what to research\"]   the repositories a report names, each cloned and read\n       researchzosho survey ui-audit <url|html-file> [--no-dark] [--no-mobile] [--wireframe]   CodeZaiku $0 headless Chromium UI audit\n       researchzosho repo analyze|map|impact|spec|products <target> […]   CodeZaiku map, impact, deep analysis, rebuild spec, or cross-repo products"); return 2; }
        if (args[2].equals("--from")) return surveyFrom(store, args);
        String subOp = args[2].toLowerCase(Locale.ROOT);
        if (Set.of("analyze", "map", "impact", "spec").contains(subOp)) return repoCodeZaiku(store, args);
        if (subOp.equals("products")) return repoProductsCli(store, args);
        if (subOp.equals("ui-audit") || subOp.equals("ui_audit")) return uiAuditCli(store, args);
        var a = new ObjectMapper().createObjectNode();
        String what = args[2];
        if (what.startsWith("db:")) a.put("database", what.substring(3));
        else if (what.startsWith("http://") || what.startsWith("https://") || what.startsWith("git@")) a.put("url", what); else a.put("path", Path.of(what).toAbsolutePath().normalize().toString());
        if (args[1].equals("repo")) a.put("kind", "repo");
        String picks = null, own = null;
        try {
            for (int i = 3; i < args.length; i++) {
                switch (args[i]) {
                    case "--kind" -> a.put("kind", flagValue(args, i++));
                    case "--pick" -> picks = flagValue(args, i++);
                    case "--do" -> own = flagValue(args, i++);
                    default -> { System.err.println("unknown flag " + args[i]); return 2; }
                }
            }
        } catch (IllegalArgumentException e) { System.err.println(e.getMessage()); return 2; }
        a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
        LibraryProtocol p = new LibraryProtocol(store);
        ObjectNode r;
        if (picks == null && own == null) {
            try { r = p.survey(a); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
            System.out.println(r.path("summary").asText());
            System.out.println();
            System.out.println("  " + r.path("what_it_is").asText());
            if (!r.path("summary_text").asText().isBlank()) System.out.println("  " + r.path("summary_text").asText());
            if (r.path("claims").size() > 0) { System.out.println("  claims:"); for (var x : r.path("claims")) System.out.println("    - " + x.asText()); }
            if (r.path("rests_on").size() > 0) { System.out.println("  rests on:"); for (var x : r.path("rests_on")) System.out.println("    - " + x.asText()); }
            if (r.path("leaves_open").size() > 0) { System.out.println("  leaves open:"); for (var x : r.path("leaves_open")) System.out.println("    - " + x.asText()); }
            System.out.println();
            System.out.println("  directions (researchzosho survey " + what + " --pick 1,3 runs them; --do \"…\" runs your own):");
            for (var o : r.path("options")) System.out.println("    " + o.path("n").asInt() + ". " + o.path("question").asText());
            for (var q : r.path("already_open")) System.out.println("    = " + q.asText() + "  (already open)");
            return 0;
        }
        if (picks != null) {
            a.put("op", "pick"); a.put("picks", picks);
            try { r = p.survey(a); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
            for (var j : r.path("runs")) System.out.println(j.hasNonNull("job_id") ? "  " + j.path("n").asInt() + ". " + j.path("question").asText() + " → " + j.path("job_id").asText() : "  " + j.path("error").asText());
            System.out.println(r.path("summary").asText());
        }
        if (own != null) {
            a.put("op", "do"); a.put("question", own); a.remove("picks");
            try { r = p.survey(a); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
            if (!r.path("surveyed_first").asText("").isBlank()) System.out.println("It had not been read yet, so the library read it first. " + r.path("surveyed_first").asText());
            for (var j : r.path("runs")) System.out.println("  " + j.path("question").asText() + " → " + j.path("job_id").asText());
            System.out.println(r.path("summary").asText());
        }
        System.out.println("  researchzosho jobs follows them");
        return 0;
    }

    /** {@code researchzosho repo analyze|map|impact|spec <path|url|name> […]}: CodeZaiku codebase analysis commands. */
    static int repoCodeZaiku(LibraryStore store, String[] args) throws IOException {
        String op = args[2].toLowerCase(Locale.ROOT);
        if (args.length < 4) {
            System.err.println("usage: researchzosho repo " + op + " <path|url|name>" + (op.equals("impact") ? " <file-or-component>" : " [options]"));
            return 2;
        }
        ObjectNode a = new ObjectMapper().createObjectNode().put("op", op);
        String what = args[3];
        if (Repos.isUrl(what)) a.put("url", what);
        else if (what.contains("/") || what.contains("\\") || what.equals(".") || what.equals("..") || what.startsWith("~") || Files.isDirectory(Path.of(what))) {
            a.put("path", Path.of(what.replaceFirst("^~", System.getProperty("user.home", "."))).toAbsolutePath().normalize().toString());
        } else a.put("name", what);

        ArrayNode extras = null;
        ArrayNode excludes = null;
        try {
            for (int i = 4; i < args.length; i++) {
                String flag = args[i];
                switch (flag) {
                    case "--depth" -> a.put("depth", flagValue(args, i++));
                    case "--subpath" -> a.put("subpath", flagValue(args, i++));
                    case "--exclude" -> {
                        if (excludes == null) excludes = a.putArray("excludes");
                        excludes.add(flagValue(args, i++));
                    }
                    case "--focus" -> a.put("focus", flagValue(args, i++));
                    case "--lens-name" -> a.put("lens_name", flagValue(args, i++));
                    case "--from-lens" -> a.put("from_lens", flagValue(args, i++));
                    case "--optimize" -> a.put("optimize", flagValue(args, i++));
                    case "--model" -> a.put("model", flagValue(args, i++));
                    case "--fast-model" -> a.put("fast_model", flagValue(args, i++));
                    case "--max-usd" -> a.put("max_usd", Double.parseDouble(flagValue(args, i++)));
                    case "--target-stack" -> a.put("target_stack", flagValue(args, i++));
                    case "--scope" -> a.put("scope", flagValue(args, i++));
                    case "--out" -> a.put("out_dir", flagValue(args, i++));
                    case "--no-fix-findings" -> a.put("fix_findings", false);
                    case "--catch-up" -> a.put("catch_up", true);
                    case "--fresh" -> a.put("fresh", true);
                    case "--preflight", "--dry-run" -> a.put("preflight_only", true);
                    case "--yes", "--approve-spend" -> a.put("approve_spend", true);
                    case "--mode" -> a.put("mode", flagValue(args, i++));
                    case "--query" -> a.put("query", flagValue(args, i++));
                    case "--from" -> a.put("from", flagValue(args, i++));
                    case "--to" -> a.put("to", flagValue(args, i++));
                    case "--limit" -> a.put("limit", Integer.parseInt(flagValue(args, i++)));
                    case "--target" -> a.put("target", flagValue(args, i++));
                    case "--extra" -> {
                        if (extras == null) extras = a.putArray("extra_paths");
                        String ex = flagValue(args, i++);
                        extras.add(Repos.isUrl(ex) ? ex : Path.of(ex.replaceFirst("^~", System.getProperty("user.home", "."))).toAbsolutePath().normalize().toString());
                    }
                    default -> {
                        if (op.equals("impact") && !flag.startsWith("-") && !a.has("target")) a.put("target", flag);
                        else { System.err.println("unknown flag " + flag); return 2; }
                    }
                }
            }
        } catch (IllegalArgumentException e) { System.err.println(e.getMessage()); return 2; }
        a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
        LibraryProtocol p = new LibraryProtocol(store);
        try {
            ObjectNode r = p.repo(a);
            if (!r.path("summary").asText("").isBlank()) System.out.println(r.path("summary").asText());
            if (!r.path("html_url").asText("").isBlank()) System.out.println("  Interactive HTML Explorer: " + r.path("html_url").asText());
            if (!r.path("spec_bundle_url").asText("").isBlank()) System.out.println("  Rebuild spec bundle: " + r.path("spec_bundle_url").asText());
            if (!r.path("build_command").asText("").isBlank()) System.out.println("  Build in CodeZaiku: " + r.path("build_command").asText());
            if (!r.path("preflight").asText("").isBlank()) System.out.println("\n" + r.path("preflight").asText());
            else if (!r.path("text").asText("").isBlank()) System.out.println("\n" + r.path("text").asText());
            if (r.hasNonNull("job_id")) System.out.println("  researchzosho jobs follows " + r.path("job_id").asText());
            return 0;
        } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
    }

    /** {@code researchzosho repo products [list|stitch|link|unlink|ignore-missing] [repos…] [--name <product>] [--target <id>]}. */
    static int repoProductsCli(LibraryStore store, String[] args) throws IOException {
        ObjectNode a = new ObjectMapper().createObjectNode().put("op", "products");
        String action = "list";
        int idx = 3;
        if (idx < args.length && !args[idx].startsWith("-") && CodeZaiku.PRODUCT_ACTIONS.contains(args[idx].toLowerCase(Locale.ROOT))) {
            action = args[idx++].toLowerCase(Locale.ROOT);
        }
        a.put("action", action);
        ArrayNode repos = null;
        try {
            for (int i = idx; i < args.length; i++) {
                String flag = args[i];
                switch (flag) {
                    case "--name" -> a.put("product_name", flagValue(args, i++));
                    case "--target" -> a.put("target", flagValue(args, i++));
                    default -> {
                        if (flag.startsWith("-")) { System.err.println("unknown flag " + flag); return 2; }
                        if ("ignore-missing".equals(action) || "ignore".equals(action)) a.put("target", flag);
                        else { if (repos == null) repos = a.putArray("repos"); repos.add(flag); }
                    }
                }
            }
        } catch (IllegalArgumentException e) { System.err.println(e.getMessage()); return 2; }
        a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
        try {
            ObjectNode r = new LibraryProtocol(store).repo(a);
            if (!r.path("summary").asText("").isBlank()) System.out.println(r.path("summary").asText());
            if (!r.path("html_url").asText("").isBlank()) System.out.println("  Interactive HTML Explorer: " + r.path("html_url").asText());
            if (!r.path("text").asText("").isBlank()) System.out.println("\n" + r.path("text").asText());
            return 0;
        } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
    }

    /** {@code researchzosho survey|repo ui-audit <url|html-file> [--no-dark] [--no-mobile] [--wireframe] [--settle-ms <ms>]}. */
    static int uiAuditCli(LibraryStore store, String[] args) throws IOException {
        if (args.length < 4) {
            System.err.println("usage: researchzosho survey ui-audit <url|html-file> [--no-dark] [--no-mobile] [--wireframe] [--settle-ms <ms>]");
            return 2;
        }
        ObjectNode a = new ObjectMapper().createObjectNode().put("op", "ui_audit");
        if (args[1].equals("repo")) a.put("kind", "repo");
        String what = args[3];
        if (what.startsWith("http://") || what.startsWith("https://")) a.put("url", what);
        else a.put("path", Path.of(what.replaceFirst("^~", System.getProperty("user.home", "."))).toAbsolutePath().normalize().toString());
        try {
            for (int i = 4; i < args.length; i++) {
                switch (args[i]) {
                    case "--no-dark" -> a.put("dark", false);
                    case "--no-mobile" -> a.put("mobile", false);
                    case "--wireframe" -> a.put("wireframe", true);
                    case "--settle-ms" -> a.put("settle_ms", Integer.parseInt(flagValue(args, i++)));
                    default -> { System.err.println("unknown flag " + args[i]); return 2; }
                }
            }
        } catch (IllegalArgumentException e) { System.err.println(e.getMessage()); return 2; }
        a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
        try {
            ObjectNode r = new LibraryProtocol(store).survey(a);
            if (!r.path("summary").asText("").isBlank()) System.out.println(r.path("summary").asText());
            if (!r.path("text").asText("").isBlank()) System.out.println("\n" + r.path("text").asText());
            return 0;
        } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
    }

    /**
     * survey --from <report> [--top N] [--do "…"]: the repositories a finished report names, the first N of them each cloned into the
     * library and read, so that a search for projects ends with the projects themselves read and not only found. --do files one
     * research question about each as well.
     */
    static int surveyFrom(LibraryStore store, String[] args) throws Exception {
        if (args.length < 4) { System.err.println("usage: researchzosho survey --from <report id> [--top 5] [--do \"what to research\"]"); return 2; }
        String id = args[3]; int top = 5; String own = null;
        try { for (int i = 4; i < args.length; i++) switch (args[i]) { case "--top" -> top = Integer.parseInt(flagValue(args, i++)); case "--do" -> own = flagValue(args, i++); default -> { System.err.println("unknown flag " + args[i]); return 2; } } }
        catch (IllegalArgumentException e) { System.err.println(e.getMessage()); return 2; }
        Investigation inv = store.investigation(id);
        if (inv == null) { System.err.println("There is no report with the id " + id + ". The command researchzosho jobs lists the runs and their reports."); return 1; }
        List<String> repos = Surveys.reposIn(inv);
        if (repos.isEmpty()) { System.out.println("The report " + id + " names no GitHub repository in its answer, so there is nothing to clone."); return 0; }
        List<String> chosen = repos.subList(0, Math.min(top, repos.size()));
        System.out.println("The report names " + repos.size() + (repos.size() == 1 ? " repository" : " repositories") + ". The library clones the first " + chosen.size() + " and reads each: its files, languages, licence, README and issues. Each takes a minute or two.\n");
        LibraryProtocol p = new LibraryProtocol(store);
        int done = 0;
        for (String url : chosen) {
            System.out.println("== " + url);
            var a = new ObjectMapper().createObjectNode(); a.put("url", url); a.put("kind", "repo");
            a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
            ObjectNode r;
            try { r = p.survey(a); } catch (ProtocolError e) { System.out.println("  could not be read: " + e.getMessage()); continue; }
            System.out.println("  " + r.path("what_it_is").asText());
            if (!r.path("summary_text").asText().isBlank()) System.out.println("  " + r.path("summary_text").asText());
            for (var x : r.path("claims")) System.out.println("    - " + x.asText());
            System.out.println("  directions (researchzosho survey " + url + " --pick 1,3 runs them):");
            for (var o : r.path("options")) System.out.println("    " + o.path("n").asInt() + ". " + o.path("question").asText());
            if (own != null) {
                a.put("op", "do"); a.put("question", own);
                try { ObjectNode d = p.survey(a); for (var j : d.path("runs")) System.out.println("  research run: " + j.path("question").asText() + " → " + j.path("job_id").asText()); }
                catch (ProtocolError e) { System.out.println("  the research question could not be filed: " + e.getMessage()); }
            }
            done++;
            System.out.println();
        }
        System.out.println(done + " of " + chosen.size() + " read and on the shelves. To read more of them: researchzosho survey --from " + id + " --top " + (chosen.size() + 5)
                + (own == null ? "\nTo file one research question about each as well: add --do \"…\"" : "\nresearchzosho jobs follows the research runs"));
        return done > 0 ? 0 : 1;
    }

    /** researchzosho remove <id> [--report-only | --claims-only] [--yes]: a report, a claim or a kept picture out of the library for good, after showing the plan. */
    static int remove(LibraryStore store, String[] args) throws Exception {
        if (args.length < 3) { System.err.println("usage: researchzosho remove <I-…|F-…|a kept picture's id or /images/ address|a collection's picture as /images/collections/<job>/<file>> [--report-only | --claims-only] [--yes]"); return 2; }
        var a = new ObjectMapper().createObjectNode();
        a.put("id", args[2]);
        boolean yes = false;
        for (int i = 3; i < args.length; i++) {
            switch (args[i]) {
                case "--report-only" -> a.put("what", "report");
                case "--claims-only" -> a.put("what", "claims");
                case "--yes" -> yes = true;
                default -> { System.err.println("unknown flag " + args[i]); return 2; }
            }
        }
        a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
        LibraryProtocol p = new LibraryProtocol(store);
        ObjectNode plan;
        try { plan = p.remove(a.deepCopy().put("dry", true)); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
        System.out.println(plan.path("plan").asText());
        boolean picture = plan.has("picture");   // a kept picture always goes: deleted, or replaced by the "Image removed" tile where something shows it
        if (plan.path("claims_go").size() == 0 && !plan.path("report_goes").asBoolean() && !picture) { System.out.println("Nothing to delete."); return 0; }
        if (!yes) {
            // a picture is asked about as what will be done to it: replaced by the "Image removed" picture, or deleted
            System.out.print(!picture ? "Delete these? This cannot be undone. [y/N] "
                    : plan.path("replaced").asBoolean(false) ? "Replace this picture with an \"Image removed\" picture? This cannot be undone. [y/N] " : "Delete this picture? This cannot be undone. [y/N] ");
            String line = System.console() != null ? System.console().readLine() : new BufferedReader(new InputStreamReader(System.in)).readLine();
            if (line == null || !line.strip().toLowerCase(Locale.ROOT).startsWith("y")) { System.out.println(picture ? "Nothing was done." : "Nothing was deleted."); return 0; }
        }
        ObjectNode r;
        try { r = p.remove(a); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
        boolean replaced = r.path("replaced").asBoolean(false);   // what was done, which the look again may have made a replacement
        for (var x : r.path("removed")) System.out.println((replaced ? "  replaced " : "  deleted ") + x.asText());
        System.out.println(r.path("summary").asText());
        if (Removal.WORDS_BEING_REWRITTEN.equals(r.path("index_words").asText())) {
            // this program wrote the record and runs the rewrite: it waits for it, and says so; Ctrl-C leaves the record for the service or the next removal
            System.out.println("Waiting while its words are written out of the search index's files. Ctrl-C leaves that to the library's service or the next removal.");
            String left = IndexRewrites.awaitIdle(store, AWAIT_REWRITE_MS);   // ten minutes at most; then it is left to the service, and this ends with 0
            System.out.println(left.isEmpty() ? "Its words are out of the search index's files now."
                    : "Its words are not out of the search index's files yet (" + left + "); the library's service does it when it next starts, or the next removal does.");
        }
        return r.path("finished").asBoolean(true) ? 0 : 1;   // a part not removed, or nothing deleted: the same command finishes it; a rewrite still owed is 0: the picture is removed
    }

    /** The commands that only read the library: they finish no removal that was cut, and status says one is owed. */
    static final Set<String> READS_ONLY = Set.of("status", "search", "get", "read", "probe", "changes", "help");

    /**
     * At the start of a command that may write the library (2026-12-07, the seventh review): the removals of kept pictures that were begun
     * and not finished, their program gone, finished first as replacements, each said in a line on the error output (a command's own
     * output stays its own). {@code mcp} begins it in the background, so the MCP server answers at once; {@code serve}'s start does it
     * as the service does.
     */
    static void finishCuts(LibraryStore store, String verb) {
        if (READS_ONLY.contains(verb) || verb.equals("serve") || !Files.isDirectory(store.root())) return;
        try { if (Conversion.marked(PersonEncryption.folder(store)) != null) return; }   // being encrypted or opened: only the conversion writes it, which the command given again finishes
        catch (IOException notTheMark) { return; }
        if (verb.equals("mcp")) { IndexRewrites.resume(store); return; }
        for (String said : IndexRewrites.finishCutsNow(store)) System.err.println(said);
    }

    /** How long the command line waits for a removed picture's words to be written out of the index's files: ten minutes. */
    static volatile long AWAIT_REWRITE_MS = 10 * 60 * 1000L;

    /** researchzosho db …: the databases the owner gives the library read-only access to. */
    static int db(LibraryStore store, String[] args) throws Exception {
        String usage = "usage: researchzosho db add <name> <address> [--hide col,table.col]\n"
                + "       researchzosho db list | schema <name> | remove <name> | drivers | driver install <kind>\n"
                + "       researchzosho db query <name> \"<sql>\" [--limit N]\n"
                + "       researchzosho db query <name> --collection <c> [--filter '<json>' | --pipeline '<json array>'] [--limit N]   (MongoDB)\n"
                + "addresses: a SQLite file path · postgres://user:password@host:5432/dbname · mysql://user:password@host:3306/dbname · sqlserver://user:password@host:1433/dbname · mongodb://user:password@host:27017/dbname · duckdb:/path/file.duckdb · a folder of CSV or Parquet files\n"
                + "Use a database user that can only read. Leave the password out of the address and you are asked for it.";
        if (args.length < 3) { System.err.println(usage); return 2; }
        try {
            switch (args[2]) {
                case "drivers" -> {
                    for (DbDrivers.Kind k : DbDrivers.KINDS.values()) System.out.println("  " + k.name() + "  " + k.label() + " — " + (k.inBox() ? "in the box" : DbDrivers.installed(k) ? "installed" : "not installed (" + k.sizeNote() + "): researchzosho db driver install " + k.name()));
                    return 0;
                }
                case "driver" -> {
                    if (args.length < 5 || !args[3].equals("install")) { System.err.println(usage); return 2; }
                    DbDrivers.Kind k = DbDrivers.kind(args[4]);
                    if (k == null) { System.err.println("No such kind. The kinds are: " + String.join(", ", DbDrivers.KINDS.keySet())); return 2; }
                    if (k.inBox()) { System.out.println("The " + k.label() + " driver is in the box. Nothing to install."); return 0; }
                    System.out.println("Downloading the " + k.label() + " driver (" + k.sizeNote() + ") to " + DbDrivers.dir() + " …");
                    for (String f : DbDrivers.install(k)) System.out.println("  " + f);
                    System.out.println("Installed. Each file matched its expected checksum.");
                    return 0;
                }
                case "list" -> {
                    List<Databases.Db> all = Databases.list();
                    if (all.isEmpty()) System.out.println("No database has been added. Add one with: researchzosho db add <name> <address>");
                    for (Databases.Db d : all) System.out.println("  " + d.name() + "  " + DbDrivers.kind(d.kind()).label() + "  " + d.shown() + (d.hide().isEmpty() ? "" : "  hidden columns: " + String.join(", ", d.hide())));
                    String w = Databases.hostedWarning(); if (!w.isEmpty()) System.out.println(w);
                    return 0;
                }
                case "add" -> {
                    if (args.length < 5) { System.err.println(usage); return 2; }
                    String name = args[3], address = args[4]; List<String> hide = new ArrayList<>();
                    for (int i = 5; i < args.length; i++) { if (args[i].equals("--hide")) { for (String h : flagValue(args, i++).split(",")) if (!h.isBlank()) hide.add(h.strip()); } else { System.err.println("unknown flag " + args[i]); return 2; } }
                    if (address.matches("^[a-z+]+://[^:/@]+@.*") && System.console() != null) {   // a user and no password: ask, so it stays out of the shell history
                        char[] pw = System.console().readPassword("Password for %s: ", address.replaceAll("^[a-z+]+://([^@]+)@.*", "$1"));
                        if (pw != null && pw.length > 0) address = address.replaceFirst("^([a-z+]+://[^@]+)@", "$1:" + Matcher.quoteReplacement(URLEncoder.encode(new String(pw), StandardCharsets.UTF_8)) + "@");
                    }
                    Databases.Db d = Databases.add(name, address, hide);
                    System.out.println("Added " + d.name() + " (" + DbDrivers.kind(d.kind()).label() + "), read-only. The address is kept in " + Databases.file() + ", not in the library.");
                    System.out.println("Next: researchzosho db schema " + d.name() + "   or   researchzosho survey db:" + d.name());
                    String w = Databases.hostedWarning(); if (!w.isEmpty()) System.out.println(w);
                    return 0;
                }
                case "remove" -> {
                    if (args.length < 4) { System.err.println(usage); return 2; }
                    System.out.println(Databases.remove(args[3]) ? "Removed " + args[3] + ". Saved query results stay in the library." : "No database is named " + args[3] + ".");
                    return 0;
                }
                case "schema" -> {
                    if (args.length < 4) { System.err.println(usage); return 2; }
                    Databases.Db d = Databases.get(args[3]);
                    if (d == null) { System.err.println("No database is named " + args[3] + "."); return 1; }
                    System.out.println(Databases.schema(d));
                    return 0;
                }
                case "query" -> {
                    if (args.length < 5) { System.err.println(usage); return 2; }
                    Databases.Db d = Databases.get(args[3]);
                    if (d == null) { System.err.println("No database is named " + args[3] + "."); return 1; }
                    String sql = "", collection = "", filter = "", pipeline = ""; int limit = 0;
                    for (int i = 4; i < args.length; i++) {
                        switch (args[i]) {
                            case "--limit" -> limit = flagInt(args, i++);
                            case "--collection" -> collection = flagValue(args, i++);
                            case "--filter" -> filter = flagValue(args, i++);
                            case "--pipeline" -> pipeline = flagValue(args, i++);
                            default -> sql = sql.isEmpty() ? args[i] : sql + " " + args[i];
                        }
                    }
                    Databases.Result r = d.kind().equals("mongo") ? Databases.queryMongo(store, d, collection, filter, pipeline, limit) : Databases.query(store, d, sql, limit);
                    System.out.println(r.text());
                    if (!r.saved().isEmpty()) System.out.println("Saved as " + r.saved());
                    return 0;
                }
                default -> { System.err.println(usage); return 2; }
            }
        } catch (IOException | IllegalArgumentException e) { System.err.println(e.getMessage()); return 1; }
    }

    /** researchzosho holdings <words…>: what the person's lists hold. */
    static int holdings(LibraryStore store, String[] args) throws Exception {
        if (args.length < 3) { System.err.println("usage: researchzosho holdings <title words, author, year…> [--limit <n>]"); return 2; }
        var a = new ObjectMapper().createObjectNode();
        StringBuilder q = new StringBuilder();
        for (int i = 2; i < args.length; i++) { if (args[i].equals("--limit")) { a.put("limit", flagInt(args, i++)); continue; } if (q.length() > 0) q.append(' '); q.append(args[i]); }
        a.put("query", q.toString());
        a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
        ObjectNode r;
        try { r = new LibraryProtocol(store).holdings(a); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
        System.out.println(r.path("summary").asText());
        for (var m : r.path("matches")) System.out.println("  " + m.path("item").asText() + (m.hasNonNull("note") ? " — " + m.path("note").asText() : "") + "   [" + m.path("list").asText() + "]");
        return 0;
    }

    /** researchzosho absorb <file|url> [--title T] [--collection N] [--verify] [--limit N]: a conversation with another assistant, as a starting point. */
    static int absorb(LibraryStore store, String[] args) throws Exception {
        if (args.length < 3) { System.err.println("usage: researchzosho absorb <transcript|export.json|url> [--title <t>] [--collection <name>] [--verify] [--limit <n>] [--field <name>]\n  --field <name>, or --<name>, runs the checking run in that field's mode"); return 2; }
        var a = new ObjectMapper().createObjectNode();
        String what = args[2];
        if (what.startsWith("http://") || what.startsWith("https://")) a.put("url", what); else a.put("path", Path.of(what).toAbsolutePath().normalize().toString());
        try {
            for (int i = 3; i < args.length; i++) {
                switch (args[i]) {
                    case "--title" -> a.put("title", flagValue(args, i++));
                    case "--collection" -> a.put("collection", flagValue(args, i++));
                    case "--verify" -> a.put("verify", true);
                    case "--limit" -> a.put("limit", flagInt(args, i++));
                    case "--field" -> a.put("field", flagValue(args, i++));
                    default -> {
                        if (!fieldFlag(a, args[i])) { System.err.println("unknown flag " + args[i]); return 2; }
                    }
                }
            }
        } catch (IllegalArgumentException e) { System.err.println(e.getMessage()); return 2; }
        a.putObject("patron").put("did", "person").put("name", System.getProperty("user.name", "person")).put("runtime", "cli");
        ObjectNode r;
        try { r = new LibraryProtocol(store).absorb(a); } catch (ProtocolError e) { System.err.println(e.getMessage()); return 1; }
        System.out.println(r.path("summary").asText());
        for (var t : r.path("threads")) {
            System.out.println("  " + t.path("title").asText() + " — " + t.path("turns").asInt() + " turns → " + t.path("raw").asText());
            for (var q : t.path("questions_filed")) System.out.println("    ? " + q.asText());
            for (var q : t.path("questions_already_open")) System.out.println("    = " + q.asText() + "  (already open)");
            for (var c : t.path("claims_to_check")) System.out.println("    • " + c.asText());
        }
        if (r.path("remaining").asInt() > 0) System.out.println("  " + r.path("remaining").asInt() + " more conversation(s) in the file; --limit takes more");
        if (r.hasNonNull("verify_job_id")) System.out.println("  checking the claims: " + r.path("verify_job_id").asText() + " — researchzosho jobs " + r.path("verify_job_id").asText());
        else if (r.path("claims_to_check").asInt() > 0) System.out.println("  --verify starts one research run that checks the claims. researchzosho research ask \"" + r.path("main_question").asText().replace("\"", "'") + "\" researches the subject");
        printSuggestion(r);
        return 0;
    }

    static int add(LibraryStore store, String[] args) throws Exception {
        if (args.length < 3) { System.err.println("usage: researchzosho add <file|url|folder|archive> [title] [--for <url>] [--collection <name>] [--register] [--link] [--survey]\n  an archive (zip, tar, tar.gz, tgz) is unpacked into a folder of the library's own and shelved as a folder is, under a collection named for it"); return 2; }
        String what = args[2];
        if (!what.startsWith("http://") && !what.startsWith("https://")) {   // the programs' own folders: their settings and keys are never read
            String own = OwnFolders.refusal(Path.of(what), store);
            if (own != null) { System.err.println(own); return 2; }
        }
        // an archive: unpacked into a folder of the library's own, shelved as a folder is, the folder removed after
        if (!what.startsWith("http://") && !what.startsWith("https://") && Archives.isArchive(what) && Files.isRegularFile(Path.of(what))) {
            String coll = "";
            for (int i = 3; i < args.length; i++) if (args[i].equals("--collection")) coll = flagValue(args, i++);
            Archives.Added ad = Archives.add(store, Path.of(what).toAbsolutePath().normalize(), coll);
            System.out.println(ad.line());
            for (String pr : ad.problems()) System.out.println("  " + pr);
            if (ad.outcome() == null) return 1;
            System.out.println("  ask them: researchzosho research ask \"…\" --shelves, or library_research {\"sources\":\"shelves\",\"collections\":[\"" + ad.collection() + "\"]}");
            return 0;
        }
        // a folder: the corpus path
        if (!what.startsWith("http://") && !what.startsWith("https://") && Files.isDirectory(Path.of(what))) {
            String coll = null; boolean register = false, link = false, survey = false, pictures = false;
            for (int i = 3; i < args.length; i++) {
                switch (args[i]) {
                    case "--collection" -> coll = flagValue(args, i++);
                    case "--register" -> register = true;
                    case "--link" -> link = true;
                    case "--survey" -> survey = true;
                    default -> { }
                }
            }
            Path dir = Path.of(what).toAbsolutePath().normalize();
            if (coll == null) coll = Corpus.nameFor(dir);
            if (survey) {
                Corpus.Survey sv = Corpus.survey(store, dir, true);
                System.out.println(dir + ": " + sv.line());
                String without = OwnFolders.leftOut(OwnFolders.within(dir));
                if (!without.isEmpty()) System.out.println("  " + without);
                System.out.println("  keep it:  researchzosho add " + what + " --collection " + coll + "        (the text is copied into the library, the files are not)");
                System.out.println("  link it:  researchzosho add " + what + " --collection " + coll + " --link (read in place; nothing copied)");
                return 0;
            }
            final boolean linkIt = link; final String intoColl = coll; final Path theDir = dir;
            Corpus.Outcome o = pictures ? Corpus.withPictures(() -> Corpus.addFolder(store, theDir, intoColl, true, linkIt)) : Corpus.addFolder(store, dir, coll, true, link);
            long left = pictures ? 0 : Corpus.picturesIn(dir);
            if (left > 0) System.out.println("  " + left + " picture(s) in the folder were left alone. If they are scanned pages or photographed documents, add them too: researchzosho add " + dir + " --pictures  (the model reads each one)");
            if (register) Corpus.register(store, coll, dir, link);
            System.out.println("collection " + coll + ": " + o.line() + (link ? " — read in place, nothing copied" : "") + (register ? " — registered, nightly maintenance rescans it" : ""));
            String without = OwnFolders.leftOut(OwnFolders.within(dir));
            if (!without.isEmpty()) System.out.println("  " + without);
            for (String pr : o.problems()) System.out.println("  " + pr);
            System.out.println("  ask them: researchzosho research ask \"…\" --shelves, or library_research {\"sources\":\"shelves\",\"collections\":[\"" + coll + "\"]}");
            return 0;
        }
        // a document supplied for a locator the runner could not read
        String forUrl = null; boolean linkFile = false;
        List<String> rest = new ArrayList<>();
        for (int i = 3; i < args.length; i++) { if (args[i].equals("--for")) forUrl = flagValue(args, i++); else if (args[i].equals("--link")) linkFile = true; else rest.add(args[i]); }
        if (linkFile && !what.startsWith("http://") && !what.startsWith("https://")) {
            Path f = Path.of(what).toAbsolutePath().normalize();
            Path raw = Corpus.addFile(store, f, "", true);
            if (raw == null) { System.err.println(!RawCapture.refused().isEmpty() ? RawCapture.refused() : "no text could be read from " + f.getFileName() + "." + Corpus.whyNoText()); return 1; }
            System.out.println("linked " + (rest.isEmpty() ? RawCapture.read(raw)[1] : String.join(" ", rest)) + "\n  read in place from " + f + ", nothing copied → " + raw.getFileName());
            return 0;
        }
        if (forUrl != null) {
            Path f = Path.of(what).toAbsolutePath().normalize();
            var doc = DocText.convert(Files.readAllBytes(f), what);
            if (doc.text().isBlank()) { System.err.println("no text could be extracted (" + doc.kind() + ")"); return 1; }
            String held = RawCapture.whyNot(store, "file://" + f, doc.text(), doc.title());
            if (held != null) { System.err.println(held); return 1; }
            Path raw = Requests.supply(store, forUrl, doc.text(), rest.isEmpty() ? doc.title() : String.join(" ", rest), RawCapture.eyeHead(doc));
            System.out.println("supplied: " + forUrl + " ← " + f.getFileName() + " (" + doc.text().length() + " chars) → " + raw.getFileName()
                    + "\n  from now on this document is read for that url");
            return 0;
        }
        String givenTitle = rest.isEmpty() ? "" : String.join(" ", rest);
        byte[] bytes;
        String locator;
        PageCheck.Page page = null;
        if (what.startsWith("http://") || what.startsWith("https://")) {
            try {
                // redirects followed, address checked; the person's own address, so of the page check only the always-dropped question
                page = PageCheck.fetch(what, Duration.ofSeconds(60), ContentPolicy.person(null), "");
            } catch (Exception e) {
                System.err.println("could not fetch " + what + ": " + e.getMessage()); return 1;
            }
            Fetch.Result resp = page.fetched();
            if (resp.status() >= 400) { System.err.println("HTTP " + resp.status() + " for " + what); return 1; }
            if (!page.kept()) { System.err.println(PageCheck.notSaved(resp.url(), page.leftOut())); return 1; }
            bytes = resp.body();
            locator = resp.url();
        } else {
            Path f = Path.of(what).toAbsolutePath().normalize();
            if (WatchHistory.looksLike(f)) {   // Google Takeout's YouTube watch history: filed as a shelf of watched videos, read first for a remembered video
                int added = WatchHistory.add(store, f);
                System.out.println("Filed " + added + (added == 1 ? " watched video" : " watched videos") + " from the YouTube watch history in " + f.getFileName() + ".");
                System.out.println("  " + WatchHistory.summary(store));
                System.out.println("  When you look for a video you remember (researchzosho video candidates, or a research run with the goal choose), the library reads this history first. It stays in the library like everything else it holds.");
                return 0;
            }
            bytes = Files.readAllBytes(f);
            locator = "file://" + f;
        }
        // a page: the text the check read is the text saved, converted once (a scanned PDF is not read twice by the model that reads pictures)
        var doc = page != null && page.doc() != null ? page.doc() : DocText.convert(bytes, what);
        if (doc.text().isBlank()) { System.err.println("no text could be extracted (" + doc.kind() + ")"); return 1; }
        String title = givenTitle.isBlank() ? doc.title() : givenTitle;
        Citations.Meta meta = Citations.resolve(store, locator, Citations.LIVE);   // a DOI / arXiv / PubMed url: the record's title and citation
        if (meta != null && !meta.title().isEmpty() && givenTitle.isBlank()) title = meta.title();
        Captions.Extract cx = Captions.extract(doc.text());
        if (doc.reading() != null) System.out.println(PdfReading.said(doc.reading().preflight(), Chrome.now()) + (doc.reading().byEye().isEmpty() && doc.reading().unread().isEmpty() ? "" : " " + doc.reading().said(Chrome.now())));   // a PDF: how its pages were read
        Path raw = RawCapture.capture(store, locator, doc.text(), title, "researchzosho-add", "", "", Corpus.readingHead(doc));   // THIS store, not the configured one (a test with two libraries found the difference)
        if (raw == null) { System.err.println(!RawCapture.refused().isEmpty() ? RawCapture.refused() : "Not saved: this machine has no library (`researchzosho init`), or the page was refused"); return 1; }
        // the person's own address: saved even when no model could check it, and checked when one answers; a checked page means a
        // model answers now, so the pages still waiting are checked, and what that check removes is said here
        UncheckedPages.Outcome later = page == null ? null : UncheckedPages.after(store, page, locator, raw, null);
        String[] onDisk = RawCapture.read(raw);
        boolean same = onDisk[2].strip().equals(doc.text().strip());
        System.out.println("saved to the library [" + doc.kind() + "] " + (title.isEmpty() ? locator : title));
        if (meta != null) System.out.println("  citation: " + meta.edition());
        if (!cx.isEmpty()) System.out.println("  " + cx.figures().size() + " figure caption(s), " + cx.tables().size() + " table caption(s), " + cx.rows().size() + " table row(s) found in the text");
        System.out.println("  " + onDisk[2].length() + " chars on disk → " + raw
                + (same ? "" : "  (an earlier saved copy of this url from today was kept)"));
        System.out.println("  A model reads it when you ask about it or research it, and that turns it into claims; with no model answering,"
                + " ask knows only the claims the library holds. `researchzosho review` does not read saved pages.");
        if (page != null && page.unchecked())
            System.out.println("  This page is " + PageCheck.NOT_CHECKED_YET + ". The library checks it when a model answers, at the next housekeeping or the next command that has a model, and removes it then if the check finds " + PageCheck.Category.CHILD.said() + ".");
        if (later != null && !later.sentence().isEmpty()) System.out.println(later.sentence());
        return 0;
    }

    private static void review(LibraryStore store, String baseUrl, String model) throws Exception {
        var idx = new LibrarianIndex(store);
        var review = new LibrarianReview(store, idx,
                LibrarianReview.driveJudge(new DriveClient(baseUrl, model)), "librarian:" + model).searcher(LibrarianReview.liveSearcher());
        int reviewed = 0;
        try (var files = Files.list(store.investigationsDir())) {
            for (var p : files.sorted().toList()) {
                if (!p.toString().endsWith(".md")) continue;
                var inv = Investigation.parse(Files.readString(p));
                if (inv.state() != Finding.State.draft) continue;
                if (ReportStanding.reviewedWhileHeld(store, inv)) { System.out.println(inv.id() + ": waits for you to look at it (researchzosho inbox says why); its claims were read out already"); continue; }
                var out = review.review(inv);
                reviewed++;
                System.out.println(inv.id() + ": " + out.accepted().size() + " accepted " + out.accepted()
                        + ", " + out.keptDraft().size() + " kept draft"
                        + (out.disputed().isEmpty() ? "" : ", DISPUTED " + out.disputed())
                        + (out.skippedDuplicates().isEmpty() ? "" : ", duplicates of " + out.skippedDuplicates()));
                for (String prob : out.problems()) System.out.println("  note: " + prob);
            }
        }
        System.out.println(reviewed == 0 ? "Nothing to review: no draft reports"
                : reviewed + " report(s) reviewed");
    }

    /** looked [<words>] | looked move <claim id…> | looked add <subject> --where <site> --what <words>: the dated ledger of what searches looked for and did not find. */
    private static int looked(LibraryStore store, String[] args) throws Exception {
        if (args.length > 2 && args[2].equals("add")) {
            // a search the person made by hand, on a site the library cannot search, that found nothing
            List<String> subject = new ArrayList<>(), where = new ArrayList<>(), what = new ArrayList<>();
            List<String> into = subject;
            for (int i = 3; i < args.length; i++) {
                if (args[i].equals("--where")) into = where;
                else if (args[i].equals("--what")) into = what;
                else into.add(args[i]);
            }
            String about = String.join(" ", subject).strip(), site = String.join(" ", where).strip(), words = String.join(" ", what).strip();
            if (about.isEmpty() || site.isEmpty() || words.isEmpty()) {
                System.err.println("usage: researchzosho looked add <person or subject> --where <site> --what <the words you searched for>\n"
                        + "  Writes down a search you made yourself that found nothing, for example on FamilySearch or in a register at an archive, with today's date.\n"
                        + "  The library's own searches are then shown it as a place somebody has already looked.");
                return 2;
            }
            String named = Graph.named(store, about);   // the library's own spelling of the name, when it holds it
            if (named != null) about = named;
            for (RecordSources.SearchLink l : RecordSources.links()) if (l.id().equalsIgnoreCase(site)) site = l.name();
            RecordSource known = RecordSources.named(site);
            if (known != null) site = known.name();
            Looked.Entry e = new Looked.Entry(Looked.today(), about, "searched by hand for " + words + ".", List.of(site), "", about);
            if (!Looked.add(store, e)) { System.out.println("This search is written down already."); return 0; }
            System.out.println("Written down: " + Looked.line(e) + "\n\nThe next search for " + about + " is shown this line: somebody looked there on this date and found nothing. "
                    + "It says where you looked, not that the record does not exist, so a later search with another spelling or in a collection added since can still find it.");
            return 0;
        }
        if (args.length > 2 && args[2].equals("move")) {
            if (args.length < 4) { System.err.println("usage: researchzosho looked move <claim id> [<claim id>…]\n  for a claim that says nothing was found: it becomes a dated line in this list, and the claim is retired."); return 2; }
            int moved = 0;
            for (int i = 3; i < args.length; i++) {
                Looked.Entry e = Looked.move(store, args[i]);
                if (e == null) { System.out.println("There is no claim " + args[i] + "."); continue; }
                System.out.println("Moved " + args[i] + ": " + Looked.line(e)); moved++;
            }
            if (moved > 0) System.out.println("\nThe " + (moved == 1 ? "claim is" : moved + " claims are") + " retired, so no answer uses " + (moved == 1 ? "it" : "them") + " as a fact. A later search about the same subject is shown the line as a place somebody has looked.");
            return moved > 0 ? 0 : 1;
        }
        String words = String.join(" ", Arrays.copyOfRange(args, 2, args.length)).strip();
        List<Looked.Entry> lines = words.isEmpty() ? Looked.all(store) : Looked.about(store, words, 200);
        if (lines.isEmpty()) { System.out.println(words.isEmpty() ? "No search has been recorded as looking for something and not finding it." : "No earlier search is recorded as looking for \"" + words + "\" and finding nothing."); return 0; }
        System.out.println("What earlier searches looked for and did not find. Each line is one search on its date: it says where somebody has looked, not what exists. "
                + "A collection that was added later, another spelling of a name, or new access can find what an earlier search did not.\n");
        lines.stream().sorted(Comparator.comparing(Looked.Entry::date).reversed()).forEach(e -> System.out.println("  " + Looked.line(e)));
        return 0;
    }

    private static int inbox(LibraryStore store, String[] args) throws Exception {
        // the same filters as the Inbox page and library_inbox
        var f = new LinkedHashMap<String, String>();
        boolean byReport = false;
        for (int i = 2; i < args.length; i++) {
            switch (args[i]) {
                case "--by-report" -> byReport = true;
                case "--report", "--subject", "--kind", "--tier", "--confidence", "--writer", "--state", "--language", "--grep" -> {
                    if (i + 1 >= args.length) { System.err.println("usage: researchzosho inbox " + args[i] + " <value>"); return 2; }
                    f.put(args[i].equals("--grep") ? "q" : args[i].substring(2), args[++i]);
                }
                default -> { System.err.println("unknown option " + args[i] + "; usage: researchzosho inbox [--report I-…] [--subject slug] [--kind extraction|synthesis|interpretation|speculation] [--tier t] [--confidence low|medium|high] [--writer text] [--state draft|stale] [--language x] [--grep words] [--by-report]"); return 2; }
            }
        }
        var all = new LibraryProtocol(store).inboxList();
        // the reports that wait for the keeper's eye come first: a report is not accepted while one of its checks stands against it
        List<ReportStanding.Waiting> reports = f.isEmpty() ? ReportStanding.waiting(store) : List.of();
        if (!reports.isEmpty()) System.out.println(waitingReports(reports));
        if (all.isEmpty()) { System.out.println(reports.isEmpty() ? "Nothing is waiting for you. New facts appear here after a research run finishes or after you read in your own material." : "No fact is waiting for you."); return 0; }
        var rows = new ArrayList<ObjectNode>();
        for (var o : all) if (LibraryProtocol.inboxMatches(o, f)) rows.add(o);
        if (rows.isEmpty()) { System.out.println("None of the " + all.size() + " facts waiting for you match what you asked for. Leave out the options at the end of the command to see them all."); return 0; }
        System.out.println(rows.size() + (rows.size() == all.size() ? "" : " of the " + all.size()) + (rows.size() == 1 ? " fact is" : " facts are") + " waiting for you to say whether "
                + (rows.size() == 1 ? "it is" : "they are") + " right. The library does not use a fact in its answers as settled until you accept it.\n");
        int w = Math.min(60, rows.stream().mapToInt(o -> o.path("id").asText().length()).max().orElse(10));
        String example = rows.get(0).path("id").asText();
        System.out.printf("  %-" + w + "s %-12s %-18s %-16s %-6s %s%n", "CODE", "STATUS", "HOW IT WAS FOUND", "SOURCE", "SURE?", "THE FACT");
        String lastGroup = null;
        for (var o : rows) {
            if (byReport) {
                String grp = o.path("report").asText("");
                if (!grp.equals(lastGroup)) { System.out.println(grp.isEmpty() ? "\nNot from a research report:" : "\nFrom the report " + grp + (o.hasNonNull("report_title") ? " — " + o.path("report_title").asText() : "") + ":"); lastGroup = grp; }
            }
            StringBuilder tail = new StringBuilder();
            for (var sj : o.path("subjects")) tail.append(" · ").append(sj.asText());
            if (!o.path("language").asText("english").equals("english")) tail.append(" · ").append(o.path("language").asText());
            if (o.path("checked_against").asText("").startsWith("a machine reading")) tail.append(" · read from a picture whose reading nobody has checked");
            System.out.printf("  %-" + w + "s %-12s %-18s %-16s %-6s %s%s%n", o.path("id").asText(),
                    o.path("stale").asBoolean() ? "check again" : o.path("state").asText().equals("draft") ? "new" : o.path("state").asText(),
                    switch (o.path("kind").asText()) { case "extraction" -> "read in one source"; case "synthesis" -> "put together"; case "interpretation" -> "a reading of it"; case "speculation" -> "a forecast"; default -> o.path("kind").asText(); },
                    switch (o.path("tier").asText()) { case "reference" -> "reference"; case "scholarly" -> "scholarly"; case "primary" -> "the thing itself"; case "code" -> "repository code"; case "personal" -> "your own"; case "blog" -> "a blog"; case "forum" -> "a forum"; default -> "a web page"; },
                    o.path("confidence").asText(),
                    Acquisitions.compress(o.path("title").asText(), 60), tail.length() > 0 ? "  (" + tail.substring(3) + ")" : "");
        }
        System.out.println("\nWhat each column means:\n"
                + "  STATUS            new: nobody has looked at it yet. check again: it was accepted, but it has changed or its time to be checked has come.\n"
                + "  HOW IT WAS FOUND  read in one source, or put together from several sources, or a reading of what the sources say, or a forecast.\n"
                + "  SOURCE            the strongest kind of source it rests on.\n"
                + "  SURE?             how sure the run was: high, medium or low.\n\n"
                + "What you can do with a fact. Type its whole code, as the first column shows it:\n"
                + "  researchzosho explain " + example + " --written\n      shows the fact as it was written. The library's web page shows its sources as well.\n"
                + "  researchzosho accept " + example + "\n      says it is right. The library then uses it in its answers.\n"
                + "  researchzosho dispute " + example + " \"why it is wrong\"\n      says it is wrong, and keeps your reason with it.\n"
                + "  researchzosho retire " + example + "\n      stops using it, without saying it is wrong.\n"
                + "  researchzosho accept --report I-0010\n      accepts every fact from one research report at once (the report's code is on its page and in researchzosho jobs).\n\n"
                + "To see only some of the facts, add for example --grep \"a word\", --report and a report's code, --state stale, or --by-report to group them by report.\n"
                + "The library's web page Inbox shows the same list, with a tick box for each fact.");
        return 0;
    }

    /** The reports that wait for the keeper to look at them, said for the person: which, why each waits, and the two commands. */
    static String waitingReports(List<ReportStanding.Waiting> reports) {
        StringBuilder b = new StringBuilder(reports.size() == 1 ? "1 research report is waiting for you to look at it." : reports.size() + " research reports are waiting for you to look at them.")
                .append(" The library filed ").append(reports.size() == 1 ? "it" : "them").append(", and does not count ").append(reports.size() == 1 ? "it" : "them").append(" as accepted until you have looked.\n");
        for (ReportStanding.Waiting w : reports)
            b.append("\n  ").append(w.report().id()).append("\n      ").append(Acquisitions.compress(w.report().title(), 100)).append("\n      Why it waits: ").append(w.hold().why()).append('\n');
        String example = reports.get(0).report().id();
        b.append("\nA write-up that was set aside is kept for you to read in the library's folder catalog/set-aside, in a file named after the report's code. It is not part of the library.\n");
        b.append("\nWhat you can do with a report that waits. Type its whole code:\n")
         .append("  researchzosho explain ").append(example).append(" --written\n      shows the report as it was filed. The library's web page shows it too.\n")
         .append("  researchzosho accept ").append(example).append("\n      says you have looked and the report can stand as it is. Its facts stay in the list for you to decide one by one.\n");
        return b.toString();
    }

    /** What a dispute or a retirement took off the waiting list, said for the person: "" when nothing. */
    static String offTheList(LibraryStore store, List<String> lines) {
        if (lines.isEmpty()) return "";
        return (lines.size() == 1 ? "1 question on the waiting list was" : lines.size() + " questions on the waiting list were") + " written with this fact, so "
                + (lines.size() == 1 ? "it was" : "they were") + " taken off the list and will not be sent." + Fields.hints(store, "taken-off") + "\n";
    }

    /** A report by its whole id, or by its code alone (I-0012); null when the library has none. */
    static Investigation reportByCode(LibraryStore store, String code) throws IOException {
        Investigation whole = store.investigation(code);
        if (whole != null || !code.matches("I-\\d+")) return whole;
        try (var files = Files.list(store.investigationsDir())) {
            for (var p : files.sorted().toList()) {
                String name = p.getFileName().toString();
                if (name.startsWith(code + "-") && name.endsWith(".md")) return store.investigation(name.substring(0, name.length() - 3));
            }
        }
        return null;
    }

    private static int council(LibraryStore store, String[] args) throws Exception {
        if (args.length < 3) { System.err.println("usage: researchzosho " + args[1] + " <id> [why]"); return 2; }
        Council c = new Council(store);
        String id = args[2];
        switch (args[1]) {
            case "accept" -> {
                // one id, several ids, or --all (every draft, in id order); each is printed so nothing passes silently
                List<String> ids = new ArrayList<>();
                if ("--all".equals(id) || "all".equals(id)) {
                    for (Finding d : store.scanFindings().findings()) if (d.state() == Finding.State.draft) ids.add(d.id());
                    if (ids.isEmpty()) { System.out.println("no drafts to accept"); return 0; }
                } else if ("--report".equals(id)) {
                    if (args.length < 4) { System.err.println("usage: researchzosho accept --report <I-…>"); return 2; }
                    for (var o : new LibraryProtocol(store).inboxList()) if (o.path("report").asText("").startsWith(args[3])) ids.add(o.path("id").asText());
                    if (ids.isEmpty()) { System.out.println("no claims of " + args[3] + " are waiting"); return 0; }
                } else {
                    ids.addAll(Arrays.asList(args).subList(2, args.length));
                }
                for (String each : ids) {
                    // a report (I-…) is accepted as it stands: the keeper has looked, and whatever held it back no longer does
                    if (each.matches("I-\\d+(?:-[a-z0-9-]+)?")) {
                        Investigation report = reportByCode(store, each);
                        if (report == null) { System.err.println("The library has no report with the code " + each + ". The command researchzosho inbox lists the reports that wait for you."); return 1; }
                        ReportStanding.Row hold = ReportStanding.held(store, report);
                        ReportStanding.accept(store, report.id(), ReportStanding.PERSON);
                        System.out.println("accepted the report " + report.id() + " as it stands" + (hold == null ? "" : ". It had waited because: " + hold.why()));
                        continue;
                    }
                    Finding f = c.accept(each);
                    System.out.println("accepted " + f.id() + "  [" + f.claimType() + ", round " + f.review().round() + "] " + f.title());
                    for (Profile p : Profiles.known()) { String note = p.onAccept(store, f); if (!note.isBlank()) System.out.println("  " + note); }
                }
                if (ids.size() > 1) System.out.println(ids.size() + " accepted, signed person");
            }
            case "retire" -> {
                List<String> ids = new ArrayList<>();
                if ("--report".equals(id)) {
                    if (args.length < 4) { System.err.println("usage: researchzosho retire --report <I-…>"); return 2; }
                    for (var o : new LibraryProtocol(store).inboxList()) if (o.path("report").asText("").startsWith(args[3])) ids.add(o.path("id").asText());
                    if (ids.isEmpty()) { System.out.println("no claims of " + args[3] + " are waiting"); return 0; }
                } else ids.addAll(args.length > 3 ? Arrays.asList(args).subList(2, args.length) : List.of(id));
                for (String each : ids) {
                    Finding f = c.retire(each);
                    System.out.println("retired " + f.id() + ": no longer used, its record is kept");
                    System.out.print(offTheList(store, c.takenOff()));
                }
            }
            case "dispute" -> {
                if (args.length < 4) { System.err.println("usage: researchzosho dispute <id> <why>"); return 2; }
                Finding f = c.dispute(id, String.join(" ", Arrays.copyOfRange(args, 3, args.length)));
                System.out.println("disputed " + f.id() + ": an open question was added");
                System.out.print(offTheList(store, c.takenOff()));
                // a doubted fact may point at a doubtful source: what else rests on each of its sources, read as the field whose work the
                // claim is reads it (a field that joins only when asked), or as the core reads it
                Profile lens = null;
                for (String field : Fields.ofClaim(store, f)) { Profile p = Fields.enabledNamed(store, field); if (p != null && p.joinsOnlyWhenAsked()) { lens = p; break; } }
                Set<String> shown = new HashSet<>();
                for (Finding.Source src : f.sources()) {
                    // a file of a cloned repository is one source, named by the file, whichever of its lines the claim cites
                    String file = CodeTool.fileOf(src.locator());
                    if (!shown.add(file != null ? file : src.locator())) continue;
                    String what = file != null ? file : src.locator().startsWith("file:") ? src.locator().substring(src.locator().lastIndexOf('/') + 1) : src.locator();
                    String said = Evidence.restingForPerson(what, Evidence.restingOn(store, src.locator(), f.id(), lens), true);
                    if (!said.isEmpty()) System.out.println("\n" + said);
                }
            }
            default -> { return 2; }
        }
        return 0;
    }

    /** What a stop did, in the sentence `research stop` and `jobs <id> --stop` both say: by what the job was doing and its kind. */
    static String stopSaid(String id, JsonNode r) {
        String kind = r.path("kind").asText("");
        if (r.path("state").asText().equals("stopped")) return id + " was waiting to start. It is stopped and will not start.";
        if (kind.equals("crews")) return "Stopping " + id + ", the nightly tasks. They end after the task they are on now, which can take a few minutes. The tasks already done stay done. The command researchzosho jobs shows it as stopped.";
        if (r.path("filed").asBoolean(false)) return "Stopping " + id + ". It had finished its research and begun filing its report before you stopped it, so the report stays in your library. "
                + "What stops is the checking of the report's claims that comes after the filing: it ends with the step it is on now, and the nightly housekeeping checks the rest. The command researchzosho jobs " + id + " shows the report.";
        if (kind.equals("research")) return "Stopping " + id + ". It ends within a few seconds, also when it is waiting for the model, a web page or a search. Nothing from it is filed. The command researchzosho jobs shows it as stopped.";
        return "Stopping " + id + ". It ends within a few seconds, also in the middle of a step: a call to the model is closed and a scorer's work is ended. Nothing from it is written. "
                + "If the service stops first, the job stays stopped and is not started again. The command researchzosho jobs shows it as stopped.";
    }

    /** How long `service stop --stop-jobs` waits for the running jobs to end themselves before the service stops; a test shortens it. */
    static volatile Duration JOBS_SETTLE = Duration.ofSeconds(15);

    /**
     * Before `service stop`: the jobs that are running, said with what becomes of them. Without {@code stopJobs} each resumes where it was
     * at the next start; with it each is asked to stop for good (the stop is kept, so it holds even when the service ends first) and given
     * a few seconds to end before the service stops.
     */
    static void serviceStopJobs(boolean stopJobs) {
        List<String> going = runningJobs();
        if (going.isEmpty()) return;
        if (!stopJobs) {
            System.out.println((going.size() == 1 ? "A job is running: " + going.get(0) + ". It stops with the service and resumes where it was at the next start, unless you stop it (researchzosho jobs "
                    + going.get(0).replaceFirst(" .*", "") + " --stop)." : going.size() + " jobs are running: " + String.join(", ", going) + ". They stop with the service and resume where they were at the next start, unless you stop them (researchzosho jobs <J-…> --stop).")
                    + " researchzosho service stop --stop-jobs stops " + (going.size() == 1 ? "it" : "them") + " for good with the service.");
            return;
        }
        try {
            LibraryStore store = LibraryStore.open();
            Jobs jobs = new Jobs(store, x -> "");
            List<String> ids = new ArrayList<>();
            for (String g : going) { String id = g.replaceFirst(" .*", ""); if (jobs.stopRun(id, System.getProperty("user.name", "person")) != null) ids.add(id); }
            long until = System.currentTimeMillis() + JOBS_SETTLE.toMillis();
            while (System.currentTimeMillis() < until) {
                boolean going2 = false;
                for (String id : ids) { var j = jobs.get(id); if (j != null && "running".equals(j.path("state").asText())) going2 = true; }
                if (!going2) break;
                Thread.sleep(250);
            }
            System.out.println("Stopped for good, with the service: " + String.join(", ", ids) + ". " + (ids.size() == 1 ? "It is" : "They are") + " not started again at the next start.");
        } catch (Exception e) { System.out.println("The running jobs could not be asked to stop (" + e.getMessage() + "); they resume at the next start."); }
    }

    /** The jobs running now in the library the service opens, each as "J-0001 (translate_document, 12 min in)"; empty when none or the library cannot be read. */
    static List<String> runningJobs() {
        List<String> out = new ArrayList<>();
        try {
            LibraryStore store = LibraryStore.open();
            if (!Files.isDirectory(store.root().resolve("catalog"))) return out;
            for (var j : new Jobs(store, x -> "").active()) {
                if (!"running".equals(j.path("state").asText())) continue;
                String started = j.path("started_at").asText("");
                long min = started.isEmpty() ? -1 : Duration.between(Instant.parse(started), Instant.now()).toMinutes();
                out.add(j.path("job_id").asText() + " (" + j.path("kind").asText() + (min >= 0 ? ", " + min + " min in" : "") + ")");
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** The research run going in this machine's library, as "J-0042, 12 min in"; null when none is going or there is no library. */
    static String runningResearch() {
        try {
            LibraryStore store = LibraryStore.open();   // the setting, else the default folder, as the service finds it
            if (!Files.isDirectory(store.root().resolve("catalog"))) return null;
            for (var j : new Jobs(store, x -> "").active()) {
                if (!"running".equals(j.path("state").asText()) || !"research".equals(j.path("kind").asText())) continue;
                String started = j.path("started_at").asText("");
                long min = started.isEmpty() ? -1 : Duration.between(Instant.parse(started), Instant.now()).toMinutes();
                return j.path("job_id").asText() + (min >= 0 ? ", " + min + " min in" : "");
            }
        } catch (Exception ignored) { }
        return null;
    }

    /** What the library holds back, as the person asked to see it ({@code researchzosho reports --held}): each report with what its run let in, newest first. */
    static void heldList(LibraryStore store, PrintStream out) throws IOException {
        Chrome c = Chrome.now();
        List<HeldBack.Held> held = HeldBack.reports(store);
        if (held.isEmpty()) { out.println(c.t("Nothing is held back: no research run let in what the library leaves out by default.")); return; }
        out.println(c.t("Held back: what these runs filed is not handed to a later run, the chat, another program, the nightly work, an export or a shared view; a run that lets in the same is given it. Each opens by its id:"));
        for (HeldBack.Held h : held) {
            Investigation inv = store.investigation(h.id());
            if (inv == null) continue;
            out.println("- " + EarlierRuns.dateOf(inv.recordedAt()) + " · " + h.id() + " · " + Acquisitions.compress(inv.title(), 100) + " · " + HeldBack.words(h.letIn(), c));
        }
        out.println("researchzosho get <id> opens one.");
    }
}
