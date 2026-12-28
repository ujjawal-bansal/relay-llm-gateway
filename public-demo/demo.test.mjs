import assert from 'node:assert/strict'
import { test } from 'node:test'
import { createServer } from 'vite'

// Vite loads the same TypeScript and cache guards as the browser bundle, without a listener.
const server = await createServer({
  configFile: false,
  appType: 'custom',
  server: { middlewareMode: true, hmr: false, watch: null },
  optimizeDeps: { noDiscovery: true },
})
try {
  const { localApi: api, streamRequest, subscribe } = await server.ssrLoadModule('/src/demo.ts')
  await test('dashboard filters, totals, percentiles and pagination', async () => {
    const cfg = await api('config')
    for (const hours of [1, 24, 168, 720]) {
      for (const team of ['', ...cfg.teams.map((t) => t.name)]) {
        const s = await api('stats?hours=' + hours + '&team=' + team)
        assert.equal(
          s.current.count,
          s.points.reduce((a, x) => a + x.count, 0),
        )
        assert.equal(
          s.current.cost,
          Object.values(s.models).reduce((a, x) => a + x.cost, 0),
        )
        assert.ok(s.points.every((x) => x.p99 >= x.p50))
        assert.ok(s.current.count > 0)
      }
    }
    assert.equal((await api('logs?page=1')).length, 26)
    for (const filter of ['errors', 'cached', 'success']) {
      const logs = await api('logs?filter=' + filter)
      assert.ok(
        logs.length > 0 &&
          logs.every((e) =>
            filter === 'cached'
              ? e.cache === 'hit'
              : filter === 'success'
                ? e.status === 200
                : e.status > 399,
          ),
      )
    }
  })
  await test('streams, PII, cache, fallback, prompt versions and tab isolation', async () => {
    let count = 0
    const unsubscribe = subscribe(() => {
      count++
    })
    const cfg = await api('config')
    const run = (prompt, fail = false, fallback = true, template = '', signal = undefined) =>
      streamRequest({
        signal,
        headers: {
          'X-Relay-Cache': 'true',
          'X-Demo-Failure': String(fail),
          'X-Relay-Fallback': String(fallback),
        },
        body: JSON.stringify({
          model: cfg.models[0].model.id,
          team: 'Engineering',
          max_tokens: 512,
          temperature: 0,
          relay_prompt: template,
          messages: [{ role: 'user', content: prompt }],
        }),
      })
    async function send(prompt, ...args) {
      const r = run(prompt, ...args)
      const text = await r.text()
      assert.ok(text.endsWith('data: [DONE]\n\n'))
      let frames = text
        .trim()
        .split('\n\n')
        .slice(0, -1)
        .map((s) => JSON.parse(s.slice(6)))
      const log = (await api('logs'))[0]
      assert.equal(log.id, r.headers.get('X-Request-Id'))
      assert.equal(log.cache, r.headers.get('X-Relay-Cache'))
      assert.equal(frames.at(-1).relay.cache, log.cache)
      assert.ok(frames[0].choices[0].delta.content)
      return log
    }
    const a = await send('Sort the orders from low to high')
    const b = await send('Sort the orders from high to low')
    const c = await send('Sort the orders from low to high')
    assert.deepEqual([a.cache, b.cache, c.cache], ['miss', 'miss', 'hit'])
    assert.equal(c.cost, 0)
    assert.equal(a.response, c.response)
    await api('rate', { id: c.id, value: 1 })
    assert.equal(await api('rating?id=' + c.id), 1)
    const pii = await send('Email support@example.org')
    assert.equal(pii.cache, 'bypass')
    assert.ok(!JSON.stringify(pii).includes('example.org'))
    assert.throws(() => run('fail', true, false), /429/)
    const f = await send('fail', true, true)
    assert.notEqual(f.model, f.requested)
    for (const body of ['first', 'second']) await api('prompts', { name: 'test', body })
    await api('experiments', { name: 'test', control: 1, variant: 2, percent: 100 })
    const p = await send('help', false, true, 'test')
    assert.equal(p.query.version, 2)
    assert.equal(p.query.messages[0].content, 'second')
    const ctrl = new AbortController()
    const cancelled = run('cancel request', false, true, '', ctrl.signal)
    ctrl.abort()
    await assert.rejects(cancelled.text(), (e) => e.name === 'AbortError')
    assert.equal(count, 7)
    unsubscribe()
    const other = await server.ssrLoadModule('/src/demo.ts?other')
    assert.equal((await other.localApi('config')).prompts.length, 3)
    assert.equal(
      (await other.localApi('logs')).some((e) => e.id === p.id),
      false,
    )
  })
} finally {
  await server.close()
}
