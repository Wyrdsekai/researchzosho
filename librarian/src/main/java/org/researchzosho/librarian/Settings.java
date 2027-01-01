package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Config;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.drive.PageGuard;
import org.researchzosho.tools.CustomSearchTool;
import org.researchzosho.tools.ExaSearchTool;
import org.researchzosho.tools.PubMed;
import org.researchzosho.tools.SemanticScholarTool;
import org.researchzosho.tools.TavilySearchTool;
import org.researchzosho.tools.WebSearchTool;
import org.researchzosho.tools.Firecrawl;

import java.io.IOException;
import java.util.regex.Pattern;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The settings a library has, as one list the command line, the web page and the chat all read from (0.5.5): each with its kind, what it is
 * for and an example. A secret is never shown back, only whether it is set and how it ends. Every setting lives in the library's config
 * file ({@link Config}); the service reads the file live, so a change takes effect without a restart, except where a note says otherwise.
 * With several accounts on, the whole service's settings live in the service's store instead ({@link ServiceChoices}, 0.8.11).
 */
public final class Settings {
    private Settings() { }

    public enum Kind { text, secret, address, number, choice }

    /** One setting: its key, its kind, what it does in a sentence, an example value, and for a choice the values allowed. */
    public record Setting(String key, Kind kind, String what, String example, List<String> choices) {
        Setting(String key, Kind kind, String what, String example) { this(key, kind, what, example, List.of()); }
        /** The key without the common prefix, lower-case: {@code brave_key}. */
        public String shortName() { return key.replaceFirst("^RESEARCHZOSHO_", "").toLowerCase(Locale.ROOT); }
    }

