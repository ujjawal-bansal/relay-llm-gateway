import { streamRequest } from './demo'
import { useEffect, useRef, useState } from 'react'
import { ArrowRight, Check, Copy, Play, Plus, Square, ThumbsDown, ThumbsUp, X } from 'lucide-react'
import {
  api,
  type Entry,
  type Config,
  type Money,
  type Stats,
  Model,
  modelName,
  Select,
  options,
  number,
  avg,
  rate,
  percentage,
  logos,
} from './lib'
import { Status } from './Overview'

type Common = { cfg: Config; money: Money; refresh: () => void }

function Vote({ id, refresh }: { id: string; refresh: () => void }) {
  const [rating, set] = useState(0)
  const [error, fail] = useState('')
  useEffect(() => {
    api<number>('rating?id=' + encodeURIComponent(id))
      .then(set)
      .catch(() => {})
  }, [id])
  async function send(value: number) {
    try {
      await api('rate', { id, value })
      set(value)
      fail('')
      refresh()
    } catch (e) {
      fail((e as Error).message)
    }
  }
  return (
    <div className="tools">
      Rate response
      <button title="Correct" className={rating === 1 ? 'active' : ''} onClick={() => send(1)}>
        <ThumbsUp size={15} />
      </button>
      <button title="Incorrect" className={rating === -1 ? 'active' : ''} onClick={() => send(-1)}>
        <ThumbsDown size={15} />
      </button>
      {error && <span className="bad">{error}</span>}
    </div>
  )
}

export function Details({
  entry: e,
  cfg,
  close,
  replay,
  money,
  refresh,
}: Common & { entry: Entry; close: () => void; replay: () => void }) {
  return (
    <div className="shade" onClick={close}>
      <div
        role="dialog"
        aria-label="Request details"
        className="drawer stack"
        onClick={(event) => event.stopPropagation()}
      >
        <div className="between">
          <h2>Request details</h2>
          <button className="icon" title="Close" onClick={close}>
            <X />
          </button>
        </div>
        <div className="muted">
          {new Date(e.time).toLocaleString()}
          <br />
          {e.id}
        </div>
        <div className="between">
          <Model cfg={cfg} id={e.model} />
          <Status entry={e} />
        </div>
        <dl>
          {Object.entries({
            Team: e.team,
            Latency: number(e.latency) + ' ms',
            'Input / output': number(e.input) + ' / ' + number(e.output),
            Cost: money(e.cost, 6) + (e.estimated ? ' (est.)' : ''),
            Cache: e.cache + (e.score >= 0 ? ' · ' + percentage(e.score * 100) + ' match' : ''),
            'Redacted fields': e.redactions,
            ...(e.query.prompt ? { Prompt: e.query.prompt + ' v' + e.query.version } : {}),
          }).map(([k, v]) => (
            <div key={k} className="between">
              <dt>{k}</dt>
              <dd>{v}</dd>
            </div>
          ))}
        </dl>
        {e.reason && <div className="notice">{e.reason}</div>}
        {e.query.messages.map((m, i) => (
          <div key={i}>
            <small>{m.role}</small>
            <pre>{m.content}</pre>
          </div>
        ))}
        {e.response && (
          <>
            <div>
              <small>Response</small>
              <pre>{e.response}</pre>
            </div>
            <Vote id={e.id} refresh={refresh} />
          </>
        )}
        <button className="primary" onClick={replay}>
          <Play size={16} /> Replay in playground
        </button>
      </div>
    </div>
  )
}

