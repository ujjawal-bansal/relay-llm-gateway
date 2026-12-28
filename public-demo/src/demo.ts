// A tab owns its whole workspace. There is no shared admin session, log store or key.
import type { Config, Entry, Message, Point, Stats, Total } from './lib'
import guardSource from './cache-guards.regex?raw'

const at = Date.now()
const cfg: Config = {
  demo: true,
  role: 'ADMIN',
  fx: 85,
  threshold: 0.95,
  monthlySavings: 0,
  models: [
    { id: 'openai/gpt-oss-20b', provider: 'Groq', input: 0.17, output: 0.36 },
    { id: 'gemini-3.5-flash-lite', provider: 'Gemini', input: 0.3, output: 2.5 },
    { id: 'llama3.2', provider: 'Ollama', input: 0, output: 0 },
  ].map((model) => ({ model, enabled: true, health: 100, circuit: 'CLOSED' })),
  teams: [
    { name: 'Engineering', budget: 500, rpm: 600, spent: 0 },
    { name: 'Product', budget: 275, rpm: 120, spent: 0 },
    { name: 'Support', budget: 250, rpm: 240, spent: 0 },
    { name: 'Marketing', budget: 175, rpm: 60, spent: 0 },
  ],
  prompts: [
    {
      name: 'support-reply',
      version: 1,
      body: 'Answer support questions in a warm, concise voice.',
      created: at - 37 * 86400000,
    },
    {
      name: 'support-reply',
      version: 2,
      body: 'Start with a specific solution. Offer one next step.',
      created: at - 30 * 86400000,
    },
    {
      name: 'summarizer',
      version: 1,
      body: 'Summarize in three short bullets.',
      created: at - 40 * 86400000,
    },
  ],
  experiments: [{ name: 'support-reply', control: 1, variant: 2, percent: 50 }],
}
const samples = [
  [
    'Explain how an LLM gateway works.',
    'An LLM gateway sits between an app and its model providers. It checks the team key, masks sensitive data, enforces spending limits and streams the selected model’s answer back through one API.',
  ],
  [
    'Write a reply to a customer requesting a refund.',
    'Thanks for getting in touch. Please share your order reference in the secure support portal so we can check eligibility and confirm the refund timeline.',
  ],
  [
    'Explain a token bucket in one sentence.',
    'A token bucket refills at a fixed rate, letting a client spend accumulated tokens in bursts while limiting its long-term request rate.',
  ],
  [
    'Suggest three names for a developer analytics dashboard.',
    'Signal Desk, Traceboard, and Metric Lens.',
  ],
  [
    'Summarize the release notes in three bullet points.',
    '• Added streaming replies with usage estimates.\n• Introduced Redis budget reservations.\n• Added prompt version comparisons.',
  ],
  [
    'What is a circuit breaker?',
    'A circuit breaker temporarily stops calls to a failing service. After a cooldown it allows a few probes and restores traffic when the service recovers.',
  ],
  [
    'How can a gateway protect private information?',
    'It can mask identifiers before sending prompts to a provider, scrub logs and keep credentials on the server. Treat pattern-based redaction as a safeguard with limits.',
  ],
  [
    'When should a cache entry be reused?',
    'Reuse an answer only if the team, user context, prompt version and model match, and the new prompt has the same intent. Skip sensitive requests.',
  ],
]
const rows: Entry[] = []
const votes = new Map<string, number>()
const listeners = new Set<(entry: Entry) => void>()
let serial = 0,
  seed = 15329