    static final List<Setting> KNOWN = List.of(
            // the model
            new Setting("RESEARCHZOSHO_DRIVE", Kind.address, "The model server's address (OpenAI-style), or bedrock:<region> for Amazon Bedrock. Research runs and the chat use it.", "http://localhost:8080"),
            new Setting("RESEARCHZOSHO_MODEL", Kind.text, "The model's name on that server, when the server holds more than one.", "qwen3.8-27b"),
            new Setting("RESEARCHZOSHO_API_KEY", Kind.secret, "The key the model server wants, when it wants one (Anthropic, OpenRouter, OpenAI…).", ""),
            new Setting("RESEARCHZOSHO_ANTHROPIC_EFFORT", Kind.choice, "With drive = https://api.anthropic.com: how hard Claude thinks on each call. Unset: the model's own default.", "", List.of("low", "medium", "high", "xhigh", "max")),
            new Setting("RESEARCHZOSHO_OPENAI_EFFORT", Kind.choice, "With drive = https://api.openai.com: how hard the model reasons on each call (each model takes some of these). Unset: the model's own default.", "", List.of("none", "minimal", "low", "medium", "high", "xhigh", "max")),
            // best judgement
            new Setting("RESEARCHZOSHO_AUTO", Kind.choice, "Whether the library chooses the model itself for a run that names none, once two models are saved (researchzosho models auto says what it would pick and why). Unset: on.", "", List.of("on", "off")),
            new Setting("RESEARCHZOSHO_AUTO_WAIT_MINUTES", Kind.number, "When somebody is waiting (a quick ask, a chat turn), the minutes best judgement may let a run take; a slower model is passed over. Unset: 5.", "5"),
            new Setting("RESEARCHZOSHO_AUTO_MAX_DOLLARS", Kind.number, "The most best judgement may let one run be estimated to cost, in dollars. Unset: no limit.", "2"),
            new Setting("RESEARCHZOSHO_AUTO_LOCAL_ONLY", Kind.choice, "Keep every run best judgement chooses on a local model, never a hosted one. Unset: off.", "", List.of("on", "off")),
            new Setting("RESEARCHZOSHO_LANGUAGE", Kind.text, "The language every report is written in, whatever language the question is asked in: English, Japanese, German… Unset: a report is written in its question's language. Each person can read reports in their own language besides (researchzosho settings read-in).", "Japanese"),
            new Setting(ReportOptions.LENGTH_SETTING, Kind.text, "How long a report is unless its run asks otherwise: short (about 400 words), medium (about 1,200), long (about 3,000), or a number of words. Unset: as long as the question needs.", "medium"),
            new Setting(ReportOptions.CITATIONS_SETTING, Kind.choice, "How the sources at the end of a report are written unless its run asks otherwise. The numbers in the text stay, so every cited sentence can still be checked. Unset: numbered.", "", List.of("numbered", "apa", "mla", "chicago", "ieee")),
            new Setting(Translation.NOTES_SETTING, Kind.choice, "Where a checked translation writes the passages its checks still doubt after their revision: off, the translated document holds the translation alone and the note beside it lists them; end, each is numbered in brackets in the document and listed at its end as well. A translation that asks for one or the other has it. Unset: off.", "", List.of(Translation.NOTES_OFF, Translation.NOTES_END)),
            new Setting("RESEARCHZOSHO_JUDGE_DRIVE", Kind.address, "A second model server for the checks (the judge); the main one when unset.", "http://localhost:8081"),
            new Setting("RESEARCHZOSHO_JUDGE_MODEL", Kind.text, "The judge model's name on that server.", ""),
            new Setting(ContentJudge.PAGE_DRIVE, Kind.address, "A model server of its own for the page check: the yes-or-no questions the library asks about every page before the model reads it. Both this and page_check_model must be set; unset, the research model answers them. If it is away, a run waits for it as it waits for its own model, and a page it could not check is left out; a page is never checked on the research model instead.", "http://localhost:8081"),
            new Setting(ContentJudge.PAGE_MODEL, Kind.text, "The model's name on the page check's own server.", ""),
            new Setting(PageGuard.DRIVE, Kind.address, "A guard model's server (Qwen3Guard-Gen) that screens every page first: when it says the page is safe, the page check does not ask its questions about pornography or gore and about step-by-step instructions for weapons, explosives, drugs or exploits, and any other answer, or none, asks them as before. Unset, the library uses a guard it finds by itself (the one model install puts beside the model); off turns the guard off; an address needs page_guard_model too.", "http://localhost:8082"),
            new Setting(PageGuard.MODEL, Kind.text, "The guard model's name on that server.", ""),
            new Setting("RESEARCHZOSHO_EMBED", Kind.address, "The embeddings server, for search by meaning, or bedrock:<region> for Amazon Bedrock; off when unset.", "http://localhost:30001"),
            new Setting(BedrockGate.ENDPOINT, Kind.address, "Under an account service whose model is Amazon Bedrock: where the service's signed calls to Bedrock go in place of AWS's own address, such as a VPC endpoint or a FIPS endpoint. The service's own setting: a library is never given it. Unset: AWS's own address for the region.", "https://bedrock.vpce.example"),
            new Setting(ModelServer.MODEL_IDLE, Kind.number, "Minutes the model of this machine's own model server stays loaded with nothing asking it; 10 unless set, 0 for always. Work that runs keeps it loaded.", "10"),
            new Setting(ModelServer.MODEL_NETWORK, Kind.choice, "Whether the model server that researchzosho model install sets up on this machine may reach the network (Linux, where it runs in Docker). closed: it is set up with no way out, so nothing a model file or the model server does can send anything off this machine; the library and the chat reach it all the same. open: it is set up as before version 0.8.1, able to reach the network, for a machine whose model server has to. A change takes effect when researchzosho model install is given again. Unset: closed.", "", List.of("closed", "open")),
            new Setting(ModelsAwake.EMBED_IDLE, Kind.number, "Minutes the embeddings model, LaBSE and the embeddings server's container stay loaded with nothing asking them; 5 unless set, 0 for always.", "5"),
            // the heavy helpers: where they run (0.7.4)
            new Setting(Helpers.LOCAL, Kind.choice, "Whether this machine runs the heavy helpers itself: MetricX-24 and LaBSE (the scores of a checked translation), the likeness helper, speech-to-text and the embeddings server. off, for a laptop or a small machine: none of them is installed or started here; one an address names runs there, and one no address names is left out, which the work says. Unset: on.", "", List.of("on", "off")),
            new Setting(Helpers.HELPERS, Kind.address, "A machine that serves the heavy helpers (researchzosho helpers install on it): each helper it serves is used from there, unless the helper's own setting names another address. Unset: the machine that serves the main model is asked, and its helpers are used when it serves them; off: no machine is asked.", "http://homebox:" + Helpers.PORT),
            new Setting(Helpers.CPU_FALLBACK_NAME, Kind.choice, "On a machine that serves the heavy helpers: whether MetricX-24 may move to the processor when its card has no room. off (helpers install --no-cpu-fallback): never; it waits for room on its card and is tried again when a library asks, at most every three minutes, and the work goes on without it meanwhile. Unset: on.", "", List.of("on", "off")),
            new Setting(Helpers.GPU_NAME, Kind.text, "On a machine that serves the heavy helpers: the card they run on (its index or UUID, as nvidia-smi lists it), or cpu; set by helpers install --gpu or --cpu. Unset: the card of the model server beside them, else the only card.", "2"),
            new Setting(Helpers.SECRET_NAME, Kind.secret, "The secret that machine serves with; it goes with every call to it.", ""),
            new Setting(Helpers.Helper.METRICX.setting, Kind.address, "MetricX-24, the second score of a checked translation: an address (a helpers machine's /metricx, or researchzosho translate scorers serve), or off. Unset: the helpers machine, else this machine.", "http://homebox:" + Helpers.PORT + "/metricx"),
            new Setting(Helpers.Helper.LABSE.setting, Kind.address, "LaBSE, the first score of a checked translation: an address, or off. Unset: the helpers machine, else a container on this machine.", "http://homebox:" + Helpers.PORT + "/labse"),
            new Setting(Helpers.Helper.LIKENESS.setting, Kind.address, "The likeness helper, which measures how alike two pictures and two faces are: an address, or off. Unset: the helpers machine, else this machine.", "http://homebox:" + Helpers.PORT + "/likeness"),
            new Setting(Uploads.TRANSLATE_SETTING, Kind.number, "The largest file the Translate form takes from a browser, in megabytes (a comic's volume is often several hundred). The file is written to the disk as it arrives. Unset: 512.", "512"),
            new Setting(ComicHelper.SETTING, Kind.choice, "The comic helper, which reads the pages of a comic (manga, a comic book, a graphic novel) and sets a translation into the balloons, on this machine's processor, or on the machine that serves the heavy helpers (helpers) when it serves it: off leaves it out, and a comic is then not translated. On this machine it is set up on your yes the first time a comic is translated, or by researchzosho translate comics install; on a helpers machine by researchzosho helpers install. Unset: on.", "", List.of("on", "off")),
            new Setting(CodeZaiku.SETTING, Kind.text, "CodeZaiku on this computer, for codebase architectural maps, impact checks, deep analysis and rebuild specifications: auto (or unset) finds codezaiku when installed; a path names its launcher; off turns the integration off.", "auto"),
            new Setting(CodeZaiku.MAX_USD_SETTING, Kind.text, "Default per-run USD spend cap for LLM-backed CodeZaiku analyses and rebuild specifications: 5 ($5.00) unless set; a positive dollar amount (for example 2.50 or 10) overrides it, or off leaves runs uncapped unless max_usd is given on the call. Always shown clearly before any paid run starts.", "5"),
            new Setting(CodeZaiku.OPTIMIZE_SETTING, Kind.choice, "Default routing profile for CodeZaiku codebase analyses and rebuild specifications when not passed on the call: local-only ($0 on local models), hybrid (local extraction, hosted synthesis), cost, balanced, speed, or quality. Unset: CodeZaiku's own default.", "", List.of("local-only", "hybrid", "cost", "balanced", "speed", "quality")),
            new Setting("RESEARCHZOSHO_VISION_DRIVE", Kind.address, "A model server that reads pictures; the main one when unset.", ""),
            new Setting("RESEARCHZOSHO_VISION_MODEL", Kind.text, "The picture-reading model's name.", ""),
            new Setting("RESEARCHZOSHO_PICTURES", Kind.choice, "Pictures in research runs: the workers' image_search and image_judge, and the picture step after them for the people, organisations and places the findings name. off leaves them out of every run. Unset: on.", "", List.of("on", "off")),
            new Setting("RESEARCHZOSHO_DESCRIBE_PICTURES", Kind.choice, "Whether the model that sees describes the pictures of a document you add, the first twenty of each, once; off keeps them with their alt text only. Unset: on.", "", List.of("on", "off")),
            // web search
            new Setting("RESEARCHZOSHO_SERPER_KEY", Kind.secret, "A Serper key (serper.dev): Google's own results, used first for web search when set. Paid per search after the free credits, about a tenth of a cent each, and a research run makes tens of searches; the key is sent only to Serper. researchzosho search status shows the month's tally.", ""),
            new Setting("RESEARCHZOSHO_SERPAPI_KEY", Kind.secret, "A SerpApi key (serpapi.com): Google's own results, used first when set and no Serper key is. Paid per search after the free hundred a month, about one and a half cents each; the key is sent only to SerpApi.", ""),
            new Setting(WebSearchTool.SERPER_LIMIT, Kind.number, "The most searches the library makes through Serper in a calendar month; at the limit the web search goes on to the next way of searching until the month turns, and says so once. No limit unless set.", "2500"),
            new Setting(WebSearchTool.SERPAPI_LIMIT, Kind.number, "The most searches the library makes through SerpApi in a calendar month; at the limit the web search goes on to the next way of searching until the month turns, and says so once. No limit unless set.", "250"),
            new Setting("RESEARCHZOSHO_FIRECRAWL_KEY", Kind.secret, "A Firecrawl key (firecrawl.dev): a page a plain fetch cannot read, built by scripts or behind a bot wall or a 403, is read through Firecrawl's browser instead. Paid per page after the free credits, about a tenth of a cent each, at most twenty pages a run; the key is sent only to Firecrawl.", ""),
            new Setting(Firecrawl.LIMIT, Kind.number, "The most pages the library reads through Firecrawl in a calendar month; at the limit a page a plain fetch cannot read is looked for in the archives instead until the month turns, and the fetch says so. No limit unless set.", "1000"),
            new Setting("RESEARCHZOSHO_RENTCAST_KEY", Kind.secret, "A RentCast key (rentcast.io): homes for sale and for rent across the United States, read by the home search when set, one call per kind of listing per search. The first fifty calls a month are free, then each is paid; the key is sent only to RentCast. researchzosho search status shows the month's count.", ""),
            new Setting(HomeJapanRecords.KEY, Kind.secret, "A key for MLIT's 不動産情報ライブラリ (free; apply on reinfolib.mlit.go.jp, about five working days): a home search in Japan reads the prices paid nearby (不動産取引価格情報), the nearest 地価公示 point and the flood, sediment and danger areas for each card. The key is sent only to the ministry's host, in a header; researchzosho search status counts the calls. Without it the search reads the listings alone.", ""),
            new Setting("RESEARCHZOSHO_CENSUS_KEY", Kind.secret, "A Census Bureau API key (free, from api.census.gov/data/key_signup.html): a home's card gives its Census tract's figures when set, the median household income and age, the owners' and renters' shares, the median home value and rent, from the American Community Survey. One call per tract, kept a year.", ""),
            new Setting("RESEARCHZOSHO_BRAVE_KEY", Kind.secret, "A Brave Search API key (brave.com/search/api); used for web search before SearXNG, after a Google key when one is set.", ""),
            new Setting(Candidates.KEY, Kind.secret, "A YouTube Data API key (in the Google Cloud console: make a project, enable the YouTube Data API v3 under APIs and services, make an API key under Credentials). The candidate search for a video you remember asks YouTube for videos in date order with it, which YouTube's own search never gives. Free: 10,000 units a day, a search page costs 100, so about ninety pages a day; the key is sent only to Google.", ""),
            new Setting(Candidates.PAGES, Kind.number, "The most Data API search pages one candidate search makes, 100 units each of the day's 10,000. Unset: 20.", "20"),
            new Setting(WebSearchTool.BRAVE_LIMIT, Kind.number, "The most searches the library makes through Brave in a calendar month, for a paid plan; at the limit the web search goes on to SearXNG or the fallback until the month turns, and says so once. No limit unless set.", "1000"),
            new Setting("RESEARCHZOSHO_SEARXNG", Kind.address, "A SearXNG address; the fallback behind Brave, or the web search when there is no key.", "http://localhost:8888"),
            new Setting(Avoided.SETTING, Kind.text, "The places your library's content is kept away from, as country codes with commas between them. A hosted model reached through OpenRouter is never served by a provider based or running in one of these places, and the search engines based there are left out of the SearXNG settings this program writes. Unset: CN, HK, MO, CU, IR, KP, RU, VE (China with Hong Kong and Macau, Cuba, Iran, North Korea, Russia, Venezuela): the countries of concern of the United States Department of Justice's data security rule (28 CFR 202.601, in effect since 2025-04-08). none: no limit.", "CN, HK, MO, CU, IR, KP, RU, VE"),
            new Setting(LogWords.SETTING, Kind.choice, "Whether the logs keep a person's words: a question's first words, a report's title, the address of a page a run read. keep: the circulation log, the research log and the program's log keep them. none: they keep the run's or the report's number and who asked, nothing of what was asked; the library's own records (its runs, reports and catalogue) are not touched. Unset: keep for a library of its own, but none in the program's log while the library is encrypted; none for the libraries under an account service, where it is set for all of them.", "none", List.of("keep", "none")),
            new Setting(Avoided.BY_OWNER, Kind.choice, "Whether a provider owned by a company based in a place your library avoids is left out too, whatever place it states for itself (a Singapore-registered arm of a company based in mainland China, for one). The owners come from a dated table that ships with the program, each row with its public source. on unless set; off lets those providers serve your library's hosted models.", "on", List.of("on", "off")),
            new Setting("RESEARCHZOSHO_FALLBACK_SEARCH", Kind.choice, "The built-in fallback search (Wikipedia and papers) when nothing else answers.", "on", List.of("on", "off")),
            // the search places of 0.7.0
            new Setting(PubMed.KEY, Kind.secret, "An NCBI API key (free, from the API Key Management part of your NCBI account's settings page): PubMed and PubMed Central answer the pubmed place ten times a second instead of three. The place works without it; the key is sent only to NCBI.", ""),
            new Setting(SemanticScholarTool.KEY, Kind.secret, "A Semantic Scholar API key (free; asked for with the form on semanticscholar.org/product/api and sent by email): the semantic-scholar place gets one call a second of its own instead of the shared allowance of every program without a key, which is busy at times. The key is sent only to Semantic Scholar.", ""),
            new Setting(ExaSearchTool.KEY, Kind.secret, "An Exa key (dashboard.exa.ai): the exa place, the web searched by meaning, each page with the passages that match. Paid from the account's credits, $7 per 1,000 searches of up to ten results and $1 per 1,000 results past ten, as read on 2026-11-27; the key is sent only to Exa.", ""),
            new Setting(ExaSearchTool.LIMIT, Kind.number, "The most searches the library makes through Exa in a calendar month; at the limit Exa is left off until the month turns. Unset: 714, under $5 a month when each search asks for ten results (its price as read on 2026-11-27); a career search's searches ask for 25 and cost $0.022 each. 0 turns it off.", "714"),
            new Setting(TavilySearchTool.KEY, Kind.secret, "A Tavily key (app.tavily.com): the tavily place, the web with the passages of each page that answer the query. 1,000 searches a month are free, then each is paid; the key is sent only to Tavily.", ""),
            new Setting(TavilySearchTool.LIMIT, Kind.number, "The most searches the library makes through Tavily in a calendar month; at the limit Tavily is left off until the month turns. Unset: 1,000, the free allowance as read on 2026-11-04. 0 turns it off.", "1000"),
            new Setting(WebSearchTool.WEB_FIRST, Kind.choice, "Exa or Tavily first in every web search, before the Google keys, Brave and SearXNG, while its key is set and its month's limit allows. Unset or off: they answer only when a run picks them as places of their own, and the web search stays as it is.", "off", List.of("off", "exa", "tavily")),
            new Setting(CustomSearchTool.URL, Kind.address, "A search service of your own, as a place a run can pick: its address with {q} where the words go, or an address that takes q=. It is asked as it is, even on your own network; the pages its hits name are checked like any page.", "http://localhost:7700/search?q={q}"),
            new Setting(CustomSearchTool.NAME, Kind.text, "The name of that place on the brain's table, one word (custom unless set).", "intranet"),
            new Setting(CustomSearchTool.KEY, Kind.secret, "The key that search service wants, sent as Authorization: Bearer, or in the header named in custom_search_header; sent only to that address.", ""),
            new Setting(CustomSearchTool.HEADER, Kind.text, "The header the key goes in when that service does not take Authorization: Bearer.", "X-API-Key"),
            new Setting(CustomSearchTool.LIMIT, Kind.number, "The most searches the library makes through that service in a calendar month; no limit unless set.", "500"),
            // the archives and the old sources
            new Setting("RESEARCHZOSHO_TROVE_KEY", Kind.secret, "A Trove API key, for Australian newspapers in old_newspapers.", ""),
            new Setting("RESEARCHZOSHO_DIGITALNZ_KEY", Kind.secret, "A DigitalNZ key, for a higher rate on Papers Past (works without one).", ""),
            new Setting("RESEARCHZOSHO_EUROPEANA_KEY", Kind.secret, "A Europeana key, for heritage items in archive_search.", ""),
            new Setting("RESEARCHZOSHO_DPLA_KEY", Kind.secret, "A DPLA key, for heritage items in archive_search.", ""),
            // podcasts and transcription
            new Setting("RESEARCHZOSHO_CAREER_COMPANIES", Kind.number, "How many companies a career search looks at: the ones you named and kept first, then the library's proposals (60 unless set).", "60"),
            new Setting("RESEARCHZOSHO_CAREER_READINGS", Kind.number, "How many of the openings that pass the model reads in one career search, the nearest to what you want first, about a minute each (40 unless set).", "40"),
            new Setting("RESEARCHZOSHO_CAREER_CARDS", Kind.number, "How many company cards a career search files, and a night when the watch is on: each a research run of about eight minutes on the library's model, three questions, for a company whose openings pass and has no card from the last month (3 unless set; 0 turns them off).", "3"),
            new Setting("RESEARCHZOSHO_CAREER_BOARDS", Kind.text, "Portfolio job boards the career search reads for your place besides the ones it knows, each as a name and the board's address: Pillar VC=https://jobs.pillar.vc, …", "Pillar VC=https://jobs.pillar.vc"),
            new Setting(CareerFind.EXA_KEY, Kind.number, "How many searches through Exa one career search may make, when an Exa key is set: each a search by meaning for 25 postings of one of the titles the search looks for, on the hiring systems' own job pages, published in the last 30 days, in your place, and for a person who takes on site or remote one search on site and one remote for each title; only the title and the place are sent (4 unless set; $0.022 a search at Exa's price as read on 2026-11-27, so four cost under nine cents; 0 turns them off). The nightly watch makes none; each counts against exa_monthly_limit.", "3"),
            new Setting("RESEARCHZOSHO_CAREER_WATCH_READINGS", Kind.number, "How many new openings the model reads each night for a person who has the career watch on (10 unless set).", "10"),
            new Setting("RESEARCHZOSHO_USAJOBS_KEY", Kind.secret, "A USAJobs API key (developer.usajobs.gov, free): federal openings in the career search.", ""),
            new Setting("RESEARCHZOSHO_USAJOBS_EMAIL", Kind.text, "The email address the USAJobs key was issued to; USAJobs asks for it with every request.", ""),
            new Setting("RESEARCHZOSHO_PODCASTINDEX_KEY", Kind.secret, "A Podcast Index API key (api.podcastindex.org/signup, free): the open podcast directory and search by person.", ""),
            new Setting("RESEARCHZOSHO_PODCASTINDEX_SECRET", Kind.secret, "The secret that came with the Podcast Index key; both are needed.", ""),
            new Setting("RESEARCHZOSHO_PODCASTINDEX_LOCAL", Kind.choice, "Keep the Podcast Index's weekly file on this machine (researchzosho podcast index download fetches it; on: the housekeeping fetches each new week's).", "off", List.of("on", "off")),
            new Setting("RESEARCHZOSHO_YAHOO_JP_CLIENT_ID", Kind.secret, "A Yahoo! JAPAN Client ID (developer.yahoo.co.jp, free): what Yahoo!ショッピング lists, with prices, for a shopping question in Japan.", ""),
            new Setting("RESEARCHZOSHO_RAKUTEN_APP_ID", Kind.secret, "A Rakuten Web Service application ID (webservice.rakuten.co.jp, free): what 楽天市場 lists, with prices; needs the access key too.", ""),
            new Setting("RESEARCHZOSHO_RAKUTEN_ACCESS_KEY", Kind.secret, "The access key that comes with the Rakuten application ID.", ""),
            new Setting("RESEARCHZOSHO_ICECAT_USER", Kind.text, "An Open Icecat account name (icecat.biz, free): a product's datasheet by brand and model, or by barcode.", ""),
            new Setting("RESEARCHZOSHO_REDDIT_CLIENT_ID", Kind.secret, "A Reddit app of your own (type script; Reddit approves new ones by ticket, and closes its public API in March 2027): what owners wrote about a product, through Reddit itself; without it the threads are read from the archive. Needs the secret too.", ""),
            new Setting("RESEARCHZOSHO_REDDIT_CLIENT_SECRET", Kind.secret, "The secret of that Reddit app.", ""),
            new Setting("RESEARCHZOSHO_REDDIT_ARCHIVE", Kind.choice, "Reddit threads read through the Arctic Shift archive, a copy of Reddit minutes to hours behind, kept by one person with no promise of uptime (on, the default). off: Reddit is pointed at and never read. Reddit's own feeds close on 2026-11-13 and its public API in March 2027.", "", List.of("on", "off")),
            new Setting("RESEARCHZOSHO_COMPANIES_HOUSE_KEY", Kind.secret, "A Companies House API key (developer.company-information.service.gov.uk, free): the UK company register read through its API for the career search; without it the register's own search page is read, twenty companies a page.", ""),
            new Setting("RESEARCHZOSHO_GBIZINFO_TOKEN", Kind.secret, "A gBizINFO API token (info.gbiz.go.jp, the API registration page, free): Japan's company information read for the career search; without it Japan has no register reader.", ""),
            new Setting("RESEARCHZOSHO_STACKEXCHANGE_KEY", Kind.secret, "A Stack Apps key (stackapps.com/apps/oauth/register, free): raises the Stack Exchange API's allowance from 300 calls a day to 10,000, for the forum_search tool and researchzosho forums on The Workplace, Software Engineering, Stack Overflow and the other sites. Without it the 300 are enough for a few dives a day.", ""),
            new Setting("RESEARCHZOSHO_EBAY_CLIENT_ID", Kind.secret, "An eBay developer keyset's client id (developer.ebay.com, free; production access by a short application): eBay listings and auctions in product_search kind=marketplaces.", ""),
            new Setting("RESEARCHZOSHO_EBAY_CLIENT_SECRET", Kind.secret, "The client secret of that keyset; both are needed.", ""),
            new Setting("RESEARCHZOSHO_ETSY_KEY", Kind.secret, "An Etsy app keystring (etsy.com/developers, a personal app): Etsy listings, the handmade and vintage tail.", ""),
            new Setting("RESEARCHZOSHO_CINII_APPID", Kind.secret, "A CiNii appid (NII's developer registration, free): CiNii Books in book_search for Japanese books by 件名 (subject heading), author and words, each with how many Japanese libraries hold it.", ""),
            new Setting("RESEARCHZOSHO_RECALLS", Kind.choice, "The recall watch: the housekeeping fetches the open product-safety feeds (US CPSC and FDA, EU Safety Gate, UK OPSS, the OECD portal) and matches them against what you own; a notice that may concern something you own waits in the inbox. on by default.", "on", List.of("on", "off")),
            new Setting("RESEARCHZOSHO_MARKET", Kind.text, "The country you buy in, as two letters (JP, US, GB, DE…): the shops, the currency, the recall notices and the reviewers a shopping run uses. Set at setup from this machine's country; the chat can switch it for one conversation.", "JP"),
            new Setting("RESEARCHZOSHO_CALIBRE", Kind.text, "Your Calibre library: its folder, or its metadata.db. Read only, never changed. What you rated there says what you like, and a book already on the shelf is not recommended again; the my_shelf tool and `researchzosho myshelf` read it.", "~/Calibre Library"),
            new Setting("RESEARCHZOSHO_DNA_MINUTES", Kind.number, "Minutes a night the housekeeping spends reading the books on your shelf for their DNA (the model labels about one book a minute; the books you went for come first; 20 unless set, 0 turns it off).", "20"),
            new Setting("RESEARCHZOSHO_DNA_SHARE", Kind.choice, "Contribute your books' DNA to the shared pool: on writes a pack of the labelled documents (the books' layers, nothing of you) to ~/.researchzosho/dna/outbox once a week for you to send. off unless set.", "off", List.of("on", "off")),
            new Setting("RESEARCHZOSHO_DNA_CONTRIBUTOR", Kind.text, "The name a contributed pack carries; anonymous when unset.", "a reader"),
            new Setting("RESEARCHZOSHO_WHISPER", Kind.address, "A transcription server (an OpenAI-style /v1/audio/transcriptions, such as speaches or faster-whisper-server); the local container when unset.", "http://gpu-box:18890"),
            new Setting("RESEARCHZOSHO_WHISPER_MODEL", Kind.text, "The transcription model on that server.", "Systran/faster-whisper-small"),
            new Setting("RESEARCHZOSHO_TRANSCRIBE_EPISODES", Kind.number, "How many podcast episodes one research run may transcribe (2 unless set).", "2"),
            new Setting("RESEARCHZOSHO_TRANSCRIBE_MINUTES", Kind.number, "How many minutes of audio one research run may transcribe (120 unless set).", "120"),
            new Setting("RESEARCHZOSHO_TRANSCRIBE_FOLLOWED_MINUTES", Kind.number, "Minutes of audio the housekeeping may transcribe per night for the podcasts you follow (0 = no cap).", "0"),
            // runs and the service
            new Setting("RESEARCHZOSHO_JOB_DRIVES", Kind.address, "The model servers the research runs use when there are several, comma-separated (OpenAI-style addresses, or bedrock:<region> for Amazon Bedrock); the drive alone when unset. Each carries one run per three of its slots, and a server with more slots takes more of the runs. How many runs go at once follows at the next restart; where a run starts follows at once.", "http://127.0.0.1:8080,http://192.168.1.20:8080"),
            new Setting("RESEARCHZOSHO_JOB_WORKERS", Kind.number, "How many research runs the service runs at once. Unset: one run per three of each model server's slots, added up over job.drives (a llama.cpp server says how many; Ollama is taken as one, vLLM as eight). Takes effect at the next restart.", "1"),
            new Setting("RESEARCHZOSHO_RESEARCH_WORKERS", Kind.number, "How many readers one research run uses at once. Unset: three, or the model server's slots when fewer. A running run follows at its next turn.", "3"),
            new Setting(Researcher.OPEN_READERS, Kind.number, "On a model server of your own that says how many calls it answers at once (llama.cpp), how many of a research run's readers are open at once; an open reader works to its end, and the next opens when one ends. Unset: one fewer than the server's calls, so each open reader keeps its place on the server and its conversation is not read again from the start, and never fewer than research.workers, so as many turns go at once as before; on a server whose calls are no more than research.workers, that many readers are open at once. The run's other questions to that server (the page check, a picture, a tool's own question) then go one at a time. 8 or more: every reader open at once and those questions as they come, the order before this setting. A hosted model, or a server that does not say, always works as before.", "3"),
            new Setting(CiteCheck.AT_ONCE, Kind.number, "How many cited sentences the check at the end of a research run reads at once (at most 32). Unset: 8 when the model that checks them is a hosted one (OpenRouter, Anthropic, OpenAI, Bedrock and the like), 1 on a model of your own, which gains nothing from more. The report comes out the same either way, unless a spending cap is reached during the check.", "8"),
            new Setting(QuickAnswer.SECONDS, Kind.number, "The most seconds a quick answer (researchzosho quick, library_quick) takes: at that time it answers with the statements it has checked. Unset: 50 on a hosted model (OpenRouter, Anthropic, OpenAI, Bedrock and the like), 90 on a model of your own, which reads and writes slower. One answer can be given its own time: researchzosho quick --seconds 120, or seconds in library_quick.", "90"),
            new Setting(QuickAnswer.SLOTS, Kind.number, "How many model calls a quick answer or a draft check makes at once. Unset: as many as a research run's readers.", "2"),
            new Setting(Verify.SECONDS, Kind.number, "The most seconds a draft check (researchzosho verify, library_verify) takes: at that time it answers with the statements it has checked. Unset: 50 on a hosted model (OpenRouter, Anthropic, OpenAI, Bedrock and the like), 90 on a model of your own, which reads and writes slower. One check can be given its own time: researchzosho verify --seconds 120, or seconds in library_verify.", "90"),
            new Setting(Researcher.CLEAR_TO, Kind.number, "How far a research run's reader clears its oldest pages, in percent of the model's window, once its conversation fills 55 % of the window. The steps after a clearing only add to the end of the conversation, which the model server keeps and does not read again. 40 unless set; 55 clears just enough on every step, as before; 10 to 55.", "40"),
            new Setting(Researcher.PARTS_SETTING, Kind.choice, "Whether a research run whose workers found more than its model can read at once writes its report in parts: each part from some of the workers' reports, read whole, and a last step that writes the answer from the parts. off writes the report in one step from the reports cut to fit, which is quicker and leaves more of what was found unread. Unset: on.", "", List.of("on", "off")),
            new Setting(Researcher.EARLIER_SETTING, Kind.choice, "Whether a research run on a question this library researched before writes its report from the workers' reports of the last two earlier runs on it as well as its own, where they can all be read whole: in one step when they fit, else in parts. The earlier reports are the first left out when the run's time is short. off writes the report from the run's own research alone. Unset: on.", "", List.of("on", "off")),
            new Setting("RESEARCHZOSHO_WRITEUP_FETCHES", Kind.number, "How many new pages the write-up of a research run may fetch to verify something doubtful; after that it writes from the evidence the readers gathered. A page a reader already read is not counted. 6 unless set; 0 for none.", "6"),
            new Setting("RESEARCHZOSHO_STALL_MINUTES", Kind.number, "After how many minutes without progress a run is marked as stalled (15 unless set).", "15"),
            new Setting("RESEARCHZOSHO_SUBMIT_CHECK_SECONDS", Kind.number, "How long a program's submit waits for the model's reading of a question before filing anyway (45 unless set).", "45"),
            new Setting("RESEARCHZOSHO_UPDATE", Kind.choice, "Updates. auto: a new release is installed by itself beside the one that runs, within a day of coming out, and runs from the next start (a service restarts onto it; a version that does not start or answer is gone back from). check: a new release is said, and installed by researchzosho update now. off: neither. Unset: auto; on an account service, its nodes and its libraries: check. Only this setting turns the automatic update off.", "auto", List.of("check", "auto", "off")),
            new Setting(InstallCount.SETTING, Kind.choice, "Whether the check for a newer version counts this install. When it is installed, when it updates, and once a month after that, the check to researchzosho.org carries a random id made for this install (the file install-id in the settings folder), beside the version and the system every check carries, from the first check after the install; at most once a day. The site keeps the id with the country; its web server's log holds a shortened address for 14 days. The count says which versions and systems to keep supporting, how fast a fix reaches people, and which languages and countries' sources to work on. Nothing from a library is sent. DO_NOT_TRACK=1 in the environment turns it off too, for the whole install once any of its commands has seen it, until this is set on. Unset: on.", "", List.of("on", "off")),
            new Setting(AgentTools.SETTING, Kind.text, "The tools an assistant is shown at /mcp, the address for assistants, with commas between, in the order they are listed; /rpc has every tool. Unset: " + String.join(", ", AgentTools.UNSET) + ".", String.join(", ", AgentTools.UNSET)),
            new Setting(ServedSkill.SETTING, Kind.choice, "Whether an assistant that connects over MCP is handed the skill that says when to use each of the assistants' tools, where its app takes skills from the server. Unset: on.", "on", List.of("on", "off")),
            new Setting(AccountService.SETTING, Kind.choice, "Several accounts on this service, each with a library of its own, people let into each other's libraries to read or to write, and keys for programs. on: researchzosho serve is the account service, and your own library is left as it is and not served. Unset or off: one library and one keeper, as always.", "off", List.of("on", "off")),
            new Setting(AccountService.SIGNUP, Kind.choice, "With accounts on: who gets an account by signing in for the first time. invited: nobody; you make each account (researchzosho accounts add). anyone: whoever signs in through the identity provider. domain: people of the mail domains in oidc_allowed_domain. Unset: invited.", "invited", List.of("invited", "anyone", "domain")),
            new Setting(AccountService.STORE, Kind.text, "With accounts on: where the accounts are kept. Unset: a file on this machine (accounts.db). A PostgreSQL address (postgresql://user:password@host/database) when more than one machine serves them.", "postgresql://zosho@db.example.org/zosho"),
            new Setting(AccountService.ROOT, Kind.text, "With accounts on: the folder the accounts' libraries are kept under. Unset: accounts, in the settings folder.", "/srv/researchzosho/accounts"),
            new Setting(AccountService.ADDRESS, Kind.address, "With accounts on: the address people reach the service at, for the join links it writes. Unset: the address it listens on.", "https://zosho.example.org"),
            new Setting(PersonEncryption.SETTING, Kind.choice, "Whether this library and your own content (recalls, preferences, the shelf) are kept encrypted on the disk, under keys kept in the keys folder of the settings folder. Turning it on takes two steps: the first makes the keys and says where they are; the second, which you give yourself once you have copied that folder, encrypts the library where it is. Turning it off opens the library again and leaves the keys where they are. Under an account service, the person who keeps a library turns it on or off as the service allows. Unset: off.", "on", List.of("on", "off")),
            new Setting(Encryption.SETTING, Kind.choice, "With accounts on: whether the libraries the service makes are encrypted on its disks, each under a key of its own that is kept under the service's master key. off: none is. optional: new libraries are not. default: every library is encrypted unless the person who keeps it turns it off, one made before at its next idle time. required: every library is encrypted, one made before at its next idle time, and nobody turns it off. The person who keeps a library turns it on under optional and default, and off under off, optional and default. Any value but off, and off while the service keeps an encrypted library: the service and its machines do not start without the master key (researchzosho accounts master-key new makes it, and every machine of the service needs a copy). Unset: off.", "off", Encryption.VALUES),
            new Setting(LibraryKeys.MASTER, Kind.text, "When the service encrypts libraries (accounts_encryption other than off) or keeps an encrypted one: the file of the service's master key on this machine, which every encrypted library's key is kept under. It lies outside accounts_root and is readable by its owner alone. Unset: accounts-master.key in the settings folder.", "/etc/researchzosho/accounts-master.key"),
            new Setting(Node.SLEEP_AFTER, Kind.text, "With accounts on: after how many minutes with nothing to do a library is stopped; the next request starts it again and waits a second or two. A job, a chat turn, an open stream or work due soon keep it up. off: never. Unset: 15.", "15"),
            new Setting(Scheduler.NIGHTS, Kind.choice, "With accounts on: whether the libraries have nights (their nightly tasks, which use your model). on: each at a minute of its own from 01:00 by this computer's clock, asleep or awake. off: none. Unset: on.", "on", List.of("on", "off")),
            new Setting(Scheduler.AT_ONCE, Kind.number, "With accounts on: how many libraries' nights run at once; the others wait their turn. Unset: 2.", "2"),
            new Setting(AccountService.SERVICE, Kind.address, "With accounts on: the address the libraries and the nodes reach the service at, on the private network between them; every process of the service has the same. Unset: the address it listens on.", "http://10.0.0.2:4649"),
            new Setting(Node.OWN, Kind.choice, "With accounts on: whether serve runs the libraries on this machine itself (on), or only on nodes of their own started with researchzosho node (off). Unset: on.", "on", List.of("on", "off")),
            new Setting(ChildLibraries.HOST, Kind.text, "With accounts on: the address of this machine its libraries and its node listen on, on the private network the service reaches them by. Unset: 127.0.0.1.", "10.0.0.3"),
            new Setting(Node.PORT, Kind.number, "With accounts on: the port this machine's node answers the service on. Unset: any free one, written into the store.", "4690"),
            new Setting(Nodes.TAKEOVER_AFTER, Kind.text, "With accounts on: after how many minutes of a machine's silence its libraries are brought back on another machine from their copies (a library whose disk another machine sees is started there at once). off: only when you say so. Unset: 15.", "15"),
            new Setting(LibraryPlaces.COPIES, Kind.text, "With accounts on: the folder each library's copy is kept in, best on another disk or a mounted bucket. A copy is brought up to date when the library goes to sleep, after each job, before a move, and every few minutes when something changed (accounts_copy_after). Unset: no copies, and a disk lost is its libraries lost.", "/mnt/backup/researchzosho-copies"),
            new Setting(LibraryPlaces.COPY_AFTER, Kind.number, "With accounts on: after how many minutes a library's copy is brought up to date at a quiet moment when something changed. Unset: 10.", "10"),
            new Setting(AccountActs.DELETE_DAYS, Kind.number, "With accounts on: how many days a deleted account waits, frozen, before it is removed with the libraries it keeps; until then it can be kept. Unset: 30.", "30"),
            new Setting(AccountActs.AUDIT_DAYS, Kind.number, "With accounts on: how many days the audit log keeps an entry (sign-ins, keys, members, caps, accounts, libraries), and how many days each use of a library is kept with who made it. Unset: 400.", "400"),
            new Setting(RateLimits.Limit.SIGNIN.setting(), Kind.text, "With accounts on: how many failed sign-ins one address may make, as 10 per 10 minutes, or off. A name tried wrongly 10 times in 10 minutes waits besides, whatever this says. Unset: " + RateLimits.Limit.SIGNIN.standard + ".", RateLimits.Limit.SIGNIN.standard),
            new Setting(RateLimits.Limit.SIGNUP.setting(), Kind.text, "With accounts on: how many accounts one address may make by signing up, and one account by letting new names into its libraries, as 5 per hour, or off. Unset: " + RateLimits.Limit.SIGNUP.standard + ".", RateLimits.Limit.SIGNUP.standard),
            new Setting(RateLimits.Limit.JOIN.setting(), Kind.text, "With accounts on: how many times one address may open a join link, as 20 per hour, or off. Unset: " + RateLimits.Limit.JOIN.standard + ".", RateLimits.Limit.JOIN.standard),
            new Setting(RateLimits.Limit.CHANGES.setting(), Kind.text, "With accounts on: how many times one account may change its password or its own keys, a wrong current password counted, as 20 per hour, or off. Unset: " + RateLimits.Limit.CHANGES.standard + ".", RateLimits.Limit.CHANGES.standard),
            new Setting(RateLimits.Limit.ADDRESS.setting(), Kind.text, "With accounts on: how many requests one address may send with no account signed in, as 120 per minute, or off. Unset: " + RateLimits.Limit.ADDRESS.standard + ".", RateLimits.Limit.ADDRESS.standard),
            new Setting(RateLimits.Limit.API.setting(), Kind.text, "With accounts on: how many API and MCP calls one account's programs may make, as 120 per minute, burst 30 (up to 30 at once, then 2 a second), or off. Unset: " + RateLimits.Limit.API.standard + ".", RateLimits.Limit.API.standard),
            new Setting(RateLimits.Limit.PAGES.setting(), Kind.text, "With accounts on: how many requests one account's browsers may send, the pages and what they ask for by themselves, as 300 per minute, or off. Unset: " + RateLimits.Limit.PAGES.standard + ".", RateLimits.Limit.PAGES.standard),
            new Setting(RateLimits.Limit.OPERATOR.setting(), Kind.text, "With accounts on: how many requests one operator key may send, whatever address they come from, as 600 per minute, burst 60 (up to 60 at once, then 10 a second), or off. Unset: " + RateLimits.Limit.OPERATOR.standard + ".", RateLimits.Limit.OPERATOR.standard),
            new Setting(FreeCalls.SETTING, Kind.choice, "With accounts on: whether a caller with no account gets a few free answers. on: a request with no key and no sign-in may use the tools accounts_free_tools names, as often as limit.free lets one address and limit.free_total lets all of them together, within the free pool's dollars a day (researchzosho accounts caps --free); it runs in one shared library that keeps nothing. Unset: off.", "off", List.of("on", "off")),
            new Setting(HouseRules.LET_IN, Kind.text, "With accounts on: what a person with an account may let into one question's research of what the library leaves out by default, with a comma between: explicit (pornography and gore), howto (step-by-step instructions for a weapon, an explosive, an illegal drug or an exploit). none: neither; then nobody lets it in, by any door, a page, a picture or a text a person adds is checked for it too, and whoever asks is told that ResearchZosho on their own computer leaves the choice to them. It holds for a library from its next start. Unset: explicit, howto, as in a library of one's own.", "none"),
            new Setting(HouseRules.UPLOADS, Kind.choice, "With accounts on: which files a person with an account may send from their own computer. all: any the library reads. text: files of plain text only (.txt, .md, and lists and transcripts written as text). off: none. Text typed or pasted in is taken under each. Whoever sends another file is told that ResearchZosho on their own computer reads any. It holds for a library from its next start. Unset: all.", "text", HouseRules.UPLOAD_VALUES),
            new Setting(FreeCalls.TOOLS, Kind.text, "With accounts_free on: which tools a caller with no account may use: library_quick, library_verify, or both with a comma; those two keep nothing. Unset: library_quick.", "library_quick"),
            new Setting(RateLimits.Limit.FREE.setting(), Kind.text, "With accounts_free on: how many free calls one address may make, in any 24 hours as 5 per day, or off. Unset: " + RateLimits.Limit.FREE.standard + ".", RateLimits.Limit.FREE.standard),
            new Setting(RateLimits.Limit.FREE_TOTAL.setting(), Kind.text, "With accounts_free on: how many free calls every address together may make, in any 24 hours as 200 per day, or off. Unset: " + RateLimits.Limit.FREE_TOTAL.standard + ".", RateLimits.Limit.FREE_TOTAL.standard),
            new Setting(AppSignIn.SETTING, Kind.choice, "With accounts on: whether an assistant's own app (Claude, ChatGPT or another that follows the MCP standard) signs in here by itself, the person approving it in their browser, in place of a key. Unset: on when accounts_address is an https address with no path; off turns it off.", "off", List.of("on", "off")),
            new Setting(AppSignIn.IDLE_DAYS, Kind.number, "With accounts_oauth on: after how many days without use an app's connection ends; 0 keeps it until its person removes it. Unset: " + AppSignIn.IDLE_DAYS_UNSET + ".", String.valueOf(AppSignIn.IDLE_DAYS_UNSET)),
            new Setting(AccountPages.TERMS, Kind.address, "With accounts on: the address of this service's terms. Every page the service answers itself links to it in its foot, the sign-in page among them, and an app that signs in is told it. Unset: no link.", "https://example.org/terms"),
            new Setting(AccountPages.PRIVACY, Kind.address, "With accounts on: the address of this service's privacy policy, linked and told the same way as its terms. Unset: no link.", "https://example.org/privacy"),
            new Setting(AppSignIn.SITES, Kind.text, "With accounts_oauth on: the only sites an app may send a person back to after they approve it, hosts with commas between; the word localhost lets a program on the person's own computer (a coding assistant) connect. Unset: any site.", "assistant.example, localhost"),
            new Setting(AppSignIn.REGISTER, Kind.choice, "With accounts_oauth on: whether an app may register by asking (dynamic client registration), as some assistants do; off leaves the apps that publish a client metadata document, and the apps that registered and are connected stay. Unset: on.", "off", List.of("on", "off")),
            new Setting(RateLimits.Limit.REGISTER.setting(), Kind.text, "With accounts_oauth on: how many new apps one address may bring, registered by asking or described in a document the service fetches, as 30 per hour, or off. Unset: " + RateLimits.Limit.REGISTER.standard + ".", RateLimits.Limit.REGISTER.standard),
            new Setting(PluginSpending.SETTING, Kind.address, "With accounts on: the address of a spending plug-in that answers whether an account may start each use and is told what it came to (docs/public/SPENDING_PLUGIN.md). Unset: the built-in caps answer.", "https://billing.example.org/researchzosho"),
            new Setting(UseNotices.SETTING, Kind.address, "With accounts on: the address of a program of your own that is told, after each use of a library has ended, which account and library, its kind, its job, how it ended and what it came to, signed as the spending plug-in's calls are (docs/public/SPENDING_PLUGIN.md, The use-ended notice). It decides nothing. Unset: no notice.", "https://ours.example.org/researchzosho"),
            new Setting(OwnKeys.FILE, Kind.text, "With accounts on: the file of the key that seals the persons' own keys, outside the accounts' folder. Unset: accounts-own-keys.key in this program's home. Keep a copy of it apart from the store's copies.", "/etc/researchzosho/own-keys.key"),
            new Setting(ChildLibraries.HEAP, Kind.text, "With accounts on: the most memory the Java heap of each library's process takes, as Java writes it (512m, 2g); in a container, the container may use this and 768 MB more. Unset: 1g.", "1g"),
            new Setting(LibraryRunner.FORM, Kind.choice, "With accounts on: what each library runs in. process: a process of its own on this machine, which needs nothing installed. container: a Docker container of its own, which sees no folder of the machine but its own library's and has no network but the web through its node, which keeps it from this machine and the private network; a service open to people you do not know should use it. Unset: process.", "container", List.of("process", "container")),
            new Setting(ContainerLibraries.IMAGE, Kind.text, "With accounts_runner container: the image each library's container runs. Unset: ghcr.io/wyrdsekai/researchzosho at this program's own version.", "ghcr.io/wyrdsekai/researchzosho:0.8.0"),
            new Setting(ContainerLibraries.SOCKETS, Kind.text, "With accounts_runner container: the folder the node makes each library's sockets in, a short path (a socket's path holds at most 107 bytes). Unset: a folder of this user's in the temporary folder.", "/run/rz-sockets"),
            new Setting(ContainerLibraries.SOCKETS_HOST, Kind.text, "With accounts_runner container, for a node that runs in a container itself: the same folder as accounts_sockets, as the machine Docker runs on sees it. Unset: the same path.", "/srv/researchzosho/data/sockets"),
            new Setting(ContainerLibraries.CPUS, Kind.text, "With accounts_runner container: how many processors each library's container may use (1, 1.5, 2). Unset: 2.", "2"),
            new Setting(AccountService.FIRST_PORT, Kind.number, "With accounts on: the first port of this computer's loopback a library is given; each library takes the next one that is free. Unset: 4700.", "4700"),
            new Setting(Oidc.ISSUER, Kind.address, "Sign-in through your identity provider (Google Workspace, Entra, Okta, Dex): the provider's issuer address, as its discovery document names it. Unset: no such sign-in.", "https://accounts.google.com"),
            new Setting(Oidc.CLIENT_ID, Kind.text, "The client id the provider gave this library.", ""),
            new Setting(Oidc.CLIENT_SECRET, Kind.secret, "The client secret, when the provider gave one.", ""),
            new Setting(Oidc.ALLOWED_DOMAIN, Kind.text, "Mail domains whose people may sign in for the first time, as readers (example.org, or several with commas). Unset: only people already listed here.", "example.org"),
            new Setting(Oidc.NAME, Kind.text, "What the sign-in button says. Unset: the provider's host.", "Example Workspace"),
            new Setting(Proxy.SETTING, Kind.text, "The proxy or load balancer in front of the library, as addresses or networks (10.0.0.0/8, 127.0.0.1): only a request from one of them has its forwarded headers and a relay's identity headers believed, and the sign-in cookie is Secure when it says the person came over https. Unset: no proxy is believed.", "10.0.0.0/8"),
            new Setting(Accounts.SESSION_DAYS, Kind.number, "How many days a browser stays signed in. Unset: 365.", "30"),
            new Setting(Logs.SETTING, Kind.choice, "Where the service writes its log: stderr at a terminal, stdout where no terminal is attached (a container, a cloud runner). Unset: by the terminal.", "", List.of("stdout", "stderr")),
            new Setting("RESEARCHZOSHO_WEB_SIGNIN", Kind.choice, "Whether the pages ask for a sign-in. Off as shipped: anyone who can open them is the person who keeps the library. researchzosho share turns it on.", "off", List.of("on", "off")),
            new Setting("RESEARCHZOSHO_WEB_LOCAL", Kind.choice, "With the sign-in on, a browser on the library's own computer is the owner without signing in (owner), or signs in like any other (signin), for a computer other people use.", "owner", List.of("owner", "signin")),
            new Setting("RESEARCHZOSHO_SHARE", Kind.choice, "Reaching the library from outside your home: off, on your tailnet, public through Tailscale Funnel, or a Cloudflare quick tunnel. researchzosho share sets it; the service follows within half a minute.", "off", List.of("off", "tailscale", "funnel", "cloudflare")),
            new Setting("RESEARCHZOSHO_SHARE_ADDRESS", Kind.address, "Where the library is reached from outside, as the relay reported it. Join links are written with it. A quick tunnel's address changes at every start.", "https://mylibrary.tail1234.ts.net"),
            new Setting("RESEARCHZOSHO_SHARE_MAIL", Kind.text, "The quick tunnel's mail list: only these addresses (or *@a-domain) get through, with a one-time code from Cloudflare. Empty: anyone with the address reaches the sign-in page.", "ann@example.com,*@example.org"),
            new Setting("RESEARCHZOSHO_DOOR", Kind.number, "The shared door's port on this computer, which only the relay points at.", "4651"),
            new Setting("RESEARCHZOSHO_RECORDS", Kind.choice, "The record sources (registers, newspapers, censuses) in every run, or only when a field asks.", "field", List.of("always", "field", "off")),
            new Setting("RESEARCHZOSHO_FETCH_PRIVATE", Kind.choice, "Whether a run may fetch addresses on your own network. Unset, a library at home may and a library behind a trusted proxy may not.", "allow", List.of("allow", "deny")),
            new Setting("RESEARCHZOSHO_FETCH_MAX_BYTES", Kind.number, "The largest document a run downloads, in bytes.", "20000000"),
            new Setting("RESEARCHZOSHO_FETCH_MIN_BYTES_PER_SECOND", Kind.number, "The slowest a page may come before the fetch is given up.", "2000"),
            new Setting("RESEARCHZOSHO_EXPLORER_PER_NIGHT", Kind.number, "How many open questions the housekeeping researches per night.", "2"),
            new Setting("RESEARCHZOSHO_EXPLORER_TYPES", Kind.text, "Which kinds of open question the housekeeping takes.", ""));

