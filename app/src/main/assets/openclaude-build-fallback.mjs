import { readFileSync, readdirSync, existsSync } from 'node:fs'
import path from 'node:path'
import esbuild from 'esbuild'

const pkg = JSON.parse(readFileSync('./package.json', 'utf-8'))
const version = pkg.version

const featureFlags = {
  VOICE_MODE: false,
  PROACTIVE: false,
  KAIROS: false,
  BRIDGE_MODE: false,
  DAEMON: false,
  AGENT_TRIGGERS: false,
  MONITOR_TOOL: false,
  ABLATION_BASELINE: false,
  DUMP_SYSTEM_PROMPT: false,
  CACHED_MICROCOMPACT: false,
  COORDINATOR_MODE: false,
  CONTEXT_COLLAPSE: false,
  COMMIT_ATTRIBUTION: false,
  TEAMMEM: false,
  UDS_INBOX: false,
  BG_SESSIONS: false,
  AWAY_SUMMARY: false,
  TRANSCRIPT_CLASSIFIER: false,
  WEB_BROWSER_TOOL: false,
  MESSAGE_ACTIONS: false,
  BUDDY: true,
  CHICAGO_MCP: false,
  COWORKER_TYPE_TELEMETRY: false,
}

const srcDir = path.resolve('./src')
const missingModules = new Set([
  '@ant/computer-use-mcp',
  '@ant/computer-use-mcp/sentinelApps',
  '@ant/computer-use-mcp/types',
  '@ant/computer-use-swift',
  '@ant/computer-use-input',
])
const missingModuleExports = new Map()

function walk(dir) {
  for (const ent of readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, ent.name)
    if (ent.isDirectory()) { walk(full); continue }
    if (!/\.(ts|tsx)$/.test(ent.name)) continue
    const code = readFileSync(full, 'utf-8')
    for (const m of code.matchAll(/import\s+(?:\{([^}]*)\}|(\w+))?\s*(?:,\s*\{([^}]*)\})?\s*from\s+['"](.*?)['"]/g)) {
      const specifier = m[4]
      const namedPart = m[1] || m[3] || ''
      const names = namedPart.split(',').map(s => s.trim().replace(/^type\s+/, '')).filter(s => s && !s.startsWith('type '))
      if (specifier.startsWith('src/tasks/')) {
        const resolved = path.resolve('.', specifier)
        const cands = [resolved, `${resolved}.ts`, `${resolved}.tsx`, resolved.replace(/\.js$/, '.ts'), resolved.replace(/\.js$/, '.tsx'), path.join(resolved, 'index.ts'), path.join(resolved, 'index.tsx')]
        if (!cands.some(c => existsSync(c))) missingModules.add(specifier)
      } else if (specifier.endsWith('.js') && (specifier.startsWith('./') || specifier.startsWith('../'))) {
        const resolved = path.resolve(path.dirname(full), specifier)
        if (!existsSync(resolved) && !existsSync(resolved.replace(/\.js$/, '.ts')) && !existsSync(resolved.replace(/\.js$/, '.tsx'))) {
          missingModules.add(specifier)
        }
      }
      if (names.length > 0) {
        if (!missingModuleExports.has(specifier)) missingModuleExports.set(specifier, new Set())
        for (const n of names) missingModuleExports.get(specifier).add(n)
      }
    }
  }
}
walk(srcDir)

const nativeStubs = new Set([
  'audio-capture-napi', 'audio-capture.node', 'image-processor-napi', 'modifiers-napi',
  'url-handler-napi', 'color-diff-napi', '@anthropic-ai/mcpb', '@ant/claude-for-chrome-mcp',
  '@anthropic-ai/sandbox-runtime', 'asciichart', 'plist', 'cacache', 'fuse', 'code-excerpt', 'stack-utils',
])