const rand = () => (seed = (Math.imul(1664525, seed) + 1013904223) >>> 0) / 4294967296
const cost = (model: string, input: number, output: number) => {
  const m = cfg.models.find((r) => r.model.id === model)!.model
  return Math.round(1000 * (m.input * input + m.output * output))
}
function createSample(time: number, initial = -1): Entry {
  const model = cfg.models[initial >= 0 ? initial % 3 : Math.floor(rand() ** 1.5 * 3)].model
  const team = cfg.teams[initial >= 0 ? initial % 4 : Math.floor(rand() * 4)]
  const index = initial >= 0 ? initial % samples.length : Math.floor(rand() * samples.length)
  const [question, response] = samples[index]
  const prompt = index === 1 ? 'support-reply' : index === 4 ? 'summarizer' : ''
  const version = prompt === 'support-reply' ? (rand() > 0.5 ? 1 : 2) : prompt ? 1 : 0
  const template = cfg.prompts.find((p) => p.name === prompt && p.version === version)
  const messages = [{ role: 'user', content: question }]
  if (template) messages.unshift({ role: 'system', content: template.body })
  const error = initial >= 0 ? initial === 5 : rand() < 0.014
  const hit = !error && (initial >= 0 ? initial === 1 || initial === 4 : rand() < 0.246)
  const input = 80 + Math.floor(rand() * 3200),
    output = error ? 0 : 30 + Math.floor(rand() * 820)
  const charge = cost(model.id, input, output)
  return {
    time,
    team: team.name,
    model: model.id,
    requested: model.id,
    id: 'chatcmpl-sample-' + ++serial,
    latency: Math.round(hit ? 18 + rand() * 65 : 150 + rand() * 780 + (rand() < 0.017 ? 1100 : 0)),
    status: error ? 429 : 200,
    input,
    output,
    estimated: true,
    redactions: 0,
    cache: hit ? 'hit' : 'miss',
    score: hit ? 0.95 + rand() * 0.05 : rand() * 0.92,
    saved: hit ? charge : 0,
    cost: hit || error ? 0 : charge,
    query: { messages, prompt, version, max: 1024, temperature: 0 },
    response: error ? '' : response,
    reason: error ? 'Simulated provider rate limit' : '',
  }
}
for (let i = 0; i < 10; i++) rows.push(createSample(at - 1800 * (i + 1), i))
for (let i = 0; i < 2880; i++) {
  const n = Math.floor(
    (i < 48 ? 184 : i < 96 ? 158 : 15) *
      (1 + 0.32 * Math.sin(i * 0.29) + 0.22 * Math.cos(i * 0.69)) *
      (0.68 + rand() * 0.62),
  )
  for (let j = 0; j < n; j++)
    rows.push(createSample(at - 20000 - 1800000 * i - Math.floor((j * 1800000) / n)))
}
const monthStart = () => {
  const now = new Date()
  return Date.UTC(now.getUTCFullYear(), now.getUTCMonth(), 1)
}
function config() {
  const month = monthStart()
  const spent = new Map<string, number>()
  let savings = 0
  for (const row of rows) {
    if (row.time < month) break
    spent.set(row.team, (spent.get(row.team) || 0) + row.cost)
    savings += row.saved
  }
  return {
    ...cfg,
    monthlySavings: savings,
    teams: cfg.teams.map((t) => ({ ...t, spent: spent.get(t.name) || 0 })),
  }
}
function publish(e: Entry) {
  rows.unshift(e)
  if (rows.length > 90000) rows.pop()
  listeners.forEach((fn) => fn(e))
}
export function subscribe(fn: (entry: Entry) => void) {
  listeners.add(fn)
  return () => {
    listeners.delete(fn)
  }
}
if (typeof window !== 'undefined')
  window.setInterval(() => {
    if (!document.hidden) publish(createSample(Date.now()))
  }, 7100)