    public static List<Setting> known() { return KNOWN; }

    /** The setting a name means: the key, the key without its prefix, upper or lower case, dots or underscores; null when there is none. */
    public static Setting named(String name) {
        if (name == null) return null;
        String n = name.strip().replace('.', '_').replace('-', '_').toUpperCase(Locale.ROOT);
        if (!n.startsWith("RESEARCHZOSHO_")) n = "RESEARCHZOSHO_" + n;
        for (Setting s : KNOWN) if (s.key().equals(n)) return s;
        Setting family = family(n);
        if (family != null) return family;
        return McpServers.keySetting(n);   // a key one of the keeper's MCP servers wants: a secret setting of its own
    }

    /** The prefix of a paid search place's price a search ({@code search_price.<place>}, 0.8.0). */
    public static final String SEARCH_PRICE = "RESEARCHZOSHO_SEARCH_PRICE_";

    /**
     * The settings named for something (0.8.0, an account service's): a model entry's calls at once and the slots kept for a person who
     * waits ({@code entry.<name>.calls}, {@code entry.<name>.kept}), and a paid search place's price a search ({@code search_price.<place>}).
     */
    static Setting family(String n) {
        String entry = "RESEARCHZOSHO_ENTRY_";
        if (n.startsWith(entry) && n.endsWith("_CALLS") && n.length() > entry.length() + "_CALLS".length())
            return new Setting(n, Kind.number, "Under an account service: how many calls at once this model entry is given at its server. Unset: what a server of one's own says it answers (4 when it says nothing), and no limit for an API on the internet.", "8");
        if (n.startsWith(entry) && n.endsWith("_KEPT") && n.length() > entry.length() + "_KEPT".length())
            return new Setting(n, Kind.number, "Under an account service: how many of this model entry's calls at once are kept for a person who waits (a chat turn), while runs and translations wait their turn. 1 unless set; 0 for none.", "1");
        if (n.startsWith(SEARCH_PRICE) && NodeGates.PRICE_READ.containsKey(n.substring(SEARCH_PRICE.length()).toLowerCase(Locale.ROOT)))
            return new Setting(n, Kind.text, "Under an account service: what one search at this place costs, in dollars, counted against the month of the account that made it. Unset: the place's published price.", NodeGates.PRICE_READ.get(n.substring(SEARCH_PRICE.length()).toLowerCase(Locale.ROOT)));
        return null;
    }

