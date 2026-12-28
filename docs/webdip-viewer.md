## Shared game catalog and viewer

Both scrapers accept an optional database path. To populate a shared catalog,
pass the same path (for example `data/games.sqlite`) to `DBNGameScraper` and
`WebDiplomacyGameScraper`. Existing per-provider defaults are unchanged.
Entries are identified by source plus external ID; matching IDs from different
providers coexist. Imports do not deduplicate the same real-world game across
providers.

Run `_app.GameBrowserApp --database data/games.sqlite` to browse the catalog.
`_app.AgentGameApp --database data/games.sqlite` saves the generated game's
historical snapshots before opening its existing in-memory viewer. SQLite JDBC
is required when using a database. Run applications from the repository root.

The common `GameHistory` model uses existing board, calendar, and order contracts.
`DiploBNGame.history()` and `WebDiplomacyParser.parse(rawBundle)` produce source
snapshots; `GameHistory.from(game)` captures a live `Game` with unavailable
submissions. For recorded games, `GameHistory.from(record, finalState, status)`
retains before-resolution boards, submitted orders, outcomes, and a terminal
position. `GameCatalog.catalog(record, finalState, title, status)` stores that
projection using the versioned `GameHistoryJson` format.

Snapshot archives retain internal unit UUIDs and their creation provinces.
They do not serialize processor provenance, private press, or agent-run scoring
metadata, and cannot be used to resume a game. Imported unit identities are
snapshot-local; cross-turn unit tracking requires additional source evidence.
Historical annotations remain separate from detective findings and local
adjudication. The existing DiploBN local-analysis behavior is preserved;
webDiplomacy and internal snapshots do not run a replacement adjudicator.

webDiplomacy decoding covers Classic country/territory IDs, exact coasts,
movement, retreats (including explicit disbands), builds, destroys, waits,
source outcomes, convoy flags, and the final `Finished` position. The original
bundle and its document fingerprints are retained. Unsupported schemas, maps,
orders, IDs, and malformed fields produce decoding errors. Other variants and
live webDiplomacy acquisition remain outside this adapter's scope.

`WebDiplomacyParser` reuses `WebDiplomacyAdapter` for map, frame, and order
decoding. The adapter's TRAIN fixture admission and replay guards remain in
place; browsing preserves convoy intent even where local replay cannot
represent it. Nullable Destroy unit types are resolved from the source board.
Only parent supply-center rows contribute ownership; `reportedCenters` retains
sparse source visibility, and previously positive ownership cannot disappear.
Finished retains the preceding source center snapshot. Overlapping terminal
units produce an explicitly unavailable board in the timeline while earlier
positions remain viewable; no replacement board is synthesized. Raw evidence
remains in the catalog. Existing internal snapshot archives remain readable.

Missing orders are never filled with holds. Availability flags distinguish
absent data from empty arrays. DiploBN retains the existing parser's limitations:
dislodgement details are unavailable and explicit retreat disbands are omitted
from its typed submissions. Source result annotations are still retained.
Training exporters retain their existing source restrictions; browser support
does not establish training eligibility or adjudication equivalence.

Focused checks: `testing.selfcheck.WebDiplomacyParserSelfCheck` and
`testing.selfcheck.AgentGameBrowserSelfCheck --catalog` (the latter needs SQLite
JDBC). They include synthetic shared-adapter/replay checks without external
fixtures. `WebDiplomacyAdapterSelfCheck` additionally requires its separately
reviewed, hash-pinned fixture ZIP. Compile with JDK 25+ and the project's
JetBrains annotations dependency.

## Backstabbr imports

Run `_app.BackstabbrGameImporter <game-url> [database-path]` from the repository
root, with SQLite JDBC on the classpath. The default database is
`data/backstabbr-catalog.sqlite`; pass `data/games.sqlite` to share the existing
catalog and browse it with `_app.GameBrowserApp --database data/games.sqlite`.
Named game URLs and historical season URLs both import the whole publicly
available history. Game IDs are retained as 64-bit decimal identifiers.

`BackstabbrCatalogImporter` implements `GameImporter<String, CatalogGame>` and
accepts the existing `GameCatalog` plus a caller-owned `BackstabbrGameClient`.
The client closes its HTTP transport when closed. Imports validate all pages
before updating the catalog, deduplicate by `BACKSTABBR` plus game ID, and
preserve locally managed notes and tags on refresh. No new dependencies or
database migrations are required.

Acquisition uses `/game/<id>/ajax/history` and the linked season pages, with
serial, rate-spaced requests and timeouts. Only public Backstabbr game URLs and
same-game HTTPS redirects are accepted. Private games, sandboxes, invitation
links, retries, bulk discovery, and authentication are outside this importer.
HTTP failures, missing history, mismatched seasons, and unsupported data abort
the import. Refreshing an active game captures its publicly visible history.

The versioned `jreferee-backstabbr-raw-v1` catalog payload retains each source
page's HTML, URL, and SHA-256 fingerprint. `BackstabbrParser` reads the inline
JSON variables `unitsByPlayer`, `territories`, `orders`, and `stage`, without
executing JavaScript, and projects them into the shared `GameHistory` model.
It preserves exact coasts, supply-center ownership, source results, movement,
support, convoy, builds, disbands, and nested retreats (including off-board
retreats). Unknown fields do not become fabricated orders; absent orders remain
explicitly unavailable.

Backstabbr combines movement and retreats on one season page. Nested retreat
submissions and their retreat-marked annotations stay with that source snapshot;
the importer does not synthesize a separate post-movement board. Dislodgement
maps are unavailable, and no terminal board or local adjudication result is
invented. Unit identities are snapshot-local. This adapter enables catalog
browsing; it does not admit Backstabbr games to training or replay pipelines.

Focused offline checks: `testing.selfcheck.BackstabbrParserSelfCheck`,
`testing.selfcheck.BackstabbrImporterSelfCheck`, and
`testing.selfcheck.AgentGameBrowserSelfCheck --catalog-only`. Synthetic fixtures
exercise the page format used by existing Backstabbr integrations, including
the earlier `ejb9469/Diplomacy23` adapter. Live acquisition should be checked
against a public game when Backstabbr is reachable; its HTML is an external
format and may change.

---