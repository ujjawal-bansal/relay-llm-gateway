import { useState } from 'react'
import {
  Activity,
  ArrowDownRight,
  ArrowUpRight,
  ArrowRight,
  ChevronRight,
  CircleDollarSign,
  Clock3,
  Layers3,
  type LucideIcon,
} from 'lucide-react'
import { AreaChart, Area, ResponsiveContainer, XAxis, YAxis, CartesianGrid, Tooltip } from 'recharts'
import {
  type Stats,
  type Config,
  type Point,
  type Money,
  type Entry,
  number,
  avg,
  rate,
  percentage,
  Model,
  colors,
  Select,
} from './lib'

function Spark({ data, color, id }: { data: number[]; color: string; id: number }) {
  const hi = Math.max(...data),
    lo = Math.min(...data)
  const path = data.map((v, i) => [(i * 100) / (data.length - 1), 34 - (29 * (v - lo)) / (hi - lo || 1)])
  const d =
    path.reduce(
      (s, [x, y], i) =>
        i
          ? s +
            ' Q ' +
            path[i - 1].join(' ') +
            ' ' +
            [(x + path[i - 1][0]) / 2, (y + path[i - 1][1]) / 2].join(' ')
          : 'M ' + x + ' ' + y,
      '',
    ) +
    ' L ' +
    path.at(-1)?.join(' ')
  return (
    <svg viewBox="0 0 100 42" preserveAspectRatio="none" className="spark" aria-hidden="true">
      <defs>
        <linearGradient id={'spark' + id} x2="0" y2="1">
          <stop stopColor={color} stopOpacity=".23" />
          <stop offset="1" stopColor={color} stopOpacity="0" />
        </linearGradient>
      </defs>
      <path d={d + ' L100 42H0Z'} fill={'url(#spark' + id + ')'} />
      <path
        d={d}
        stroke={color}
        strokeWidth="1.8"
        strokeLinecap="round"
        fill="none"
        vectorEffect="non-scaling-stroke"
      />
    </svg>
  )
}

export function Metrics({ stats: s, money, hours }: { stats: Stats; money: Money; hours: string }) {
  const c = s.current,
    p = s.previous
  const cards: [string, LucideIcon, string, number, number, (t: Point) => number, string][] = [
    ['Total requests', Activity, number(c.count), c.count, p.count, (t) => t.count, colors[0]],
    ['Total cost', CircleDollarSign, money(c.cost), c.cost, p.cost, (t) => t.cost, colors[2]],
    ['Avg. latency', Clock3, number(avg(c)), avg(c), avg(p), avg, colors[1]],
    ['Cache hit rate', Layers3, percentage(rate(c)), rate(c), rate(p), rate, colors[3]],
  ]
  return (
    <div className="metrics">
      {cards.map(([title, Icon, value, now, prev, fn, color], i) => {
        const change = prev ? 100 * (now / prev - 1) : 0
        const Trend = change >= 0 ? ArrowUpRight : ArrowDownRight
        return (
          <section key={title} className="metric">
            <div>
              <span className="tint" style={{ color, background: color + '16' }}>
                <Icon size={17} />
              </span>
              {title}
            </div>
            <strong>
              {value}
              {i === 2 && <small> ms</small>}
            </strong>
            <Spark
              data={s.points.filter((_, idx) => idx % 2 || s.points.length === 30).map(fn)}
              color={color}
              id={i}
            />
            <footer>
              {prev ? (
                <span
                  className={
                    'trend ' +
                    (change === 0 ? 'neutral' : (i === 1 || i === 2) === change > 0 ? 'loss' : 'gain')
                  }
                >
                  <Trend size={13} strokeWidth={2.6} />
                  {percentage(Math.abs(change))}
                </span>
              ) : (
                '—'
              )}{' '}
              vs previous{' '}
              {
                ({ '1': 'hour', '24': '24h', '168': '7d', '720': '30d' } as Record<string, string>)[
                  hours
                ]
              }
            </footer>
          </section>
        )
      })}
    </div>
  )
}