export function Playground({
  cfg,
  replay,
  team,
  money,
  refresh,
}: Common & { replay?: Entry; team: string }) {
  const models = cfg.models.filter((m) => m.enabled).map((m) => m.model.id)
  const [model, setModel] = useState(replay && models.includes(replay.model) ? replay.model : models[0])
  const [owner, setOwner] = useState(replay?.team || team || cfg.teams[0].name)
  const [messages, setMessages] = useState(
    replay?.query.messages || [{ role: 'user', content: 'Explain how an LLM gateway works.' }],
  )
  const [max, setMax] = useState(replay?.query.max || 512)
  const [temperature, setTemp] = useState(replay?.query.temperature ?? 0)
  const [prompt, setPrompt] = useState('')
  const [cache, enable] = useState(false)
  const [force, setForce] = useState(false)
  const [fallback, route] = useState(true)
  const [output, setOutput] = useState('')
  const [status, setStatus] = useState('')
  const [id, setId] = useState('')
  const [error, fail] = useState('')
  const [busy, setBusy] = useState(false)
  const controller = useRef<AbortController | null>(null)
  useEffect(() => () => controller.current?.abort(), [])
  async function run() {
    setBusy(true)
    fail('')
    setStatus('Connecting…')
    setOutput('')
    setId('')
    controller.current = new AbortController()
    const start = performance.now()
    try {
      const res = streamRequest({
        method: 'POST',
        signal: controller.current.signal,
        headers: {
          'Content-Type': 'application/json',
          'X-Relay-Console': '1',
          'X-Relay-Cache': String(cache),
          'X-Relay-Fallback': String(fallback),
          'X-Demo-Failure': String(force),
        },
        body: JSON.stringify({
          model,
          team: owner,
          messages,
          stream: true,
          stream_options: { include_usage: true },
          max_tokens: max,
          temperature,
          relay_prompt: prompt,
        }),
      })
      if (!res.ok) throw new Error((await res.json()).error.message)
      const reader = res.body!.pipeThrough(new TextDecoderStream()).getReader()
      let pending = '',
        done = false
      while (true) {
        const chunk = await reader.read()
        if (chunk.done) break
        const lines = (pending + chunk.value).split('\n')
        pending = lines.pop() || ''
        for (const line of lines) {
          if (!line.startsWith('data: ')) continue
          if (line === 'data: [DONE]') {
            done = true
            continue
          }
          const frame = JSON.parse(line.slice(6))
          if (frame.error) throw new Error(frame.error.message)
          const delta = frame.choices[0]?.delta?.content
          if (delta) setOutput((v) => v + delta)
          if (frame.relay)
            setStatus(
              [
                frame.model,
                frame.usage
                  ? frame.usage.total_tokens + ' tokens'
                  : '~' + frame.relay.estimated_tokens + ' tokens',
                money((frame.relay.cost_usd ?? frame.relay.estimated_cost_usd) * 1e9, 6),
                Math.round(performance.now() - start) + ' ms',
                frame.relay.cache === 'hit' ? 'Cache hit' : '',
              ]
                .filter(Boolean)
                .join(' · '),
            )
        }
      }
      if (!done) throw new Error('Stream interrupted')
      setId(res.headers.get('X-Request-Id') || '')
    } catch (e) {
      setStatus('')
      fail((e as Error).name === 'AbortError' ? 'Request stopped' : (e as Error).message)
    } finally {
      setBusy(false)
      refresh()
    }
  }
  return (
    <>
      {cfg.demo && (
        <div className="notice">
          Run a prompt twice with caching on, or simulate a 429 to test fallback. Use sample text only.
        </div>
      )}
      {replay && (
        <div className="notice">
          Replaying redacted messages from {replay.model}. Choose another model to compare responses.
        </div>
      )}
      <div className="split">
        <section className="form stack">
          <h2>Request</h2>
          <div className="fields">
            <label>
              Model
              <Select
                label="Playground model"
                items={Object.fromEntries(models.map((id) => [id, modelName(id)]))}
                value={model || 'None configured'}
                onChange={setModel}
              />
            </label>
            <label>
              Team
              <Select
                label="Playground team"
                items={options(cfg.teams.map((t) => t.name))}
                value={owner}
                onChange={setOwner}
              />
            </label>
          </div>
          <label>
            System prompt
            <Select
              label="System prompt"
              items={{ '': 'No additional prompt', ...options(cfg.prompts.map((p) => p.name)) }}
              value={prompt}
              onChange={setPrompt}
            />
          </label>
          {messages.map((m, i) => (
            <label key={i}>
              {m.role === 'user' ? 'User message' : m.role}
              <textarea
                rows={m.role === 'user' ? 5 : 3}
                value={m.content}
                onChange={(e) =>
                  setMessages(
                    messages.map((original, j) =>
                      i === j ? { ...original, content: e.target.value } : original,
                    ),
                  )
                }
              />
            </label>
          ))}
          <div className="fields">
            <label>
              Max tokens
              <input
                type="number"
                min={1}
                max={16384}
                value={max}
                onChange={(e) => setMax(+e.target.value)}
              />
            </label>
            <label>
              Temperature
              <input
                type="number"
                step=".1"
                min="0"
                max="1"
                value={temperature}
                onChange={(e) => setTemp(+e.target.value)}
              />
            </label>
          </div>
          <div className="tools">
            <label>
              <input type="checkbox" checked={cache} onChange={(e) => enable(e.target.checked)} />{' '}
              Semantic cache
            </label>
            <label>
              <input type="checkbox" checked={fallback} onChange={(e) => route(e.target.checked)} />{' '}
              Allow fallback
            </label>
            <label>
              <input type="checkbox" checked={force} onChange={(e) => setForce(e.target.checked)} />{' '}
              Simulate 429
            </label>
          </div>
          <button
            className="primary"
            disabled={!model || !messages.at(-1)?.content.trim()}
            onClick={() => (busy ? controller.current?.abort() : run())}
          >
            {busy ? (
              <>
                <Square size={15} />
                Stop
              </>
            ) : (
              <>
                <Play size={15} />
                Run request
              </>
            )}
          </button>
        </section>
        <section className="form stack">
          <h2>Response</h2>
          {status && <p className="muted">{status}</p>}
          {error && <p className="bad">{error}</p>}
          {output ? (
            <pre>{output}</pre>
          ) : (
            !busy && !error && <div className="empty">Run a request to see the streamed response.</div>
          )}
          {id && <Vote id={id} refresh={refresh} />}
          {replay && (
            <>
              <h3>Original response</h3>
              <pre>{replay.response || replay.reason}</pre>
            </>
          )}
        </section>
      </div>
    </>
  )
}

