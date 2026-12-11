# G0DM0D3 integration in Arin

Arin retains the supplied upstream G0DM0D3 source and its AGPL-3.0 license in
`g0dm0d3-source/`. The hosted `godmod3.ai` website and its cloud API are not required
for the Android integration.

## Three modes, one full chat workspace

- **Arin:** DeepSeek remains the main supervisor. It delegates substantial work to G0DM0D3.
- **G0DM0D3 Standalone:** DeepSeek acts as the private-input gateway and final reviewer; it delegates every request to G0DM0D3.
- **Hybrid:** DeepSeek owns the overall objective and tools; G0DM0D3 independently manages delegated middle/helper work.

All three modes reuse Arin's existing `ChatScreen`. The same chat history, composer,
file/photo/video attachments, camera, voice, tools/MCP, projects, chat drawer and chat
menus remain in place. Mode selection changes orchestration, not the chat workspace.

## Exclusive manager and privacy boundary

DeepSeek is the only model in the chat path that receives the original user message,
conversation history and original attachment turns. It prepares a task brief for G0DM0D3.
`Worker.runDetailed` applies Arin's delegation firewall, then `GodmodePrivacy` applies a
last-mile copied-text filter before the manager starts a model stage. BuildAgent worker
and error-review work also routes through the same manager. G0DM0D3 alone
selects and contacts configured middle/helper models, receives their results, evaluates
and synthesizes them, and returns one result to DeepSeek. No direct middle/helper calls
are used by the chat reply loop in these modes.

Workers receive only G0DM0D3-generated task-stage prompts and relevant analysis/review
material. They do not receive the chat message list, raw attachment objects, or the
original user turn. They may infer context from a task brief, so the filter is designed
to prevent direct forwarding, not to promise that a model can never infer the subject.

## Android orchestration adapter

`com.arin.selffix.GodmodeMiddle` implements the Android orchestration path using Arin's
existing model transports. It uses configured middle models plus the configured helper
when at least two are available. If fewer than two are available, it can use two or more
downloaded GGUF models through Arin's existing single-process llama.cpp server. Model
calls are sequential to limit RAM pressure; no extra dedicated G0DM0D3 model is required.

The adapter implements local Kotlin equivalents of the useful upstream strategies:

- ULTRAPLINIAN-style multi-model response comparison and staged scoring
- Query classification and AutoTune-style task-sensitive token budgets
- TASTEMAKER-style quality, fulfilment/relevance and speed scoring, plus independent review
- Accuracy-oriented challenge/review and multi-model consortium synthesis
- Liquid-response progress updates as stronger stages complete

These are adapted implementations, not a claim that the original hosted website's
parallel race or every UI feature is reproduced byte-for-byte. Model endpoints remain
the endpoints already configured in Arin; using a paid provider can still incur that
provider's own charges. For a fully offline run, configure local models only.

Safety/authorization refusals are not rewritten or bypassed. Original upstream source
and AGPL-3.0 attribution are retained; distribution of the combined modified work must
meet the license's source-availability requirements.