    /**
     * A value as it may be shown: a secret only as set or not, and its last three characters when it is long enough ({@link #end}); any other value without the password an
     * address in it carries ({@link #withoutPasswords}). What is shown here is read by the chat's model too (0.8.1: a database's address
     * with its password in it was a setting of the text kind, and was shown whole).
     */
    public static String shown(Setting s, String value) {
        if (value == null || value.isBlank()) return "";
        if (s.kind() != Kind.secret) return withoutPasswords(value);
        String end = end(value);
        return end.isEmpty() ? "set" : "set (ends with " + end + ")";
    }

    /** The fewest characters a secret has before its last three are shown: of a shorter one they would be much of it, or all (0.8.4). */
    static final int END_SHOWN_FROM = 12;

    /** How a secret ends, as it may be shown ("…xyz"), so a person can tell which key is set; "" for a secret too short to show any of. */
    public static String end(String value) {
        String v = value == null ? "" : value.strip();
        return v.length() < END_SHOWN_FROM ? "" : "…" + v.substring(v.length() - 3);
    }

    private static final Pattern USER_PART = Pattern.compile("(://[^\\s:/@]*):[^\\s@/]*@"),
            SECRET_PARAMETER = Pattern.compile("(?i)([?&;](?:[a-z0-9_.-]*(?:password|passwd|pwd|secret|token|apikey|api_key|api-key|access_key|signature)|key|sig)=)[^&;\\s#]*");

