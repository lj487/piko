# Unified artwork protocol — incremental migration (2026-12-12)

Use the existing verified people snapshot and immutable processing records as cloud authority, not a device cache. Keep existing paths and add quality-only candidates:
- /_片库/封面/<video-GCID-prefix>/<video-GCID>.jpg: existing poster.
- /_片库/封面/头像/<person-id>[-<image-GCID-prefix>].jpg: existing automatic/manual portrait.
- /_片库/封面/候选头像/<candidate-GCID-prefix>/<candidate-GCID>.jpg: pre-cropped immutable JPEG candidate.
- /_片库/处理记录/r1-<batch-GCID>.json: version 1, separate batch with kind portrait, key = source poster image GCID, values = one candidate image GCID. No vectors or inferred identity. Isolate from legacy kinds for compatibility.

Preflight: JPEG signature, actual decode, 2,000–2,000,000 bytes, dimensions 120–4096, <=8 million pixels, mean brightness 16–242, sampled luminance range >=16 and mean neighbor difference >=2. Candidate: one detected face >=56px, that face >=90px, front >=0.55, brightness 35–225. Crop 2:3, max 720px; validate again. Quality-only, not verified identity. No permanent negative marker on model failure.

Change portrait first reads candidate files linked to the person's current indexed posters, verifies GCID, shows them as unverified quality suggestions. Find more retains the live search. Source poster replacements naturally invalidate the old candidate lookup.

Do not enable multiple authoritative snapshot publishers until replay, retention, conflicts and publication locks pass integration tests. Current manual/automatic associations retain legacy compatibility. Failed candidate publication does not invalidate the original poster. Bounded backfill retries. No automatic destructive cleanup here; 168-hour retention requires verified reference reconciliation. Jasna unchanged.

The latest iOS migration also integrates verified LOOK operations into cloud replay, and automatically fills missing artwork from the shared processing ledger during edit-only synchronization. Manual changes are replayed in time/id order. Candidate cache is account-scoped. The Windows integration branch uses the same shared replay and artwork implementation, with the Windows FFmpeg/native shell adapters retained. Native and cross-device tests are required before release.
