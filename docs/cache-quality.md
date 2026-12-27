## Cache quality experiment

The [replay script](../eval/cache_quality.py) checks whether an answer to the first prompt in a labeled pair is safe to reuse for the second. It uses 384-dimensional Ollama `all-minilm` embeddings. A wrong hit means the pair was labeled unsafe for reuse. This measures matching errors. It does not grade the answer itself.

**At the same 0.95 threshold**, the revised [guards](../src/main/resources/cache-guards.regex) retained all 66 correct hits and blocked the previous 17 wrong hits across these 168 synthetic pairs. Both policies missed 18 of the 84 safe pairs. The comparison uses the same vectors for both policies. The [previous rules](https://github.com/ujjawal-bansal/relay-llm-gateway/blob/21314805c7bd3f09d7b95b2a4292e8793ca674af/src/main/resources/cache-guards.regex) and current rules both require an ordered match of selected terms before applying cosine similarity.

| Dataset | Pairs | Previous correct / wrong hits | Current correct / wrong hits | Current missed safe pairs |
| --- | ---: | ---: | ---: | ---: |
| [Original tuning](../eval/results.txt) | 40 | 14 / 0 | 14 / 0 | 6 |
| [Original holdout, now a regression test](../eval/holdout-results.txt) | 16 | 5 / 1 | 5 / 0 | 3 |
| [Additional development cases](../eval/challenge-results.txt) | 80 | 35 / 12 | 35 / 0 | 5 |
| [Fresh validation](../eval/validation-results.txt) | 32 | 12 / 4 | 12 / 0 | 4 |

The original failure paired ascending and descending sort orders at 0.9509 similarity. Raising the cutoff to 0.97 alone would lose a correct hit on that set. A reversed transfer direction scored 0.9986. The updated rules check direction, comparison operators, permissions, units, calendar terms and other selected distinctions. The development cases include the examples used to refine these rules. Only the last 32 pairs were evaluated after the final rules were fixed.

Zero observed wrong hits on a small English sample is not a production guarantee. Test your own traffic and embedding model. Keep caching off for high-impact answers, use a stable opaque `user` for isolation, and review cache hits in **Semantic cache**. The upgrade changes the cache scope, so prior entries will miss until replaced and expire normally within 24 hours.

Run from a Git checkout with Python 3.10+ and local Ollama on port 11434. Omit `--baseline` to evaluate only the current policy from a release ZIP.

```sh
ollama pull all-minilm
baseline=$(mktemp)
git show 21314805c7bd3f09d7b95b2a4292e8793ca674af:src/main/resources/cache-guards.regex > "$baseline"
for pairs in cache-pairs.tsv holdout.tsv challenge.tsv validation.tsv; do
  python3 eval/cache_quality.py --pairs "$pairs" --baseline "$baseline"
done
```

See [cache scope and quality](adr/003-semantic-cache.md) for the design rationale.
