#!/usr/bin/env node
/* 统一验证入口（通用模板）。

   为什么需要它：多数仓库有一堆互不相干的测试命令，却没有聚合入口。
   结果是「我跑了一个测试通过了」和「整个仓库是绿的」听起来一样，其实差很远。
   这个脚本把两者分开，并且每次把跑过什么、**没跑什么**写进台账。

   用法：
     node verify.mjs                  # 全量：静态检查 + 全部测试
     node verify.mjs --changed        # 只跑与本次 git 改动相关的测试（按依赖关系反查）
     node verify.mjs --fast           # 冒烟：静态检查 + 最小测试集
     node verify.mjs --only 'regex'   # 只跑名字匹配的测试
     node verify.mjs --parallel 4     # 并发数，默认 4
     node verify.mjs --with-build     # 追加构建
     node verify.mjs --ledger <dir>   # 台账目录，默认 <repo>/_fei
     node verify.mjs --json           # 机器可读输出
     node verify.mjs --no-ledger      # 不写台账

   退出码 0 = 通过，1 = 有失败。没有第三种结果。

   并发安全：并发跑时失败的测试会自动串行复跑一次。只有复跑仍失败才算真失败；
   复跑通过的一律标为「并发假失败」，单独列进台账，不计入退出码。
   这条规则是踩过坑加的：并发会让互不相干的测试互相写坏，报出根本不存在的问题。 */

import { readFileSync, existsSync, appendFileSync, mkdirSync, writeFileSync, readdirSync, statSync } from 'node:fs'
import { spawn, execFileSync } from 'node:child_process'
import path from 'node:path'

/* ---------- 参数 ---------- */

const argv = process.argv.slice(2)
const flag = n => argv.includes(`--${n}`)
const opt = (n, fb) => { const i = argv.findIndex(a => a === `--${n}`); return i >= 0 && argv[i + 1] ? argv[i + 1] : fb }
const PARALLEL = Number(opt('parallel', 4)) || 1

/* ---------- 仓库根 ---------- */

function findRepoRoot() {
  try { return execFileSync('git', ['rev-parse', '--show-toplevel'], { encoding: 'utf8' }).trim() } catch { return process.cwd() }
}
const REPO = findRepoRoot()
const LEDGER_DIR = path.resolve(REPO, opt('ledger', '_fei'))
const LEDGER = path.join(LEDGER_DIR, 'verification-ledger.md')

/* ---------- 发现这个仓库怎么跑测试 ----------
   不假设语言。按仓库里实际存在的清单文件决定。 */

const jobs = []
const notes = []
/* package.json 不一定在仓库根（monorepo / 嵌套应用目录）。先定位它所在目录，
   npm 脚本的 cwd 和脚本里的相对路径都按它解析。 */
const PKG_DIR = (() => {
  if (existsSync(path.join(REPO, 'package.json'))) return REPO
  try {
    for (const e of readdirSync(REPO)) {
      const p = path.join(REPO, e)
      if (e === 'node_modules' || e.startsWith('.')) continue
      try { if (statSync(p).isDirectory() && existsSync(path.join(p, 'package.json'))) return p } catch {}
    }
  } catch {}
  return REPO
})()
const pkg = (() => { try { return JSON.parse(readFileSync(path.join(PKG_DIR, 'package.json'), 'utf8')) } catch { return null } })()

function addJob(label, cmdLine, cwd = REPO) {
  const [cmd, ...args] = cmdLine.split(/\s+/)
  jobs.push({ label, cmd, args, cwd })
}
const npmJob = (label, cmdLine) => addJob(label, cmdLine, PKG_DIR)

const testKeys = []      // 名字 → 命令行，用于 --only / --changed 过滤
const cmdOf = new Map()