    /** A text with the password of every address in it left out: the part between user: and @, and a parameter named as a password, a token or a key is. */
    public static String withoutPasswords(String text) {
        if (text == null || text.isEmpty()) return text == null ? "" : text;
        return SECRET_PARAMETER.matcher(USER_PART.matcher(text).replaceAll("$1:***@")).replaceAll("$1***");
    }

    /** Why a value cannot be this setting's, in a sentence; "" when it can. */
    public static String refuse(Setting s, String value) {
        if (value == null || value.isBlank()) return "";
        String v = value.strip();
        return switch (s.kind()) {
            case address -> {
                if (v.equalsIgnoreCase("off") && (Helpers.Helper.ofSetting(s.key()) != null || s.key().equals(Helpers.HELPERS))) yield "";   // a heavy helper's own setting, or the helpers address: an address, or off
                if (s.key().equals(DRIVE) && ModelEntries.knownHost(v) != null) yield "";   // the drive by a host's word, as models add takes it (gemini, openrouter …)
                boolean several = s.key().equals(JOB_DRIVES), bedrock = s.key().equals(DRIVE) || s.key().equals(EMBED) || several;
                for (String part : several ? v.split("\\s*,\\s*") : new String[]{v})
                    if (!part.matches("^https?://\\S+$") && !(bedrock && BEDROCK.matcher(part).matches())) yield s.shortName() + " is an address" + (several ? ", or several with commas between," : "") + " and must start with http:// or https://, for example " + s.example() + ".";
                yield "";
            }
            case number -> v.matches("^\\d+$") ? "" : s.shortName() + " is a number, for example " + s.example() + ".";
            case choice -> s.choices().contains(v.toLowerCase(Locale.ROOT)) ? "" : s.shortName() + " is one of " + String.join(", ", s.choices()) + ".";
            default -> s.key().equals(ReportOptions.LENGTH_SETTING) ? (ReportOptions.length(v) == null ? s.shortName() + " is short, medium, long or a number of words, for example 800." : "")
                     : s.key().equals(MARKET) ? (v.matches("(?i)^[a-z]{2}$") ? "" : "market is a country as two letters, for example JP or US.")
                     : s.key().startsWith(SEARCH_PRICE) ? (v.matches("^\\d+(\\.\\d+)?$") ? "" : s.shortName() + " is dollars a search, for example " + s.example() + ".")
                     : s.key().startsWith(RateLimits.PREFIX) ? RateLimits.refuse(s.shortName(), v)
                     : s.key().equals(FreeCalls.TOOLS) ? FreeCalls.refuseTools(s.shortName(), v)
                     : s.key().equals(HouseRules.LET_IN) ? HouseRules.refuseLetIn(s.shortName(), v)
                     : s.key().equals(AgentTools.SETTING) ? AgentTools.refuse(s.shortName(), v)
                     : s.key().equals(CodeZaiku.MAX_USD_SETTING) ? CodeZaiku.refuseMaxUsd(s.shortName(), v)
                     : s.key().equals(AppSignIn.SITES) ? AppClients.refuseSites(s.shortName(), v)
                     : v.contains("\n") ? s.shortName() + " is one line."
                     : s.key().equals(CustomSearchTool.NAME) && Places.builtIn(v.replaceAll("[\\s_]+", "-")) ? s.shortName() + " is the name of a place on the table, and " + v + " is already one of the library's own places: choose another word." : "";
        };
    }

