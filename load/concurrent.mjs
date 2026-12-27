// A barrier makes the number of simultaneously open streams verifiable.
// No provider keys or non-loopback addresses are used by this test.
import http from 'node:http'
import { spawn } from 'node:child_process'
import { readFileSync } from 'node:fs'
import { createInterface } from 'node:readline'
import { setTimeout as sleep } from 'node:timers/promises'
import { once } from 'node:events'
import { performance } from 'node:perf_hooks'

const target = Number(process.env.STREAMS || 5000)
const ramp = Number(process.env.OPEN_PER_SEC || 80)
const warmup = Number(process.env.WARMUP_STREAMS || 0)
const openingBatch = Number(process.env.OPEN_BATCH || Math.ceil(ramp / 10))
const closingBatch = Number(process.env.CLOSE_BATCH || 10)
const rounds = Number(process.env.PULSE_ROUNDS || 0)
const perTick = Number(process.env.PULSES_PER_TICK || 10)
const budget = process.env.P99_MS === undefined ? null : Number(process.env.P99_MS)
const driver = process.env.CAPACITY_DRIVER || 'node'
const useK6 = driver === 'k6'
const pending = new Set()
const fail = (message) => {
  console.error(message)
  process.exit(1)
}
if (
  !['node', 'k6'].includes(driver) ||
  ![target, ramp, perTick, openingBatch, closingBatch].every(
    (n) => Number.isSafeInteger(n) && n > 0,
  ) ||
  !Number.isSafeInteger(warmup) ||
  warmup < 0 ||
  !Number.isSafeInteger(rounds) ||
  rounds < 0 ||
  (budget !== null && !(Number.isFinite(budget) && budget > 0))
)
  fail('Invalid test settings')
let warming = warmup > 0
function finish({ res, start }) {
  const sent = performance.now()
  res.end(
    'data: {"choices":[{"delta":{"content":"duration=' +
      (sent - start) +
      ';start=' +
      start +
      '"}}]}\n\n' +
      'data: {"choices":[],"usage":{"prompt_tokens":4,"completion_tokens":3}}\n\ndata: [DONE]\n\n',
  )
}
const mock = http.createServer((req, res) => {
  req.resume()
  req.on('end', () => {
    const start = performance.now()
    res.writeHead(200, { 'Content-Type': 'text/event-stream' })
    res.write('data: {"choices":[{"delta":{"content":"first"}}]}\n\n')
    const entry = { res, start }
    if (warming) return finish(entry)
    pending.add(entry)
    res.once('close', () => pending.delete(entry))
  })
})
mock.listen(0, '127.0.0.1')
await once(mock, 'listening')
console.log('http://127.0.0.1:' + mock.address().port)
const channel = createInterface({ input: process.stdin })
const [line] = await once(channel, 'line')
channel.close()
const { base, key, metrics } = JSON.parse(line)
if (new URL(base).hostname !== 'localhost') fail('Expected local fixture')
let active = 0,
  complete = 0
