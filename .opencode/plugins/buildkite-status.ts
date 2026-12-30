import type { Plugin } from "@opencode-ai/plugin"
import { randomBytes } from "node:crypto"
import { constants } from "node:fs"
import fs from "node:fs/promises"
import path from "node:path"

const THROTTLE_FILE = ".tmp/.buildkite-status-last-run"
const STATUS_FILE = ".tmp/.buildkite-status"
const THROTTLE_HOURS = 1

// .tmp/ is writable by sandboxed commands and this plugin is not sandboxed, so it never writes
// through a link at the file's name: it writes a new file and renames it over the name. A link
// swapped in for .tmp/ itself after the folder check can still move this fixed-name file elsewhere.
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

// A refused write (a link at .tmp/, say) skips the record instead of failing the event.
const record = (file: string, data: string) => replaceNoFollow(file, data).catch(() => {})

async function shouldRun(worktree: string): Promise<boolean> {
  try {
    const stat = await fs.lstat(path.join(worktree, THROTTLE_FILE))
    return Date.now() - stat.mtimeMs > THROTTLE_HOURS * 3600 * 1000
  } catch {
    return true
  }
}

async function ensureDir(dir: string): Promise<void> {
  await fs.mkdir(dir, { recursive: true })
}

export const BuildkiteStatus: Plugin = async ({ $, client, worktree }) => {
  return {
    event: async ({ event }) => {
      if (event.type !== "session.created") return
      if (!(await shouldRun(worktree))) return

      const tmpDir = path.join(worktree, ".tmp")
      await ensureDir(tmpDir)

      const token = process.env.BUILDKITE_TOKEN
      if (!token) {
        await record(
          path.join(worktree, THROTTLE_FILE),
          new Date().toISOString()
        )
        return
      }

      let builds: Array<{
        number: number
        state: string
        message: string
        branch: string
        web_url: string
        created_at: string
      }>
      try {
        const response = await fetch(
          "https://api.buildkite.com/v2/organizations/mockserver/pipelines/mockserver/builds?per_page=5",
          { headers: { Authorization: `Bearer ${token}` } }
        )
        if (!response.ok) {
          await record(
            path.join(worktree, THROTTLE_FILE),
            new Date().toISOString()
          )
          return
        }
        builds = await response.json()
      } catch {
        await record(
          path.join(worktree, THROTTLE_FILE),
          new Date().toISOString()
        )
        return
      }

      const failed = builds.filter((b) => b.state === "failed")
      const TEN_MINUTES = 10 * 60 * 1000
      const stuck = builds.filter(
        (b) =>
          b.state === "scheduled" &&
          Date.now() - new Date(b.created_at).getTime() > TEN_MINUTES
      )

      const problems: string[] = []
      let toastMessage = ""
      let toastVariant: "warning" | "error" = "warning"

      if (stuck.length > 0) {
        const stuckSummary = stuck
          .map(
            (b) =>
              `- Build #${b.number} (${b.branch}): scheduled ${Math.round((Date.now() - new Date(b.created_at).getTime()) / 60000)}min ago — no agent\n  ${b.web_url}`
          )
          .join("\n")
        problems.push(
          `${stuck.length} build(s) stuck waiting for an agent:\n\n${stuckSummary}`
        )
        toastMessage = `Buildkite: ${stuck.length} build(s) waiting for agent — check AWS ASG`
        toastVariant = "error"
      }

      if (failed.length > 0) {
        const failedSummary = failed
          .map(
            (b) =>
              `- Build #${b.number} (${b.branch}): ${b.message?.split("\n")[0] || "no message"}\n  ${b.web_url}`
          )
          .join("\n")
        problems.push(
          `${failed.length} of ${builds.length} recent builds failed:\n\n${failedSummary}`
        )
        if (!toastMessage) {
          toastMessage = `Buildkite: ${failed.length} recent build(s) failing`
        }
      }

      if (problems.length > 0) {
        await record(
          path.join(worktree, STATUS_FILE),
          `# Buildkite Status\n\nChecked at ${new Date().toISOString()}\n\n${problems.join("\n\n---\n\n")}\n`
        )
        await client.tui.showToast({
          body: {
            message: toastMessage,
            variant: toastVariant,
          },
        })
      } else {
        try {
          await fs.unlink(path.join(worktree, STATUS_FILE))
        } catch {}
      }

      await record(
        path.join(worktree, THROTTLE_FILE),
        new Date().toISOString()
      )
    },
  }
}
