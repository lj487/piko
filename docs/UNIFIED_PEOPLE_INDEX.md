# Unified cloud people index (migration branch)

All readers use `/_片库/people-YYYYMMDD-HHmmss.json` or the existing `-phone.json` form, schema version 1. Jasna is unchanged. Select by valid generation timestamp, then modified/created time, filename and ID. A corrupt newest generation must not silently select an older generation. Piko records the actual source platform, UTC publication time, method, base generation and changed IDs in the optional publication object. Operation folders keep the existing e1 protocol and add optional d (origin).

This is an incremental migration, not a complete multi-writer rollout. Until the shared durable operation journal, replay including undo, conflict reconciliation and safe cross-client retention are implemented and verified, do not enable multiple authoritative publishers. Preserve all legacy fields and existing manual conflict review. Automatic publication remains opt-in. A running Viewer checks hourly (with its existing scan mutex and unchanged-content check); the scan interval settings now include one hour. Viewer retains its newly verified owned snapshots for 168 hours from confirmed replacement; the cleanup gate authorizes only the verified IDs and uses the recycle bin. iOS cannot promise execution at an exact hourly interval while suspended; a running publisher is necessary.

Required next phase: cloud-side durable operations with idempotent replay and acknowledgement, preserve pending edits from every origin, consolidate scanner differences, enforce one-hour publishing without no-op writes, and extend the seven-day retention policy from verified owned receipts to a durable shared cross-client retirement ledger. Cleanup must be scoped to confirmed snapshot IDs only, never videos, subtitles, or the latest verified generation.

## Shared metadata evidence and publisher migration

Cloud evidence: `/_片库/metadata-YYYYMMDD-HHmmss.json` (version 1, works array, each row source/code/actors). Exact normalized code only; JAVDB weight 100, AVBase 80. Conflicting equal-weight casts are not authoritative. Existing verified/manual classifications are not destructively rewritten; this phase applies to discovery and preserves matching AVBase identity. Supply an authorized JAVDB export or connector output in this format; the client does not yet fetch JAVDB directly.

Example with synthetic data: `{"version":1,"works":[{"source":"javdb","code":"EXAMPLE-001","actors":["Example Person"]}]}`.

Publisher selection: `/_片库/people-publisher.json` with `{"version":1,"authority":"piko"}` or `{"version":1,"authority":"hub"}`. Piko rejects Hub authority and invalid/ambiguous policy before upload. Absent policy is legacy Piko mode, not a distributed lock. Do not run multiple Piko publishers. A Hub takeover requires identity/operation migration and operator verification; do not enable a legacy Hub against a Piko generation. Jasna stays unchanged.

The shared scan now attempts the same TPDB enrichment as refresh. Automatic publishing remains opt-in. This is not yet a complete durable multi-writer journal or cloud metadata publisher.
