# The site's side of the check for a newer version

ResearchZosho asks its site once a day whether a newer version exists, and on three occasions, at most once a day, the
question carries a random id made for the install (`docs/PRIVACY.md` says what is sent, when, why, and how to turn it off). These
are the site's tools for it. They use Python 3's standard library and nothing else.

| file | what it does |
|---|---|
| `write-latest <site folder> <version>` | writes `<site folder>/v1/latest`, `{"latest":"<version>"}`, the file every install reads. It refuses when the site's front page or download page names another version. The release build runs it. |
| `check-latest <version> [address]` | after a deploy, reads the file as the program does and says whether it names the version just released. |
| `count-installs digest …` | reads the web server's log of `/v1/latest` into the count, every hour: one row per id (the id, the version, the system, the country, the month first seen, the month last seen, why it was last sent), and a count per day and version of the checks without an id. The address of a request is used to look up the country in a database file on the server and is written nowhere. A row not seen for 12 whole months after the month it was last seen is removed. It also keeps the history, as totals only and for good: per day the checks, new installs and updates, by version, system and country; per month the installs seen, new and gone; per year the installs seen. It reads the log and every rolled file beside it, a line at a time, each from where it stopped. |
| `count-installs digest … --data FILE [--private]` | then writes the data of the page of graphs: one small JSON file of totals (the last 120 days, the last 104 weeks, every month and year; the 12 largest versions and countries, every system, the rest as "other"), its size the same at any number of installs. The default form sums a country with fewer than 5 installs in a period into "other"; `--private` names every country as counted. |
| `count-installs report …` | prints the installs by version, system and country (countries with fewer than 5 installs summed as "other"). |
| `test_count_installs.py`, `test_site_tools.py` | their tests, with made-up log lines and addresses from the documentation ranges. |

The web server answers `/v1/latest` with the same small file whatever the query says, tells caches not to keep it, and
writes those requests, and no other, to a log of their own: the address shortened to its network (enough for the
country), no port and no headers, rolled daily (and hourly once it grows past 20 MB) and kept 14 days. The digest
remembers how far it read each log file, never a time of day, and no total it keeps holds an id, an address or a time of day.

The country database is DB-IP's IP to Country Lite (CSV, `dbip-country-lite-YYYY-MM.csv.gz`, monthly, no account
needed), licensed under Creative Commons Attribution 4.0: IP Geolocation by DB-IP (https://db-ip.com). The digest never
fetches it; it says when the file is missing (the rows then keep the country unknown, and nothing else is lost) or more
than three months old.

```
python3 scripts/site/test_count_installs.py
python3 scripts/site/test_site_tools.py
```