    public static final String MARKET = "RESEARCHZOSHO_MARKET";
    public static final String JOB_DRIVES = "RESEARCHZOSHO_JOB_DRIVES";
    public static final String EMBED = "RESEARCHZOSHO_EMBED";
    /** Amazon Bedrock as a model setting takes it ({@code drive}, {@code embed}, {@code job_drives}): {@code bedrock}, or {@code bedrock:<region>}. */
    static final Pattern BEDROCK = Pattern.compile("(?i)^bedrock(:[a-z]{2}(-[a-z]+)+-\\d+)?$");
    /** The model server's address: an address, or the word of a host {@code models add} takes. */
    public static final String DRIVE = "RESEARCHZOSHO_DRIVE";
    public static final String CALIBRE = "RESEARCHZOSHO_CALIBRE";

    /** The country the person buys in, as two upper-case letters: the setting, else this machine's country, else US. */
    public static String market() {
        String m = Config.get(MARKET);
        if (m != null && m.strip().matches("(?i)^[a-z]{2}$")) return m.strip().toUpperCase(Locale.ROOT);
        String c = Locale.getDefault().getCountry();
        return c != null && c.matches("^[A-Z]{2}$") ? c : "US";
    }

    /** Every setting with its value as it may be shown, in the order above. */
    /**
     * The settings of a list whose name or description holds what {@code words} names: the one setting the words name exactly (its key, or
     * its name with or without the prefix), else every setting whose key, name and description hold each of the words of three letters or
     * more, case aside, an underscore or a dot read as a space. The chat's model narrows a list of some 160 settings with it; it is
     * otherwise cut to what one tool result carries, and the setting it looked for may not be among those shown.
     */
    public static ArrayNode narrowed(ArrayNode all, String words) {
        ArrayNode out = all.arrayNode();
        Setting exact = named(words);
        for (JsonNode s : all) if (exact != null && s.path("key").asText("").equals(exact.key())) out.add(s);
        if (!out.isEmpty()) return out;
        List<String> want = new ArrayList<>();
        for (String w : words.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) if (w.codePointCount(0, w.length()) >= 3 && !want.contains(w)) want.add(w);
        if (want.isEmpty()) return out;
        for (JsonNode s : all) {
            String text = (s.path("key").asText("") + " " + s.path("name").asText("") + " " + s.path("what").asText("")).toLowerCase(Locale.ROOT).replace('_', ' ').replace('.', ' ');
            if (want.stream().allMatch(text::contains)) out.add(s);
        }
        return out;
    }

