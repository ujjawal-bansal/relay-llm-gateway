import { useEffect, useState, useCallback } from 'react'
import { createRoot } from 'react-dom/client'
import {
  ArrowUpRight,
  BookOpen,
  CalendarDays,
  ChartNoAxesCombined,
  ChevronsUpDown,
  Database,
  FileText,
  LayoutGrid,
  Menu,
  PanelLeftClose,
  PanelLeftOpen,
  Play,
  ScrollText,
  Settings2,
  SquareTerminal,
  Users,
  Wallet,
  X,
  Zap,
  Boxes,
  type LucideIcon,
} from 'lucide-react'
import '@fontsource-variable/inter/index.css'
import './style.css'
import {
  api,
  ApiError,
  type Config,
  type Entry,
  type Stats,
  ranges,
  options,
  Select,
  modelName,
} from './lib'
import { Metrics, Traffic, Breakdown, Logs } from './Overview'
import { Details, Playground, Prompts, Cache, Providers, Budgets, Docs, Settings } from './Panels'

const navigation: Record<string, LucideIcon> = {
  Overview: LayoutGrid,
  'Request logs': ScrollText,
  Analytics: ChartNoAxesCombined,
  Playground: SquareTerminal,
  Providers: Boxes,
  Prompts: FileText,
  'Semantic cache': Database,
  'Budgets & limits': Wallet,
  Documentation: BookOpen,
  Settings: Settings2,
}
const pages = Object.keys(navigation)
function currentPage() {
  return pages.find((p) => location.hash === '#' + p.toLowerCase().split(' ')[0]) || 'Overview'
}
function Brand() {
  return (
    <div className="brand">
      <img src="/relay.svg" alt="" />
      Relay
    </div>
  )
}
function App() {
  const [page, setPage] = useState(currentPage)
  const [cfg, setCfg] = useState<Config>()
  const [currency, changeCurrency] = useState(localStorage.currency || 'USD')
  const [stats, setStats] = useState<Stats>()
  const [team, setTeam] = useState('')
  const [hours, setHours] = useState('24')
  const [model, setModel] = useState('')
  const [filter, setFilter] = useState('')
  const [index, setIndex] = useState(0)
  const [before, setBefore] = useState(0)
  const [logs, setLogs] = useState<Entry[]>([])
  const [detail, setDetail] = useState<Entry>()
  const [replay, setReplay] = useState<Entry>()
  const [live, setLive] = useState(false)
  const [collapsed, setCollapsed] = useState(false)
  const [menu, setMenu] = useState(false)
  const [showWorkspace, setShowWorkspace] = useState(false)
  const [error, setError] = useState('')
  const [auth, setAuth] = useState(false)
  const [showPublicDemo, setShowPublicDemo] = useState(false)
  const [key, setKey] = useState('')
  const [rev, setRev] = useState(0)
  const refresh = useCallback(() => setRev((v) => v + 1), [])
  function failure(e: Error) {
    if (e.name === 'AbortError') return
    if (e instanceof ApiError && e.status === 401) {
      setShowPublicDemo(e.showPublicDemo)
      setCfg(undefined)
      setLogs([])
      setDetail(undefined)
      setReplay(undefined)
      setStats(undefined)
      setLive(false)
      setAuth(true)
    } else setError(e.message)
  }
  function navigate(p: string) {
    location.hash = p.toLowerCase().split(' ')[0]
    setPage(p)
    setMenu(false)
    setDetail(undefined)
    setError('')
    setShowWorkspace(false)
    setIndex(0)
    setBefore(0)
    setModel('')
    setFilter('')
    window.scrollTo(0, 0)
  }
  useEffect(() => {
    function hash() {
      setPage(currentPage())
      setDetail(undefined)
      setMenu(false)
    }
    function esc(e: KeyboardEvent) {
      if (e.key === 'Escape') {
        setDetail(undefined)
        setMenu(false)
        setShowWorkspace(false)
      }
    }
    window.addEventListener('hashchange', hash)
    window.addEventListener('keydown', esc)
    return () => {
      window.removeEventListener('hashchange', hash)
      window.removeEventListener('keydown', esc)
    }
  }, [])
  const params = new URLSearchParams({ team, hours }).toString()
  const ready = !!cfg
  const canInspect = ready && cfg.role !== 'VIEWER'
  const visible = (p: string) =>
    (canInspect || !['Request logs', 'Playground'].includes(p)) &&
    (cfg?.role === 'ADMIN' || p !== 'Prompts')
  useEffect(() => {
    if (ready && !visible(page)) navigate('Overview')
  }, [page, cfg?.role])
  useEffect(() => {
    if (auth) return
    const controller = new AbortController()
    const load = () => api<Config>('config', undefined, controller.signal).then(setCfg).catch(failure)
    load()
    const poll = setInterval(load, 30000)
    return () => {
      clearInterval(poll)
      controller.abort()
    }
  }, [rev, auth, page])
  useEffect(() => {
    if (!ready) return
    const controller = new AbortController()
    const load = () =>
      api<Stats>('stats?' + params, undefined, controller.signal)
        .then(setStats)
        .catch(failure)
    load()
    const poll = setInterval(load, 20000)
    return () => {
      clearInterval(poll)
      controller.abort()
    }
  }, [params, ready, rev, page])
  useEffect(() => {
    if (!canInspect) return
    const controller = new AbortController()
    const query = new URLSearchParams({
      model,
      filter,
      page: String(index),
      ...(before ? { before: String(before) } : {}),
    })
    const load = () =>
      api<Entry[]>('logs?' + params + '&' + query, undefined, controller.signal)
        .then(setLogs)
        .catch(failure)
    load()
    const poll = setInterval(load, 15000)
    return () => {
      controller.abort()
      clearInterval(poll)
    }
  }, [canInspect, params, rev, model, filter, index, before, page])
  useEffect(() => {
    if (!canInspect) return
    let ws: WebSocket,
      timer: number,
      closed = false
    function connect() {
      ws = new WebSocket((location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/live')
      ws.onopen = () => setLive(true)
      ws.onmessage = (event) => {
        const e: Entry = JSON.parse(event.data)
        if (index || before || (team && e.team !== team) || (model && e.model !== model)) return
        if (
          (filter === 'cached' && e.cache !== 'hit') ||
          (filter === 'errors' && e.status < 400) ||
          (filter === 'success' && e.status !== 200)
        )
          return
        setLogs((rows) => [e, ...rows.filter((r) => r.id !== e.id)].slice(0, 26))
      }
      ws.onclose = () => {
        if (!closed) {
          setLive(false)
          timer = window.setTimeout(connect, 2500)
        }
      }
    }
    connect()
    return () => {
      closed = true
      clearTimeout(timer)
      ws.close()
    }
  }, [canInspect, team, model, filter, index, before])
  async function login() {
    try {
      await api('login', { key })
      setKey('')
      setError('')
      setAuth(false)
    } catch (e) {
      setError((e as Error).message)
    }
  }
  if (!cfg || !stats)
    return (
      <main className="center">
        <section className="form stack">
          <Brand />
          {auth ? (
            <>
              <h2>Sign in to the gateway</h2>
              <input
                aria-label="Console key"
                type="password"
                placeholder="Console key"
                value={key}
                onChange={(e) => setKey(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === 'Enter') login()
                }}
              />
              <button className="primary" onClick={login}>
                Sign in
              </button>
              {showPublicDemo && (
                <div className="sample-link">
                  <p>Just looking around? Try the dashboard with simulated requests.</p>
                  <a href="https://relay-llm-gateway.gardendate256.chatgpt.site/" rel="noreferrer">
                    Explore the public demo <ArrowUpRight size={16} />
                  </a>
                </div>
              )}
            </>
          ) : error ? (
            <button
              onClick={() => {
                setError('')
                refresh()
              }}
            >
              Retry connection
            </button>
          ) : (
            <div className="muted">Connecting to gateway…</div>
          )}
          {error && <p className="bad">{error}</p>}
        </section>
      </main>
    )
  const money = (n: number, digits = 2) =>
    (currency === 'USD' ? '$' : '₹') +
    ((n / 1e9) * (currency === 'USD' ? 1 : cfg.fx)).toLocaleString(
      currency === 'USD' ? 'en-US' : 'en-IN',
      { minimumFractionDigits: digits, maximumFractionDigits: digits },
    )
  const filters = ['Overview', 'Request logs', 'Analytics', 'Semantic cache', 'Prompts'].includes(page)
  function reset() {
    setIndex(0)
    setBefore(0)
  }
  function nav(p: string) {
    if (!visible(p)) return null
    const Icon = navigation[p]
    return (
      <button
        key={p}
        className={page === p ? 'selected' : ''}
        title={p}
        onClick={() => {
          if (p === 'Playground') setReplay(undefined)
          navigate(p)
        }}
      >
        <Icon size={18} />
        <span>{p}</span>
        {p === 'Request logs' && live && <i className="dot" />}
      </button>
    )
  }
  const logProps = { cfg, money, live, open: setDetail }
  return (
    <div className={'shell ' + (collapsed ? 'collapsed ' : '') + (menu ? 'opened' : '')}>
      {menu && <div className="shade navshade" onClick={() => setMenu(false)} />}
      <aside>
        <div className="brandrow">
          <Brand />
          <button
            className="icon collapse"
            title={collapsed ? 'Expand sidebar' : 'Collapse sidebar'}
            onClick={() => {
              setCollapsed(!collapsed)
              setShowWorkspace(false)
            }}
          >
            {collapsed ? <PanelLeftOpen /> : <PanelLeftClose />}
          </button>
          <button className="icon mobile" onClick={() => setMenu(false)} aria-label="Close menu">
            <X />
          </button>
        </div>
        <button
          className="workspace"
          onClick={() => setShowWorkspace(!showWorkspace)}
          aria-expanded={showWorkspace}
        >
          <span className="workspaceicon">
            <Boxes size={19} />
          </span>
          <div>
            {cfg.demo ? 'Acme AI' : cfg.standalone ? 'Standalone' : 'Production'}
            <small>{cfg.demo ? 'Demo workspace' : cfg.role.toLowerCase() + ' access'}</small>
          </div>
          <ChevronsUpDown size={15} />
        </button>
        {showWorkspace && (
          <section className="popover stack">
            <b>{cfg.demo ? 'Demo workspace' : cfg.standalone ? 'Standalone' : 'Production'}</b>
            <p>
              {cfg.demo
                ? 'Explore sample traffic and simulate requests without API keys.'
                : cfg.standalone
                  ? 'This server keeps recent requests in memory. Restarts clear logs and reset budget counters.'
                : 'This workspace sends requests to configured providers.'}
            </p>
            <button onClick={() => navigate('Settings')}>Workspace settings</button>
          </section>
        )}
        <nav>
          <small>Monitor</small>
          {pages.slice(0, 3).map(nav)}
          <small>Gateway</small>
          {pages.slice(3, 8).map(nav)}
        </nav>
        <div className="bottom">
          <button className="savings" onClick={() => navigate('Semantic cache')}>
            <span>
              <Zap size={15} fill="currentColor" /> Cache savings <ArrowUpRight size={15} />
            </span>
            <strong>{money(cfg.monthlySavings)}</strong>
            <small>This month · All teams</small>
            <svg viewBox="0 0 200 60" width="100%" preserveAspectRatio="none" aria-hidden="true">
              {Array.from({ length: 23 }, (_, i) => (
                <path
                  key={i}
                  d={`M-10 ${18 + i * 2} C55 ${90 - i * 2},101 ${-15 + i * 5},150 ${28 + i * 0.85} S225 ${-50 + i * 3},235 ${25 + i}`}
                  fill="none"
                  stroke="#8966ff"
                  strokeWidth=".75"
                  opacity={0.28 + i * 0.014}
                />
              ))}
            </svg>
          </button>
          {pages.slice(8).map(nav)}
        </div>
      </aside>
      <main>
        <header>
          <div className="pagetitle">
            <button className="mobile icon" onClick={() => setMenu(true)} aria-label="Open menu">
              <Menu />
            </button>
            <h1>{page}</h1>
          </div>
          <div className="tools">
            {filters && (
              <>
                <Select
                  label="Team"
                  value={team}
                  onChange={(s) => {
                    reset()
                    setTeam(s)
                  }}
                  items={{ '': 'All teams', ...options(cfg.teams.map((t) => t.name)) }}
                  icon={Users}
                />
                <Select
                  label="Period"
                  value={hours}
                  onChange={(s) => {
                    reset()
                    setHours(s)
                  }}
                  icon={CalendarDays}
                  items={ranges}
                />
              </>
            )}
            {canInspect && page !== 'Playground' && (
              <button
                className="primary"
                onClick={() => {
                  setReplay(undefined)
                  navigate('Playground')
                }}
              >
                <Play size={15} /> Playground
              </button>
            )}
          </div>
        </header>
        {error && (
          <button className="notice bad" onClick={() => setError('')}>
            {error}
            <X size={15} />
          </button>
        )}
        {page === 'Overview' && (
          <>
            <Metrics stats={stats} money={money} hours={hours} />
            <div className="charts">
              <Traffic stats={stats} hours={hours} />
              <Breakdown stats={stats} cfg={cfg} money={money} />
            </div>
            {canInspect ? (
              <Logs {...logProps} logs={logs.slice(0, 7)} viewAll={() => navigate('Request logs')} />
            ) : (
              <Traffic stats={stats} latency hours={hours} />
            )}
          </>
        )}
        {canInspect && page === 'Request logs' && (
          <>
            <div className="tools">
              <Select
                label="Model"
                value={model}
                items={{
                  '': 'All models',
                  ...Object.fromEntries(cfg.models.map(({ model: m }) => [m.id, modelName(m.id)])),
                }}
                onChange={(s) => {
                  reset()
                  setModel(s)
                }}
              />
              <Select
                label="Status"
                value={filter}
                items={{ '': 'All statuses', success: 'Success', cached: 'Cached', errors: 'Errors' }}
                onChange={(s) => {
                  reset()
                  setFilter(s)
                }}
              />
            </div>
            <Logs {...logProps} logs={logs.slice(0, 25)} paused={index > 0} />
            <div className="tools">
              <button
                disabled={!index}
                onClick={() => {
                  if (index === 1) setBefore(0)
                  setIndex(index - 1)
                  window.scrollTo(0, 0)
                }}
              >
                Previous
              </button>
              Page {index + 1}
              <button
                disabled={logs.length <= 25}
                onClick={() => {
                  if (!index) setBefore(Date.now())
                  setIndex(index + 1)
                  window.scrollTo(0, 0)
                }}
              >
                Next
              </button>
            </div>
          </>
        )}
        {page === 'Analytics' && (
          <>
            <Metrics stats={stats} money={money} hours={hours} />
            <div className="charts">
              <Traffic stats={stats} latency hours={hours} />
              <Breakdown stats={stats} cfg={cfg} money={money} team />
            </div>
            <div className="charts">
              <Traffic stats={stats} hours={hours} />
              <Breakdown stats={stats} cfg={cfg} money={money} />
            </div>
          </>
        )}
        {canInspect && page === 'Playground' && (
          <Playground cfg={cfg} team={team} replay={replay} refresh={refresh} money={money} />
        )}
        {page === 'Budgets & limits' && <Budgets cfg={cfg} money={money} />}
        {page === 'Providers' && <Providers cfg={cfg} />}
        {page === 'Semantic cache' && (
          <Cache
            cfg={cfg}
            stats={stats}
            refresh={refresh}
            money={money}
            inspect={() => {
              navigate('Request logs')
              setFilter('cached')
            }}
          />
        )}
        {cfg.role === 'ADMIN' && page === 'Prompts' && (
          <Prompts money={money} cfg={cfg} stats={stats} refresh={refresh} />
        )}
        {page === 'Documentation' && <Docs cfg={cfg} />}
        {page === 'Settings' && (
          <Settings
            cfg={cfg}
            currency={currency}
            setCurrency={(v) => {
              localStorage.currency = v
              changeCurrency(v)
            }}
          />
        )}
      </main>
      {detail && (
        <Details
          entry={detail}
          close={() => setDetail(undefined)}
          cfg={cfg}
          money={money}
          replay={() => {
            setReplay(detail)
            navigate('Playground')
          }}
          refresh={refresh}
        />
      )}
    </div>
  )
}
createRoot(document.getElementById('root')!).render(<App />)