const total = (): Total => ({
  count: 0,
  latency: 0,
  hits: 0,
  misses: 0,
  cost: 0,
  saved: 0,
  errors: 0,
  positive: 0,
  negative: 0,
  reviewed: 0,
  wrong: 0,
})
const point = (time: number): Point => ({ ...total(), time, p50: 0, p99: 0, providers: {} })
function add(t: Total, e: Entry) {
  t.count++
  t.latency += e.latency
  t.cost += e.cost
  t.saved += e.saved
  if (e.status >= 400) t.errors++
  if (e.cache === 'miss') t.misses++
  const v = votes.get(e.id)
  if (v === 1) t.positive++
  if (v === -1) t.negative++
  if (e.cache === 'hit') {
    t.hits++
    if (v) t.reviewed++
    if (v === -1) t.wrong++
  }
}
function stats(hours: number, team: string): Stats {
  const span = hours * 3600000,
    end = Date.now() + 1,
    start = end - span
  const count = hours === 720 || hours === 1 ? 30 : hours === 168 ? 42 : 48,
    interval = span / count
  const points = Array.from({ length: count }, (_, i) => point(start + i * interval))
  const prior = Array.from({ length: count }, (_, i) => point(start - span + i * interval))
  const times = Array.from({ length: count }, (): number[] => [])
  const s: Stats = {
    current: total(),
    previous: total(),
    teams: {},
    models: {},
    prompts: {},
    points,
    prior,
  }
  for (const e of rows) {
    if (e.time < start - span) break
    if ((team && e.team !== team) || e.time >= end) continue
    const i = Math.floor((e.time - start) / interval)
    if (i < 0) {
      add(s.previous, e)
      add(prior[i + count], e)
      continue
    }
    add(s.current, e)
    add(points[i], e)
    times[i].push(e.latency)
    const provider = cfg.models.find((m) => m.model.id === e.model)!.model.provider
    const p = points[i].providers
    p[provider] = (p[provider] || 0) + 1
    add((s.teams[e.team] ??= total()), e)
    add((s.models[e.model] ??= total()), e)
    if (e.query.prompt) add((s.prompts[e.query.prompt + '@' + e.query.version] ??= total()), e)
  }
  times.forEach((v, i) => {
    v.sort((a, b) => a - b)
    points[i].p50 = v[Math.ceil(0.5 * v.length) - 1] || 0
    points[i].p99 = v[Math.ceil(0.99 * v.length) - 1] || 0
  })
  return s
}
const pii =
  /(?<![\w.%+-])[\w.%+-]+@[\w.-]+\.[a-z]{2,}|\b[A-Z]{5}\d{4}[A-Z]\b|(?<!\d)(?:\+?\d[ .()\-]?){9,18}\d(?!\d)/giu
const scrub = (s: string) => s.replace(pii, '[REDACTED]')
export async function localApi(path: string, data?: unknown, signal?: AbortSignal): Promise<unknown> {
  signal?.throwIfAborted()
  const [route, search] = path.split('?'),
    q = new URLSearchParams(search)
  const team = q.get('team') || '',
    hours = Number(q.get('hours') || 24)
  switch (route) {
    case 'config':
      return structuredClone(config())
    case 'stats':
      return stats(hours, team)
    case 'logs': {
      const m = q.get('model'),
        filter = q.get('filter'),
        before = +(q.get('before') || Date.now() + 1)
      const offset = Number(q.get('page') || 0) * 25
      const out = []
      let n = 0
      for (const e of rows) {
        if (e.time < before - hours * 3600000) break
        if (e.time >= before || (team && team !== e.team) || (m && m !== e.model)) continue
        if (
          (filter === 'errors' && e.status < 400) ||
          (filter === 'success' && e.status !== 200) ||
          (filter === 'cached' && e.cache !== 'hit')
        )
          continue
        if (n++ >= offset) out.push(e)
        if (out.length === 26) break
      }
      return out
    }
    case 'rating':
      return votes.get(q.get('id') || '') || 0
    case 'rate': {
      const { id, value } = data as { id: string; value: number }
      if (![1, -1].includes(value)) throw Error('Choose a rating')
      votes.set(id, value)
      return
    }
    case 'threshold': {
      const v = (data as { value: number }).value
      if (!(v >= 0.8 && v <= 1)) throw Error('Choose 80–100%')
      cfg.threshold = v
      return
    }
    case 'prompts': {
      const { name, body } = data as { name: string; body: string }
      if (!/^[\w-]{1,48}$/.test(name) || !body.trim() || body.length > 8000)
        throw Error('Use a short name with letters, digits, _ or - and up to 8,000 characters of text.')
      const p = {
        name,
        body: scrub(body),
        created: Date.now(),
        version: 1 + cfg.prompts.filter((p) => p.name === name).length,
      }
      cfg.prompts.push(p)
      return p
    }
    case 'experiments': {
      const split = data as Config['experiments'][number]
      if (
        split.control === split.variant ||
        !(split.percent >= 0 && split.percent <= 100) ||
        ![split.control, split.variant].every((v) =>
          cfg.prompts.some((p) => p.name === split.name && p.version === v),
        )
      )
        throw Error('Choose two different versions and a percentage from 0 to 100.')
      cfg.experiments = [...cfg.experiments.filter((s) => s.name !== split.name), split]
      return
    }
    default:
      throw Error('Unavailable in the public demo')
  }
}