    public static ArrayNode list(ObjectMapper m) {
        ArrayNode out = m.createArrayNode();
        for (Setting s : KNOWN) {
            String v = Config.get(s.key());
            ObjectNode o = out.addObject();
            o.put("key", s.key()); o.put("name", s.shortName()); o.put("kind", s.kind().name()); o.put("what", s.what());
            o.put("set", v != null && !v.isBlank());
            o.put("value", shown(s, v));
            if (!s.example().isEmpty()) o.put("example", s.example());
            if (!s.choices().isEmpty()) { ArrayNode c = o.putArray("choices"); for (String x : s.choices()) c.add(x); }
        }
        // the keys MCP servers want: the presets' always, so they can be set here; the keeper's own servers' once one is kept
        List<String> more = new ArrayList<>();
        for (McpServers.Preset p : McpServers.presets()) if (!p.keySetting().isEmpty()) more.add(p.keySetting());
        more.addAll(Config.storedWithPrefix(McpServers.KEY_PREFIX).keySet());
        for (String key : more) {
            if (KNOWN.stream().anyMatch(k -> k.key().equals(key)) || seen(out, key)) continue;
            Setting s = McpServers.keySetting(key);
            if (s == null) continue;
            String v = Config.get(key);
            ObjectNode o = out.addObject();
            o.put("key", s.key()); o.put("name", s.shortName()); o.put("kind", s.kind().name()); o.put("what", s.what());
            o.put("set", v != null && !v.isBlank()); o.put("value", shown(s, v));
        }
        return out;
    }

    private static boolean seen(ArrayNode rows, String key) { for (var r : rows) if (r.path("key").asText().equals(key)) return true; return false; }

    /** Writes the value (a blank value unsets it); the value must pass {@link #refuse}. */
    public static void set(Setting s, String value) throws IOException {
        String v = written(s, value);
        Config.set(s.key(), v);
        if (s.key().equals(InstallCount.SETTING)) InstallCount.settingSet(v);   // on takes back what DO_NOT_TRACK wrote down for the install (0.8.8)
    }

    /** A value as it is written: a choice in lower case, a market in upper case, a report's length as a word, a host's word as its address. */
    static String written(Setting s, String value) {
        String v = value == null ? "" : value.strip();
        if (s.kind() == Kind.choice) v = v.toLowerCase(Locale.ROOT);
        if (s.key().equals(MARKET)) v = v.toUpperCase(Locale.ROOT);
        if (s.key().equals(ReportOptions.LENGTH_SETTING) && ReportOptions.length(v) != null) v = ReportOptions.length(v);
        if (s.key().equals(DRIVE) && ModelEntries.knownHost(v) != null) v = ModelEntries.knownHost(v);   // written as the address the word names
        return v;
    }
}