if (pkg?.scripts) {
  for (const [k, v] of Object.entries(pkg.scripts)) {
    if (k === 'test' || k.startsWith('test:') || k.startsWith('test-') || k.startsWith('test_')) {
      testKeys.push(k); cmdOf.set(k, `npm run --silent ${k}`)
    }
  }
  for (const cand of ['typecheck', 'check-types', 'tsc']) {
    if (pkg.scripts[cand]) { npmJob(cand, `npm run --silent ${cand}`); break }
  }
  if (!testKeys.length) notes.push('package.json 里没有 test 开头的脚本。JS 侧无测试可跑——这不等于代码是安全的。')
}
if (existsSync(path.join(REPO, 'go.mod'))) { testKeys.push('go-test'); cmdOf.set('go-test', 'go test ./...') }
if (existsSync(path.join(REPO, 'Cargo.toml'))) { testKeys.push('cargo-test'); cmdOf.set('cargo-test', 'cargo test') }
if (['pyproject.toml', 'pytest.ini', 'setup.cfg', 'tox.ini'].some(f => existsSync(path.join(REPO, f))) || existsSync(path.join(REPO, 'tests'))) {
  testKeys.push('pytest'); cmdOf.set('pytest', 'python -m pytest -q')
}
if (!testKeys.length && existsSync(path.join(REPO, 'Makefile'))) {
  try {
    if (/^test:/m.test(readFileSync(path.join(REPO, 'Makefile'), 'utf8'))) { testKeys.push('make-test'); cmdOf.set('make-test', 'make test') }
  } catch {}
}
if (!testKeys.length) notes.push('没有发现任何测试入口（无 npm test / pytest / go test / cargo test / make test）。本次只有静态检查，改动等于未验证。')

/* ---------- 改动 → 相关测试 的反查 ----------
   读每个测试文件引用的仓库内文件，反过来就是「改了这个文件，哪些测试会看到」。
   不靠文件名猜。 */

function walk(dir, depth = 6, out = []) {
  if (depth <= 0 || out.length > 4000) return out
  let entries
  try { entries = readdirSync(dir) } catch { return out }
  for (const e of entries) {
    if (e === 'node_modules' || e === '.git' || e.startsWith('.') || e === 'dist' || e === 'build' || e === '__pycache__' || e === 'venv' || e === '.venv') continue
    const p = path.join(dir, e)
    let st
    try { st = statSync(p) } catch { continue }
    if (st.isDirectory()) walk(p, depth - 1, out); else out.push(p)
  }
  return out
}
const allFiles = walk(REPO)
const relFiles = allFiles.map(f => path.relative(REPO, f))

const TEST_FILE_RE = /(^|[-_.\/])(test|tests|spec)[-_.\/]|[-_.](test|spec)\.(mjs|cjs|js|jsx|ts|tsx|py|go|rs|java|rb|php)$|^(test|spec)[-_].*\.(mjs|cjs|js|ts|py|go|rs)$/i
function isTestFile(rel) {
  const base = path.basename(rel)
  if (/\.(test|spec)\.(mjs|cjs|js|jsx|ts|tsx|py|go|rs|java|rb|php)$/i.test(base)) return true
  if (/^(test|spec)[-_].*\.(mjs|cjs|js|ts|py|go|rs)$/i.test(base)) return true
  if (/(^|\/)(tests?|specs?)\//.test(rel) && /\.(mjs|cjs|js|jsx|ts|tsx|py|go|rs|java|rb|php)$/i.test(base)) return true
  return false
}

/* 一个 test: 脚本可能跑多个测试文件，从命令里展开。
   命令里的相对路径按 PKG_DIR 解析，结果统一转成仓库根相对路径。 */
function testFilesOf(key) {
  const cmd = cmdOf.get(key) || ''
  const out = []
  for (const m of cmd.matchAll(/([\w./-]+\.(?:mjs|cjs|js|ts|tsx|py|go|rs))\b/g)) {
    const abs = path.resolve(PKG_DIR, m[1])
    if (!existsSync(abs)) continue
    const rel = path.relative(REPO, abs)
    if (!rel.startsWith('..')) out.push(rel)
  }
  // pytest / go test / cargo test 这类整目录跑的，无法从命令里展开
  return out
}

function depsOf(rel) {
  let text
  try { text = readFileSync(path.join(REPO, rel), 'utf8') } catch { return [] }
  const found = new Set()
  const dir = path.dirname(path.join(REPO, rel))
  const resolve = spec => {
    const base = path.resolve(dir, spec)
    for (const c of [base, `${base}.mjs`, `${base}.js`, `${base}.ts`, `${base}.tsx`, `${base}.py`, `${base}.go`, path.join(base, 'index.mjs'), path.join(base, '__init__.py')]) {
      if (existsSync(c)) { const r = path.relative(REPO, c); if (!r.startsWith('..')) return r }
    }
    return null
  }
  if (/\.(mjs|cjs|js|jsx|ts|tsx)$/.test(rel)) {
    for (const re of [/from\s+['"](\.[^'"]+)['"]/g, /require\(\s*['"](\.[^'"]+)['"]\s*\)/g, /import\(\s*['"](\.[^'"]+)['"]\s*\)/g]) {
      for (const m of text.matchAll(re)) { const r = resolve(m[1]); if (r) found.add(r) }
    }
  }
  if (rel.endsWith('.py')) {
    for (const m of text.matchAll(/^(?:from|import)\s+([a-zA-Z_][\w.]*)/gm)) {
      const mod = m[1].split('.').join('/')
      for (const c of [`${mod}.py`, `${mod}/__init__.py`]) if (existsSync(path.join(REPO, c))) found.add(c)
    }
  }
  if (rel.endsWith('.go')) {
    let modName = ''
    try { modName = readFileSync(path.join(REPO, 'go.mod'), 'utf8').match(/^module\s+(\S+)/m)?.[1] || '' } catch {}
    if (modName) for (const m of text.matchAll(/"([^"]+)"/g)) {
      if (!m[1].startsWith(modName)) continue
      const r = m[1].slice(modName.length + 1)
      if (r && existsSync(path.join(REPO, r))) found.add(r)
    }
  }
  return [...found]
}