export function Prompts({ cfg, money, stats, refresh }: Common & { stats: Stats }) {
  const names = [...new Set(cfg.prompts.map((p) => p.name))]
  const [selected, select] = useState(names[0] || '')
  const [name, setName] = useState('')
  const [body, setBody] = useState('')
  const [message, set] = useState('')
  const versions = cfg.prompts.filter((p) => p.name === selected).reverse()
  const split = cfg.experiments.find((e) => e.name === selected)
  async function save() {
    try {
      const result = await api<{ name: string; version: number }>('prompts', {
        name: selected || name,
        body,
      })
      refresh()
      select(result.name)
      setBody('')
      set('Saved v' + result.version)
    } catch (e) {
      set((e as Error).message)
    }
  }
  return (
    <div className="split">
      <section className="form stack">
        <div className="between">
          <h2>Prompt library</h2>
          <button
            onClick={() => {
              select('')
              setName('')
              setBody('')
              set('')
            }}
          >
            <Plus size={15} />
            New prompt
          </button>
        </div>
        <Select
          value={selected}
          onChange={(v) => {
            select(v)
            setBody('')
            set('')
          }}
          label="Prompt name"
          items={{ '': 'Create prompt', ...options(names) }}
        />
        {!selected && (
          <label>
            Name
            <input value={name} placeholder="support-reply" onChange={(e) => setName(e.target.value)} />
          </label>
        )}
        <label>
          System instructions
          <textarea
            rows={5}
            value={body}
            onChange={(e) => setBody(e.target.value)}
            placeholder="Write a new version or edit an existing one."
          />
        </label>
        <button className="primary" disabled={!body.trim() || !(selected || name.trim())} onClick={save}>
          Save new version
        </button>
        {message && <p>{message}</p>}
        {versions.length >= 2 && (
          <form
            key={selected + versions.length}
            className="stack"
            onSubmit={async (e) => {
              e.preventDefault()
              const data = new FormData(e.currentTarget)
              try {
                await api('experiments', {
                  name: selected,
                  control: Number(data.get('control')),
                  variant: Number(data.get('variant')),
                  percent: Number(data.get('percent')),
                })
                refresh()
                set('Traffic split saved')
              } catch (err) {
                set((err as Error).message)
              }
            }}
          >
            <h3>A/B test</h3>
            <div className="fields">
              {['control', 'variant'].map((key, i) => (
                <label key={key}>
                  {i ? 'Variant' : 'Control'}
                  <select
                    name={key}
                    defaultValue={
                      i ? split?.variant || versions[0].version : split?.control || versions[1].version
                    }
                  >
                    {versions.map((p) => (
                      <option key={p.version} value={p.version}>
                        v{p.version}
                      </option>
                    ))}
                  </select>
                </label>
              ))}
            </div>
            <label>
              Traffic to variant (%)
              <input
                type="number"
                name="percent"
                min="0"
                max="100"
                defaultValue={split?.percent ?? 50}
                required
              />
            </label>
            <button>Save traffic split</button>
          </form>
        )}
      </section>
      <section className="form stack">
        <h2>Version history</h2>
        {!versions.length && <p>Save a prompt to start tracking cost, latency and ratings.</p>}
        {versions.map((p) => {
          const t = stats.prompts[p.name + '@' + p.version]
          return (
            <div className="version" key={p.version}>
              <div className="between">
                <b>
                  v{p.version} · {new Date(p.created).toLocaleDateString()}
                </b>
                <button onClick={() => setBody(p.body)}>Edit as new</button>
              </div>
              <pre>{p.body}</pre>
              <p>
                {t
                  ? number(t.count) +
                    ' requests · ' +
                    money(t.cost, 4) +
                    ' · ' +
                    avg(t) +
                    ' ms avg · ' +
                    t.positive +
                    ' positive / ' +
                    t.negative +
                    ' negative'
                  : 'No requests in this period'}
              </p>
            </div>
          )
        })}
      </section>
    </div>
  )
}

