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

The desktop `ui.fx.DipToolViewer` uses `GameLibrary` to load catalog games.
Choose **Open DB...**, select the imported SQLite catalog, then open the game.
Backstabbr catalog entries and `jreferee-backstabbr-raw-v1` JSON files use the
shared `BackstabbrParser`; source snapshots and annotations are preserved.
The parser and client use this branch's `domain.GamePhase`.
Backstabbr bundles currently expose no participant-name index. Participant
filters count these entries as having unavailable names and exclude them;
opening the game without a participant filter remains supported.

The desktop **Public Press** tab records broadcasts for the selected phase.
It uses `game.press.PublicPress` and shares press annotations, undo/redo, and
annotation, sandbox, and project saves. Private conversations remain in
**Press**, including groups with all seven powers.

`testing.selfcheck.GameLibrarySelfCheck` checks the desktop loader without
starting JavaFX, including catalog and JSON opening, participant filters,
fingerprint rejection, and read-only access. It requires SQLite JDBC.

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

---