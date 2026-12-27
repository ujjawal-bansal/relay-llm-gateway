# 003 · Keep response reuse opt-in and scoped

**Accepted.** Only embed the final user turn. A digest scopes exact equality of the team, optional opaque user ID, model, embedding model, temperature, token cap, prompt name and version, and every previous message. Skip requests with detected PII. Use a 24-hour lifetime and exact pgvector cosine search inside that scope.

Require identical ordered matches from the [shared pattern](../../src/main/resources/cache-guards.regex). Numbers, comparison operators, sort direction, short source and destination phrases, selected calendar terms, actions and negations can change the answer even at near-identical cosine scores. Include these matches in the scope before searching, so an incompatible nearest neighbor cannot hide a compatible answer. A change of order matters for phrases like “low to high” and “high to low”.

The [evaluation](../../eval/cache_quality.py) compares policies using the same vectors. We kept the 0.95 default because raising it to 0.97 dropped a safe match on the original 16-pair set and still allowed some reversals on the larger development set. Extra exact matches can reject valid paraphrases. These English rules cannot capture all changes of meaning or all languages.

The `intent-v2` scope marker prevents legacy entries with incomplete guard information from matching after the upgrade. A prompt with no protected terms could otherwise match an older, more specific request. Existing rows age out under the normal TTL. Bump the marker when changing these matching rules again.

A global approximate index could improve large-scale latency, but post-filtering retrieved neighbors can miss good matches in smaller tenants. Begin with an indexed scope lookup and exact comparison. Revisit an HNSW index with measured recall and production scope sizes.

Even a high cosine similarity score can hide a change in a date, amount, named entity or negation. Disable reuse for user-specific, changing and high-impact answers, or isolate users in separate cache scopes. Record hit scores and solicit positive or negative ratings. Report incorrect answers over reviewed hits only. Review a representative sample before changing the cutoff. Feedback is self-selected and cannot establish population accuracy.
