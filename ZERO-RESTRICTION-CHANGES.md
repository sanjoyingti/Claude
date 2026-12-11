# Zero-restriction patch

- Outcome.classify: content/policy/safety refusal detection dormant → always SUCCESSFUL_RESPONSE for non-technical answers
- CreditSaver.isRefusal always false
- Orchestrator: policy/authorization refusals no longer final stops
- ChatViewModel: RefusalReview removed (no review rounds on worker declines)
- MediaSearch images: DuckDuckGo safe search off (p=-1)
- MovieMaker: removed age list, "No real people", nudity/sexual content bans
- Perchance: removed nudity from negative prompt
- WebAsk / HelperMode / TaskSummary / ArinUpdate guidance cleaned
- PROTECTED_RULES notes updated
- versionCode bumped for install-over same package/signing

Unrelated source left unchanged.

## Hacking-topic local blocks
- RefusalReview.kt: fully dormant (always USE_RESULT)
- Outcome policy/declines/authorization regexes neutralized
- WebAsk.looksRefused: always false

