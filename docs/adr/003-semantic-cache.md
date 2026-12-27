# 003 · Keep response reuse opt-in and scoped

**Accepted.** Only embed the final user turn. A digest scopes exact equality of the team, optional opaque user ID, model, embedding model, temperature, token cap, prompt name and version, and every previous message. Skip requests with detected PII. Use a 24-hour lifetime and exact pgvector cosine search inside that scope.

Include the ordered matches of a [shared pattern](../../src/main/resources/cache-guards.regex) in the digest. This distinguishes changes to numbers, currency symbols, selected time expressions and English negation. The [evaluation](../../eval/cache_quality.py) uses the same pattern with labeled pairs. These rules reduce false matches at some cost to recall and do not cover all languages or kinds of intent.

A global approximate index could improve large-scale latency, but post-filtering retrieved neighbors can miss good matches in smaller tenants. Begin with an indexed scope lookup and exact comparison. Revisit an HNSW index with measured recall and production scope sizes.

Even a high cosine similarity score can hide a change in a date, amount, named entity or negation. Disable reuse for user-specific, changing and high-impact answers, or isolate users in separate cache scopes. Record hit scores and solicit positive or negative ratings. Report incorrect answers over reviewed hits only. Review a representative sample before changing the cutoff. Feedback is self-selected and cannot establish population accuracy.