const overhead = []
const connect = []
const forwarding = []
const beforeProvider = []
const afterProvider = []
const finalContent = []
const terminal = []
const responseEnd = []
const firstDelta = []
const delivery = []
function open(index) {
  let connected
  const start = performance.now()
  const req = http.request(
    base + '/v1/chat/completions',
    {
      agent: false,
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: 'Bearer ' + key,
        'X-Relay-Fallback': 'false',
      },
    },
    (res) => {
      if (res.statusCode !== 200) fail('HTTP ' + res.statusCode)
      let body = '',
        cursor = 0,
        received = 0,
        finalAt,
        doneAt,
        first = false
      res.setEncoding('utf8')
      res.on('data', (chunk) => {
        body += chunk
        if (!first && body.includes('"content":"first"')) {
          first = true
          if (!warming) firstDelta.push(performance.now() - start)
          active++
        }
        // A TCP read can split a frame or contain several frames. Use complete
        // SSE boundaries before counting and timing each provider update.
        let end
        while ((end = body.indexOf('\n\n', cursor)) !== -1) {
          const frame = body.slice(cursor, end)
          cursor = end + 2
          if (frame === 'data: [DONE]') doneAt = performance.now()
          if (frame.includes('"content":"duration=')) finalAt = performance.now()
          const stamp = frame.match(/"content":"pulse=(\d+)@([0-9.]+)"/)
          if (!stamp) continue
          if (Number(stamp[1]) !== ++received) fail('Missing or reordered pulse')
          delivery.push(performance.now() - Number(stamp[2]))
        }
      })
      res.on('error', (err) => fail(err.message))
      res.on('end', () => {
        const ended = performance.now()
        const match = body.match(/duration=([0-9.]+);start=([0-9.]+)/)
        if (
          connected === undefined ||
          !first ||
          received !== (warming ? 0 : rounds) ||
          !match ||
          finalAt === undefined ||
          doneAt === undefined ||
          !body.trim().endsWith('data: [DONE]') ||
          !body.includes('"total_tokens":')
        )
          fail('Incomplete stream ' + body.slice(-140))
        // Preserve launch order, even when streams finish in a different order.
        if (!warming) {
          connect[index] = connected - start
          forwarding[index] = Number(match[2]) - connected
          beforeProvider[index] = Number(match[2]) - start
          afterProvider[index] = ended - (Number(match[2]) + Number(match[1]))
          finalContent[index] = finalAt - (Number(match[2]) + Number(match[1]))
          terminal[index] = doneAt - finalAt
          responseEnd[index] = ended - doneAt
          overhead[index] = ended - start - Number(match[1])
        }
        active--
        complete++
      })
    },
  )
  req.once('socket', (socket) => {
    socket.once('connect', () => {
      connected = performance.now()
    })
  })
  req.on('error', (err) => fail(err.message))
  req.end(
    JSON.stringify({
      model: 'gpt-4o',
      messages: [{ role: 'user', content: 'barrier' }],
      stream: true,
      stream_options: { include_usage: true },
    }),
  )
}
async function scrape() {
  const response = await fetch(base + '/metrics', {
    headers: { Authorization: 'Bearer ' + metrics },
  })
  if (!response.ok) fail('Metrics HTTP ' + response.status)
  return response.text()
}
async function confirm() {
  const metric = (await scrape()).match(/^relay_streams_active\s+([0-9.]+)/m)
  const measured = Number(metric?.[1])
  if (useK6) {
    console.log('Open gateway streams ' + measured + ', provider ' + pending.size)
    if (pending.size !== target || measured !== target) fail('Barrier not met')
    return
  }
  console.log(
    'Open client streams ' + active + ', gateway ' + measured + ', provider ' + pending.size,
  )
  if (active !== target || pending.size !== target || measured !== target) fail('Barrier not met')
}
async function ledger() {
  const lines = (await scrape()).split('\n')
  const values = {}
  for (const stage of ['admission', 'settlement']) {
    const prefix = 'relay_budget_' + stage + '_seconds_'
    const read = (suffix) => {
      const line = lines.find((s) => s.startsWith(prefix + suffix + ' '))
      if (!line) fail('Missing ' + prefix + suffix)
      return Number(line.split(' ')[1])
    }
    values[stage] = { count: read('count'), sum: read('sum'), within: read('bucket{le="0.015"}') }
  }
  return values
}
// Optional Linux context for comparing runs. These are process and cgroup
// readings, so they include other JVM work and any tasks sharing the quota.
function cpuSample() {
  try {
    const group = readFileSync('/proc/self/cgroup', 'utf8').match(/^0::(\/.*)$/m)?.[1]
    if (!group || group.includes('..')) return
    const root = '/sys/fs/cgroup' + group
    const fields = readFileSync(root + '/cpu.stat', 'utf8')
      .trim()
      .split('\n')
    const stats = Object.fromEntries(fields.map((line) => line.split(/\s+/)))
    return [stats.usage_usec, stats.nr_throttled, stats.throttled_usec].map(Number)
  } catch {
    return
  }
}