export function Traffic({
  stats: s,
  latency = false,
  hours,
}: {
  stats: Stats
  latency?: boolean
  hours: string
}) {
  const [mode, setMode] = useState('providers')
  const series = latency
    ? ['p50', 'p99']
    : mode === 'total'
      ? ['Requests', 'Previous period']
      : Object.keys(
          s.points.reduce((a, p) => ({ ...a, ...p.providers }), {} as Record<string, number>),
        ).sort(
          (a, b) =>
            ['Groq', 'Gemini', 'Ollama', 'OpenAI', 'Anthropic'].indexOf(a) -
            ['Groq', 'Gemini', 'Ollama', 'OpenAI', 'Anthropic'].indexOf(b),
        )
  const date = (time: number) =>
    new Date(time).toLocaleString(
      'en-GB',
      Number(hours) > 24 ? { month: 'short', day: 'numeric' } : { hour: '2-digit', minute: '2-digit' },
    )
  const data = s.points.map((p, i) => ({
    ...p,
    ...Object.fromEntries(series.map((key) => [key, p.providers[key] || 0])),
    p50: p.p50,
    p99: p.p99,
    Requests: p.count,
    'Previous period': s.prior[i].count,
  }))
  const gradient = latency ? 'latency-' : 'volume-'
  const palette = latency
    ? [colors[0], colors[3]]
    : [colors[0], colors[1], colors[2], colors[3], colors[4]]
  return (
    <section className="traffic">
      <div className="panelhead">
        <h2>{latency ? 'Latency percentiles' : 'Request volume'}</h2>
        {latency ? (
          <span className="muted">Milliseconds</span>
        ) : (
          <Select
            label="Group requests"
            value={mode}
            items={{ providers: 'By provider', total: 'Compare periods' }}
            onChange={setMode}
          />
        )}
      </div>
      <div className="legend">
        {series.map((k, i) => (
          <span key={k}>
            <i style={{ background: palette[i] }} />
            {k}
          </span>
        ))}
      </div>
      <div className="graph">
        {!s.current.count ? (
          <div className="empty">No requests in this period</div>
        ) : (
          <ResponsiveContainer width="100%" height="100%">
            <AreaChart data={data} margin={{ top: 12, bottom: 0, left: 0, right: 10 }}>
              <defs>
                {series.map((k, i) => (
                  <linearGradient key={k} id={gradient + i} x1="0" x2="0" y1="0" y2="1">
                    <stop offset="0" stopColor={palette[i]} stopOpacity={i === 0 ? 0.22 : 0.16} />
                    <stop offset="1" stopColor={palette[i]} stopOpacity=".01" />
                  </linearGradient>
                ))}
              </defs>
              <CartesianGrid vertical={false} stroke="#e6e7ef" strokeDasharray="4 4" />
              <XAxis
                dataKey="time"
                tickFormatter={date}
                tickLine={false}
                axisLine={false}
                tickMargin={12}
                minTickGap={25}
                tick={{ fontSize: 11, fill: '#848898' }}
                height={30}
                ticks={data
                  .filter((_, i) => i % Math.ceil(data.length / 6) === 0 || i === data.length - 1)
                  .map((p) => p.time)}
              />
              <YAxis
                tickLine={false}
                axisLine={false}
                tick={{ fontSize: 11, fill: '#848898' }}
                tickMargin={8}
                width={42}
                allowDecimals={false}
                tickFormatter={(v) => (v >= 1000 ? Number((v / 1000).toFixed(1)) + 'k' : String(v))}
              />
              <Tooltip
                labelFormatter={(time) => new Date(Number(time)).toLocaleString()}
                contentStyle={{
                  borderRadius: 10,
                  border: '1px solid #ececf4',
                  boxShadow: '0 4px 20px #17143412',
                  fontSize: 12,
                }}
                cursor={{ stroke: '#b5abc9', strokeDasharray: '4 4' }}
              />
              {series.map((key, i) => (
                <Area
                  key={key}
                  type="monotone"
                  dataKey={key}
                  stroke={palette[i]}
                  strokeWidth={2.2}
                  fill={'url(#' + gradient + i + ')'}
                  activeDot={{ r: 4 }}
                  isAnimationActive={false}
                />
              ))}
            </AreaChart>
          </ResponsiveContainer>
        )}
      </div>
    </section>
  )
}

