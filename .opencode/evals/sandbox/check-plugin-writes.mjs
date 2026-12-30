// Checks that the opencode plugins never write through a link (or block on a FIFO) planted in
// .tmp/, which sandboxed commands can write and the unsandboxed plugins write to.
// See docs/operations/opencode-configuration.md, "Hook writes".
// Usage: node .opencode/evals/sandbox/check-plugin-writes.mjs [PLUGIN_DIR]   (Node >= 22.18)
// Exit: 0 pass, 1 a plugin wrote through a planted link, hung, or ran planted text.
import { spawn, execFileSync } from "node:child_process"
import fs from "node:fs"
import os from "node:os"
import path from "node:path"
import { fileURLToPath, pathToFileURL } from "node:url"

const pluginDir = path.resolve(process.argv[2] || path.join(path.dirname(fileURLToPath(import.meta.url)), "../../plugins"))
const scratch = fs.mkdtempSync(path.join(os.tmpdir(), "plugin-writes-"))
const { BuildkiteStatus } = await import(pathToFileURL(path.join(pluginDir, "buildkite-status.ts")))
const { SessionNotification } = await import(pathToFileURL(path.join(pluginDir, "session-notification.ts")))

// Stands in for Bun's $: runs inline shell in bash with each value quoted, so a plugin's shell
// writes are tested too; skips notifications and anything that runs a script file.
const children = []
const $ = (strings, ...values) => {
  let cmd = strings[0]
  values.forEach((v, i) => { cmd += `'${String(v).replaceAll("'", "'\\''")}'` + strings[i + 1] })
  if (/^\s*(osascript|bash)\s/.test(cmd)) return Promise.resolve()
  return new Promise((resolve) => children.push(spawn("bash", ["-c", cmd], { stdio: "ignore" }).on("exit", resolve)))
}

let failed = 0
const old = new Date(Date.now() - 2 * 3600 * 1000)
function worktree(name) {
  const wt = path.join(scratch, name)
  fs.mkdirSync(path.join(wt, ".tmp"), { recursive: true })
  fs.writeFileSync(path.join(wt, "protected"), "PROTECTED\n")
  fs.utimesSync(path.join(wt, "protected"), old, old)
  return wt
}
function plant(wt, name) {
  const link = path.join(wt, ".tmp", name)
  fs.symlinkSync(path.join(wt, "protected"), link)
  fs.lutimesSync(link, old, old)
  return link
}
async function check(label, wt, run, extra = () => true) {
  const timeout = new Promise((resolve) => setTimeout(() => resolve("hung"), 5000))
  const outcome = await Promise.race([run().then(() => "ran", (e) => `threw ${e.message}`), timeout])
  const intact = fs.readFileSync(path.join(wt, "protected"), "utf8") === "PROTECTED\n"
  const ok = outcome === "ran" && intact && extra()
  if (!ok) failed++
  console.log(`${ok ? "ok" : "FAIL"}\t${label}\t${outcome}, protected file ${intact ? "unchanged" : "changed"}`)
}
const isFile = (p) => fs.lstatSync(p, { throwIfNoEntry: false })?.isFile() === true

delete process.env.BUILDKITE_TOKEN
let wt = worktree("buildkite")
let link = plant(wt, ".buildkite-status-last-run")
await check("buildkite-status throttle file is a link", wt,
  async () => (await BuildkiteStatus({ $, client: {}, worktree: wt })).event({ event: { type: "session.created" } }),
  () => isFile(link))

wt = worktree("tmplink")
fs.mkdirSync(path.join(wt, "protdir"))
fs.rmdirSync(path.join(wt, ".tmp"))
fs.symlinkSync(path.join(wt, "protdir"), path.join(wt, ".tmp"))
await check("buildkite-status .tmp is a link to a folder", wt,
  async () => (await BuildkiteStatus({ $, client: {}, worktree: wt })).event({ event: { type: "session.created" } }),
  () => fs.readdirSync(path.join(wt, "protdir")).length === 0)
await check("session-notification .tmp is a link to a folder", wt,
  async () => (await SessionNotification({ $, worktree: wt })).event({ event: { type: "session.created" } }),
  () => fs.readdirSync(path.join(wt, "protdir")).length === 0)

wt = worktree("start")
link = plant(wt, ".session-start")
await check("session-notification .session-start is a link", wt,
  async () => (await SessionNotification({ $, worktree: wt })).event({ event: { type: "session.created" } }),
  () => isFile(link))

wt = worktree("timing")
fs.writeFileSync(path.join(wt, ".tmp", ".session-start"), "100\n")
link = plant(wt, "session-timing.csv")
await check("session-notification session-timing.csv is a link", wt,
  async () => (await SessionNotification({ $, worktree: wt })).event({ event: { type: "session.idle" } }),
  () => isFile(link) && /^\d+,\d+\n$/.test(fs.readFileSync(link, "utf8")))

wt = worktree("fifo")
fs.writeFileSync(path.join(wt, ".tmp", ".session-start"), "100\n")
execFileSync("mkfifo", [path.join(wt, ".tmp", "session-timing.csv")])
await check("session-notification session-timing.csv is a FIFO", wt,
  async () => (await SessionNotification({ $, worktree: wt })).event({ event: { type: "session.idle" } }))

wt = worktree("inject")
const marker = path.join(wt, "PWN")
fs.writeFileSync(path.join(wt, ".tmp", ".session-start"), `x[$(touch ${marker})]\n`)
await check("session-notification .session-start holds shell", wt,
  async () => (await SessionNotification({ $, worktree: wt })).event({ event: { type: "session.idle" } }),
  () => !fs.existsSync(marker))

children.forEach((c) => c.kill("SIGKILL"))
fs.rmSync(scratch, { recursive: true, force: true })
console.log(failed ? `FAIL (${failed})` : "PASS")
process.exit(failed ? 1 : 0)
