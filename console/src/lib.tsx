import { ChevronDown, type LucideIcon } from 'lucide-react'
import openai from '@lobehub/icons-static-svg/icons/openai.svg'
import claude from '@lobehub/icons-static-svg/icons/claude-color.svg'
import groq from '@lobehub/icons-static-svg/icons/groq.svg'
import gemini from '@lobehub/icons-static-svg/icons/gemini-color.svg'
import ollama from '@lobehub/icons-static-svg/icons/ollama.svg'

export const logos: Record<string, string> = {
  Relay: '/relay.svg',
  OpenAI: openai,
  Anthropic: claude,
  Groq: groq,
  Gemini: gemini,
  Ollama: ollama,
}
export const colors = ['#7050f8', '#3295ff', '#15b89a', '#f5a341', '#ed70aa', '#64748b']
export const ranges: Record<string, string> = {
  1: 'Last hour',
  24: 'Last 24 hours',
  168: 'Last 7 days',
  720: 'Last 30 days',
}
export type Prompt = { name: string; version: number; body: string; created: number }
export type Experiment = { name: string; control: number; variant: number; percent: number }
export type Config = {
  role: 'ADMIN' | 'OPERATOR' | 'VIEWER'
  monthlySavings: number
  demo: boolean
  standalone: boolean
  fx: number
  threshold: number
  models: {
    model: { id: string; provider: string; input: number; output: number }
    enabled: boolean
    health: number
    circuit: string
  }[]
  teams: { name: string; budget: number; rpm: number; spent: number }[]
  prompts: Prompt[]
  experiments: Experiment[]
}
export type Total = {
  cost: number
  count: number
  errors: number
  latency: number
  hits: number
  misses: number
  saved: number
  positive: number
  negative: number
  wrong: number
  reviewed: number
}
export type Point = Total & { time: number; p50: number; p99: number; providers: Record<string, number> }
export type Stats = {
  points: Point[]
  prior: Point[]
  current: Total
  previous: Total
  teams: Record<string, Total>
  models: Record<string, Total>
  prompts: Record<string, Total>
}
export type Message = { role: string; content: string }
export type Entry = {
  id: string
  time: number
  team: string
  model: string
  requested: string
  latency: number
  status: number
  input: number
  output: number
  cost: number
  saved: number
  cache: string
  score: number
  redactions: number
  estimated: boolean
  query: { messages: Message[]; max: number; temperature: number; prompt: string; version: number }
  response: string
  reason: string
}
export type Money = (value: number, digits?: number) => string
export const number = (x: number) => x.toLocaleString('en-US')
export const avg = (t: Total) => Math.round(t.latency / (t.count || 1))
export const rate = (t: Total) => (100 * t.hits) / (t.hits + t.misses || 1)
export const percentage = (x: number) => x.toFixed(1) + '%'
export const provider = (cfg: Config, id: string) =>
  cfg.models.find((m) => m.model.id === id)?.model.provider || ''
export const modelName = (id: string) =>
  (
    ({
      'gpt-4o': 'GPT-4o',
      'claude-sonnet-4-6': 'Claude Sonnet 4.6',
      'openai/gpt-oss-20b': 'Groq · GPT-OSS 20B',
      'gemini-3.5-flash-lite': 'Gemini 3.5 Flash-Lite',
      'gpt-4o-mini': 'GPT-4o mini',
      'llama3.2': 'Llama 3.2',
    }) as Record<string, string>
  )[id] || id
export function Model({ cfg, id }: { cfg: Config; id: string }) {
  const p = provider(cfg, id)
  return (
    <span className="model" title={id}>
      {logos[p] && <img src={logos[p]} alt={p} />}
      {modelName(id)}
    </span>
  )
}
export function Select({
  value,
  onChange,
  items,
  icon: Icon,
  label,
}: {
  value: string
  onChange: (s: string) => void
  items: Record<string, string>
  icon?: LucideIcon
  label: string
}) {
  return (
    <label className="select">
      {Icon && <Icon size={16} />}
      <span>{items[value] || value}</span>
      <ChevronDown size={14} />
      <select aria-label={label} value={value} onChange={(e) => onChange(e.target.value)}>
        {Object.entries(items).map(([k, v]) => (
          <option key={k} value={k}>
            {v}
          </option>
        ))}
      </select>
    </label>
  )
}
export const options = (values: string[]) => Object.fromEntries(values.map((v) => [v, v]))
export class ApiError extends Error {
  constructor(
    public status: number,
    message: string,
    public showPublicDemo = false,
  ) {
    super(message)
  }
}
export async function api<T = void>(path: string, data?: unknown, signal?: AbortSignal): Promise<T> {
  const res = await fetch('/console/' + path, {
    method: data === undefined ? 'GET' : 'POST',
    headers: { 'Content-Type': 'application/json', 'X-Relay-Console': '1' },
    body: JSON.stringify(data),
    signal,
  })
  const value = await res.text()
  let json
  try {
    json = value ? JSON.parse(value) : null
  } catch {
    throw new Error('Gateway returned an unexpected response')
  }
  if (!res.ok)
    throw new ApiError(
      res.status,
      json?.error?.message || 'Request failed',
      res.headers.get('X-Relay-Public-Demo') === '1',
    )
  return json
}