function reportProcess() {
  try {
    const status = readFileSync('/proc/' + process.ppid + '/status', 'utf8')
    const rss = status.match(/^VmRSS:\s+(\d+) kB/m)?.[1]
    const cpus = status.match(/^Cpus_allowed_list:\s+([0-9,-]+)/m)?.[1]
    if (rss && cpus) console.log('Test JVM at barrier, RSS ' + rss + ' KiB, allowed CPUs ' + cpus)
  } catch {
    // Process stats are not exposed on every platform.
  }
}

const watchdog = setTimeout(() => fail('Timed out waiting for streams'), 225000)
if (warming) {
  for (let i = 0; i < warmup; i++) {
    open(i)
    if ((i + 1) % 8 === 0) await sleep(100)
  }
  while (complete < warmup) await sleep(10)
  console.log('Warmup completed ' + complete + ' streams, excluded from measurement')
  warming = false
  complete = 0
}
// Keep a cold run cold. This test starts an isolated gateway with empty timers.
const empty = { count: 0, sum: 0, within: 0 }
const initial = warmup ? await ledger() : { admission: empty, settlement: empty }
console.log('Target ' + target + ' streams, ramp up to ' + ramp + '/s')
console.log('Opening batch ' + openingBatch + ', closing batch ' + closingBatch + ' at up to 100/s')
console.log('Client driver ' + driver)
let k6Result
const cpuStart = cpuSample()
const launchStart = performance.now()
if (useK6) {
  // Leave the barrier and provider clock here, and run the client in k6.
  const child = spawn('k6', ['run', '--quiet', 'load/held-streams.js'], {
    env: {
      PATH: process.env.PATH,
      HOME: process.env.HOME,
      K6_NO_USAGE_REPORT: 'true',
      RELAY_FIXTURE_URL: base,
      RELAY_FIXTURE_KEY: key,
      STREAMS: String(target),
      OPEN_PER_SEC: String(ramp),
      OPEN_BATCH: String(openingBatch),
      PULSE_ROUNDS: String(rounds),
    },
    stdio: ['ignore', 'pipe', 'inherit'],
  })
  const stopChild = () => child.kill()
  process.on('exit', stopChild)
  child.on('error', (err) => fail('Cannot run k6: ' + err.message))
  let summary = ''
  child.stdout.setEncoding('utf8')
  child.stdout.on('data', (text) => {
    summary += text
  })
  k6Result = new Promise((resolve) => {
    child.once('close', (code) => {
      process.off('exit', stopChild)
      if (code !== 0) fail('k6 failed with exit code ' + code + ': ' + summary.slice(-500))
      resolve(JSON.parse(summary))
    })
  })
  while (pending.size < target) await sleep(10)
} else {
  for (let i = 0; i < target; i++) {
    open(i)
    if ((i + 1) % openingBatch === 0) {
      // Alternate integer waits for fractional periods such as 12.5 ms at 80/s.
      const elapsed = (n) => Math.round((1000 * n) / ramp)
      await sleep(elapsed(i + 1) - elapsed(i + 1 - openingBatch))
    }
    if ((i + 1) % 1000 === 0)
      console.log('Launched ' + (i + 1) + ', first delta received ' + active)
  }
}
console.log(
  'Observed opening rate ' +
    ((target * 1000) / (performance.now() - launchStart)).toFixed(2) +
    '/s',
)
while (!useK6 && active < target) await sleep(50)
await confirm()
reportProcess()
await sleep(5000)
await confirm()
if (rounds > 0) {
  const began = performance.now()
  const connections = [...pending]
  for (let round = 1; round <= rounds; round++) {
    let sent = 0
    for (const { res } of connections) {
      res.write(
        'data: {"choices":[{"delta":{"content":"pulse=' +
          round +
          '@' +
          performance.now() +
          '"}}]}\n\n',
      )
      if (++sent % perTick === 0) await sleep(10)
    }
  }
  while (!useK6 && delivery.length < rounds * target) await sleep(10)
  const seconds = (performance.now() - began) / 1000
  console.log(
    (useK6 ? 'Sent ' : 'Delivered ') +
      rounds * target +
      ' timed deltas in ' +
      seconds.toFixed(2) +
      ' seconds, ' +
      ((rounds * target) / seconds).toFixed(1) +
      '/s',
  )
  await confirm()
}
let released = 0
for (const entry of [...pending]) {
  finish(entry)
  if (++released % closingBatch === 0) await sleep(10 * closingBatch)
}
let result
if (useK6) {
  result = await k6Result
  if (
    result.peak !== target ||
    result.complete !== target ||
    result.requests !== target ||
    result.failed !== 0
  )
    fail('Incomplete k6 run')
  complete = result.complete
  console.log(
    'k6 peak in flight ' + result.peak + ', HTTP failures 0, ordered updates ' + complete * rounds,
  )
} else {
  while (complete < target) await sleep(50)
}
const cpuEnd = cpuSample()
if (cpuStart && cpuEnd) {
  const [used, periods, throttled] = cpuEnd.map((value, i) => value - cpuStart[i])
  if ([used, periods, throttled].every((n) => Number.isFinite(n) && n >= 0))
    console.log(
      'CPU group during measurement, core-seconds ' +
        (used / 1e6).toFixed(2) +
        ', throttled periods ' +
        periods +
        ', aggregate throttled ms ' +
        (throttled / 1000).toFixed(1),
    )
}
const final = await ledger()
for (const stage of ['admission', 'settlement']) {
  const count = final[stage].count - initial[stage].count
  const mean = ((final[stage].sum - initial[stage].sum) * 1000) / count
  const slow = count - (final[stage].within - initial[stage].within)
  console.log(
    'Budget ' + stage + ' calls ' + count + ', mean ' + mean.toFixed(2) + ' ms, over 15 ms ' + slow,
  )
  if (count !== target) fail('Missing budget operations')
}
function report(label, samples) {
  samples.sort((a, b) => a - b)
  const pct = (q) => samples[Math.ceil(samples.length * q) - 1]
  console.log(
    label +
      ' in ms, p50 ' +
      pct(0.5).toFixed(2) +
      ', p95 ' +
      pct(0.95).toFixed(2) +
      ', p99 ' +
      pct(0.99).toFixed(2),
  )
  return pct(0.99)
}
console.log('Completed ' + complete + ' streams including usage and [DONE]')
let p99
if (useK6) {
  const trend = (label, data) => {
    const values = [data.med, data['p(95)'], data['p(99)']]
    if (!values.every(Number.isFinite)) fail('Missing k6 trend: ' + label)
    console.log(
      label +
        ' in ms, p50 ' +
        values[0].toFixed(2) +
        ', p95 ' +
        values[1].toFixed(2) +
        ', p99 ' +
        values[2].toFixed(2),
    )
    return values[2]
  }
  trend('k6 HTTP duration less hold', result.http)
  p99 = trend('k6 elapsed time less hold', result.wall)
} else {
  report('First delta from request start', firstDelta)
  report('Before provider', beforeProvider)
  report('Client connection setup', connect)
  report('Client connected to provider request', forwarding)
  report('After provider', afterProvider)
  report('Final content delivery', finalContent)
  report('Final content to [DONE]', terminal)
  report('HTTP end after [DONE]', responseEnd)
  if (rounds > 0) report('Delta delivery during full concurrency', delivery)
  if (target >= 2000) {
    for (let i = 0; i < target; i += 1000) {
      const end = Math.min(target, i + 1000)
      report('Overhead for requests ' + (i + 1) + ' to ' + end, overhead.slice(i, end))
    }
  }
  p99 = report('Duration minus provider hold', overhead)
}
clearTimeout(watchdog)
mock.close()
mock.closeAllConnections()
if (budget !== null && p99 >= budget) fail('Request overhead p99 must be below ' + budget + ' ms')
process.exit(0)