/* 会起进程/端口的测试不 import 被测模块，而是把整个应用拉起来打接口。
   只看 import 关系会系统性漏掉它们。 */
function processSpawningTests() {
  const hits = new Set()
  const RE = /child_process|subprocess|exec\.Command|spawn\(|Popen|createServer|listen\(|http\.server|uvicorn|gunicorn/
  for (const key of testKeys) {
    const files = testFilesOf(key)
    const pool = files.length ? files : relFiles.filter(isTestFile)
    for (const f of pool) {
      let text
      try { text = readFileSync(path.join(REPO, f), 'utf8') } catch { continue }
      if (RE.test(text)) { hits.add(key); break }
    }
  }
  return hits
}

function buildReverseMap() {
  const map = new Map()
  for (const key of testKeys) {
    let files = testFilesOf(key)
    if (!files.length) files = relFiles.filter(isTestFile)   // 整目录跑的测试，纳入所有测试文件
    for (const f of files) {
      const deps = new Set([f, ...depsOf(f)])
      for (const d of deps) { if (!map.has(d)) map.set(d, new Set()); map.get(d).add(key) }
    }
  }
  return map
}

function changedFiles() {
  try {
    const out = execFileSync('git', ['-C', REPO, 'diff', '--name-only', 'HEAD'], { encoding: 'utf8' })
    const untracked = execFileSync('git', ['-C', REPO, 'ls-files', '--others', '--exclude-standard'], { encoding: 'utf8' })
    return [...new Set([...out.split('\n'), ...untracked.split('\n')].map(f => f.trim()).filter(Boolean))]
  } catch { return null }
}

/* ---------- 选择要跑什么 ---------- */

const mode = flag('changed') ? 'changed' : flag('fast') ? 'fast' : 'full'
const only = opt('only', '')
const onlyRe = only ? new RegExp(only) : null

let selectedTests = testKeys
if (mode === 'fast') {
  selectedTests = testKeys.slice(0, 1)
  notes.push(`冒烟模式：只跑 ${selectedTests.join(', ') || '（无）'}，其余 ${testKeys.length - selectedTests.length} 个测试未运行。`)
} else if (mode === 'changed') {
  const changed = changedFiles()
  if (changed === null) notes.push('无法读取 git 改动，--changed 退化为全量。')
  else {
    const map = buildReverseMap()
    const spawnTests = processSpawningTests()
    const hit = new Set()
    const untested = []
    let srcTouched = false
    const SRC_DIRS = ['src', 'server', 'app', 'lib', 'pkg', 'internal', 'cmd', 'scripts', 'specs', 'tests', 'test']
    // 路径是仓库根相对的；嵌套应用目录下时前缀是应用目录名，所以按段匹配
    const isSrc = f => f.split('/').some((seg, i) => i > 0 && SRC_DIRS.includes(seg)) || SRC_DIRS.includes(f.split('/')[0])
    for (const f of changed) {
      if (map.get(f)?.size) map.get(f).forEach(k => hit.add(k))
      if (isSrc(f)) srcTouched = true
      for (const key of testKeys) if (testFilesOf(key).includes(f)) hit.add(key)
      if (!map.get(f)?.size && isSrc(f) && !isTestFile(f)) untested.push(f)
    }
    if (srcTouched) spawnTests.forEach(k => hit.add(k))
    selectedTests = [...hit]
    if (srcTouched) notes.push(`改动落在被测源码目录，纳入 ${spawnTests.size} 个会起进程的测试（它们不 import 被测模块，靠 import 反查抓不到）。`)
    if (untested.length) notes.push(`以下改动没有任何测试依赖它，本次无法自动验证：${untested.slice(0, 20).join(', ')}${untested.length > 20 ? ` …共 ${untested.length} 个` : ''}`)
    notes.push(`改动反查：命中 ${selectedTests.length} / ${testKeys.length} 个测试。未命中的测试本次未运行。`)
  }
}
if (onlyRe) selectedTests = selectedTests.filter(k => onlyRe.test(k))
/* 需要外部服务（模型密钥、数据库、网络）才能跑的测试，必须显式排除并记进台账，
   不能让它红着——红着就没人再相信这个门禁了。 */
const skipRe = opt('skip', '') ? new RegExp(opt('skip')) : null
const skipped = skipRe ? selectedTests.filter(k => skipRe.test(k)) : []
if (skipRe) selectedTests = selectedTests.filter(k => !skipRe.test(k))
if (skipped.length) notes.push(`显式跳过 ${skipped.length} 个测试（${skipped.join(', ')}）——它们需要外部依赖，本次未验证这部分。`)
for (const key of selectedTests) {
  const c = cmdOf.get(key)
  addJob(key, c, c.startsWith('npm ') ? PKG_DIR : REPO)
}
if (flag('with-build') && pkg?.scripts?.build) npmJob('build', 'npm run --silent build')

/* ---------- 执行 ---------- */

const head = (() => { try { return execFileSync('git', ['-C', REPO, 'rev-parse', 'HEAD'], { encoding: 'utf8' }).trim() } catch { return 'NO_VCS' } })()
const branch = (() => { try { return execFileSync('git', ['-C', REPO, 'rev-parse', '--abbrev-ref', 'HEAD'], { encoding: 'utf8' }).trim() } catch { return '?' } })()
const dirty = (() => { try { return execFileSync('git', ['-C', REPO, 'status', '--porcelain'], { encoding: 'utf8' }).trim().length > 0 } catch { return false } })()

function run(job) {
  const started = Date.now()
  return new Promise(resolve => {
    const child = spawn(job.cmd, job.args, { cwd: job.cwd, env: process.env })
    let out = ''
    child.stdout.on('data', d => { out += d })
    child.stderr.on('data', d => { out += d })
    child.on('error', e => { out += String(e) })
    child.on('close', code => resolve({ ...job, code: code ?? 1, ms: Date.now() - started, output: out }))
  })
}
async function pool(list, limit) {
  const res = []
  let i = 0
  await Promise.all(Array.from({ length: Math.min(limit, list.length) }, async () => {
    while (i < list.length) res.push(await run(list[i++]))
  }))
  return res
}

console.log(`\n验证 — ${path.basename(REPO)} (${mode})`)
console.log('─'.repeat(52))
console.log(`分支 ${branch} @ ${head.slice(0, 8)}${dirty ? ' · 工作区有未提交改动' : ''} · 并发 ${PARALLEL} · Node ${process.version}`)
if (PKG_DIR !== REPO) console.log(`package.json 在子目录 ${path.relative(REPO, PKG_DIR)}/`)
console.log(`计划 ${jobs.length} 项\n`)

const started = Date.now()
let results = await pool(jobs, PARALLEL)

/* 并发下的失败自动串行复跑，避免把并发互相写坏当成真 bug */
const flaky = []
if (PARALLEL > 1) {
  const failed = results.filter(r => r.code !== 0)
  if (failed.length) {
    console.log(`\n串行复跑 ${failed.length} 个失败项，排除并发假失败…`)
    const reruns = await pool(failed.map(f => ({ label: f.label, cmd: f.cmd, args: f.args, cwd: f.cwd })), 1)
    for (const rr of reruns) {
      const orig = results.find(r => r.label === rr.label)
      if (rr.code === 0) {
        flaky.push(rr.label)
        Object.assign(orig, { code: 0, output: rr.output, note: '并发下失败，串行复跑通过 → 并发假失败，不是代码问题' })
      } else Object.assign(orig, rr)
    }
  }
}
results.sort((a, b) => a.label.localeCompare(b.label))

const failed = results.filter(r => r.code !== 0)
for (const r of results) {
  console.log(`${r.code === 0 ? '✓' : '✗'} ${r.label.padEnd(28)} ${(r.ms / 1000).toFixed(1)}s${r.code ? `  (exit ${r.code})` : ''}${r.note ? `  ← ${r.note}` : ''}`)
}
for (const r of failed) {
  console.log(`\n── ${r.label} 输出（末 30 行）──`)
  console.log(r.output.trimEnd().split('\n').slice(-30).join('\n'))
}

const elapsed = ((Date.now() - started) / 1000).toFixed(1)
console.log('\n' + '─'.repeat(52))
console.log(`通过 ${results.length - failed.length} / ${results.length} · 失败 ${failed.length} · 并发假失败 ${flaky.length} · 用时 ${elapsed}s`)
for (const n of notes) console.log(`注意 ${n}`)
if (flaky.length) console.log(`并发假失败（${flaky.length}）：${flaky.join(', ')} —— 这些测试之间不隔离，并发跑不可信`)
const notRun = testKeys.filter(k => !selectedTests.includes(k))
if (notRun.length) console.log(`未运行的测试 (${notRun.length})：${notRun.join(', ')}`)

/* ---------- 台账 ---------- */

if (!flag('no-ledger')) {
  mkdirSync(LEDGER_DIR, { recursive: true })
  if (!existsSync(LEDGER)) {
    writeFileSync(LEDGER, '# 验证台账\n\n每次跑 verify 追加一条。规则：只追加，不修改历史条目。\n任何「已完成」的声明都必须能在这里找到对应条目；找不到就是没验证。\n')
  }
  const entry = [
    `\n## ${new Date().toISOString()} — ${mode}`,
    '',
    `- 仓库 \`${path.basename(REPO)}\` · 分支 \`${branch}\` @ \`${head.slice(0, 12)}\`${dirty ? '（工作区有未提交改动）' : ''} · 并发 ${PARALLEL}`,
    `- 结果：**${failed.length ? `${failed.length} 项失败` : '全部通过'}** · ${results.length - failed.length}/${results.length} · ${elapsed}s`,
    `- 运行：${results.map(r => `${r.code ? '✗' : '✓'} ${r.label}`).join(' ')}`,
  ]
  if (notRun.length) entry.push(`- **本次未验证**：${notRun.filter(k => !skipped.includes(k)).join(', ') || '（无）'}`)
  if (skipped.length) entry.push(`- **显式跳过（需外部依赖）**：${skipped.join(', ')}`)
  if (failed.length) entry.push(`- 失败项：${failed.map(f => `\`${f.label}\``).join(', ')}`)
  if (flaky.length) entry.push(`- 并发假失败（串行复跑通过，不计入结论）：${flaky.join(', ')}`)
  for (const n of notes) entry.push(`- ${n}`)
  appendFileSync(LEDGER, entry.join('\n') + '\n')
  console.log(`\n台账：${path.relative(REPO, LEDGER)}`)
}

if (flag('json')) {
  console.log('\n' + JSON.stringify({ repo: path.basename(REPO), head, branch, dirty, mode, elapsed: Number(elapsed), results: results.map(({ output, ...r }) => r), notRun, flaky, notes }, null, 2))
}

process.exit(failed.length ? 1 : 0)
