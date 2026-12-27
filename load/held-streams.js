// CapacityIT supplies a new loopback gateway, credential and controlled provider.
// One VU schedules independent asynchronous requests. Every request has its own socket.
import http from 'k6/http'
import { check } from 'k6'
import { Counter, Trend } from 'k6/metrics'

const base = __ENV.RELAY_FIXTURE_URL
const total = Number(__ENV.STREAMS)
const ramp = Number(__ENV.OPEN_PER_SEC)
const batch = Number(__ENV.OPEN_BATCH)
const rounds = Number(__ENV.PULSE_ROUNDS)
if (!/^http:\/\/localhost:\d+$/.test(base) || !__ENV.RELAY_FIXTURE_KEY)
  throw new Error('Launch this test with CapacityIT and CAPACITY_DRIVER=k6')

const wall = new Trend('wall_overhead', true)
const duration = new Trend('stream_overhead', true)
const verified = new Counter('verified_streams')
const concurrent = new Trend('requests_in_flight')
export const options = {
  scenarios: {
    capacity: { executor: 'per-vu-iterations', vus: 1, iterations: 1, maxDuration: '4m' },
  },
  noConnectionReuse: true,
  thresholds: {
    checks: ['rate==1'],
    http_req_failed: ['rate==0'],
    http_reqs: ['count==' + total],
    verified_streams: ['count==' + total],
    requests_in_flight: ['max==' + total],
  },
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
}

const payload = JSON.stringify({
  model: 'gpt-4o',
  messages: [{ role: 'user', content: 'barrier' }],
  stream: true,
  stream_options: { include_usage: true },
})
const params = {
  headers: {
    Authorization: 'Bearer ' + __ENV.RELAY_FIXTURE_KEY,
    'Content-Type': 'application/json',
    'X-Relay-Fallback': 'false',
    'X-Relay-Cache': 'false',
  },
  redirects: 0,
  timeout: '240s',
}

function holdTime(body) {
  const frames = body.split('\n\n')
  if (frames.pop() !== '' || frames.pop() !== 'data: [DONE]' || frames.length !== rounds + 4)
    return null
  const chunks = frames.map((frame) => {
    if (!frame.startsWith('data: ')) throw new Error('Invalid SSE frame')
    return JSON.parse(frame.slice(6))
  })
  const first = chunks[0]
  if (!first.id || chunks.some((c) => c.id !== first.id || c.model !== 'gpt-4o')) return null
  if (first.choices[0].delta.content !== 'first') return null
  for (let i = 1; i <= rounds; i++) {
    const content = chunks[i].choices[0].delta.content
    if (!content.startsWith('pulse=' + i + '@')) return null
  }
  const marker = chunks[rounds + 1].choices[0].delta.content.match(
    /^duration=([0-9.]+);start=[0-9.]+$/,
  )
  if (chunks[rounds + 2].choices[0].finish_reason !== 'stop') return null
  const last = chunks[rounds + 3]
  if (
    last.usage.prompt_tokens !== 4 ||
    last.usage.completion_tokens !== 3 ||
    last.usage.total_tokens !== 7 ||
    last.relay.cache !== 'bypass' ||
    last.relay.estimated !== false
  )
    return null
  return marker && Number(marker[1])
}

let inFlight = 0
async function openStream() {
  const start = Date.now()
  const response = http.asyncRequest('POST', base + '/v1/chat/completions', payload, params)
  concurrent.add(++inFlight)
  const res = await response
  const elapsed = Date.now() - start
  concurrent.add(--inFlight)
  let held = null
  try {
    if (res.status === 200) held = holdTime(res.body)
  } catch {
    // Missing or malformed frames must count against the pass rate.
  }
  if (
    check(held, {
      'complete ordered stream with exact usage': (n) =>
        Number.isFinite(n) && n > 0 && n <= elapsed + 1,
    })
  ) {
    wall.add(elapsed - held)
    duration.add(res.timings.duration - held)
    verified.add(1)
  }
}

export default async function () {
  const calls = []
  for (let i = 1; i <= total; i++) {
    calls.push(openStream())
    if (i % batch === 0 && i < total) {
      const delay = Math.round((1000 * i) / ramp) - Math.round((1000 * (i - batch)) / ramp)
      await new Promise((resolve) => setTimeout(resolve, delay))
    }
  }
  await Promise.all(calls)
}

export function handleSummary({ metrics }) {
  const values = (name) => metrics[name]?.values || {}
  return {
    stdout:
      JSON.stringify({
        requests: values('http_reqs').count,
        failed: values('http_req_failed').rate,
        peak: values('requests_in_flight').max,
        complete: values('verified_streams').count,
        wall: values('wall_overhead'),
        http: values('stream_overhead'),
      }) + '\n',
  }
}
