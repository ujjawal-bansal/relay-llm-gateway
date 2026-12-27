"""Offline replay of labeled cache pairs. Sends only synthetic TSV text to local Ollama."""
import argparse
import csv
import json
import math
import re
import urllib.request
from pathlib import Path

parser = argparse.ArgumentParser()
parser.add_argument("--model", default="all-minilm")
parser.add_argument("--port", type=int, default=11434)
parser.add_argument("--pairs", default="cache-pairs.tsv",
                    choices=["cache-pairs.tsv", "holdout.tsv", "challenge.tsv", "validation.tsv"])
parser.add_argument("--baseline", type=Path, help="Previous guard regex to compare at 0.95")
args = parser.parse_args()
root = Path(__file__).parent
pattern = re.compile((root.parent / "src/main/resources/cache-guards.regex").read_text().strip())
baseline = re.compile(args.baseline.read_text().strip()) if args.baseline else None
with (root / args.pairs).open() as file:
    pairs = list(csv.DictReader(file, delimiter="\t"))
texts = list(dict.fromkeys(p[k] for p in pairs for k in ("first", "second")))
vectors = {}
for i in range(0, len(texts), 8):
    batch = texts[i:i + 8]
    data = {"input": batch, "model": args.model, "truncate": False, "options": {"num_thread": 2}}
    request = urllib.request.Request(f"http://127.0.0.1:{args.port}/api/embed", json.dumps(data).encode(),
                                     {"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=60) as response:
        embeddings = json.load(response)["embeddings"]
    vectors.update(zip(batch, embeddings, strict=True))


def scope(text, guard=pattern):
    return [m.group() for m in guard.finditer(text.lower())]


def similarity(first, second):
    a, b = vectors[first], vectors[second]
    return sum(x * y for x, y in zip(a, b, strict=True)) / (math.hypot(*a) * math.hypot(*b))


scores = [(similarity(p["first"], p["second"]), p["reuse"] == "1",
           scope(p["first"]) == scope(p["second"])) for p in pairs]
print(f"{args.pairs} | Model {args.model} | {len(pairs)} synthetic pairs | {len(vectors[texts[0]])} dimensions")
print("guarded  cutoff  hits  wrong  hit_rate  wrong_per_hit  missed_reuse")
for guard in [False, True]:
    for cutoff in [.80, .85, .90, .92, .95, .97, .99]:
        hits = [good for score,good,safe in scores if score >= cutoff and (safe or not guard)]
        missed = sum(good for _,good,_ in scores) - sum(hits)
        wrong = hits.count(False)
        error = f"{wrong / len(hits):.1%}" if hits else "n/a"
        print(f"{str(guard):<9}{cutoff:>5.2f}{len(hits):>6}{wrong:>7}{len(hits)/len(pairs):>10.1%}{error:>15}{missed:>14}")
if baseline:
    print("\nGuard comparison at 0.95 using the same vectors")
    print("policy    correct_hits  wrong_hits  missed_reuse")
    for policy, guard in (("baseline", baseline), ("current", pattern)):
        hits = [good for pair, (score, good, _) in zip(pairs, scores, strict=True)
                if score >= .95 and scope(pair["first"], guard) == scope(pair["second"], guard)]
        print(f"{policy:<10}{sum(hits):>12}{hits.count(False):>12}{sum(g for _, g, _ in scores) - sum(hits):>14}")

print("\nIncorrect reuse at 0.95 before guard")
for pair, (score, good, safe) in zip(pairs, scores):
    if not good and score >= .95:
        print(f"{score:.4f}   {'kept' if safe else 'blocked'}   {pair['first']} | {pair['second']}")