export function Cache({
  cfg,
  stats,
  refresh,
  money,
  inspect,
}: Common & { stats: Stats; inspect: () => void }) {
  const [threshold, set] = useState(Math.round(cfg.threshold * 100))
  const [message, notify] = useState('')
  const t = stats.current
  return (
    <div className="split">
      <section className="form stack">
        <h2>Cache performance</h2>
        <dl>
          {Object.entries({
            'Cache hit rate': percentage(rate(t)),
            'Estimated savings': money(t.saved),
            'Hits / misses': number(t.hits) + ' / ' + number(t.misses),
            'Reviewed hits': number(t.reviewed),
            'Incorrect among reviewed': t.reviewed
              ? percentage((t.wrong / t.reviewed) * 100)
              : 'No ratings',
          }).map(([key, v]) => (
            <div key={key} className="between">
              <dt>{key}</dt>
              <dd>{v}</dd>
            </div>
          ))}
        </dl>
        {cfg.role !== 'VIEWER' && (
          <button onClick={inspect}>
            Inspect cached requests <ArrowRight size={15} />
          </button>
        )}
      </section>
      <section className="form stack">
        <h2>Similarity threshold</h2>
        <p>
          Higher thresholds require closer matches. Rate cached answers in request details to measure the
          error rate among reviewed hits.
        </p>
        <label>
          Minimum cosine similarity · {threshold}%
          <input
            type="range"
            disabled={cfg.role !== 'ADMIN'}
            min="80"
            max="100"
            value={threshold}
            onChange={(e) => set(+e.target.value)}
          />
        </label>
        {cfg.role === 'ADMIN' && (
          <button
            className="primary"
            onClick={async () => {
              try {
                await api('threshold', { value: threshold / 100 })
                refresh()
                notify('Threshold saved')
              } catch (e) {
                notify((e as Error).message)
              }
            }}
          >
            Save threshold
          </button>
        )}
        {message && <p>{message}</p>}
        <p>
          Opt in with <code>X-Relay-Cache: true</code>. Entries expire after 24 hours. Sensitive requests
          bypass the cache.{' '}
          {cfg.demo
            ? 'The demo uses word overlap for local simulation.'
            : 'Embeddings require a configured Ollama endpoint.'}
        </p>
      </section>
    </div>
  )
}

