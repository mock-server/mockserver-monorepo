import type { Plugin } from "@opencode-ai/plugin"
import { randomBytes } from "node:crypto"
import { constants } from "node:fs"
import fs from "node:fs/promises"
import path from "node:path"

// .tmp/ is writable by sandboxed commands and this plugin is not sandboxed, so it never reads or
// writes through a link at a file's name (or blocks on a FIFO), and treats what it reads as data.
// A link swapped in for .tmp/ itself after the folder check can still move a fixed-name file.
async function readNoFollow(file: string): Promise<string> {
  const handle = await fs.open(file, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK)
  try {
    return await handle.readFile("utf8")
  } finally {
    await handle.close()
  }
}

async function replaceNoFollow(file: string, data: string): Promise<void> {
  if (!(await fs.lstat(path.dirname(file))).isDirectory()) throw new Error(`not a folder: ${file}`)
  const tmp = `${file}.${randomBytes(6).toString("hex")}`
  const flags = constants.O_WRONLY | constants.O_CREAT | constants.O_EXCL | constants.O_NOFOLLOW
  const handle = await fs.open(tmp, flags, 0o644)
  try {
    await handle.writeFile(data)
  } finally {
    await handle.close()
  }
  await fs.rename(tmp, file).catch(async (e) => {
    await fs.unlink(tmp).catch(() => {})
    throw e
  })
}

async function recordTiming(tmpDir: string): Promise<void> {
  const start = (await readNoFollow(path.join(tmpDir, ".session-start")).catch(() => "")).trim()
  if (!/^\d+$/.test(start)) return
  const now = Math.floor(Date.now() / 1000)
  const csv = path.join(tmpDir, "session-timing.csv")
  const previous = await readNoFollow(csv).catch(() => "")
  await replaceNoFollow(csv, `${previous}${now},${now - Number(start)}\n`)
}

export const SessionNotification: Plugin = async ({ $, worktree }) => {
  const tmpDir = path.join(worktree, ".tmp")
  return {
    event: async ({ event }) => {
      if (event.type === "session.created") {
        await fs.mkdir(tmpDir, { recursive: true }).catch(() => {})
        await replaceNoFollow(path.join(tmpDir, ".session-start"), `${Math.floor(Date.now() / 1000)}\n`).catch(() => {})
      }
      if (event.type === "session.idle") {
        await $`osascript -e 'display notification "Task completed" with title "opencode — MockServer"'`
        await recordTiming(tmpDir).catch(() => {})
        await $`bash ${worktree}/.opencode/scripts/aggregate-telemetry.sh ${worktree}/.tmp/decisions >/dev/null 2>&1 || true`
      }
      if (event.type === "session.error") {
        await $`osascript -e 'display notification "Session error occurred" with title "opencode — MockServer" sound name "Basso"'`
      }
    },
  }
}