const guard = new RegExp(
  guardSource
    .replace(/^\(\?x\)/, '')
    .replace(/#.*$/gm, '')
    .replace(/\s+/g, ''),
  'gi',
)
const cache: { scope: string; words: Map<string, number>; entry: Entry }[] = []
function vector(s: string) {
  const v = new Map<string, number>()
  for (const w of s.toLowerCase().split(/\s+/)) v.set(w, (v.get(w) || 0) + 1)
  const norm = Math.hypot(...v.values())
  for (const [k, n] of v) v.set(k, n / norm)
  return v
}
function similarity(a: Map<string, number>, b: Map<string, number>) {
  let value = 0
  for (const [word, weight] of a) value += weight * (b.get(word) || 0)
  return Math.min(1, value + 1e-12)
}
function simulate(s: string, provider: string, version: number) {
  const t = s.toLowerCase()
  const sample = samples.find((a) => a[0].toLowerCase() === t)
  const response =
    sample?.[1] ??
    (t.includes('gateway')
      ? samples[0][1]
      : t.includes('refund')
        ? samples[1][1]
        : t.includes('bucket')
          ? samples[2][1]
          : t.includes('circuit breaker')
            ? samples[5][1]
            : t.includes('redact')
              ? samples[6][1]
              : t.includes('cache')
                ? samples[7][1]
                : null)
  const reply =
    response ||
    'The gateway accepted this request and streamed the response through ' +
      provider +
      '. Your input was “' +
      s +
      '”.'
  const label = provider + (version ? ' · prompt v' + version : '')
  return label + ' · simulated reply\n\n' + reply
}
export function streamRequest(init: RequestInit) {
  const h = new Headers(init.headers),
    signal = init.signal
  const q = JSON.parse(String(init.body)) as {
    messages: Message[]
    model: string
    team: string
    max_tokens: number
    temperature: number
    relay_prompt: string
  }
  const now = Date.now()
  const id = 'chatcmpl-demo-' + ++serial
  const selected = cfg.models.find((r) => r.model.id === q.model)
  const last = q.messages.at(-1)?.content.trim() || ''
  if (
    !selected ||
    !last ||
    q.messages.some((m) => m.content.length > 16000) ||
    q.max_tokens < 1 ||
    q.max_tokens > 16384 ||
    !Number.isInteger(q.max_tokens) ||
    q.temperature < 0 ||
    q.temperature > 1
  )
    throw Error('Check the model, message length, temperature and token limit.')
  const split = cfg.experiments.find((s) => s.name === q.relay_prompt)
  const choices = cfg.prompts.filter((p) => p.name === q.relay_prompt)
  const template = split
    ? choices.find((p) => p.version === (rand() * 100 < split.percent ? split.variant : split.control))
    : choices.at(-1)
  let redactions = 0
  const clean = (s: string) =>
    s.replace(pii, () => {
      redactions++
      return '[REDACTED]'
    })
  const messages = q.messages.map((m) => ({ role: m.role, content: clean(m.content) }))
  if (template) messages.unshift({ role: 'system', content: template.body })
  const query = {
    messages,
    temperature: q.temperature,
    max: q.max_tokens,
    prompt: q.relay_prompt,
    version: template?.version || 0,
  }
  const force = h.get('X-Demo-Failure') === 'true'
  const eligible = h.get('X-Relay-Cache') === 'true' && !redactions && !force
  const scope = JSON.stringify([
    q.team,
    q.model,
    { ...query, messages: messages.slice(0, -1) },
    last.match(guard)?.map((t) => t.toLowerCase()),
  ])
  const words = vector(last)
  let matched: Entry | undefined,
    score = -1
  if (eligible)
    for (const row of cache) {
      if (scope !== row.scope || now - row.entry.time >= 86400000) continue
      const n = similarity(row.words, words)
      if (n > score) {
        score = n
        matched = n >= cfg.threshold ? row.entry : undefined
      }
    }
  const fail = force && h.get('X-Relay-Fallback') !== 'true'
  const route =
    force && !fail ? cfg.models.find((m) => m.model.provider !== selected.model.provider)! : selected
  const model = route.model.id
  const text = fail
    ? ''
    : (matched?.response ??
      simulate(last, route.model.provider, query.version).slice(0, q.max_tokens * 4))
  const input = matched?.input ?? messages.reduce((n, m) => n + 4 + Math.ceil(m.content.length / 4), 0)
  const output = Math.ceil(text.length / 4),
    charge = cost(model, input, output)
  const entry: Entry = {
    id,
    time: now,
    model,
    requested: q.model,
    query,
    team: q.team,
    input,
    output,
    status: fail ? 429 : 200,
    redactions,
    estimated: true,
    score,
    latency: 0,
    cache: matched ? 'hit' : eligible ? 'miss' : 'bypass',
    cost: fail || matched ? 0 : charge,
    saved: matched ? charge : 0,
    reason: fail
      ? 'Simulated provider rate limit'
      : force
        ? 'Fallback after ' + selected.model.provider + ' 429'
        : '',
    response: scrub(text),
  }
  if (fail) {
    publish(entry)
    throw Error('Simulated HTTP 429. Enable fallback to retry on another provider.')
  }
  const encoder = new TextEncoder()
  const parts = matched ? [text] : (text.match(/\S+\s*|\s+/g) ?? [])
  const stream = new ReadableStream<Uint8Array>({
    async start(controller) {
      const send = (value: unknown) =>
        controller.enqueue(encoder.encode('data: ' + JSON.stringify(value) + '\n\n'))
      let n = 0
      for (const content of parts) {
        await new Promise((resolve) => setTimeout(resolve, matched ? 18 : 36))
        signal?.throwIfAborted()
        n += content.length
        const tokens = Math.ceil(n / 4)
        send({
          id,
          model,
          choices: [{ delta: { content } }],
          relay: {
            estimated_tokens: input + tokens,
            estimated_cost_usd: matched ? 0 : cost(model, input, tokens) / 1e9,
          },
        })
      }
      entry.time = Date.now()
      entry.latency = entry.time - now
      if (eligible && !matched) {
        cache.unshift({ scope, words, entry })
        if (cache.length > 100) cache.pop()
      }
      publish(entry)
      send({
        id,
        model,
        choices: [],
        usage: { total_tokens: input + output },
        relay: { cost_usd: entry.cost / 1e9, cache: entry.cache },
      })
      controller.enqueue(encoder.encode('data: [DONE]\n\n'))
      controller.close()
    },
  })
  return new Response(stream, {
    headers: { 'Content-Type': 'text/event-stream', 'X-Request-Id': id, 'X-Relay-Cache': entry.cache },
  })
}
