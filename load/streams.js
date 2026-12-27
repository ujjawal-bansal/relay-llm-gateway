import http from 'k6/http'
import { check } from 'k6'
import { Trend } from 'k6/metrics'

// The local test provider includes its actual generation interval in its last
// delta. Subtraction leaves two network hops, gateway work and client overhead.
const overhead = new Trend('stream_overhead', true)
export const options = {
  vus: Number(__ENV.VUS || 12),
  duration: __ENV.DURATION || '15s',
  thresholds: {
    checks: ['rate==1'],
    http_req_failed: ['rate==0'],
    ...(__ENV.P99_MS ? { stream_overhead: ['p(99)<' + __ENV.P99_MS] } : {}),
  },
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
}
const payload = JSON.stringify({
  model: 'gpt-4o',
  messages: [{ role: 'user', content: 'relay-load-fixture' }],
  stream: true,
  stream_options: { include_usage: true },
})
export default function () {
  const response = http.post(__ENV.RELAY_URL + '/v1/chat/completions', payload, {
    headers: {
      Authorization: 'Bearer ' + __ENV.RELAY_KEY,
      'Content-Type': 'application/json',
      'X-Relay-Fallback': 'false',
    },
  })
  const body = response.body || ''
  const time = body.match(/generation_ms=([0-9.]+)/)
  const ok = check(response, {
    'HTTP 200': (r) => r.status === 200,
    'all deltas, usage and terminal frame': () =>
      (body.match(/fixture-token/g) || []).length === 20 &&
      body.includes('"total_tokens":') &&
      body.trim().endsWith('data: [DONE]'),
    'provider timing returned': () => Boolean(time),
  })
  if (ok) overhead.add(response.timings.duration - Number(time[1]))
}