export function Providers({ cfg }: { cfg: Config }) {
  return (
    <section className="form stack">
      <h2>Model routes</h2>
      <p>These sample routes show simulated provider health. Rates are in USD per million tokens.</p>
      <div className="scroll">
        <table>
          <thead>
            <tr>
              {['Provider', 'Model', 'Health', 'Breaker', 'Input', 'Output'].map((k) => (
                <th key={k}>{k}</th>
              ))}
            </tr>
          </thead>
          <tbody>
            {cfg.models.map(({ model: m, enabled, health, circuit }) => (
              <tr key={m.id}>
                <td>
                  <span className="model">
                    <img src={logos[m.provider]} alt="" />
                    {m.provider}
                  </span>
                </td>
                <td>{m.id}</td>
                <td>{enabled ? health + '/100' : 'Disabled'}</td>
                <td>{enabled ? circuit : '—'}</td>
                <td>${m.input}</td>
                <td>${m.output}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <p>
        Configure provider keys, model IDs and prices in the server environment. Credentials stay on the
        gateway.
      </p>
    </section>
  )
}
export function Budgets({ cfg, money }: Pick<Common, 'cfg' | 'money'>) {
  return (
    <section className="form stack">
      <h2>Monthly usage</h2>
      <p>
        Spend includes active reservations. Limits reset on the first day of each month at 00:00 UTC.
      </p>
      {cfg.teams.map((t) => (
        <div className="budget" key={t.name}>
          <div className="between">
            <b>{t.name}</b>
            <span>
              {money(t.spent)} of {money(t.budget * 1e9)}
            </span>
          </div>
          <div className="track">
            <i style={{ width: Math.min(100, t.spent / t.budget / 1e7) + '%' }} />
          </div>
          <p>
            {t.rpm} requests per minute · {percentage(t.spent / t.budget / 1e7)} used
          </p>
        </div>
      ))}
      <p>
        Manage team keys, budgets and rate limits in <code>RELAY_TEAMS</code> on the gateway.
      </p>
    </section>
  )
}
export function Docs({ cfg }: { cfg: Config }) {
  const [copied, set] = useState(false)
  const url = 'http://127.0.0.1:3000/v1'
  return (
    <section className="form stack">
      <h2>Connect to a local gateway</h2>
      <p>
        This public demo runs in your browser.{' '}
        <a
          href="https://github.com/ujjawal-bansal/relay-llm-gateway#quick-start"
          target="_blank"
          rel="noopener noreferrer"
        >
          Start the Java gateway locally
        </a>{' '}
        to use the SDK example below. For example, Groq runs <code>openai/gpt-oss-20b</code> using your
        Groq account.
      </p>
      <div className="tools">
        <code>{url}</code>
        <button
          onClick={async () => {
            await navigator.clipboard.writeText(url)
            set(true)
          }}
        >
          {copied ? <Check size={15} /> : <Copy size={15} />} {copied ? 'Copied' : 'Copy URL'}
        </button>
      </div>
      <pre>
        {'from openai import OpenAI\nimport os\n\nclient = OpenAI(base_url="' +
          url +
          '", api_key=' +
          (cfg.demo ? '"demo"' : 'os.environ["RELAY_KEY"]') +
          ')\nstream = client.chat.completions.create(\n    model="' +
          (cfg.models.find((m) => m.enabled)?.model.id || 'openai/gpt-oss-20b') +
          '",\n    messages=[{"role": "user", "content": "Hello"}],\n    stream=True,\n)\nfor event in stream:\n    print(event.choices[0].delta.content or "", end="")'}
      </pre>
      <h3>Request controls</h3>
      <p>
        Set <code>X-Relay-Cache: true</code> to enable semantic caching or{' '}
        <code>X-Relay-Fallback: false</code> to keep a request on one provider.
      </p>
      <p>
        Pass <code>relay_prompt</code> and an optional <code>relay_version</code> in{' '}
        <code>extra_body</code>. Set a stable <code>user</code> value for consistent experiment
        assignment.
      </p>
      {cfg.demo && (
        <p>
          Demo traffic is simulated. Set RELAY_MODE to live and configure the server to use provider
          accounts.
        </p>
      )}
    </section>
  )
}
export function Settings({
  cfg,
  currency,
  setCurrency,
}: {
  cfg: Config
  currency: string
  setCurrency: (v: string) => void
}) {
  return (
    <section className="form stack">
      <h2>Workspace settings</h2>
      <p>
        {cfg.demo
          ? 'Sample data and simulated providers are enabled. Refresh this page to reset your local demo.'
          : 'Production workspace. Team keys and provider access are managed on the server.'}
      </p>
      <label>
        Display currency
        <Select
          label="Display currency"
          value={currency}
          onChange={setCurrency}
          items={{ USD: 'USD · US dollar', INR: 'INR · Indian rupee' }}
        />
      </label>
      <p>1 USD = ₹{cfg.fx} at the configured rate. Budget accounting uses USD.</p>
      {!cfg.demo && (
        <button
          onClick={async () => {
            await api('logout', {})
            location.reload()
          }}
        >
          Sign out
        </button>
      )}
    </section>
  )
}