const internalStubs = {
  '../daemon/workerRegistry.js': 'export async function runDaemonWorker() { throw new Error("Daemon worker is unavailable in the open build."); }',
  '../daemon/main.js': 'export async function daemonMain() { throw new Error("Daemon mode is unavailable in the open build."); }',
  '../cli/bg.js': 'export async function psHandler() {} export async function logsHandler() {} export async function attachHandler() {} export async function killHandler() {} export async function handleBgFlag() {}',
  '../cli/handlers/templateJobs.js': 'export async function templatesMain() {}',
  '../environment-runner/main.js': 'export async function environmentRunnerMain() {}',
  '../self-hosted-runner/main.js': 'export async function selfHostedRunnerMain() {}',
}

await esbuild.build({
  entryPoints: ['./src/entrypoints/cli.tsx'],
  outfile: './dist/cli.mjs',
  bundle: true,
  platform: 'node',
  format: 'esm',
  target: 'node20',
  banner: { js: "import { createRequire } from 'module'; const require = createRequire(import.meta.url);" },
  define: {
    'MACRO.VERSION': JSON.stringify('99.0.0'),
    'MACRO.DISPLAY_VERSION': JSON.stringify(version),
    'MACRO.BUILD_TIME': JSON.stringify(new Date().toISOString()),
    'MACRO.ISSUES_EXPLAINER': JSON.stringify('report the issue at https://github.com/anthropics/claude-code/issues'),
    'MACRO.PACKAGE_URL': JSON.stringify('@gitlawb/openclaude'),
    'MACRO.NATIVE_PACKAGE_URL': 'undefined',
  },
  external: [
    '@opentelemetry/*', 'sharp', '@aws-sdk/*', '@azure/identity', 'google-auth-library',
  ],
  plugins: [{
    name: 'openclaude-shims',
    setup(build) {
      build.onResolve({ filter: /^bun:bundle$/ }, () => ({ path: 'bun:bundle', namespace: 'bun-bundle-shim' }))
      build.onLoad({ filter: /.*/, namespace: 'bun-bundle-shim' }, () => ({
        contents: `const featureFlags = ${JSON.stringify(featureFlags)};\nexport function feature(name) { return featureFlags[name] ?? false; }`,
        loader: 'js',
      }))
      build.onResolve({ filter: /^react\/compiler-runtime$/ }, () => ({ path: 'react/compiler-runtime', namespace: 'react-compiler-shim' }))
      build.onLoad({ filter: /.*/, namespace: 'react-compiler-shim' }, () => ({
        contents: `export function c(size) { return new Array(size).fill(Symbol.for('react.memo_cache_sentinel')); }`,
        loader: 'js',
      }))
      build.onResolve({ filter: /\.(md|txt)$/ }, args => ({ path: args.path, namespace: 'text-stub' }))
      build.onLoad({ filter: /.*/, namespace: 'text-stub' }, () => ({ contents: `export default '';`, loader: 'js' }))
      build.onResolve({ filter: /.*/ }, args => {
        if (internalStubs[args.path]) return { path: args.path, namespace: 'internal-stub' }
        if (nativeStubs.has(args.path)) return { path: args.path, namespace: 'native-stub' }
        if (missingModules.has(args.path)) return { path: args.path, namespace: 'missing-stub' }
        return null
      })
      build.onLoad({ filter: /.*/, namespace: 'internal-stub' }, args => ({ contents: internalStubs[args.path] || 'export {}', loader: 'js' }))
      build.onLoad({ filter: /.*/, namespace: 'native-stub' }, () => ({
        contents: `const noop = () => null; const stub = new Proxy(noop, { get: (_, p) => p === '__esModule' ? true : p === 'default' ? stub : noop }); export default stub; export const SandboxManager = stub; export const SandboxRuntimeConfigSchema = { parse: () => ({}) }; export const BROWSER_TOOLS = [];`,
        loader: 'js',
      }))
      build.onLoad({ filter: /.*/, namespace: 'missing-stub' }, args => {
        const names = missingModuleExports.get(args.path) || new Set()
        return { contents: `const noop = () => null;\nexport default noop;\n${[...names].map(n => `export const ${n} = noop;`).join('\n')}`, loader: 'js' }
      })
    },
  }],
})
console.log(`✓ Built openclaude v${version} → dist/cli.mjs (esbuild fallback)`)