export function Breakdown({
  stats: s,
  cfg,
  money,
  team = false,
}: {
  stats: Stats
  cfg: Config
  money: Money
  team?: boolean
}) {
  const [mode, setMode] = useState(team ? 'teams' : 'models')
  const rows = Object.entries(mode === 'teams' ? s.teams : s.models).sort(
    ([, a], [, b]) => b.cost - a.cost,
  )
  return (
    <section className="breakdown">
      <div className="panelhead">
        <h2>Cost breakdown</h2>
        <Select
          label="Group costs"
          value={mode}
          onChange={setMode}
          items={{ models: 'By model', teams: 'By team' }}
        />
      </div>
      <div className="bars">
        {!rows.length ? (
          <div className="empty">No costs to show</div>
        ) : (
          rows.map(([name, data], i) => {
            const fraction = data.cost / (s.current.cost || 1)
            return (
              <div key={name} title={percentage(100 * fraction) + ' of spend'}>
                <div className="between">
                  {mode === 'teams' ? <b>{name}</b> : <Model id={name} cfg={cfg} />}
                  <b>{money(data.cost)}</b>
                </div>
                <div className="track">
                  <i style={{ width: fraction * 100 + '%', background: colors[i % colors.length] }} />
                </div>
              </div>
            )
          })
        )}
      </div>
    </section>
  )
}
function relative(ms: number) {
  const secs = Math.max(0, Math.floor((Date.now() - ms) / 1000))
  return secs < 5
    ? 'Just now'
    : secs < 60
      ? secs + 's ago'
      : secs < 3600
        ? Math.floor(secs / 60) + 'm ago'
        : secs < 86400
          ? Math.floor(secs / 3600) + 'h ago'
          : new Date(ms).toLocaleDateString()
}
export function Status({ entry: e }: { entry: Entry }) {
  const type = e.status !== 200 ? 'error' : e.cache === 'hit' ? 'cached' : 'success'
  return (
    <span className={'badge ' + type}>
      <i />
      {type === 'success' ? 'Success' : type === 'cached' ? 'Cached' : e.status + ' Error'}
    </span>
  )
}
export function Logs({
  logs,
  cfg,
  money,
  live,
  open,
  viewAll,
  paused,
}: {
  paused?: boolean
  logs: Entry[]
  cfg: Config
  money: Money
  live: boolean
  open: (e: Entry) => void
  viewAll?: () => void
}) {
  return (
    <section className="logs">
      <div className="panelhead">
        <h2>
          {viewAll ? 'Recent requests' : 'Request stream'}{' '}
          <span className={'live ' + (!live ? 'pending' : '')}>
            <i />
            {paused ? 'Paused' : live ? 'Demo feed' : 'Connecting'}
          </span>
        </h2>
        {viewAll && (
          <button className="link" onClick={viewAll}>
            View all <ArrowRight size={15} />
          </button>
        )}
      </div>
      <div className="scroll">
        <table>
          <thead>
            <tr>
              {['Model', 'Team', 'Status', 'Tokens', 'Latency', 'Cost', 'Time', ''].map((x) => (
                <th key={x}>{x}</th>
              ))}
            </tr>
          </thead>
          <tbody>
            {logs.map((e) => (
              <tr
                key={e.id}
                tabIndex={0}
                onKeyDown={(event) => {
                  if (event.key === 'Enter') open(e)
                }}
                onClick={() => open(e)}
              >
                <td>
                  <Model cfg={cfg} id={e.model} />
                </td>
                <td>{e.team}</td>
                <td>
                  <Status entry={e} />
                </td>
                <td>{number(e.input + e.output)}</td>
                <td>{number(e.latency)} ms</td>
                <td>{money(e.cost, 4)}</td>
                <td title={new Date(e.time).toLocaleString()} className="muted">
                  {relative(e.time)}
                </td>
                <td>
                  <ChevronRight size={15} />
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      {!logs.length && <div className="empty">No matching requests</div>}
    </section>
  )
}
